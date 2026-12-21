package dev.evvie.waylandcraft.capture;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import org.jetbrains.annotations.Nullable;
import org.lwjgl.system.MemoryUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import dev.evvie.waylandcraft.WaylandCraft;
import dev.evvie.waylandcraft.WindowDisplay;
import dev.evvie.waylandcraft.bridge.WaylandCraftBridge;
import dev.evvie.waylandcraft.localmode.LocalModePolicy;
import dev.evvie.waylandcraft.localmode.LocalModePolicy.WindowDisplayMode;
import dev.evvie.waylandcraft.render.WindowBrightness;
import dev.evvie.waylandcraft.shared.RemoteWindowRenderer;
import net.minecraft.client.Minecraft;

/**
 * 桌面窗口捕获管理器（XDG Desktop Portal / GNOME Mutter ScreenCast + PipeWire）
 *
 * 通过 native bridge 调用 portal_capture_start/frame/stop/list：
 * - start(spec): 启动捕获并返回 PipeWire 节点 ID。spec 支持：
 *   "portal"（系统弹窗选窗口）、"monitor <connector>"（GNOME 直抓显示器）、
 *   "area <x> <y> <w> <h>"（GNOME 直抓区域）。
 * - frame: 返回 [width(4), height(4), rgba...] 或空数组
 * - stop:  停止捕获
 * - list:  枚举可选显示器（GNOME Mutter）
 *
 * v1.6.5：start 必须异步（portal 弹窗等待期间不能阻塞 Minecraft 主线程），
 * 用 {@link #startCaptureSpec(String, Consumer, Consumer)}；带代际/取消逻辑，
 * 弹窗期间 stop 或重复 start 时过期结果丢弃并回收刚建的原生会话。
 *
 * 捕获到的帧通过 {@link RemoteWindowRenderer} 上传为纹理，并以
 * {@link VirtualCaptureWindow} + {@link WindowDisplay} 作为正式本地世界窗口
 * 渲染/参与布局（v1.6.6：不再用浮在镜头前的 SharedWindowDisplay）。
 */
public class PipeWireCaptureManager {
	
	private static final Logger LOGGER = LoggerFactory.getLogger("waylandcraft-capture");
	
	/** 当前激活的捕获会话（同一时间只允许一个） */
	private CaptureSession activeSession = null;
	
	/** 生命周期锁：保护 activeSession / generation / pendingGeneration */
	private final Object lifecycleLock = new Object();
	
	/** 启动代际：每次 start/stop 自增；异步结果回来时过期即丢弃 */
	private long generation = 0;
	
	/** 正在等待 native 返回的启动代际（0 = 无）；用于过期回调安全清理 */
	private long pendingGeneration = 0;
	
	/** native portalCaptureStart 回执解析结果（纯数据，便于单测）。 */
	public static final class StartResult {
		public final boolean ok;
		public final long nodeId;
		public final String error;
		
		private StartResult(boolean ok, long nodeId, String error) {
			this.ok = ok;
			this.nodeId = nodeId;
			this.error = error;
		}
		
		public static StartResult success(long nodeId) {
			return new StartResult(true, nodeId, "");
		}
		
		public static StartResult failure(String error) {
			return new StartResult(false, -1, error == null ? "未知错误" : error);
		}
	}
	
	/** 纯函数：构造 /wl capture monitor 的 native 规格串。 */
	public static String specForMonitor(String connector) {
		if(connector == null || connector.isBlank()) {
			throw new IllegalArgumentException("缺少显示器名称（用 /wl capture list 查看）");
		}
		String c = connector.trim();
		if(c.length() > 128 || c.startsWith("-") || !c.matches("[A-Za-z0-9_.-]+")) {
			throw new IllegalArgumentException("显示器名称非法: " + c);
		}
		return "monitor " + c;
	}
	
	/** 纯函数：构造 /wl capture area 的 native 规格串（x/y 允许负值；w/h 1..16384）。 */
	public static String specForArea(int x, int y, int width, int height) {
		if(width < 1 || width > 16384 || height < 1 || height > 16384) {
			throw new IllegalArgumentException("区域宽高须在 1–16384 之间");
		}
		return "area " + x + " " + y + " " + width + " " + height;
	}
	
	/** 纯函数：解析 native 返回字节（UTF-8 文本 `ok:<node>` / `err:<msg>`）。 */
	public static StartResult parseStartResult(byte[] result) {
		if(result == null || result.length == 0) {
			return StartResult.failure("捕获启动返回空结果（可能被取消或超时）");
		}
		String text = new String(result, StandardCharsets.UTF_8).trim();
		if(text.startsWith("ok:")) {
			String nodeText = text.substring(3).trim();
			try {
				long nodeId = Long.parseLong(nodeText);
				if(nodeId <= 0) return StartResult.failure("无法解析节点 ID: " + text);
				return StartResult.success(nodeId);
			} catch(NumberFormatException e) {
				return StartResult.failure("无法解析节点 ID: " + text);
			}
		}
		if(text.startsWith("err:")) {
			String msg = text.substring(4).trim();
			return StartResult.failure(msg.isEmpty() ? "捕获启动失败（无错误详情）" : msg);
		}
		return StartResult.failure("未知捕获响应: " + text);
	}
	
	/** 纯函数：把 helper list 输出解析为 `connector|WxH` 列表项（忽略未知行）。 */
	public static List<String> parseMonitorLines(String text) {
		List<String> out = new ArrayList<>();
		if(text == null) return out;
		for(String raw : text.split("\\R")) {
			String line = raw.trim();
			if(!line.startsWith("MON ")) continue;
			String rest = line.substring(4).trim();
			int sep = rest.indexOf(' ');
			if(sep <= 0) continue;
			String connector = rest.substring(0, sep).trim();
			String size = rest.substring(sep + 1).trim();
			if(!connector.isEmpty() && !size.isEmpty()) {
				out.add(connector + "|" + size);
			}
		}
		return out;
	}
	
	/**
	 * 异步启动一次捕获（不阻塞调用线程）。
	 * 先在调用线程停掉旧会话，再起守护线程调 native（可能阻塞等待 portal 弹窗）。
	 * 成功/失败回调经 {@link Minecraft#execute(Runnable)} 投回主线程。
	 */
	public void startCaptureSpec(String spec, Consumer<CaptureSession> onStarted, Consumer<String> onFailed) {
		WaylandCraft wlc = WaylandCraft.instance;
		if(wlc == null || wlc.bridge == null) {
			if(onFailed != null) onFailed.accept("WaylandCraft 未初始化");
			return;
		}
		String normalized = spec == null || spec.isBlank() ? "portal" : spec.trim();
		final long myGen;
		CaptureSession old;
		synchronized(lifecycleLock) {
			generation++;
			myGen = generation;
			pendingGeneration = myGen;
			old = activeSession;
			activeSession = null;
		}
		if(old != null) {
			old.stop(); // 停止旧会话并调用 native stop
		}
		Thread worker = new Thread(() -> {
			byte[] raw = null;
			String thrown = null;
			try {
				raw = wlc.bridge.portalCaptureStart(normalized);
			} catch(Throwable t) {
				thrown = t.getMessage() != null ? t.getMessage() : t.toString();
			}
			StartResult parsed = thrown != null ? StartResult.failure(thrown) : parseStartResult(raw);
			final long nodeId = parsed.nodeId;
			final String error = parsed.error;
			final boolean ok = parsed.ok;
			Runnable deliver = () -> completeAsyncStart(wlc, myGen, ok, nodeId, error, onStarted, onFailed);
			try {
				Minecraft.getInstance().execute(deliver);
			} catch(Throwable t) {
				LOGGER.error("Cannot schedule capture start callback on main thread: {}", t.toString());
				if(myGen == currentGeneration()) {
					stopNativeQuietly(wlc);
				}
			}
		}, "waylandcraft-capture-start");
		worker.setDaemon(true);
		worker.start();
	}
	
	private long currentGeneration() {
		synchronized(lifecycleLock) {
			return generation;
		}
	}
	
	private static void stopNativeQuietly(WaylandCraft wlc) {
		try {
			if(wlc != null && wlc.bridge != null) {
				wlc.bridge.portalCaptureStop();
			}
		} catch(Throwable t) {
			LOGGER.warn("Failed to stop native capture: {}", t.toString());
		}
	}
	
	private void completeAsyncStart(WaylandCraft wlc, long myGen, boolean ok, long nodeId, String error,
			Consumer<CaptureSession> onStarted, Consumer<String> onFailed) {
		if(!ok) {
			boolean notify;
			synchronized(lifecycleLock) {
				notify = (myGen == generation && pendingGeneration == myGen);
				if(notify) pendingGeneration = 0;
			}
			if(notify) {
				LOGGER.error("Capture start failed: {}", error);
				if(onFailed != null) onFailed.accept(error);
			} else {
				LOGGER.info("Discarding stale capture failure (generation {} superseded)", myGen);
			}
			return;
		}
		CaptureSession session = null;
		boolean stopOrphanNative = false;
		synchronized(lifecycleLock) {
			if(myGen == generation && pendingGeneration == myGen) {
				pendingGeneration = 0;
				session = new CaptureSession(nodeId);
				activeSession = session;
			} else if(activeSession == null && pendingGeneration == 0) {
				// 期间被 stop/换代且当前无新会话/新启动占用 native 槽：
				// 停掉刚建的原生会话，防止弹窗期间退出/重复导致孤儿捕获。
				stopOrphanNative = true;
			}
		}
		if(session != null) {
			LOGGER.info("Capture started, PipeWire node={}", nodeId);
			if(onStarted != null) onStarted.accept(session);
			return;
		}
		LOGGER.info("Discarding stale capture start result (node={}, generation {} superseded)", nodeId, myGen);
		if(stopOrphanNative) {
			stopNativeQuietly(wlc);
		}
	}
	
	/**
	 * @deprecated 同步版本会在 portal 弹窗期间阻塞调用线程（冻结游戏）；
	 * 保留仅为兼容旧调用点。请改用 {@link #startCaptureSpec(String, Consumer, Consumer)}。
	 */
	@Deprecated
	public CaptureSession startCapture() {
		return startCaptureSync("portal");
	}
	
	private CaptureSession startCaptureSync(String spec) {
		WaylandCraft wlc = WaylandCraft.instance;
		if(wlc == null || wlc.bridge == null) {
			LOGGER.error("Cannot start capture: WaylandCraft not initialized");
			return null;
		}
		stopCapture(); // 停旧会话/取消旧 pending（并递增代际）
		final long myGen;
		synchronized(lifecycleLock) {
			generation++;
			myGen = generation;
			pendingGeneration = myGen;
		}
		byte[] raw = null;
		String thrown = null;
		try {
			raw = wlc.bridge.portalCaptureStart(spec);
		} catch(Throwable t) {
			thrown = t.getMessage() != null ? t.getMessage() : t.toString();
		}
		StartResult parsed = thrown != null ? StartResult.failure(thrown) : parseStartResult(raw);
		CaptureSession session = null;
		boolean stopOrphanNative = false;
		synchronized(lifecycleLock) {
			if(parsed.ok && myGen == generation && pendingGeneration == myGen) {
				pendingGeneration = 0;
				session = new CaptureSession(parsed.nodeId);
				activeSession = session;
			} else if(parsed.ok) {
				if(activeSession == null && pendingGeneration == 0) stopOrphanNative = true;
			} else if(pendingGeneration == myGen) {
				pendingGeneration = 0;
			}
		}
		if(session != null) {
			LOGGER.info("Capture started (sync), PipeWire node={}", parsed.nodeId);
			return session;
		}
		if(stopOrphanNative) {
			stopNativeQuietly(wlc);
		}
		if(!parsed.ok) {
			LOGGER.error("Capture start failed: {}", parsed.error);
		}
		return null;
	}
	
	/** 枚举可选显示器文本（native helper list；失败以 `err:` 开头）。 */
	public String listMonitorsText() {
		WaylandCraft wlc = WaylandCraft.instance;
		if(wlc == null || wlc.bridge == null) return "err:WaylandCraft 未初始化";
		try {
			String text = wlc.bridge.portalCaptureList();
			return text == null ? "err:无法枚举显示器（native 不可用）" : text;
		} catch(Throwable t) {
			String msg = t.getMessage() != null ? t.getMessage() : t.toString();
			return "err:" + msg;
		}
	}
	
	/**
	 * 每帧调用：拉取当前捕获帧并更新纹理。
	 * 由 {@link WaylandCraft#update()} 驱动。
	 */
	public void tick() {
		CaptureSession session;
		synchronized(lifecycleLock) {
			session = activeSession;
		}
		if(session != null) {
			session.tick();
		}
	}
	
	/**
	 * 停止当前捕获会话（如有）并取消正在等待弹窗的异步启动。幂等。
	 */
	public void stopCapture() {
		CaptureSession old;
		synchronized(lifecycleLock) {
			generation++;
			pendingGeneration = 0;
			old = activeSession;
			activeSession = null;
		}
		if(old != null) {
			old.stop();
		} else {
			// 没有 activeSession 但可能正有异步 start 阻塞在 portal 弹窗：
			// 调 native stop 杀掉 helper 取消请求；旧线程稍后返回的结果因
			// 代际过期被 completeAsyncStart 丢弃。
			WaylandCraft wlc = WaylandCraft.instance;
			if(wlc != null && wlc.bridge != null) {
				stopNativeQuietly(wlc);
			}
		}
	}
	
	/**
	 * 当前是否有激活的捕获会话
	 */
	public boolean isCapturing() {
		CaptureSession session;
		synchronized(lifecycleLock) {
			session = activeSession;
		}
		return session != null && session.isRunning();
	}

	/** v1.6.7：是否有异步 start（portal 弹窗）在等待。 */
	public boolean hasPendingStart() {
		synchronized(lifecycleLock) {
			return pendingGeneration != 0;
		}
	}

	/** v1.6.7：活动会话的虚拟捕获窗（未注册/已停止返回 null）。 */
	public @Nullable VirtualCaptureWindow activeVirtualWindow() {
		CaptureSession session;
		synchronized(lifecycleLock) {
			session = activeSession;
		}
		if(session == null || !session.isRunning()) return null;
		VirtualCaptureWindow v = session.getVirtualWindow();
		return v != null && v.isAlive() ? v : null;
	}

	/** v1.6.7：按合成句柄解析活动虚拟捕获窗（无匹配返回 null）。 */
	public @Nullable VirtualCaptureWindow virtualWindowForHandle(long handle) {
		VirtualCaptureWindow v = activeVirtualWindow();
		return v != null && v.getHandle() == handle ? v : null;
	}

	/** v1.6.7：活动虚拟捕获窗句柄快照（供 alive_windows 同步；无则空数组）。 */
	public long[] aliveVirtualHandles() {
		VirtualCaptureWindow v = activeVirtualWindow();
		return v != null ? new long[] { v.getHandle() } : new long[0];
	}
	
	/**
	 * 一次 Portal ScreenCast 捕获会话。
	 *
	 * v1.6.7：捕获不再是"启动即自动显示"。会话建立后注册虚拟捕获窗并
	 * 在 ITEM 模式发放绑定合成句柄的窗口物品（不立即加入 displays），
	 * 玩家右键长按物品才创建 WindowDisplay 并像普通窗口一样摆放/进布局；
	 * LOCAL_DIRECT 模式仍自动显示（无物品体系兜底）。帧用复用直接缓冲经
	 * JNI portalCaptureFrameInto 零堆分配拉取，只在显示存在时上传纹理。
	 */
	public static class CaptureSession {
		
		/** 直接帧缓冲初始容量：8 字节头 + 1080p RGBA（4K 首帧按 native 负返回值自动扩容）。 */
		private static final int INITIAL_FRAME_BUFFER_BYTES = 8 + 1920 * 1080 * 4;
		/** 直接帧缓冲上限：8 + 16384×16384×4（与尺寸守卫同口径）。 */
		private static final long MAX_FRAME_BUFFER_BYTES = 8L + 16384L * 16384L * 4L;
		/** fetch 返回：无新帧 */
		private static final int FETCH_NONE = 0;
		/** fetch 返回：新帧已写入直接缓冲 */
		private static final int FETCH_NEW = 1;
		/** fetch 返回：native 不支持 into 接口，走旧 byte[] 路径 */
		private static final int FETCH_LEGACY = -2;
		
		/** PipeWire 节点 ID（由 native 侧分配） */
		private final long nodeId;
		
		private volatile boolean running = true;
		
		/** 虚拟显示句柄（用 nodeId 合成，避开真实窗口句柄） */
		private final long displayHandle;
		
		private volatile VirtualCaptureWindow virtualWindow = null;
		private RemoteWindowRenderer renderer = null;
		/** 上次已同步的帧尺寸（仅尺寸变化才更新虚拟窗 geometry） */
		private int lastWidth = -1;
		private int lastHeight = -1;
		
		/** 直接帧缓冲：[8 字节小端头][RGBA...]，native 直写、Java 零拷贝上传。 */
		private ByteBuffer frameBuffer = null;
		/** 直接缓冲中当前保留的最近一帧尺寸 */
		private int frameWidth = -1;
		private int frameHeight = -1;
		/** 缓冲内是否存有可上传的帧（物品未放置时也保留最新帧） */
		private boolean hasFrame = false;
		/** 当前保留帧是否尚未成功上传（新帧/显示重建/亮度变化时置位） */
		private boolean frameDirty = false;
		/** 上次成功上传时使用的亮度（NaN=尚未上传） */
		private double lastUploadedBrightness = Double.NaN;
		private boolean legacyWarned = false;
		private long lastFrameWarnMs = 0;
		
		CaptureSession(long nodeId) {
			this.nodeId = nodeId;
			// 用 nodeId 合成句柄；与真实窗口句柄空间隔离（VirtualCaptureWindow 同式）
			this.displayHandle = VirtualCaptureWindow.syntheticHandle(nodeId);
		}
		
		/**
		 * v1.6.7：注册虚拟捕获窗口并授予捕获物品（ITEM 模式）/自动显示（LOCAL_DIRECT 模式）。
		 * ITEM 模式不创建 WindowDisplay——必须由玩家手持物品右键长按放置
		 * （WaylandCraft.updateWorld 物品使用路径）。
		 *
		 * @param title 窗口标题
		 */
		public synchronized void registerToplevel(String title) {
			WaylandCraft wlc = WaylandCraft.instance;
			if(wlc == null) return;
			if(!running) return; // 会话已停止：不再注册孤儿显示/物品
			if(virtualWindow != null) return; // 幂等：同一会话不重复注册
			
			renderer = wlc.remoteWindowRenderer;
			if(renderer == null) return;
			VirtualCaptureWindow v = new VirtualCaptureWindow(nodeId, title, renderer);
			virtualWindow = v;
			// 活动纹理保护：静止画面无新帧时 cleanupOldTextures 也不得逐出
			renderer.protectTexture(displayHandle);
			
			WindowDisplayMode mode = wlc.effectiveDisplayMode();
			if(mode == WindowDisplayMode.ITEM) {
				if(wlc.serverHasMod) {
					// 标准档：服务端权威发放物品；syncToplevels 会带上合成句柄保持有效
					if(wlc.itemManager != null) {
						wlc.itemManager.giveHandlesIfMissing(new long[] { displayHandle });
					}
				}
				else if(LocalModePolicy.LOCAL_ITEMS_ITEMS.equals(LocalModePolicy.normalizeLocalItems(wlc.effectiveLocalItems()))) {
					// 显式 items 档（无 mod、无反作弊）：客户端本地创建物品
					if(wlc.itemManager != null) {
						wlc.itemManager.giveHandlesLocallyIfMissing(new long[] { displayHandle });
					}
				}
				else {
					// 兜底（理论上 effectiveDisplayMode 已排除）：退回自动显示
					wlc.registerCaptureDisplay(v, v.getTitle());
				}
				LOGGER.info("[capture] Registered virtual capture window (item mode): '{}' handle=0x{}",
					v.getTitle(), Long.toHexString(displayHandle));
			}
			else {
				// 无物品体系（LOCAL_DIRECT default）：保持既有自动显示行为
				wlc.registerCaptureDisplay(v, v.getTitle());
				LOGGER.info("[capture] Registered virtual capture display (local-direct mode): '{}' handle=0x{}",
					v.getTitle(), Long.toHexString(displayHandle));
			}
		}
		
		/**
		 * v1.6.7：每帧调用（客户端 tick / 渲染线程）。
		 * - touch 活动纹理，杜绝静止画面 30s 被清理；
		 * - 零堆分配拉帧（portalCaptureFrameInto 写入复用直接缓冲，缓冲不足时按
		 *   native 负返回值扩容重试，帧未消费不丢失）；
		 * - 物品未放置时仅保留最新帧（不 GPU 上传）；显示存在且有新帧/纹理缺失/
		 *   亮度变化才 updateTextureRGBADirect 上传真实时画面。
		 */
		public synchronized void tick() {
			if(!running) return;
			WaylandCraft wlc = WaylandCraft.instance;
			if(wlc == null || wlc.bridge == null || renderer == null || virtualWindow == null) return;
			
			// 静止画面/无新帧也刷新 lastUpdate（双保险：另有 protectTexture 豁免）
			renderer.touch(displayHandle);
			
			WindowDisplay display = wlc.getDisplay(virtualWindow);
			// 运行期因 give 自愈翻到 LOCAL_DIRECT（服务端物品不可用）时自动显示捕获窗
			if(display == null && wlc.effectiveDisplayMode() == WindowDisplayMode.LOCAL_DIRECT) {
				display = wlc.registerCaptureDisplay(virtualWindow, virtualWindow.getTitle());
			}
			
			int fetch = fetchIntoFrameBuffer(wlc);
			if(fetch == FETCH_LEGACY) {
				pollLegacyFrame(wlc, display);
				return;
			}
			if(!hasFrame) return;
			// 捕获物品还在背包/未摆放：只保留缓冲里的最新帧，不上传 GPU
			if(display == null) return;
			
			double brightness = WindowBrightness.current();
			boolean brightnessChanged = Double.isNaN(lastUploadedBrightness)
					|| Double.compare(lastUploadedBrightness, brightness) != 0;
			boolean texturePresent = renderer.hasTexture(displayHandle);
			if(!RemoteWindowRenderer.captureUploadNeeded(true, true, texturePresent, frameDirty, brightnessChanged)) {
				return;
			}
			renderer.updateTextureRGBADirect(displayHandle, frameWidth, frameHeight, frameBuffer, 8);
			if(renderer.hasTexture(displayHandle)) {
				frameDirty = false;
				lastUploadedBrightness = brightness;
			}
			// 尺寸变化时刷新显示几何（虚拟窗 geometry 已在 acceptFrame 更新）
			display.updateGeometry();
		}
		
		/** 确保直接帧缓冲存在且容量 >= needed；不足则分配新缓冲并释放旧缓冲。 */
		private boolean ensureFrameBuffer(int needed) {
			int target = Math.max(needed, INITIAL_FRAME_BUFFER_BYTES);
			if(frameBuffer != null && frameBuffer.capacity() >= target) return true;
			if(target <= 0 || (long) target > MAX_FRAME_BUFFER_BYTES) return false;
			ByteBuffer grown;
			try {
				grown = MemoryUtil.memAlloc(target);
			} catch(Throwable t) {
				LOGGER.warn("[capture] Failed to allocate capture frame buffer ({} bytes): {}", target, t.toString());
				return false;
			}
			grown.order(ByteOrder.LITTLE_ENDIAN);
			if(frameBuffer != null) {
				MemoryUtil.memFree(frameBuffer);
			}
			frameBuffer = grown;
			return true;
		}
		
		/**
		 * v1.6.7：拉取新帧到复用直接缓冲。
		 * @return FETCH_NEW / FETCH_NONE / FETCH_LEGACY
		 */
		private int fetchIntoFrameBuffer(WaylandCraft wlc) {
			if(frameBuffer == null && !ensureFrameBuffer(INITIAL_FRAME_BUFFER_BYTES)) return FETCH_NONE;
			while(true) {
				int capacity = frameBuffer.capacity();
				int result = wlc.bridge.portalCaptureFrameInto(MemoryUtil.memAddress(frameBuffer), capacity);
				if(result == WaylandCraftBridge.CAPTURE_FRAME_INTO_UNAVAILABLE) {
					return FETCH_LEGACY;
				}
				if(result == 0) return FETCH_NONE; // 无新帧
				if(result < 0) {
					long needed = -(long) result;
					if(needed > MAX_FRAME_BUFFER_BYTES) {
						warnFrameThrottled("capture frame too large ({} bytes > {})", needed, MAX_FRAME_BUFFER_BYTES);
						return FETCH_NONE;
					}
					if(needed <= capacity) {
						// 防御：负返回值应大于当前容量；否则避免死循环
						warnFrameThrottled("capture frame into returned -{} with capacity {}", result, capacity);
						return FETCH_NONE;
					}
					if(!ensureFrameBuffer((int) needed)) return FETCH_NONE;
					continue; // 帧未消费：扩容后立即重试
				}
				if(result < 8) return FETCH_NONE;
				int width = frameBuffer.getInt(0);
				int height = frameBuffer.getInt(4);
				if(!acceptFrame(width, height, result - 8)) return FETCH_NONE;
				return FETCH_NEW;
			}
		}
		
		/** 校验并接受一帧（更新虚拟窗 geometry 与待上传状态；不触碰 GL）。 */
		private boolean acceptFrame(int width, int height, int payloadBytes) {
			if(width <= 0 || height <= 0 || width > 16384 || height > 16384) return false;
			long pixelBytes = (long) width * (long) height * 4L;
			if(pixelBytes <= 0L || pixelBytes > Integer.MAX_VALUE) return false;
			if((long) payloadBytes < pixelBytes) return false;
			if(frameBuffer == null || (long) frameBuffer.capacity() < 8L + pixelBytes) return false;
			frameWidth = width;
			frameHeight = height;
			hasFrame = true;
			frameDirty = true;
			if(width != lastWidth || height != lastHeight) {
				lastWidth = width;
				lastHeight = height;
				VirtualCaptureWindow v = virtualWindow;
				if(v != null) v.setSize(width, height);
			}
			return true;
		}
		
		/**
		 * 旧 .so 兼容路径：native 无 portalCaptureFrameInto 时退回 byte[] 帧。
		 * 旧路径为消费式且需要堆拷贝，故仅在显示存在时拉帧上传。
		 */
		private void pollLegacyFrame(WaylandCraft wlc, @Nullable WindowDisplay display) {
			if(display == null) return; // 物品未放置：把帧留给 native 槽，等显示出现再取
			if(!legacyWarned) {
				legacyWarned = true;
				LOGGER.warn("[capture] portalCaptureFrameInto unavailable; using legacy byte[] frame path");
			}
			byte[] frame = wlc.bridge.portalCaptureFrame();
			if(frame == null || frame.length < 8) return;
			ByteBuffer buf = ByteBuffer.wrap(frame).order(ByteOrder.LITTLE_ENDIAN);
			int width = buf.getInt();
			int height = buf.getInt();
			if(width <= 0 || height <= 0 || width > 16384 || height > 16384) return;
			long pixelBytes = (long) width * (long) height * 4L;
			if(pixelBytes <= 0L || frame.length - 8 < pixelBytes) return;
			renderer.updateTextureRGBA(displayHandle, width, height, frame, 8);
			if(renderer.hasTexture(displayHandle)) {
				frameDirty = false;
				lastUploadedBrightness = WindowBrightness.current();
			}
			if(width != lastWidth || height != lastHeight) {
				lastWidth = width;
				lastHeight = height;
				virtualWindow.setSize(width, height);
				display.updateGeometry();
			}
		}
		
		private void warnFrameThrottled(String pattern, Object... args) {
			long now = System.currentTimeMillis();
			if(now - lastFrameWarnMs < 2000) return;
			lastFrameWarnMs = now;
			LOGGER.warn("[capture] " + pattern, args);
		}
		
		/**
		 * 停止捕获并清理显示/物品有效性/纹理/直接缓冲。
		 * 句柄从 aliveVirtualHandles 消失 → 服务端下一 tick 清理对应窗口物品。
		 */
		public synchronized void stop() {
			if(!running) return;
			running = false;
			
			WaylandCraft wlc = WaylandCraft.instance;
			VirtualCaptureWindow v = virtualWindow;
			if(wlc != null && v != null) {
				WindowDisplay d = wlc.getDisplay(v);
				if(d != null) wlc.unregisterCaptureDisplay(d);
			}
			if(frameBuffer != null) {
				try {
					MemoryUtil.memFree(frameBuffer);
				} catch(Throwable t) {
					LOGGER.warn("[capture] Failed to free frame buffer: {}", t.toString());
				}
				frameBuffer = null;
			}
			if(renderer != null) {
				renderer.unprotectTexture(displayHandle);
				// 断线事件可能不在渲染线程：纹理/TextureManager 释放必须回到客户端线程
				boolean onClientThread = false;
				Minecraft mc = null;
				try {
					mc = Minecraft.getInstance();
					onClientThread = mc != null && mc.isSameThread();
				} catch(Throwable ignored) {
					// 测试/无客户端环境：按当前线程直接释放
				}
				if(onClientThread) {
					renderer.destroyTexture(displayHandle);
				}
				else if(mc != null) {
					try {
						mc.execute(() -> renderer.destroyTexture(displayHandle));
					} catch(Throwable t) {
						LOGGER.warn("[capture] Failed to schedule texture destroy on client thread: {}", t.toString());
					}
				}
			}
			if(v != null) {
				v.markDead();
			}
			if(wlc != null && wlc.bridge != null) {
				try {
					wlc.bridge.portalCaptureStop();
				} catch(Throwable t) {
					LOGGER.warn("[capture] portalCaptureStop failed: {}", t.toString());
				}
			}
			hasFrame = false;
			frameDirty = false;
			LOGGER.info("Portal capture stopped");
		}
		
		public boolean isRunning() {
			return running;
		}
		
		/** v1.6.7：当前虚拟捕获窗（会话未注册/已停止返回 null）。 */
		public @Nullable VirtualCaptureWindow getVirtualWindow() {
			return running ? virtualWindow : null;
		}
		
		public long getNodeId() {
			return nodeId;
		}
		
		public long getDisplayHandle() {
			return displayHandle;
		}
	}
}
