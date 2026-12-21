package dev.evvie.waylandcraft.capture;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import dev.evvie.waylandcraft.WaylandCraft;
import dev.evvie.waylandcraft.WindowDisplay;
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
	
	/**
	 * 一次 Portal ScreenCast 捕获会话。
	 * 会话建立后注册一个虚拟显示，把捕获帧渲染到游戏世界。
	 */
	public static class CaptureSession {
		
		/** PipeWire 节点 ID（由 native 侧分配） */
		private final long nodeId;
		
		private volatile boolean running = true;
		
		/** 虚拟显示句柄（用 nodeId 合成，避开真实窗口句柄） */
		private final long displayHandle;
		
		private VirtualCaptureWindow virtualWindow = null;
		private WindowDisplay display = null;
		private RemoteWindowRenderer renderer = null;
		/** 上次已同步的帧尺寸（仅尺寸变化才更新虚拟窗 geometry） */
		private int lastWidth = -1;
		private int lastHeight = -1;
		
		CaptureSession(long nodeId) {
			this.nodeId = nodeId;
			// 用 nodeId 合成句柄；与真实窗口句柄空间隔离（VirtualCaptureWindow 同式）
			this.displayHandle = VirtualCaptureWindow.syntheticHandle(nodeId);
		}
		
		/**
		 * 注册虚拟捕获窗口，把它作为正式本地世界窗口显示到游戏世界
		 * （布局开启且自动加入时进入布局槽位；否则锚定到镜头前 2 格）。
		 * 
		 * @param title 窗口标题
		 */
		public void registerToplevel(String title) {
			WaylandCraft wlc = WaylandCraft.instance;
			if(wlc == null) return;
			if(!running) return; // 会话已停止：不再注册孤儿显示
			if(display != null) return; // 幂等：同一会话不重复注册
			
			renderer = wlc.remoteWindowRenderer;
			virtualWindow = new VirtualCaptureWindow(nodeId, title, renderer);
			display = wlc.registerCaptureDisplay(virtualWindow, title);
			LOGGER.info("Registered portal capture display: '{}'", title);
		}
		
		/**
		 * 拉取最新一帧并更新纹理（需在渲染线程调用）。
		 * v1.6.6：native 为 consume-on-read —— 无新帧时返回空数组（length<8），
		 * 直接返回、不重复上传同一帧；新帧整体传给 offset=8 的重载，避免
		 * System.arraycopy 与逐像素转换。
		 */
		public void tick() {
			if(!running) return;
			WaylandCraft wlc = WaylandCraft.instance;
			if(wlc == null || wlc.bridge == null || renderer == null || display == null || virtualWindow == null) return;
			
			byte[] frame = wlc.bridge.portalCaptureFrame();
			if(frame == null || frame.length < 8) return; // 无新帧（consume-on-read）
			
			ByteBuffer buf = ByteBuffer.wrap(frame).order(ByteOrder.LITTLE_ENDIAN);
			int width = buf.getInt();
			int height = buf.getInt();
			if(width <= 0 || height <= 0 || width > 16384 || height > 16384) return;
			long pixelBytes = (long) width * (long) height * 4L;
			if(pixelBytes <= 0L || frame.length - 8 < pixelBytes) return;
			
			renderer.updateTextureRGBA(displayHandle, width, height, frame, 8);
			// 仅尺寸变化时更新虚拟窗 geometry / 显示几何（避免每帧无谓更新）
			if(width != lastWidth || height != lastHeight) {
				lastWidth = width;
				lastHeight = height;
				virtualWindow.setSize(width, height);
				display.updateGeometry();
			}
		}
		
		/**
		 * 停止捕获并清理显示
		 */
		public void stop() {
			if(!running) return;
			running = false;
			
			WaylandCraft wlc = WaylandCraft.instance;
			if(renderer != null) {
				renderer.destroyTexture(displayHandle);
			}
			if(virtualWindow != null) {
				virtualWindow.markDead();
			}
			if(wlc != null) {
				if(wlc.bridge != null) {
					wlc.bridge.portalCaptureStop();
				}
				if(display != null) {
					wlc.unregisterCaptureDisplay(display);
				}
			}
			LOGGER.info("Portal capture stopped");
		}
		
		public boolean isRunning() {
			return running;
		}
		
		public long getNodeId() {
			return nodeId;
		}
		
		public long getDisplayHandle() {
			return displayHandle;
		}
	}
}
