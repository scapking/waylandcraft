package dev.evvie.waylandcraft.shared;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;

import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import dev.evvie.waylandcraft.WaylandCraft;
import dev.evvie.waylandcraft.bridge.WaylandCraftBridge;
import dev.evvie.waylandcraft.network.SharedWindowAudioPayload;
import dev.evvie.waylandcraft.network.SharedWindowClientHandler;
import dev.evvie.waylandcraft.utils.X11WindowLister;
// B1：PCM 分包发送改走 SharedWindowClientHandler.sendIfConnected 统一收口
import net.minecraft.client.Minecraft;

/**
 * 共享窗口音频捕获管理器（发送端）。
 *
 * 流程：
 * 1. start(handle, title, appId)：解析窗口所属进程 PID（SO_PEERCRED /
 *    X11 _NET_WM_PID），交给 native。native 优先按 PID 直连该应用自己的
 *    PipeWire 播放流节点捕获（mode=per-app，"只要窗口的声音"）；应用没有
 *    播放流节点或 PID 未知时进入 mode=waiting——无 PCM、无捕获流、会话存活，
 *    native watchdog 每 ~1s 重扫拓扑，窗口应用一出声立即绑定（"不退避始终
 *    窗口，没有声音就是没有声音，不要录音的声音"——用户裁定 2026-11-30，
 *    整机 monitor 自动降级路径已移除，仅手动通道保留）。start 对 waiting
 *    同样返回成功（会话已就绪）。
 * 2. tick()：周期 poll native 累积的 PCM，分包成 SharedWindowAudioPayload
 *    发送；并周期同步 native 状态 JSON（watchdog 可能随时重连/退等/绑定，
 *    mode 会变）。
 * 3. stop()：停止 native 捕获。
 *
 * 实际捕获模式/目标节点以 native 状态 JSON 为准（audio_capture.rs），
 * getStatusSummary 透出 mode / target node / reason / 最近候选扫描摘要。
 */
public class AudioCaptureManager {
	
	private static final Logger LOGGER = LoggerFactory.getLogger("waylandcraft-audio-capture");
	
	/** 单包 PCM 上限（30KB，远低于协议包上限，避免大包卡服务器） */
	private static final int MAX_PACKET_BYTES = 30_000;
	
	/** poll 间隔：每 100ms 拉一次 PCM 并发送 */
	private static final long POLL_INTERVAL_MS = 100;

	// B1（v1.5.3, issue8）：断线竞态窗内被连接守卫拦下的 tick 次数。
	// DISCONNECT 事件在网络线程触发，而 audioCapture.stop() 由 WindowShareManager
	// 的 executor 异步执行——窗口期内 started 仍为 true，tick 的裸
	// ClientPlayNetworking.send 会对空连接抛 IllegalStateException 每 100ms
	// 上抛一次刷崩 tick。守卫见 tick 开头；计数透出到 getStatusSummary。
	private volatile long noConnectionSkips = 0;
	
	private final WaylandCraft clientMod;
	
	/** handle -> 发送序号 */
	private long lastPollTime = 0;
	private int seqCounter = 0;
	/** ⑧ v1.4.8：start/stop 挪到 waylandcraft-share-audio executor 线程，
	 *  tick()/isStarted() 仍在主线程读 —— 跨线程可见性必须 volatile */
	private volatile boolean started = false;
	private boolean firstAudioLogged = false;
	private long totalAudioBytes = 0;
	private long nextAudioLogBytes = 1_000_000;

	// 全链路状态追踪（供 /wl audio status 查询）
	private volatile int resolvedPid = -1;        // 来源：窗口 → PID
	private volatile String sourceStage = "idle"; // 来源解析方式（wayland / x11 / none）
	private volatile String lastError = null;     // 最近一次失败原因
	private volatile long sentPackets = 0;        // 接口：已发送的音频包数
	private volatile long startedAt = 0;          // 捕获启动时间戳

	// native 捕获模式（audio_capture.rs 状态 JSON 透出；watchdog 会动态改）：
	// mode = per-app | waiting | monitor-fallback（仅手动通道） | none，
	// per-app 时显示选中的 node.name；waiting 时显示最近候选扫描摘要。
	// 状态 JSON 的 bind_level = exact|client|tree|name|appname（native 五级
	// 证据分级，appname 为 v1.5.6 新增最弱级：application.process.binary
	// 缺席时 application.name 整 token 覆盖 comm，绑定时 native 打
	// "weak-evidence appname" 留痕）；link_method = null(target.object)
	// | pw-link。两者随 native JSON 原样透出在下方 "native:" 行。
	private volatile String nativeMode = "none";
	private volatile int nativeTargetNode = 0;
	private volatile String nativeTargetName = "";
	private volatile String nativeFallbackReason = null;
	// waiting 每轮重扫的候选摘要（native last_scan：pid/comm/候选数/命中结论）
	private volatile String nativeLastScan = null;
	private volatile long lastNativeSync = 0;

	/** native 状态同步节流（per-app/monitor 切换要能在 /wl audio status 看到） */
	private static final long NATIVE_SYNC_INTERVAL_MS = 2000;
	
	public AudioCaptureManager(WaylandCraft clientMod) {
		this.clientMod = clientMod;
	}
	
	/**
	 * v1.6.2（审计 P0#2）：窗口 → 音频源**快照值对象**。
	 *
	 * 根因：WindowShareManager 的 share-audio executor 线程旧版直调
	 * bridge.toplevelPid/getSatelliteDisplay——native 侧 jptr_to_instance! 对
	 * 合成器对象裸指针**无校验**，而渲染线程可同时 free 同一句柄（窗口销毁/
	 * surface 树重建）= UAF 窗口（崩溃主嫌家族）。修法：**主线程**发起
	 * requestAudioSync 时就把 handle→(pid/satelliteDisplay/title/appId) 解析成
	 * 本不可变值对象传进 executor，executor 只消费值；X11 枚举/锁文件读取是
	 * 独立的 socket/file IO（不触碰合成器指针），留在 executor 无碍。
	 */
	public record WindowAudioInfo(long handle, int waylandPid, @Nullable String satelliteDisplay,
			@Nullable String title, @Nullable String appId) {}

	/**
	 * 主线程（客户端/渲染线程）把窗口解析为音频源快照：仅有的两处合成器句柄
	 * JNI（toplevelPid/getSatelliteDisplay）在这里执行，之后一切跨线程传递
	 * 都是纯值。失败按 0/null 快照（executor 侧走 X11 枚举回退，语义同旧）。
	 */
	public WindowAudioInfo snapshotWindow(long windowHandle, @Nullable String title, @Nullable String appId) {
		String satelliteDisplay = null;
		int pid = 0;
		if(clientMod != null && clientMod.bridge != null) {
			try {
				String d = clientMod.bridge.getSatelliteDisplay();
				if(d != null && !d.isEmpty()) satelliteDisplay = d;
			} catch(Throwable t) {
				LOGGER.debug("Failed to query satellite display", t);
			}
			// 1. 原生 wayland 窗口：直接问 compositor（SO_PEERCRED）；
			//    xid（X11 共享句柄）查不到返回 0，自然落到 executor 侧 X11 枚举。
			if(windowHandle != 0) {
				try {
					pid = clientMod.bridge.toplevelPid(windowHandle);
				} catch(Throwable t) {
					LOGGER.debug("Audio capture: toplevelPid failed for window '{}'", title, t);
				}
			}
		}
		return new WindowAudioInfo(windowHandle, pid, satelliteDisplay, title, appId);
	}

	/**
	 * 启动音频捕获（窗口 → PID → native）。
	 *
	 * v1.6.2（审计 P0#2）：入参改为**主线程快照**（WindowAudioInfo）——executor
	 * 线程不再触碰任何合成器句柄 JNI。
	 *
	 * @return true 表示成功启动（捕获到音频）；false 表示无法定位进程（无声）
	 */
	public boolean start(WindowAudioInfo info) {
		String title = info.title();
		String appId = info.appId();
		if(clientMod == null || clientMod.bridge == null) {
			return false;
		}
		if(started) {
			stop();
		}

		// ⑦ per-app 捕获下 pid 是捕获目标本身（native 按 pid 直连该应用的
		// PipeWire 播放流节点）。PID 解析失败不放弃启动：native 以 pid=0 进入
		// waiting——会话存活但无从匹配绑定（pid 未知），没有声音就是没有
		// 声音，绝不录整机（用户裁定 2026-11-30）。
		int pid = findPidForWindow(info);
		if(pid <= 0) {
			LOGGER.info("Audio capture: cannot resolve PID for window '{}' (appId={}) — native mode=waiting (never machine-wide recording)",
				title, appId);
			sourceStage = "waiting(no-pid)";
		}
		resolvedPid = Math.max(0, pid);

		try {
			clientMod.bridge.audioCaptureStart(resolvedPid);
		} catch(Throwable t) {
			lastError = "audioCaptureStart failed: " + t.toString();
			LOGGER.error("Audio capture start failed: {}", t.toString());
			nativeMode = "none";
			return false;
		}

		// 立即同步 native 实际选择的模式（per-app 直连成功？还是 waiting 等出声？）
		syncNativeStatus(true);
		if("per-app".equals(nativeMode)) {
			LOGGER.info("Audio capture mode=per-app: direct link to app stream node {} \"{}\" (window's own audio)",
				nativeTargetNode, nativeTargetName);
		} else if("waiting".equals(nativeMode)) {
			LOGGER.info("Audio capture mode=waiting (window stream not found yet — will bind when the app starts playing); scan: {}",
				nativeLastScan);
		} else if("monitor-fallback".equals(nativeMode)) {
			// kept: 自动路径已不可能到达（native 裁定 2026-11-30）；万一出现即缺陷，保留 WARN 留痕
			LOGGER.warn("Audio capture mode=monitor-fallback: machine-wide audio, not the window's app — reason: {}",
				nativeFallbackReason);
		}
		
		started = true;
		startedAt = System.currentTimeMillis();
		seqCounter = 0;
		lastPollTime = 0;
		firstAudioLogged = false;
		totalAudioBytes = 0;
		sentPackets = 0;
		nextAudioLogBytes = 1_000_000;
		lastError = null;
		noConnectionSkips = 0; // B1：新一轮捕获重新计数，首个跳帧重新 WARN
		LOGGER.info("Audio capture started for window '{}' (pid={}, source={})", title, pid, sourceStage);
		return true;
	}
	
	/**
	 * 每帧调用（由 WindowShareManager.update 驱动）：周期 poll PCM 并发送。
	 */
	public void tick() {
		if(!started || clientMod == null || clientMod.bridge == null) return;

		// B1：统一连接守卫（判定收口 SharedWindowClientHandler.canSendToServer）。
		// 断线竞态窗（connection 已 null、executor 尚未 stop）整帧跳过——连 poll
		// 都不做：拉回来的 PCM 已无处可发，native 环形缓冲自行丢弃。首个跳帧打
		// 一行 WARN 留痕，后续只计数（每 100ms 一帧，不能刷屏）。
		if(!SharedWindowClientHandler.canSendToServer(Minecraft.getInstance().getConnection() != null)) {
			noConnectionSkips++;
			if(noConnectionSkips == 1) {
				LOGGER.warn("Audio capture tick: no play connection (disconnect race window) — dropping polls/sends until stop, window 0x{}",
					Long.toHexString(activeWindowHandle));
			}
			return;
		}

		long now = System.currentTimeMillis();
		if(now - lastPollTime < POLL_INTERVAL_MS) return;
		lastPollTime = now;

		// 周期同步 native 模式：watchdog 重连/降级/升级都会反映到这里
		if(now - lastNativeSync >= NATIVE_SYNC_INTERVAL_MS) {
			syncNativeStatus(false);
		}
		
		byte[] data;
		try {
			data = clientMod.bridge.audioCapturePoll();
		} catch(Throwable t) {
			LOGGER.error("Audio capture poll failed", t);
			return;
		}
		if(data == null || data.length <= 8) return;
		
		ByteBuffer buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
		int sampleRate = buf.getInt();
		int channels = buf.getInt();
		byte[] pcm = new byte[data.length - 8];
		System.arraycopy(data, 8, pcm, 0, pcm.length);
		
		if(sampleRate <= 0 || channels <= 0 || pcm.length == 0) return;
		
		if(!firstAudioLogged) {
			LOGGER.info("Audio capture: first PCM received ({} bytes, {} Hz, {} ch) — capture pipeline LIVE",
				pcm.length, sampleRate, channels);
			firstAudioLogged = true;
		}
		totalAudioBytes += pcm.length;
		if(totalAudioBytes >= nextAudioLogBytes) {
			LOGGER.info("Audio capture: {} bytes streamed so far ({} Hz, {} ch)", totalAudioBytes, sampleRate, channels);
			nextAudioLogBytes += 1_000_000;
		}
		
		// 分包发送。⑦ 每个 chunk 的 captureTs = 本次 poll 时刻回推该 chunk 在
		// PCM 时间线上的样本位置（poll 到点收集了 [now-span, now) 的音频），
		// 使接收端音视频共用同一 playout 时钟。
		int bytesPerSecond = sampleRate * channels * 2;
		for(int offset = 0; offset < pcm.length; offset += MAX_PACKET_BYTES) {
			int len = Math.min(MAX_PACKET_BYTES, pcm.length - offset);
			byte[] chunk = new byte[len];
			System.arraycopy(pcm, offset, chunk, 0, len);
			long chunkCaptureTs = now - (long)(pcm.length - offset) * 1000 / Math.max(1, bytesPerSecond);
			
			SharedWindowAudioPayload payload = new SharedWindowAudioPayload(
				windowHandle(), seqCounter++, sampleRate, channels, chunk, chunkCaptureTs);
			// B1：守卫后仍可能出现"取连接与发送之间"断线的微观竞态（连接在网络线程
			// 置 null）——发送本身也走统一收口，双保险且丢弃计入共享计数；
			// sentPackets 只统计真实发出，seq 允许空洞（接收端按 seq 排序本就容忍丢包）。
			if(SharedWindowClientHandler.sendIfConnected(payload, "audio frame")) {
				sentPackets++;
			}
		}
	}
	
	/**
	 * 停止音频捕获。
	 */
	public void stop() {
		if(!started) return;
		started = false;
		if(clientMod != null && clientMod.bridge != null) {
			try {
				clientMod.bridge.audioCaptureStop();
			} catch(Throwable t) {
				LOGGER.warn("Audio capture stop failed", t);
			}
		}
		nativeMode = "none";
		nativeTargetNode = 0;
		nativeTargetName = "";
		nativeFallbackReason = null;
		nativeLastScan = null;
		LOGGER.info("Audio capture stopped (total {} bytes, {} packets)", totalAudioBytes, sentPackets);
	}

	/**
	 * 读取并解析 native 状态 JSON（audio_capture.rs get_audio_capture_status）。
	 * 失败不影响捕获本身，只是状态过期。force=true 忽略节流。
	 */
	private void syncNativeStatus(boolean force) {
		if(clientMod == null || clientMod.bridge == null) return;
		long now = System.currentTimeMillis();
		if(!force && now - lastNativeSync < NATIVE_SYNC_INTERVAL_MS) return;
		try {
			String json = clientMod.bridge.audioCaptureStatus();
			if(json == null || json.isEmpty()) return;
			JsonObject o = JsonParser.parseString(json).getAsJsonObject();
			String prev = nativeMode;
			nativeMode = strOr(o, "mode", "none");
			nativeTargetNode = o.has("target_node") && !o.get("target_node").isJsonNull()
				? o.get("target_node").getAsInt() : 0;
			nativeTargetName = strOr(o, "target_name", "");
			nativeFallbackReason = o.has("fallback_reason") && !o.get("fallback_reason").isJsonNull()
				? o.get("fallback_reason").getAsString() : null;
			nativeLastScan = o.has("last_scan") && !o.get("last_scan").isJsonNull()
				? o.get("last_scan").getAsString() : null;
			lastNativeSync = now;
			if(started && !nativeMode.equals(prev)) {
				// 模式切换（watchdog 重连 / 退回 waiting / 出声绑定）值得单独一行日志
				LOGGER.info("Audio capture mode changed: {} -> {} (node {} \"{}\"){}{}",
					prev, nativeMode, nativeTargetNode, nativeTargetName,
					nativeFallbackReason != null ? " reason: " + nativeFallbackReason : "",
					nativeLastScan != null ? " scan: " + nativeLastScan : "");
			}
		} catch(Throwable t) {
			LOGGER.debug("Audio capture: native status sync failed", t);
		}
	}

	private static String strOr(JsonObject o, String key, String fallback) {
		return o.has(key) && !o.get(key).isJsonNull() ? o.get(key).getAsString() : fallback;
	}
	
	public boolean isStarted() {
		return started;
	}
	
	/**
	 * 发送端全链路状态（供 /wl audio status 展示）。
	 * 覆盖：来源(PID) → 捕获(是否已启动 native) → 接口(已发字节/包数) + native 侧状态。
	 */
	public String getStatusSummary() {
		StringBuilder sb = new StringBuilder();
		sb.append("发送端 (capture):\n");
		sb.append("  started: ").append(started).append("\n");
		sb.append("  pid: ").append(resolvedPid > 0 ? resolvedPid : "N/A").append("\n");
		sb.append("  pid source: ").append(sourceStage).append("\n");
		if(System.currentTimeMillis() - lastNativeSync > NATIVE_SYNC_INTERVAL_MS) {
			syncNativeStatus(false);
		}
		sb.append("  capture mode: ").append(started ? nativeMode : "none").append("\n");
		if(started && nativeTargetNode > 0) {
			sb.append("  capture node: ").append(nativeTargetNode)
				.append(" \"").append(nativeTargetName).append("\"\n");
		}
		if(started && nativeFallbackReason != null) {
			// waiting = "窗口应用还没出声，等出声即绑"；monitor 自动降级已移除（裁定 2026-11-30）
			sb.append("  mode reason: ").append(nativeFallbackReason).append("\n");
		}
		if(started && "waiting".equals(nativeMode)) {
			sb.append("  waiting: window stream not found yet — will bind when the app starts playing\n");
			if(nativeLastScan != null) {
				sb.append("  last scan: ").append(nativeLastScan).append("\n");
			}
		}
		sb.append("  window: 0x").append(Long.toHexString(activeWindowHandle)).append("\n");
		sb.append("  bytes streamed: ").append(totalAudioBytes).append("\n");
		sb.append("  packets sent: ").append(sentPackets).append("\n");
		if(noConnectionSkips > 0) {
			// B1：断线竞态窗内被守卫拦下的 tick 帧数（非零=发生过竞态，正常现象是每轮断线一次小数值）
			sb.append("  tick skips (no connection): ").append(noConnectionSkips).append("\n");
		}
		if(SharedWindowClientHandler.getNoConnectionDrops() > 0) {
			sb.append("  client send drops (disconnect races): ").append(SharedWindowClientHandler.getNoConnectionDrops()).append("\n");
		}
		if(startedAt > 0) {
			sb.append("  uptime: ").append((System.currentTimeMillis() - startedAt) / 1000).append("s\n");
		}
		if(lastError != null) {
			sb.append("  last error: ").append(lastError).append("\n");
		}
		// native 侧链路状态（JSON）
		if(clientMod != null && clientMod.bridge != null) {
			try {
				String nativeStatus = clientMod.bridge.audioCaptureStatus();
				sb.append("  native: ").append(nativeStatus).append("\n");
			} catch(Throwable t) {
				sb.append("  native: unavailable (").append(t.toString()).append(")\n");
			}
		}
		return sb.toString();
	}
	
	/**
	 * 解析窗口所属进程 PID。两条路：
	 * 
	 * 1. 原生 wayland 窗口（Firefox 等）：xdg_toplevel 没有 X11 的 _NET_WM_PID，
	 *    compositor 直接通过 SO_PEERCRED（wl_client_get_credentials）拿到连
	 *    wayland socket 的客户端 PID —— 对原生 wayland 窗口这是唯一可靠的 PID 来源。
	 *    注意 windowHandle 是 xdg_toplevel 的 handle（wayland 共享）或 xid（X11 共享）；
	 *    传 xid 时 toplevelPid 查不到会返回 0，自动落到下面的 X11 枚举。
	 * 
	 * 2. X11 窗口枚举（_NET_WM_PID）：共享窗口运行在 waylandcraft 自己的
	 *    xwayland-satellite X display 上（由 native 启动，号是动态的，如 ":2"）。
	 *    必须显式连 satellite display 枚举，用 Minecraft 进程自己的 DISPLAY 会
	 *    枚举到空/宿主桌面 → PID 永远解析失败 → 无声。
	 * 
	 * @return PID；找不到返回 0
	 */
	private int findPidForWindow(WindowAudioInfo info) {
		long windowHandle = info.handle();
		String title = info.title();
		String appId = info.appId();
		// v1.6.2（审计 P0#2）：本函数在 share-audio executor 线程运行，**不得**
		// 触碰合成器句柄 JNI——waylandPid/satelliteDisplay 已是主线程快照值。
		// 剩余的锁文件读取（readSatellitePid）与 /proc/comm（readProcComm）、X11
		// 枚举（X11WindowLister）都是独立 file/socket IO，任意线程安全。
		//
		// B4①（issue9 配套，native A1 契约）：satellite pid 取自 X display 锁文件
		// （satellite 进程自己写的，native satellite.rs try_lock_display），零 JNI。
		// 命中 satellite 自身的 pid 不是窗口的真实音频源（per-app 直连会抓到
		// satellite/Xwayland 自己的流或空流），按未知处理进 waiting（裁定
		// 2026-11-30 后不再 monitor-fallback）。
		String satelliteDisplay = info.satelliteDisplay();
		int satellitePid = readSatellitePid(satelliteDisplay);

		// 1. 原生 wayland 窗口：主线程已问 compositor（SO_PEERCRED）取回纯值 pid
		{
			int pid = info.waylandPid();
			// B4①r 红线（用户裁定 2026-11-30）：原生 wayland 窗口的 SO_PEERCRED
			// 真实 pid 绝不被 satellite 自检误清零——自检仅在 comm 命中
			// Xwayland/satellite 名单（窗口实为 X 桥接路径、旧 .so 未归零）时生效。
			if(pid > 0 && distrustWaylandPeerPid(pid, satellitePid, readProcComm(pid))) {
				// 旧 .so / 未升级 native 对 X 窗口仍可能回传 Xwayland/satellite pid——
				// 不采信，落 X11 枚举拿真实应用 pid（新契约下 native 已回 0，这里不触发）
				LOGGER.warn("Audio capture: toplevelPid({})={} is the satellite itself (X-bridge comm) — not a real app pid, falling through to X11 enumeration",
					Long.toHexString(windowHandle), pid);
			} else if(pid > 0) {
				sourceStage = "wayland(SO_PEERCRED)";
				LOGGER.info("Audio capture: wayland client pid={} for window '{}'", pid, title);
				return pid;
			}
		}
		List<X11WindowLister.WindowInfo> windows = X11WindowLister.getDesktopWindows(satelliteDisplay);
		if(windows.isEmpty()) {
			LOGGER.debug("No X11 windows on display '{}'", satelliteDisplay);
			return 0;
		}
		
		X11WindowLister.WindowInfo best = null;
		int bestScore = 0;
		
		for(X11WindowLister.WindowInfo w : windows) {
			int score = 0;
			boolean titleMatch = title != null && !title.isEmpty() && title.equals(w.title);
			boolean appMatch = appId != null && !appId.isEmpty() && appId.equalsIgnoreCase(w.appId);
			
			if(titleMatch && appMatch) score = 3;
			else if(titleMatch) score = 2;
			else if(appMatch) score = 1;
			
			if(score > bestScore && w.pid > 0) {
				bestScore = score;
				best = w;
			}
		}
		
		if(best == null) {
			LOGGER.debug("No X11 window matches '{}' / '{}' ({} windows listed)", title, appId, windows.size());
			return 0;
		}
		// B4①：X11 枚举结果同样过 satellite 自检——_NET_WM_PID 指向 satellite 本体
		// 时窗口音频源不可信（抓的是 X server 桥接进程），按未知返回 0。
		// （X11 枚举本就是 Xwayland 桥接窗口的路径，自检在此保留；原生 wayland
		// 窗口走上面的 B4①r 红线分支。）
		if(isSatelliteSelfPid(best.pid, satellitePid)) {
			LOGGER.warn("Audio capture: X11 _NET_WM_PID={} for window '{}' resolves to the satellite itself — treating as unknown (mode=waiting)",
				best.pid, title);
			sourceStage = "satellite(self)";
			return 0;
		}
		sourceStage = "x11(_NET_WM_PID)";
		return best.pid;
	}

	/**
	 * B4① 纯函数（可单测）：pid 是否等于 satellite 进程自身。satellitePid<=0
	 * （未知/未启动 satellite/锁文件不可读）时永不判真——宁可漏判走原路径，
	 * 不可误判把真实应用 pid 清零。
	 */
	static boolean isSatelliteSelfPid(int pid, int satellitePid) {
		return satellitePid > 0 && pid == satellitePid;
	}

	/**
	 * B4①r 红线（用户裁定 2026-11-30）纯函数（可单测）：原生 wayland 窗口的
	 * SO_PEERCRED pid 是否应被 satellite 自检否决。否决仅当两个证据同时成立：
	 * pid 等于 satellite pid **且** 该 pid 的 comm 命中 X 服务/桥接名单——
	 * 即窗口实际是 Xwayland 桥接路径（旧 .so 未归零的兜底）。
	 * 真实原生应用（comm=chrome/firefox/java/…）或 comm 读不到（无证据）时
	 * 一律放行：**原生窗口的真实 pid 绝不因锁文件陈旧等误清零**。
	 */
	static boolean distrustWaylandPeerPid(int pid, int satellitePid, String comm) {
		return isSatelliteSelfPid(pid, satellitePid) && isXserverLikeComm(comm);
	}

	/**
	 * B4①r 纯函数（可单测）：comm 是否 X 服务/桥接进程——与 native
	 * satellite.rs XSERVER_COMMS（"Xwayland" / 15 字符截断的 "xwayland-satell"）
	 * 判定对齐：trim 后大小写不敏感相等或前缀命中（覆盖带架构后缀二进制）；
	 * null/空白 → false（无证据不误伤）。
	 */
	static boolean isXserverLikeComm(String comm) {
		if(comm == null) return false;
		String c = comm.trim().toLowerCase();
		if(c.isEmpty()) return false;
		return c.startsWith("xwayland") || c.startsWith("xwayland-satell");
	}

	/**
	 * B4①r：读 /proc/&lt;pid&gt;/comm 作为证据注入；非 Linux/进程已退/无权限
	 * 读不到 → null（调用方按"无证据"处理，不误伤真实 pid）。
	 */
	static String readProcComm(int pid) {
		if(pid <= 0) return null;
		try {
			java.nio.file.Path p = java.nio.file.Path.of("/proc/" + pid + "/comm");
			if(!java.nio.file.Files.isRegularFile(p)) return null;
			return java.nio.file.Files.readString(p).trim();
		} catch(Throwable t) {
			LOGGER.debug("Audio capture: reading /proc comm of pid {} failed", pid, t);
			return null;
		}
	}

	/**
	 * B4① 纯函数（可单测）：X display 字符串 → satellite display 锁文件路径。
	 * 兼容 ":2" / "2" / "host:2" / ":0.1"（screen 序号截掉，":0" 合法）；
	 * 非法输入（null、空、无数字、非数字、负号）返回 null。
	 * 锁文件由 native satellite 在 try_lock_display 时写入（satellite.rs，
	 * "/tmp/.X{dpy}-lock"，内容为 10 宽度右对齐的 pid）。
	 */
	static String satelliteLockFilePath(String display) {
		if(display == null) return null;
		String d = display.trim();
		int colon = d.lastIndexOf(':');
		if(colon >= 0) d = d.substring(colon + 1);
		// X 规范 display 号后可带 screen 序号（":0.1"）——截掉
		int dot = d.indexOf('.');
		if(dot >= 0) d = d.substring(0, dot);
		if(d.isEmpty()) return null;
		int num;
		try {
			num = Integer.parseInt(d);
		} catch(NumberFormatException e) {
			return null;
		}
		if(num < 0) return null;
		return "/tmp/.X" + num + "-lock";
	}

	/**
	 * B4①：从锁文件读 satellite pid（只读现有环境接口，不新增 JNI）。
	 * 读不到/解析失败返回 0 = 未知，调用方据此跳过自检（不误伤）。
	 */
	static int readSatellitePid(String display) {
		String path = satelliteLockFilePath(display);
		if(path == null) return 0;
		try {
			java.nio.file.Path p = java.nio.file.Path.of(path);
			if(!java.nio.file.Files.isRegularFile(p)) return 0;
			String content = java.nio.file.Files.readString(p).trim();
			int pid = Integer.parseInt(content);
			return Math.max(0, pid);
		} catch(Throwable t) {
			LOGGER.debug("Audio capture: reading satellite lockfile '{}' failed", path, t);
			return 0;
		}
	}
	
	// 由 WindowShareManager 在切换共享窗口时更新
	private long activeWindowHandle = 0;
	
	public void setActiveWindow(long windowHandle) {
		this.activeWindowHandle = windowHandle;
	}
	
	private long windowHandle() {
		return activeWindowHandle;
	}
}
