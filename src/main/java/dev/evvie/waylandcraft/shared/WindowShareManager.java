package dev.evvie.waylandcraft.shared;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;

import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import dev.evvie.waylandcraft.WaylandCraft;
import dev.evvie.waylandcraft.WaylandCraftCommon;
import dev.evvie.waylandcraft.bridge.WLCToplevel;
import dev.evvie.waylandcraft.network.SharedWindowClientHandler;
import dev.evvie.waylandcraft.network.SharedWindowImagePayload;
import dev.evvie.waylandcraft.network.SharedWindowImageChunkPayload;
// B1：帧发送改走 SharedWindowClientHandler.sendIfConnected 统一收口，裸 ClientPlayNetworking 不再使用
import dev.evvie.waylandcraft.render.SharedWindowDisplay;
import dev.evvie.waylandcraft.render.WindowFramebuffer;
import dev.evvie.waylandcraft.utils.WcLogging;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.world.phys.Vec3;

/**
 * 窗口共享管理器（优化版）
 * 
 * 优化内容：
 * 1. 码率限速（Token Bucket）
 * 2. 自适应质量（根据带宽利用率动态调整scale）
 * 3. 像素差异检测（跳过无变化帧）
 */
public class WindowShareManager {
	
	private static final Logger LOGGER = LoggerFactory.getLogger("waylandcraft-share-manager");
	
	private final WaylandCraft clientMod;
	private final WaylandCraftCommon serverMod;
	
	private ImageCapture.CaptureConfig captureConfig;
	private final FrameRateController frameRateController;
	private final DiffUpdateManager diffUpdateManager;
	
	private final Map<Long, ShareState> shareStates = new ConcurrentHashMap<>();
	private boolean sharingEnabled = true;
	
	// === 码率限速 ===
	private long bytesSentThisSecond = 0;
	private long currentSecondStart = 0;
	
	// === 自适应（带宽不足时降 fps，而非降 scale）===
	// v0.9.18：原自适应是降 scale（缩放窗口 UI），违反"远程跟本地渲染一致"底线。
	// 改为动态帧率因子：带宽超限时下调实际 fps（保 scale=1.0 不变），充足时恢复。
	private float adaptiveFpsFactor = 1.0f; // 乘以 maxFps 得到实际帧率上限
	private int adaptiveEvalCounter = 0;
	private int adaptiveOverLimitCount = 0;    // 连续超限帧数
	private int adaptiveUnderUtilCount = 0;    // 连续低利用帧数
	private static final int ADAPTIVE_EVAL_INTERVAL = 60; // 每60帧评估一次
	private static final float ADAPTIVE_FPS_MIN = 0.25f;  // 最低降到目标帧率的 25%
	private static final float ADAPTIVE_FPS_MAX = 1.0f;
	private static final float ADAPTIVE_FPS_DOWN = 0.9f;  // 超限时降 10%
	private static final float ADAPTIVE_FPS_UP = 1.1f;    // 低利用时提 10%
	
	// === 帧间统计 ===
	private long adaptiveFrameBytes = 0; // 当前评估周期内的总字节
	private boolean lastFrameOverLimit = false;
	
	// === 心跳帧 ===
	// v1.6.21：事件驱动——无内容变化不发帧；仅长间隔用已编码帧（不重捕获/重编码）
	// 兜底新加入观众能拿到静态窗口首帧。
	private static final long HEARTBEAT_INTERVAL_MS = 30_000;
	
	// === JPEG 大小保护 / 编码耗时 ===
	// 整帧 capture+encode（含降级重编码）超过 20ms 时 LOGGER.debug 输出，用于诊断发送端是否吃紧
	private static final long ENCODE_WARN_THRESHOLD_NANOS = 20_000_000L; // 20ms
	
	public WindowShareManager(WaylandCraft clientMod) {
		this.clientMod = clientMod;
		this.serverMod = null;
		// ⑨ v1.4.9 用户裁定默认：scale=1.0（底线绝不动）、quality=0.95（默认最高档；
		// 1.0 是 JPEG 病态档——体积暴涨 40%+ 无视觉增益，故"最高"取 0.95）、
		// fps=0（解除帧率上限，跟随性能；diff 跳帧+每窗在途 1 帧编码自然节流）。
		// maxBitrate=40000（40Mbps 宽松天花板）：它是画质自适应环的负载信号——
		// 正常单窗/局域网永远用不满（≈不限速），仅多窗高画质并发时触发
		// "降 fps → 降 quality"的自动降载（默认最高、按负载自动降低/提高）。
		// v1.6.21：默认无损一比一（scale 锁 1.0、不再做 JPEG 质量降级；无限码率，事件驱动
		// 只发真实变化帧；延迟由 playout 缓冲吸收）。
		this.captureConfig = new ImageCapture.CaptureConfig(1.0f, 1.0f, 0, true, 0, 3, 0, false, "lossless", 0.0f);
		this.frameRateController = new FrameRateController();
		this.diffUpdateManager = new DiffUpdateManager();
		
		registerClientEvents();
		LOGGER.info("WindowShareManager initialized (client)");
	}
	
	public WindowShareManager(WaylandCraftCommon serverMod) {
		this.clientMod = null;
		this.serverMod = serverMod;
		this.captureConfig = null;
		this.frameRateController = new FrameRateController();
		this.diffUpdateManager = new DiffUpdateManager();
		
		LOGGER.info("WindowShareManager initialized (server)");
	}
	
	private void registerClientEvents() {
		ClientPlayConnectionEvents.DISCONNECT.register((handler, server) -> {
			handleDisconnect();
		});
	}
	
	/**
	 * 共享窗口音频捕获（每窗口独立轨道；多窗口同时共享时全部窗口同时有声音）。
	 * audioDesiredHandles = 当前应处于捕获状态的窗口 handle 集合（主线程维护，
	 * executor 执行启动前用其做 stale-intent 检查）。
	 */
	private volatile AudioCaptureManager audioCapture;
	private final Set<Long> audioDesiredHandles = ConcurrentHashMap.newKeySet();
	
	// ===== ⑧ v1.4.8 异步基础设施（命名/守护/惰性重建规范与 relay 线程池一致） =====
	//
	// 音频同步 executor：AudioCaptureManager.start/stop 内含同步 JNI（native PipeWire
	// boot 预算 10s + ack 15s + 线程 join）+ X11 枚举。旧实现全部在命令线程/渲染线程
	// 串行执行，`/wl share start all` 就是 N 次"停旧起新"全套阻塞——"瞬间卡一下"的
	// 主病灶。现在主线程只登记每窗口意图并异步投递 start/stop 任务；每个窗口各自
	// 独立 native 会话，互不抢占（不再有单例"最后窗口跟随"）。
	private final Object audioExecLock = new Object();
	private java.util.concurrent.ExecutorService audioSyncExecutor;
	
	// 编码 executor：JPEG/PNG 编码 + 大小保护重编码全部出渲染线程（1080p PNG 编码
	// 50–200ms/帧在旧路径直接压在渲染线程 = "分享时特别卡"的稳态病灶）。
	// 每窗口至多一帧在途（帧序 + 过载自然丢新帧，与 viewer 解码管线同范式）。
	private final Object encodeExecLock = new Object();
	private java.util.concurrent.ExecutorService encodeExecutor;
	private static final int ENCODE_THREADS = 2;
	/** 首帧风暴预算：新窗口首帧每 tick 最多放行这么多个（start all 第二波卡顿的闸门） */
	static final int FIRST_FRAME_CAPTURES_PER_TICK = 2;
	
	public boolean startSharing(long windowHandle, String windowTitle) {
		return startSharing(windowHandle, windowTitle, null);
	}

	/**
	 * 开始共享窗口。
	 * @param targetPlayer 定向共享目标玩家名（null/空 = 公开共享给所有人）
	 */
	public boolean startSharing(long windowHandle, String windowTitle, String targetPlayer) {
		if(clientMod == null) {
			LOGGER.warn("Cannot start sharing on server side");
			return false;
		}
		// ⑩ 共享注册/帧中继 100% 依赖服务端 mod，vanilla 服务端下会静默失效——明确拒绝
		if(!clientMod.requireServerMod("多人共享")) return false;

		if(shareStates.containsKey(windowHandle)) {
			LOGGER.warn("Window 0x{} is already being shared", Long.toHexString(windowHandle));
			return false;
		}
		
		ShareState state = new ShareState(windowHandle, windowTitle);
		shareStates.put(windowHandle, state);
		
		SharedWindowClientHandler.requestWindowRegister(windowHandle, windowTitle, targetPlayer);
		
		// 多窗口音频并行：登记该窗口应捕获，并异步启动它的独立捕获轨；
		// 其它共享窗口的捕获轨不受影响。快照在主线程完成（合成器句柄 JNI）。
		AudioCaptureManager capture = resolveAudioCapture();
		if(capture != null) {
			audioDesiredHandles.add(windowHandle);
			WLCToplevel toplevel = getLocalWindow(windowHandle);
			String appId = toplevel != null ? toplevel.appID : null;
			AudioCaptureManager.WindowAudioInfo target =
				capture.snapshotWindow(windowHandle, windowTitle, appId);
			scheduleAudioStart(windowHandle, target, capture);
		}
		
		LOGGER.info("Started sharing window 0x{}: {}", Long.toHexString(windowHandle), windowTitle);
		return true;
	}

	/**
	 * 开始共享一个 X11 窗口（XGetImage 抓帧）。
	 * 用于微信等 X11-only 应用：它们不在 xdg toplevel 列表里，
	 * 没有 wayland framebuffer，必须直接从 X server 抓像素。
	 *
	 * @param xid X window id（也作为共享 handle 使用）
	 * @param title 窗口标题
	 * @param displayName X display（如 ":2"，null = 默认 DISPLAY）
	 * @param appId 应用 ID（WM_CLASS 实例名），用于音频 PID 匹配
	 * @param pid 窗口进程 PID（_NET_WM_PID）
	 */
	public boolean startX11Sharing(long xid, String title, String displayName, String appId, int pid) {
		return startX11Sharing(xid, title, displayName, appId, pid, null);
	}

	/**
	 * 开始共享一个 X11 窗口（XGetImage 抓帧）。
	 * 用于微信等 X11-only 应用：它们不在 xdg toplevel 列表里，
	 * 没有 wayland framebuffer，必须直接从 X server 抓像素。
	 *
	 * @param xid X window id（也作为共享 handle 使用）
	 * @param title 窗口标题
	 * @param displayName X display（如 ":2"，null = 默认 DISPLAY）
	 * @param appId 应用 ID（WM_CLASS 实例名），用于音频 PID 匹配
	 * @param pid 窗口进程 PID（_NET_WM_PID）
	 * @param targetPlayer 定向共享目标玩家名（null/空 = 公开共享给所有人）
	 */
	public boolean startX11Sharing(long xid, String title, String displayName, String appId, int pid, String targetPlayer) {
		if(clientMod == null) {
			LOGGER.warn("Cannot start sharing on server side");
			return false;
		}
		// ⑩ 同上：共享必须有服务端中继
		if(!clientMod.requireServerMod("多人共享")) return false;

		if(shareStates.containsKey(xid)) {
			LOGGER.warn("X11 window 0x{} is already being shared", Long.toHexString(xid));
			return false;
		}

		// 校验窗口可访问
		dev.evvie.waylandcraft.utils.X11Capture.Geometry geo =
			dev.evvie.waylandcraft.utils.X11Capture.getGeometry(displayName, xid);
		if(geo == null) {
			LOGGER.warn("Cannot access X11 window 0x{} on display '{}'", Long.toHexString(xid), displayName);
			return false;
		}

		ShareState state = new ShareState(xid, title, ShareState.Source.X11, displayName, xid);
		state.x11Width = geo.width();
		state.x11Height = geo.height();
		state.x11RootX = geo.rootX();
		state.x11RootY = geo.rootY();
		state.x11AppId = appId;
		state.x11Pid = pid;
		shareStates.put(xid, state);

		SharedWindowClientHandler.requestWindowRegister(xid, title, targetPlayer);

		// 多窗口音频并行：X11 窗口同样分配独立捕获轨（key = xid）；
		// 主线程快照 appId/pid 信息，executor 异步启动，不影响其它窗口。
		AudioCaptureManager capture = resolveAudioCapture();
		if(capture != null) {
			audioDesiredHandles.add(xid);
			AudioCaptureManager.WindowAudioInfo target =
				capture.snapshotWindow(xid, title, appId);
			scheduleAudioStart(xid, target, capture);
		}

		LOGGER.info("Started sharing X11 window 0x{}: {} ({}x{} on {})",
			Long.toHexString(xid), title, geo.width(), geo.height(), displayName);
		return true;
	}
	
	public boolean stopSharing(long windowHandle) {
		ShareState state = shareStates.remove(windowHandle);
		if(state == null) {
			LOGGER.warn("Window 0x{} is not being shared", Long.toHexString(windowHandle));
			return false;
		}
		
		SharedWindowClientHandler.requestWindowUnregister(windowHandle);
		
		// 只停该窗口自己的音频捕获轨；其它共享窗口的音频照常。
		scheduleAudioStop(windowHandle);
		
		diffUpdateManager.clearWindow(windowHandle);
		frameRateController.reset(windowHandle);
		ImageCapture.clearDiffCache(windowHandle);
		ImageCapture.cleanupPbo(windowHandle);
		ImageCapture.cleanupScaleFbo(windowHandle);
		// ⑧ 编码在途帧持有的 raw slot / diff 基准缓冲随窗口释放
		ImageCapture.cleanupRawSlots(windowHandle);
		
		LOGGER.info("Stopped sharing window 0x{}", Long.toHexString(windowHandle));
		return true;
	}
	
	public void update() {
		if(clientMod == null || !sharingEnabled || shareStates.isEmpty()) return;
		
		// 重置每秒码率计数器
		long now = System.currentTimeMillis();
		if(now - currentSecondStart > 1000) {
			bytesSentThisSecond = 0;
			currentSecondStart = now;
		}
		
		// ⑧ 首帧风暴预算：start all 后 N 个新窗口不再同 tick 全部放行首帧
		// （旧路径每窗首帧 2–3 次全帧同步回读 + 编码，N 倍同帧执行 = "瞬间卡一下"的
		// 第二波；预算把错峰摊到后续 tick，稳态老窗口完全不受影响）
		for(ShareState state : pickCaptureOrder(shareStates.values(), FIRST_FRAME_CAPTURES_PER_TICK)) {
			updateSharedWindow(state);
		}
	}
	
	/**
	 * ⑧ 纯函数（可单测）：本轮 update() 允许处理的窗口。稳态窗（frameCount&gt;0）直通；
	 * 首帧窗（frameCount==0）消耗预算，超出者顺延后续 tick。null 元素安全跳过。
	 */
	static List<ShareState> pickCaptureOrder(Iterable<ShareState> states, int firstFrameBudget) {
		List<ShareState> out = new ArrayList<>();
		int budget = Math.max(0, firstFrameBudget);
		for(ShareState s : states) {
			if(s == null) continue;
			if(s.frameCount == 0) {
				if(budget <= 0) continue;
				budget--;
			}
			out.add(s);
		}
		return out;
	}
	
	/**
	 * 更新单个共享窗口（⑧ v1.4.8 异步管线版）
	 *
	 * 旧实现全程压在渲染线程：回读（diff 时两次）→ JPEG/PNG 编码（1080p PNG
	 * 可达 50–200ms）→ 降级重编码每轮再回读+再编 → 组包发送。这是
	 * "分享窗口特别卡"的稳态病灶，start all 首帧风暴时还要 ×N。
	 *
	 * 新管线（三条线程职责清晰，帧序由"每窗在途 1 帧"保证）：
	 *   渲染线程：帧率闸 → 编码在途闸 → GPU blit 缩放 + PBO 回读进窗口自有
	 *             **双缓冲 raw slot**（一次回读；diff 检测与编码共用同一份数据，
	 *             旧 diff 路径的第二次全量回读就此消除）→ meta 快照 → 提交编码任务
	 *   编码线程：JPEG/PNG 编码 + 大小保护降级重编码（纯 CPU，不碰 GL/MC 状态）
	 *             → 释放 slot → Minecraft.execute 回渲染线程收尾
	 *   渲染线程：码率闸 / 自适应评估 / 组 payload / 发送 / 统计（与旧路径同样的
	 *             单线程所有权，计数器无需加锁）
	 *
	 * captureTs 语义变化（⑧）：由"发送时刻"改为"**捕获时刻**"——真内容时间，
	 * 编码排队延迟进 transit 下界观测（SharePlayoutController 共享时钟自然吸收），
	 * 不再进入排期环节；音频轨 poll 回推的 captureTs 同为内容时刻，两轨同锚。
	 *
	 * 底线不变：scale 永不动（大小保护只降 quality）、心跳帧语义、大小保护降级
	 * 强制 JPEG（v0.2.32 教训）、超限丢帧。
	 */
	private void updateSharedWindow(ShareState state) {
		// X11 窗口走独立抓帧路径（XGetImage，无 framebuffer/toplevel）
		if(state.source == ShareState.Source.X11) {
			updateSharedWindowX11(state);
			return;
		}

		ImageCapture.CaptureConfig effectiveConfig = state.getEffectiveConfig(captureConfig);
		WLCToplevel toplevel = getLocalWindow(state.windowHandle);
		if(toplevel == null || !toplevel.isMapped() || toplevel.framebuffer == null) {
			return;
		}
		WindowFramebuffer fb = toplevel.framebuffer;

		// === v1.6.21 事件驱动门：只有内容版本/窗口变换/配置变化才捕获； ===
		// 编码仍在 Asynchronous executor，渲染线程零 encode/零整帧拷贝。
		long version = fb.getRenderVersion();
		long metaKey = waylandMetaKey(state, toplevel, fb, effectiveConfig);
		long configKey = captureConfigKey(effectiveConfig);
		boolean sameFrame = state.frameCount > 0
			&& state.lastCapturedFramebuffer == fb
			&& state.lastCapturedVersion == version
			&& state.lastCapturedMetaKey == metaKey
			&& state.lastCapturedConfigKey == configKey;
		boolean settle = sameFrame && state.settlePending;
		long nowMs = System.currentTimeMillis();
		if(sameFrame && !settle) {
			state.skippedFrames++;
			if(nowMs - state.lastFrameSentTime <= HEARTBEAT_INTERVAL_MS) return;
			// 心跳：复用上帧已编码 payload（不重捕获/不重编码），让后加入观众拿到静态画面
			SharedWindowImagePayload cached = state.lastEncodedPayload;
			if(cached != null) {
				SharedWindowImagePayload hb = cached.withTiming(nowMs, (int) state.frameCount);
				if(SharedWindowClientHandler.sendIfConnected(hb, "shared-window heartbeat")) {
					state.lastEncodedPayload = hb;
					state.lastFrameSentTime = nowMs;
				}
			}
			return;
		}

		// 帧率限制（仅对显式 maxFps>0 生效；默认 0 = 事件驱动不限制）
		int effectiveFps = effectiveConfig.maxFps <= 0 ? 0
			: Math.max(1, Math.round(effectiveConfig.maxFps * adaptiveFpsFactor));
		if(effectiveFps > 0 && !frameRateController.shouldUpdate(state.windowHandle, effectiveFps)) {
			return;
		}
		if(state.encodeBusy) {
			state.encodeDroppedFrames++;
			return;
		}

		// === 1:1 捕获：scale 强制 1.0（禁止缩略/JPEG 降级）；PBO 回读只进单槽 ===
		ImageCapture.RawFrame raw = ImageCapture.captureRawFrame(state.windowHandle, fb, 1.0f);
		if(raw == null) return;

		// 记录本次捕获请求版本；PBO 双缓冲稳态返回上一请求帧内容，
		// settlePending 让下一帧（即使内容不变）再捕获一次，确保最终画面精确落地。
		state.lastCapturedFramebuffer = fb;
		state.lastCapturedVersion = version;
		state.lastCapturedMetaKey = metaKey;
		state.lastCapturedConfigKey = configKey;
		state.settlePending = !settle;

		// === meta 快照（仅事件触发时构建，不再每帧分配） ===
		EncodeJob job = new EncodeJob();
		job.state = state;
		job.raw = raw;
		job.config = effectiveConfig;
		job.captureTs = nowMs;
		job.frameSeq = (int) state.frameCount;
		job.originalW = fb.getWidth();
		job.originalH = fb.getHeight();
		job.xOff = fb.getXOff();
		job.yOff = fb.getYOff();
		job.geometryWidth = toplevel.geometry.width();
		job.geometryHeight = toplevel.geometry.height();
		if(clientMod != null) {
			for(var display : clientMod.displays) {
				if(display.window.getHandle() == state.windowHandle) {
					Vec3 pivot = display.pivot;
					Vec3 normal = display.normal();
					Vec3 d = display.down();
					job.pivotX = pivot.x; job.pivotY = pivot.y; job.pivotZ = pivot.z;
					job.normalX = normal.x; job.normalY = normal.y; job.normalZ = normal.z;
					job.downX = d.x; job.downY = d.y; job.downZ = d.z;
					job.viewScale = display.viewScale;
					break;
				}
			}
		}
		job.senderPixelsPerBlock = senderPixelsPerBlock();
		
		state.encodeBusy = true;
		try {
			ensureEncodeExecutor().submit(() -> runEncode(job));
		} catch(RejectedExecutionException e) {
			state.encodeBusy = false;
			ImageCapture.releaseRawFrame(raw);
			job.raw = null;
		}
	}

	/** 事件驱动版本签名辅助：窗口变换/尺寸/偏移/几何/PPB/scale（任意变化需重捕获）。 */
	private long waylandMetaKey(ShareState state, WLCToplevel toplevel, WindowFramebuffer fb,
			ImageCapture.CaptureConfig config) {
		long h = 1469598103934665603L;
		double px = 0, py = 0, pz = 0;
		double nx = 0, ny = 0, nz = 1;
		double dx = 0, dy = -1, dz = 0;
		double viewScale = 1.0;
		if(clientMod != null) {
			for(var display : clientMod.displays) {
				if(display.window.getHandle() == state.windowHandle) {
					Vec3 pivot = display.pivot;
					Vec3 normal = display.normal();
					Vec3 d = display.down();
					px = pivot.x; py = pivot.y; pz = pivot.z;
					nx = normal.x; ny = normal.y; nz = normal.z;
					dx = d.x; dy = d.y; dz = d.z;
					viewScale = display.viewScale;
					break;
				}
			}
		}
		h = mixLong(h, fb.getXOff());
		h = mixLong(h, fb.getYOff());
		h = mixLong(h, fb.getWidth());
		h = mixLong(h, fb.getHeight());
		if(toplevel.geometry != null) {
			h = mixLong(h, toplevel.geometry.x());
			h = mixLong(h, toplevel.geometry.y());
			h = mixLong(h, toplevel.geometry.width());
			h = mixLong(h, toplevel.geometry.height());
		}
		h = mixLong(h, Double.doubleToLongBits(px));
		h = mixLong(h, Double.doubleToLongBits(py));
		h = mixLong(h, Double.doubleToLongBits(pz));
		h = mixLong(h, Double.doubleToLongBits(nx));
		h = mixLong(h, Double.doubleToLongBits(ny));
		h = mixLong(h, Double.doubleToLongBits(nz));
		h = mixLong(h, Double.doubleToLongBits(dx));
		h = mixLong(h, Double.doubleToLongBits(dy));
		h = mixLong(h, Double.doubleToLongBits(dz));
		h = mixLong(h, Double.doubleToLongBits(viewScale));
		h = mixLong(h, senderPixelsPerBlock());
		h = mixLong(h, Float.floatToIntBits(config.scale));
		return h;
	}

	private static long captureConfigKey(ImageCapture.CaptureConfig config) {
		if(config == null) return 0L;
		long h = 1469598103934665603L;
		h = mixLong(h, Float.floatToIntBits(config.scale));
		h = mixLong(h, config.diffUpdate ? 1 : 0);
		return h;
	}

	private static long mixLong(long h, long v) {
		h ^= v;
		return h * 1099511628211L;
	}
	
	/** 惰性创建编码线程池（daemon；断线不销毁——任务自校验 shareStates） */
	private java.util.concurrent.ExecutorService ensureEncodeExecutor() {
		synchronized(encodeExecLock) {
			if(encodeExecutor == null || encodeExecutor.isShutdown() || encodeExecutor.isTerminated()) {
				java.util.concurrent.atomic.AtomicInteger idx = new java.util.concurrent.atomic.AtomicInteger();
				encodeExecutor = java.util.concurrent.Executors.newFixedThreadPool(ENCODE_THREADS, r -> {
					Thread t = new Thread(r, "waylandcraft-share-encode-" + idx.getAndIncrement());
					t.setDaemon(true);
					return t;
				});
			}
			return encodeExecutor;
		}
	}
	
	/**
	 * ⑧ 编码任务：渲染线程填好输入快照，编码线程只读这些字段；
	 * 结果经 Minecraft.execute 回渲染线程组包发送（netty 入队也留在主线程，
	 * 与旧路径同线程语义，规避 ClientPlayNetworking 线程约束的不确定性）。
	 */
	private static final class EncodeJob {
		ShareState state;
		ImageCapture.RawFrame raw;          // wayland 路径：窗口 slot（编码完释放）
		ImageCapture.CaptureConfig config;
		long captureTs;
		int frameSeq;
		int originalW, originalH, xOff, yOff, geometryWidth, geometryHeight;
		double pivotX = 0, pivotY = 0, pivotZ = 0;
		double normalX = 0, normalY = 0, normalZ = 1;
		double downX = 0, downY = -1, downZ = 0;
		double viewScale = 1.0;
		int senderPixelsPerBlock = 500;
		// X11 专用
		boolean x11;
		String x11Display;
		long x11Xid;
		java.nio.ByteBuffer x11Buffer;      // 编码线程本地（XGetImage 结果，无 slot 池）
		int x11SrcW, x11SrcH, x11TargetW, x11TargetH;
		// 编码结果
		byte[] result;
		int degradeRounds;
		boolean sizeDropped;
	}
	
	/**
	 * ⑧ 编码线程：JPEG/PNG 编码 + 大小保护（只降 quality，scale 冻结——单槽捕获天然保持）。
	 * 与旧 captureFrameWithSizeProtection 语义逐条对齐：降级轮强制 JPEG
	 * （v0.2.32 教训：PNG 无损路径 quality 无效，降级必须能生效）、超限丢帧、每轮 WARN。
	 */
	private void runEncode(EncodeJob job) {
		long frameStart = System.nanoTime();
		try {
			ImageCapture.CaptureConfig config = job.config;
			byte[] imageData;
			int w, h;
			if(job.x11) {
				dev.evvie.waylandcraft.utils.X11Capture.Frame frame =
					dev.evvie.waylandcraft.utils.X11Capture.captureRgba(job.x11Display, job.x11Xid);
				if(frame == null) {
					completeEncode(job, null, 0, false);
					return;
				}
				int srcW = frame.width();
				int srcH = frame.height();
				if(srcW <= 0 || srcH <= 0) {
					completeEncode(job, null, 0, false);
					return;
				}
				java.nio.ByteBuffer rgba = frame.rgba();
				job.state.x11Width = srcW;
				job.state.x11Height = srcH;
				job.state.x11RootX = frame.rootX();
				job.state.x11RootY = frame.rootY();
				job.x11SrcW = srcW; job.x11SrcH = srcH;
				job.x11TargetW = srcW; job.x11TargetH = srcH;
				job.x11Buffer = rgba;
				// v1.6.21：1:1 无损（不缩放/不 JPEG）
				imageData = LosslessCodec.encode(rgba, srcW, srcH, false);
				w = srcW; h = srcH;
			}
			else {
				// v1.6.21：WCL1 无损（Paeth+Deflate），保留 alpha/全色深，逐字节 1:1
				imageData = LosslessCodec.encode(job.raw.buffer, job.raw.width, job.raw.height, true);
				w = job.raw.width; h = job.raw.height;
			}
			long frameNanos = System.nanoTime() - frameStart;
			if(WcLogging.verbose() && frameNanos > ENCODE_WARN_THRESHOLD_NANOS) {
				LOGGER.debug("Window 0x{} async lossless encode took {} ms ({} bytes)",
					Long.toHexString(job.state.windowHandle), String.format("%.1f", frameNanos / 1_000_000.0),
					imageData == null ? 0 : imageData.length);
			}
			completeEncode(job, imageData, 0, false);
		} finally {
			if(job.raw != null) {
				ImageCapture.releaseRawFrame(job.raw);
			}
		}
	}
	
	/** ⑧ 编码完回渲染线程收尾（execute 失败=MC 正在关闭，直接清在途标志） */
	private void completeEncode(EncodeJob job, byte[] data, int degradeRounds, boolean sizeDropped) {
		job.result = data;
		job.degradeRounds = degradeRounds;
		job.sizeDropped = sizeDropped;
		try {
			Minecraft.getInstance().execute(() -> finishEncodedFrame(job));
		} catch(Throwable t) {
			job.state.encodeBusy = false;
		}
	}
	
	/**
	 * 渲染线程收尾：码率闸/自适应评估/无损帧封装/发送/统计。
	 * v1.6.21：无损 data 超过单包安全上限时分成多个 chunk payload 发送；
	 * 单包则正常发送并缓存一份供 30s 心跳复用（不重编码）。
	 */
	private void finishEncodedFrame(EncodeJob job) {
		ShareState state = job.state;
		state.encodeBusy = false;
		if(clientMod == null || !sharingEnabled || !shareStates.containsKey(state.windowHandle)) {
			return;
		}
		byte[] imageData = job.result;
		if(imageData == null) return;
		ImageCapture.CaptureConfig config = job.config;
		
		// === 码率限速（默认 maxBitrate=0 不限；用户显式设置时保留） ===
		if(config.maxBitrate > 0) {
			long maxBytesPerSecond = (long)config.maxBitrate * 1000 / 8;
			if(bytesSentThisSecond + imageData.length > maxBytesPerSecond) {
				state.rateLimitedFrames++;
				lastFrameOverLimit = true;
				adaptiveOverLimitCount++;
				adaptiveUnderUtilCount = 0;
				return;
			}
			lastFrameOverLimit = false;
		}
		
		// 自适应质量评估保留（lossless 下 quality 不生效，但保持统计/接口兼容）
		adaptiveEvalCounter++;
		adaptiveFrameBytes += imageData.length;
		if(adaptiveEvalCounter >= ADAPTIVE_EVAL_INTERVAL) {
			evaluateAdaptiveQuality(config);
			adaptiveEvalCounter = 0;
			adaptiveFrameBytes = 0;
		}
		
		byte[] processedData = job.x11 ? imageData : diffUpdateManager.processFrame(state.windowHandle, imageData);
		if(processedData == null) return;
		
		long now = System.currentTimeMillis();
		SharedWindowImagePayload imagePayload = job.x11
			? new SharedWindowImagePayload(
				state.windowHandle, 0, 0, 0,
				job.x11SrcW, job.x11SrcH,
				processedData,
				0, 0, 0,
				0, 0, 1,
				0, -1, 0,
				1.0, job.x11SrcW, job.x11SrcH,
				job.senderPixelsPerBlock,
				job.captureTs, job.frameSeq)
			: new SharedWindowImagePayload(
				state.windowHandle, 0, job.xOff, job.yOff,
				job.originalW, job.originalH,
				processedData,
				job.pivotX, job.pivotY, job.pivotZ,
				job.normalX, job.normalY, job.normalZ,
				job.downX, job.downY, job.downZ,
				job.viewScale, job.geometryWidth, job.geometryHeight,
				job.senderPixelsPerBlock,
				job.captureTs, job.frameSeq);

		boolean sent;
		if(processedData.length <= SharedWindowImagePayload.MAX_SINGLE_FRAME_BYTES) {
			sent = SharedWindowClientHandler.sendIfConnected(imagePayload, "shared-window frame");
			state.lastEncodedPayload = sent ? imagePayload : state.lastEncodedPayload;
		} else {
			sent = sendChunkedFrame(imagePayload);
			state.lastEncodedPayload = null; // 大帧不额外保留一份压缩缓冲
		}
		if(!sent) return;

		bytesSentThisSecond += processedData.length;
		state.lastUpdateTime = now;
		state.lastFrameSentTime = now;
		state.frameCount++;
		state.totalBytes += processedData.length;
		state.currentFps = frameRateController.getCurrentFps(state.windowHandle);
		state.currentBitrate = bytesSentThisSecond * 8 / 1000;
	}

	/** v1.6.21：大无损帧按 <=1.5MB 分片发送（每片独立 CustomPacketPayload）。 */
	private static boolean sendChunkedFrame(SharedWindowImagePayload payload) {
		byte[] data = payload.imageData();
		int total = data.length;
		int chunkCount = (total + SharedWindowImageChunkPayload.MAX_CHUNK_BYTES - 1) / SharedWindowImageChunkPayload.MAX_CHUNK_BYTES;
		if(chunkCount <= 0 || chunkCount > SharedWindowImageChunkPayload.MAX_CHUNKS) {
			LOGGER.error("Lossless frame too large to chunk: window=0x{} bytes={} chunks={}",
				Long.toHexString(payload.windowHandle()), total, chunkCount);
			return false;
		}
		for(int i = 0; i < chunkCount; i++) {
			int off = i * SharedWindowImageChunkPayload.MAX_CHUNK_BYTES;
			int len = Math.min(SharedWindowImageChunkPayload.MAX_CHUNK_BYTES, total - off);
			byte[] chunk = new byte[len];
			System.arraycopy(data, off, chunk, 0, len);
			SharedWindowImageChunkPayload cp = payload.asChunk(i, chunkCount, off, chunk);
			if(!SharedWindowClientHandler.sendIfConnected(cp, "shared-window frame chunk")) return false;
		}
		return true;
	}
	
	/**
	 * 更新单个 X11 共享窗口（⑧ v1.4.8：整段挪进编码线程）。
	 *
	 * 与 wayland 路径的区别：
	 * - 没有 toplevel/framebuffer，直接问 X server 要像素（XGetImage 往返）；
	 * - 没有本地 WindowDisplay，用默认变换（原点正对）；
	 * - 不做 diff 检测（X11 抓帧已经是整帧开销，diff 收益低，先全帧发送）。
	 *
	 * ⑧ X11 抓帧是 X 连接往返 + 逐像素缩放 + 编码，全部无 GL 依赖、连接独立，
	 * 旧实现把它们压在渲染线程 = X11 窗口共享的稳态卡顿。现在 updateSharedWindowX11
	 * 只做闸门与意图快照，真实工作由 runEncode(job.x11) 分支完成；几何字段经
	 * volatile 写回供交互注入读"最近一帧"（抓帧失败仍按旧语义跳过本帧）。
	 */
	private void updateSharedWindowX11(ShareState state) {
		ImageCapture.CaptureConfig effectiveConfig = state.getEffectiveConfig(captureConfig);

		// X11 无 Wayland damage 事件源；默认限 10fps 防 XGetImage 每渲染帧空转
		int configuredFps = effectiveConfig.maxFps <= 0 ? 10 : effectiveConfig.maxFps;
		int effectiveFps = Math.max(1, Math.round(configuredFps * adaptiveFpsFactor));
		if(!frameRateController.shouldUpdate(state.windowHandle, effectiveFps)) {
			return;
		}
		if(state.encodeBusy) {
			state.encodeDroppedFrames++;
			return;
		}

		EncodeJob job = new EncodeJob();
		job.state = state;
		job.x11 = true;
		job.config = effectiveConfig;
		job.x11Display = state.x11Display;
		job.x11Xid = state.x11Xid;
		job.captureTs = System.currentTimeMillis();
		job.frameSeq = (int) state.frameCount;
		job.senderPixelsPerBlock = senderPixelsPerBlock();
		state.encodeBusy = true;
		try {
			ensureEncodeExecutor().submit(() -> runEncode(job));
		} catch(RejectedExecutionException e) {
			state.encodeBusy = false;
		}
	}

	/** 发送端自己的 pixelsPerBlock（与 wayland 路径一致） */
	private int senderPixelsPerBlock() {
		if(WaylandCraft.instance != null && WaylandCraft.instance.settings != null) {
			return WaylandCraft.instance.settings.getPixelsPerBlock();
		}
		return 500;
	}

	/** 最近邻 RGBA 缩放（top-down） */
	private static java.nio.ByteBuffer scaleRgbaNearest(java.nio.ByteBuffer src, int srcW, int srcH, int dstW, int dstH) {
		java.nio.ByteBuffer dst = java.nio.ByteBuffer.allocateDirect(dstW * dstH * 4).order(java.nio.ByteOrder.nativeOrder());
		for(int y = 0; y < dstH; y++) {
			int srcY = y * srcH / dstH;
			for(int x = 0; x < dstW; x++) {
				int srcX = x * srcW / dstW;
				int si = (srcY * srcW + srcX) * 4;
				int di = (y * dstW + x) * 4;
				dst.put(di, src.get(si));
				dst.put(di + 1, src.get(si + 1));
				dst.put(di + 2, src.get(si + 2));
				dst.put(di + 3, src.get(si + 3));
			}
		}
		return dst;
	}

	// ⑧ v1.4.8：旧 encodeJpegWithSizeProtection（渲染线程同步编码 + 每轮 rewind 重编码）
	// 由 runEncode 的 x11 分支取代——大小保护/降级阶梯/WARN 语义逐条保留，编码挪出渲染线程。

	// ⑧ v1.4.8：旧 captureFrameWithSizeProtection（渲染线程"回读→编码→每轮降级再回读再编码"）
	// 由管线取代：渲染线程只 captureRawFrame 一次进 slot（PBO 异步回读），runEncode 在编码
	// 线程对同一份 slot 数据做编码与降级重编码（forceJpeg 语义保留，scale 天然冻结——
	// 重编码不再需要重回读，比旧路径每轮少 1 次全帧回读）。
	
	/**
	 * 在降级阶梯中取严格小于 current 的最大档位；阶梯为 null 或无更小档位时返回 -1。
	 * ⑨ 包私有：ShareQualityLadderTest 直打（降/升档对偶语义的回归网）。
	 */
	static float nextLadderValue(float[] ladder, float current) {
		if(ladder == null) {
			return -1f;
		}
		float best = -1f;
		for(float v : ladder) {
			if(v < current - 1e-4f && v > best) {
				best = v;
			}
		}
		return best;
	}
	
	/**
	 * 评估自适应帧率
	 * 带宽超限 → 降 fps（保 scale=1.0 不变），低利用 → 恢复 fps
	 */
	private void evaluateAdaptiveQuality(ImageCapture.CaptureConfig config) {
		if(config.maxBitrate <= 0) return; // 无码率限制时不做自适应
		
		long maxBytesPerSecond = (long)config.maxBitrate * 1000 / 8;
		float utilization = maxBytesPerSecond > 0 ? (float)adaptiveFrameBytes / (maxBytesPerSecond * ADAPTIVE_EVAL_INTERVAL / 20) : 0;
		
		if(adaptiveOverLimitCount >= ADAPTIVE_EVAL_INTERVAL / 2) {
			// 超过一半帧数都超限 → 降 fps（绝不降 scale，避免缩放窗口 UI）
			adaptiveFpsFactor = Math.max(ADAPTIVE_FPS_MIN, adaptiveFpsFactor * ADAPTIVE_FPS_DOWN);
			// 分级=细节（INFO→debug）：自适应调速是周期控制环噪声，发布档
			// latest.log 默认不可见；调优时把 log4j2 的本 mod logger 提到
			// DEBUG 即可看回。分级表见 docs/LOGGING.md。
			LOGGER.debug("[ADAPTIVE] FPS factor decreased to {} (over limit: {} frames)", String.format("%.2f", adaptiveFpsFactor), adaptiveOverLimitCount);
			adaptiveOverLimitCount = 0;
			// ⑨ v1.4.9 第二维降载（用户裁定：画质按负载自动降低）：fps 已降到最低档
			// 仍持续超限 → 才动 quality（沿阶梯下一档）。fps 优先、画质兜底，
			// 保证不到万不得已不牺牲观感。
			if(adaptiveFpsFactor <= ADAPTIVE_FPS_MIN + 0.001f) {
				if(++adaptiveQualityDownStreak >= QUALITY_DOWN_STREAK) {
					lowerAdaptiveQuality(config);
				}
			}
			else {
				adaptiveQualityDownStreak = 0;
			}
		} else if(utilization < 0.5f && adaptiveFpsFactor < ADAPTIVE_FPS_MAX) {
			// 利用率低于50% → 恢复 fps（逐步回到目标帧率）
			adaptiveFpsFactor = Math.min(ADAPTIVE_FPS_MAX, adaptiveFpsFactor * ADAPTIVE_FPS_UP);
			LOGGER.debug("[ADAPTIVE] FPS factor increased to {} (utilization: {}%)", String.format("%.2f", adaptiveFpsFactor), String.format("%.1f", utilization * 100));
			adaptiveUnderUtilCount = 0;
		}
		else if(utilization < 0.4f && adaptiveFpsFactor >= ADAPTIVE_FPS_MAX - 0.001f) {
			// ⑨ v1.4.9 升载：fps 已满且带宽持续宽裕 → 沿阶梯升回画质
			//（升档更保守：连续 QUALITY_UP_STREAK 个周期 ≈ 15s 才升一档，防振荡）
			if(++adaptiveQualityUpStreak >= QUALITY_UP_STREAK) {
				raiseAdaptiveQuality(config);
			}
		}
		else {
			adaptiveQualityDownStreak = 0;
			adaptiveQualityUpStreak = 0;
		}
	}
	
	// ===== ⑨ v1.4.9 自适应画质（默认最高档，按负载自动降低/提高；scale 永不动） =====
	/** 当前自适应画质（-1 = 未启用自适应，用 config.quality）。编码线程跨线程读 → volatile */
	private volatile float adaptiveQuality = -1f;
	private int adaptiveQualityDownStreak = 0;
	private int adaptiveQualityUpStreak = 0;
	/** fps 到底仍连续这么多个评估周期超限才降画质（fps 优先、画质兜底） */
	static final int QUALITY_DOWN_STREAK = 2;
	/** fps 已满且连续这么多个评估周期低利用才升画质（≈15s/档，防振荡） */
	static final int QUALITY_UP_STREAK = 6;
	
	private float currentAdaptiveQuality(ImageCapture.CaptureConfig config) {
		float aq = adaptiveQuality;
		return aq < 0 ? config.quality : aq;
	}
	
	private void lowerAdaptiveQuality(ImageCapture.CaptureConfig config) {
		float next = nextLadderValue(config.jpegQualityLadder, currentAdaptiveQuality(config));
		adaptiveQualityDownStreak = 0;
		if(next < 0) return; // 阶梯底，无可再降
		adaptiveQuality = next;
		adaptiveQualityUpStreak = 0;
		LOGGER.info("[share] adaptive quality lowered to {} (bandwidth saturated even at min fps)", String.format("%.2f", next));
	}
	
	private void raiseAdaptiveQuality(ImageCapture.CaptureConfig config) {
		float next = nextLadderUpValue(config.jpegQualityLadder, currentAdaptiveQuality(config));
		adaptiveQualityUpStreak = 0;
		if(next < 0) return; // 阶梯顶（默认最高档），无可再升
		adaptiveQuality = next;
		adaptiveQualityDownStreak = 0;
		LOGGER.info("[share] adaptive quality raised to {} (sustained bandwidth headroom)", String.format("%.2f", next));
	}
	
	/** ⑨ 纯函数（可单测）：阶梯中取严格大于 current 的最小档；无更高档/阶梯空返回 -1 */
	static float nextLadderUpValue(float[] ladder, float current) {
		if(ladder == null) return -1f;
		float best = -1f;
		for(float v : ladder) {
			if(v > current + 1e-4f && (best < 0 || v < best)) {
				best = v;
			}
		}
		return best;
	}
	
	/** ⑨ 编码线程取生效画质：自适应未启用时用配置值（默认最高档恒定） */
	private float effectiveQuality(ImageCapture.CaptureConfig config) {
		return currentAdaptiveQuality(config);
	}
	
	/**
	 * 纯函数（可单测）：executor 执行某窗口 start 前是否仍应启动——
	 * handle 有效、窗口仍在共享表且仍在当前 desired 集合、尚未有捕获轨。
	 * 用于丢弃 start all 连发后窗口已停止等过期任务；多窗口各自独立启动，
	 * 不再合并成单例。
	 */
	static boolean shouldStartAudioForHandle(long handle, boolean desired, boolean stillShared, boolean alreadyStarted) {
		return handle != 0 && desired && stillShared && !alreadyStarted;
	}

	@Nullable
	private AudioCaptureManager resolveAudioCapture() {
		AudioCaptureManager cap = audioCapture;
		if(cap == null && WaylandCraft.instance != null) {
			cap = WaylandCraft.instance.audioCaptureManager;
			if(cap != null) audioCapture = cap;
		}
		return cap;
	}

	/** 惰性创建音频同步 executor（单线程串行 native start/stop，保证顺序与幂等）。 */
	private java.util.concurrent.ExecutorService ensureAudioSyncExecutor() {
		synchronized(audioExecLock) {
			if(audioSyncExecutor == null || audioSyncExecutor.isShutdown() || audioSyncExecutor.isTerminated()) {
				audioSyncExecutor = java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
					Thread t = new Thread(r, "waylandcraft-share-audio");
					t.setDaemon(true);
					return t;
				});
			}
			return audioSyncExecutor;
		}
	}

	/**
	 * 异步启动单窗口独立音频捕获。target 是主线程已解析好的不可变快照
	 * （executor 线程不再触碰合成器句柄 JNI）；若任务执行时窗口已停止共享
	 * 或意图已撤销则跳过，绝不启动孤儿会话。
	 */
	private void scheduleAudioStart(long handle, AudioCaptureManager.WindowAudioInfo target,
			AudioCaptureManager capture) {
		try {
			ensureAudioSyncExecutor().submit(() -> {
				try {
					if(!shouldStartAudioForHandle(handle, audioDesiredHandles.contains(handle),
							shareStates.containsKey(handle), capture.isStarted(handle))) {
						LOGGER.debug("Audio start skipped for stale window 0x{} (desired/shared/alreadyStarted)",
							Long.toHexString(handle));
						return;
					}
					boolean ok = capture.start(target);
					if(ok) {
						LOGGER.info("Audio sharing enabled for 0x{} ({} active window(s))",
							Long.toHexString(handle), capture.getTrackCount());
					} else {
						LOGGER.warn("Audio capture start failed for 0x{} (other shared windows keep their audio)",
							Long.toHexString(handle));
					}
				} catch(Throwable t) {
					LOGGER.error("Audio capture start task failed for 0x{}", Long.toHexString(handle), t);
				}
			});
		} catch(java.util.concurrent.RejectedExecutionException e) {
			LOGGER.debug("Audio start executor rejected (0x{}), deferred", Long.toHexString(handle));
		}
	}

	/**
	 * 异步停止单窗口音频捕获（只停该窗口；其它窗口的捕获轨继续）。
	 */
	private void scheduleAudioStop(long handle) {
		audioDesiredHandles.remove(handle);
		AudioCaptureManager capture = audioCapture;
		if(capture == null) return;
		try {
			ensureAudioSyncExecutor().submit(() -> {
				try {
					capture.stop(handle);
				} catch(Throwable t) {
					LOGGER.warn("Audio capture stop task failed for 0x{}", Long.toHexString(handle), t);
				}
			});
		} catch(java.util.concurrent.RejectedExecutionException e) {
			LOGGER.debug("Audio stop executor rejected (0x{}), deferred", Long.toHexString(handle));
		}
	}

	/**
	 * 异步停止全部窗口音频捕获（断线/退出；幂等，先清 desired 使未执行 start 跳过）。
	 */
	private void scheduleAudioStopAll() {
		AudioCaptureManager capture = audioCapture;
		if(capture == null) return;
		try {
			ensureAudioSyncExecutor().submit(() -> {
				try {
					capture.stopAll();
				} catch(Throwable t) {
					LOGGER.warn("Audio capture stopAll task failed", t);
				}
			});
		} catch(java.util.concurrent.RejectedExecutionException e) {
			LOGGER.debug("Audio stopAll executor rejected, deferred");
		}
	}

	@Nullable
	private WLCToplevel getLocalWindow(long windowHandle) {
		if(clientMod == null || clientMod.bridge == null) {
			return null;
		}
		return clientMod.bridge.getToplevel(windowHandle);
	}
	
	private void handleDisconnect() {
		// v1.6.1（退出加固 a）→ v1.6.2（审计 P0#1）：owner 侧共享 teardown **两段式**。
		// DISCONNECT 事件在 netty 线程触发——旧实现在此直接调
		// ImageCapture.cleanupAllWindowResources()（glDeleteBuffers/glDeleteFramebuffers，
		// netty 线程无 current GL context）：驱动若抛异常会把 teardown 打断在中段
		// （stage 31 之后不再执行 → 音频停会话永不投递 = PipeWire 会话泄漏不投递），
		// 最坏驱动 UB。现在照抄观众侧 SharedWindowClientHandler（v1.6.1）成熟范式：
		//  段一（本线程）：纯 Java 状态/派生缓存（shareStates/diff/fps/ImageCapture
		//    的 map 表）——立即清，杜绝 cleared 后仍有帧入队（幂等：全为 clear/置 0）。
		//  段二（客户端/渲染线程，经 Minecraft.execute 投递）：GL 资源释放 + 音频
		//    停会话投递（executor 异步）。任务因进程退出未执行：泄漏随进程消亡，
		//    远好于错误线程释放。execute 投递失败（无客户端）时同步兜底执行。
		dev.evvie.waylandcraft.utils.ShutdownTrace.stage(30, "owner 侧共享 teardown 进入 shares="
				+ shareStates.size());
		shareStates.clear();
		diffUpdateManager.clear();
		frameRateController.clear();
		adaptiveFpsFactor = 1.0f;
		bytesSentThisSecond = 0;
		ImageCapture.clearAllDiffCaches();
		ImageCapture.cleanupAllRawSlots();
		audioDesiredHandles.clear();
		dev.evvie.waylandcraft.utils.ShutdownTrace.stage(31, "共享状态/派生缓存已清（netty 线程，未触碰 GL）");
		Minecraft mc = Minecraft.getInstance();
		boolean posted = false;
		if(mc != null) {
			try {
				mc.execute(this::finishDisconnectClientThread);
				posted = true;
			} catch(Throwable t) {
				// 主循环已停（退出风暴）：下面同步兜底
				LOGGER.debug("Disconnect GL cleanup post failed, running inline: {}", t.toString());
			}
		}
		if(!posted) {
			finishDisconnectClientThread();
		}
		dev.evvie.waylandcraft.utils.ShutdownTrace.stage(33, "owner 侧 teardown 状态段完成（GL/音频段已安排）");
		LOGGER.info("Cleared all share states due to disconnect");
	}

	/**
	 * handleDisconnect 段二（渲染线程）：GL 资源释放 + 音频停会话投递。
	 * 各步独立 try/catch——GL 释放失败绝不阻断音频停投递（PipeWire 流必须活着时停，
	 * 这是原泄漏的修复点）；audioCapture 不置 null：置 null 会让 executor 里的
	 * stop 任务读到 null 而跳过（幂等 stop 由 isStarted 把关）。幂等：重复调用皆 no-op。
	 *
	 * 线程守卫：BlockableEventLoop.submit 在**主循环已停**（退出风暴）时会在调用
	 * 线程内联执行任务——若发生在 netty 线程，又回到"无 GL context 调 glDelete*"
	 * 的原缺陷。这里显式验线程：非客户端线程则跳过 GL（泄漏随进程消亡，与观众侧
	 * v1.6.1 纪律一致），音频停投递走 executor 与线程无关、照常。
	 */
	private void finishDisconnectClientThread() {
		Minecraft mc = Minecraft.getInstance();
		if(mc != null && !mc.isSameThread()) {
			dev.evvie.waylandcraft.utils.ShutdownTrace.stage(32,
					"ImageCapture GL 释放被投递到非客户端线程（" + Thread.currentThread().getName()
							+ "），跳过——泄漏随进程消亡");
			scheduleAudioStopAll();
			return;
		}
		try {
			ImageCapture.cleanupAllWindowResources();
			dev.evvie.waylandcraft.utils.ShutdownTrace.stage(32, "ImageCapture GL 资源已释放（渲染线程）");
		} catch(Throwable t) {
			dev.evvie.waylandcraft.utils.ShutdownTrace.stage(32, "ImageCapture GL 释放异常（继续音频停投递）: " + t);
			LOGGER.warn("[shutdown] owner 侧 ImageCapture GL 释放失败（音频停投递继续）: {}", t.toString());
		}
		scheduleAudioStopAll();
	}
	
	@Nullable
	public ShareState getShareState(long windowHandle) {
		return shareStates.get(windowHandle);
	}
	
	public Map<Long, ShareState> getAllShareStates() {
		return Map.copyOf(shareStates);
	}
	
	public void setCaptureConfig(ImageCapture.CaptureConfig config) {
		this.captureConfig = config;
		// ⑨ 手动画质/帧率变更即复位自适应画质（新配置档成为基准，避免环状态覆盖手动档）
		this.adaptiveQuality = -1f;
		this.adaptiveQualityDownStreak = 0;
		this.adaptiveQualityUpStreak = 0;
		LOGGER.info("Updated capture config: {}", config.getSummary());
	}
	
	public void setPerWindowConfig(long windowHandle, ImageCapture.CaptureConfig config) {
		ShareState state = shareStates.get(windowHandle);
		if(state == null) {
			LOGGER.warn("Cannot set per-window config: window 0x{} not shared", Long.toHexString(windowHandle));
			return;
		}
		state.perWindowConfig = config;
		LOGGER.info("Set per-window config for 0x{}: {}", Long.toHexString(windowHandle), config.getSummary());
	}
	
	public void clearPerWindowConfig(long windowHandle) {
		ShareState state = shareStates.get(windowHandle);
		if(state != null) {
			state.perWindowConfig = null;
			LOGGER.info("Cleared per-window config for 0x{}", Long.toHexString(windowHandle));
		}
	}
	
	public void setSharingEnabled(boolean enabled) {
		this.sharingEnabled = enabled;
		LOGGER.info("Sharing {}", enabled ? "enabled" : "disabled");
	}
	
	public boolean isSharingEnabled() {
		return sharingEnabled;
	}
	
	/**
	 * 获取自适应帧率因子（供stats命令使用；1.0 = 满目标帧率）
	 */
	public float getAdaptiveFpsFactor() {
		return adaptiveFpsFactor;
	}
	
	/**
	 * 获取当前码率利用率（0.0-1.0+）
	 */
	public float getBitrateUtilization() {
		if(captureConfig == null || captureConfig.maxBitrate <= 0) return 0;
		long maxBytesPerSecond = (long)captureConfig.maxBitrate * 1000 / 8;
		return maxBytesPerSecond > 0 ? (float)bytesSentThisSecond / maxBytesPerSecond : 0;
	}
	
	public String getStats() {
		long totalFrames = shareStates.values().stream().mapToLong(s -> s.frameCount).sum();
		long totalBytes = shareStates.values().stream().mapToLong(s -> s.totalBytes).sum();
		long totalSkipped = shareStates.values().stream().mapToLong(s -> s.skippedFrames).sum();
		long totalRateLimited = shareStates.values().stream().mapToLong(s -> s.rateLimitedFrames).sum();
		long totalDegraded = shareStates.values().stream().mapToLong(s -> s.degradedFrames).sum();
		long totalSizeDropped = shareStates.values().stream().mapToLong(s -> s.sizeDroppedFrames).sum();
		
		return String.format("Windows: %d, Frames: %d, Skipped: %d, RateLimited: %d, Degraded: %d, SizeDropped: %d, Bytes: %d, FpsFactor: %.2f, Quality: %s, Utilization: %.1f%%",
			shareStates.size(), totalFrames, totalSkipped, totalRateLimited, totalDegraded, totalSizeDropped, totalBytes,
			adaptiveFpsFactor, adaptiveQuality < 0 ? "config" : String.format("%.2f (adaptive)", adaptiveQuality), getBitrateUtilization() * 100);
	}
	
	/**
	 * 共享状态
	 */
	public static class ShareState {
		/** 窗口像素来源：wayland 窗口（framebuffer 抓帧）还是 X11 窗口（XGetImage 抓帧） */
		public enum Source { WAYLAND, X11 }

		public final long windowHandle;
		public final String windowTitle;
		// P2-18：非 final——音频回落候选按"最近启动"选择；单测需要可控注入该时刻
		public long startTime;

		public final Source source;

		// === X11 共享专用 ===
		public final String x11Display;   // X display（如 ":2"），仅 X11 源
		public final long x11Xid;         // X window id（== windowHandle），仅 X11 源
		public volatile int x11Width = 0;      // 最近一次抓帧的原始窗口宽
		public volatile int x11Height = 0;     // 最近一次抓帧的原始窗口高
		public volatile int x11RootX = 0;      // 窗口原点在根窗口的 X（交互注入用）
		public volatile int x11RootY = 0;      // 窗口原点在根窗口的 Y（交互注入用）
		public volatile String x11AppId = null;
		public volatile int x11Pid = 0;

		public long lastUpdateTime = 0;
		public long lastFrameSentTime = 0;   // 最近一次实际发送帧的时间（心跳帧用）
		public long frameCount = 0;
		// v1.6.21 事件驱动捕获状态（仅渲染线程读写）
		WindowFramebuffer lastCapturedFramebuffer;
		long lastCapturedVersion = -1;
		long lastCapturedMetaKey = Long.MIN_VALUE;
		long lastCapturedConfigKey = Long.MIN_VALUE;
		boolean settlePending = false;
		/** 最近一次单包已发送 payload（30s 心跳复用；不分片大帧为 null 省内存） */
		volatile SharedWindowImagePayload lastEncodedPayload;
		public long totalBytes = 0;
		public long skippedFrames = 0;      // diff检测跳过的帧数
		/** ⑧ v1.4.8：编码在途帧占位时丢弃的新帧数（编码跟不上的自然背压计数，诊断用） */
		public long encodeDroppedFrames = 0;
		/** ⑧ 每窗口至多一帧在途编码（仅渲染线程读写） */
		volatile boolean encodeBusy = false;
		public long rateLimitedFrames = 0;   // 码率限制跳过的帧数
		public long degradedFrames = 0;      // 因超限降级后实际发送的帧数
		public long sizeDroppedFrames = 0;   // 降级后仍超限被丢弃的帧数
		public int currentFps = 0;           // 当前实际帧率
		public long currentBitrate = 0;      // 当前码率 (kbps)

		public ImageCapture.CaptureConfig perWindowConfig = null;

		public ShareState(long windowHandle, String windowTitle) {
			this(windowHandle, windowTitle, Source.WAYLAND, null, windowHandle);
		}

		public ShareState(long windowHandle, String windowTitle, Source source, String x11Display, long x11Xid) {
			this.windowHandle = windowHandle;
			this.windowTitle = windowTitle;
			this.source = source;
			this.x11Display = x11Display;
			this.x11Xid = x11Xid;
			this.startTime = System.currentTimeMillis();
		}

		public ImageCapture.CaptureConfig getEffectiveConfig(ImageCapture.CaptureConfig globalConfig) {
			return perWindowConfig != null ? perWindowConfig : globalConfig;
		}
	}
}
