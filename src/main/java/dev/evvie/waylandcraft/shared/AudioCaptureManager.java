package dev.evvie.waylandcraft.shared;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import dev.evvie.waylandcraft.WaylandCraft;
import dev.evvie.waylandcraft.network.SharedWindowAudioPayload;
import dev.evvie.waylandcraft.network.SharedWindowClientHandler;
import dev.evvie.waylandcraft.utils.X11WindowLister;
// B1：PCM 分包发送改走 SharedWindowClientHandler.sendIfConnected 统一收口
import net.minecraft.client.Minecraft;

/**
 * 共享窗口音频捕获管理器（发送端，多窗口并行）。
 *
 * 每个共享窗口拥有独立捕获轨（key = 共享窗口 handle，对应 native 侧独立
 * 的 owner 线程/PipeWire mainloop/context/stream 会话），多窗口同时共享
 * 时每个窗口都能同时出声，互不抢占；停止某窗口只停该窗口轨道。
 *
 * 流程：
 * 1. start(handle, title, appId)：解析窗口所属进程 PID（SO_PEERCRED /
 *    X11 _NET_WM_PID），按窗口 handle key 交给 native。native 优先按 PID
 *    直连该应用自己的 PipeWire 播放流节点捕获（mode=per-app，"只要窗口
 *    的声音"）；应用没有播放流节点或 PID 未知时进入 mode=waiting——无
 *    PCM、无捕获流、会话存活，native watchdog 每 ~1s 重扫拓扑，窗口应用
 *    一出声立即绑定（"不退避始终窗口，没有声音就是没有声音，不要录音的
 *    声音"——用户裁定 2026-11-30，整机 monitor 自动降级路径已移除，仅手动
 *    通道保留）。start 对 waiting 同样返回成功（会话已就绪）。
 * 2. tick()：周期逐轨 poll native 累积的 PCM，分包成
 *    SharedWindowAudioPayload(windowHandle=该轨 handle) 发送；并周期同步
 *    各轨 native 状态 JSON（watchdog 可能随时重连/退等/绑定，mode 会变）。
 * 3. stop(handle)/stopAll()：只停对应窗口/全部窗口的 native 捕获。
 *
 * 实际捕获模式/目标节点以 native 状态 JSON 为准（audio_capture.rs），
 * getStatusSummary 按窗口透出 mode / target node / reason / 最近候选扫描摘要。
 */
public class AudioCaptureManager {
	
	private static final Logger LOGGER = LoggerFactory.getLogger("waylandcraft-audio-capture");
	
	/** 单包 PCM 上限（30KB，远低于协议包上限，避免大包卡服务器） */
	private static final int MAX_PACKET_BYTES = 30_000;
	
	/** poll 间隔：每 100ms 拉一次 PCM 并发送 */
	private static final long POLL_INTERVAL_MS = 100;

	// B1（v1.5.3, issue8）：断线竞态窗内被连接守卫拦下的 tick 次数。
	// DISCONNECT 事件在网络线程触发，而 audioCapture.stopAll() 由
	// WindowShareManager 的 executor 异步执行——窗口期内 tracks 仍非空，
	// tick 的裸发送会对空连接抛 IllegalStateException 每 100ms 上抛一次刷崩
	// tick。守卫见 tick 开头；计数透出到 getStatusSummary。
	private volatile long noConnectionSkips = 0;
	
	private final WaylandCraft clientMod;
	
	/** 按共享窗口 handle 索引的独立捕获轨（多窗口并行；线程安全表） */
	private final Map<Long, CaptureTrack> tracks = new ConcurrentHashMap<>();
	
	/** native 状态同步节流（per-app/monitor 切换要能在 /wl audio status 看到） */
	private static final long NATIVE_SYNC_INTERVAL_MS = 2000;

	/**
	 * 单窗口捕获轨状态（一条 native PipeWire 会话的全部 Java 侧观测值）。
	 * start/stop 在 share-audio executor 线程；tick 在主线程；status 在命令
	 * 线程；故跨线程字段 volatile，仅 tick 访问的计数器为普通字段。
	 */
	private static final class CaptureTrack {
		final long handle;
		@Nullable final String title;
		/** tick 线程专用发送序号 */
		int seqCounter = 0;

		volatile int resolvedPid = -1;
		volatile String sourceStage = "idle";
		volatile String lastError = null;
		volatile long startedAt = 0;
		volatile long lastPollTime = 0;
		volatile long lastNativeSync = 0;
		volatile String nativeMode = "none";
		volatile int nativeTargetNode = 0;
		volatile String nativeTargetName = "";
		volatile @Nullable String nativeFallbackReason = null;
		volatile @Nullable String nativeLastScan = null;
		volatile long totalAudioBytes = 0;
		volatile long sentPackets = 0;
		volatile boolean firstAudioLogged = false;
		volatile long nextAudioLogBytes = 1_000_000;

		CaptureTrack(long handle, @Nullable String title) {
			this.handle = handle;
			this.title = title;
		}
	}
	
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
	 * 音频启动前就把 handle→(pid/satelliteDisplay/title/appId) 解析成本
	 * 不可变值对象传进 executor，executor 只消费值；X11 枚举/锁文件读取是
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
	 * 启动指定窗口的独立音频捕获轨（窗口 → PID → native keyed 会话）。
	 *
	 * 只替换同一 handle 的旧捕获轨；其它已启动窗口的捕获轨保持运行。
	 * v1.6.2（审计 P0#2）：入参为主线程快照（WindowAudioInfo）——executor
	 * 线程不再触碰任何合成器句柄 JNI。
	 *
	 * @return true 表示启动成功（会话已就绪，per-app 或 waiting）；false 表示
	 *         无法初始化 native 会话
	 */
	public boolean start(WindowAudioInfo info) {
		if(info == null) return false;
		long handle = info.handle();
		String title = info.title();
		String appId = info.appId();
		if(clientMod == null || clientMod.bridge == null || handle == 0) {
			return false;
		}
		// 同窗口重复启动：只停该窗口旧轨，再建新会话（不影响其它窗口）。
		if(tracks.containsKey(handle)) {
			stop(handle);
		}

		CaptureTrack track = new CaptureTrack(handle, title);
		// ⑦ per-app 捕获下 pid 是捕获目标本身（native 按 pid 直连该应用的
		// PipeWire 播放流节点）。PID 解析失败不放弃启动：native 以 pid=0 进入
		// waiting——会话存活但无从匹配绑定（pid 未知），没有声音就是没有
		// 声音，绝不录整机（用户裁定 2026-11-30）。
		int pid = findPidForWindow(info, track);
		if(pid <= 0) {
			LOGGER.info("Audio capture: cannot resolve PID for window '{}' 0x{} (appId={}) — native mode=waiting (never machine-wide recording)",
				title, Long.toHexString(handle), appId);
			// 与旧逻辑保持：来源解析方式以"找不到 PID"落盘
			if("idle".equals(track.sourceStage)) track.sourceStage = "waiting(no-pid)";
		}
		track.resolvedPid = Math.max(0, pid);

		try {
			clientMod.bridge.audioCaptureStart(handle, track.resolvedPid);
		} catch(Throwable t) {
			track.lastError = "audioCaptureStart failed: " + t.toString();
			LOGGER.error("Audio capture start failed for window 0x{}: {}", Long.toHexString(handle), t.toString());
			return false;
		}

		// 立即同步 native 实际选择的模式（per-app 直连成功？还是 waiting 等出声？）
		syncNativeStatus(track, true);
		if("per-app".equals(track.nativeMode)) {
			LOGGER.info("Audio capture mode=per-app: direct link to app stream node {} \"{}\" (window 0x{})",
				track.nativeTargetNode, track.nativeTargetName, Long.toHexString(handle));
		} else if("waiting".equals(track.nativeMode)) {
			LOGGER.info("Audio capture mode=waiting (window 0x{} stream not found yet — will bind when the app starts playing); scan: {}",
				Long.toHexString(handle), track.nativeLastScan);
		} else if("monitor-fallback".equals(track.nativeMode)) {
			// kept: 自动路径已不可能到达（native 裁定 2026-11-30）；万一出现即缺陷，保留 WARN 留痕
			LOGGER.warn("Audio capture mode=monitor-fallback: machine-wide audio, not the window's app — reason: {}",
				track.nativeFallbackReason);
		}

		track.startedAt = System.currentTimeMillis();
		tracks.put(handle, track);
		noConnectionSkips = 0; // 新一轮捕获重新计数，首个跳帧重新 WARN
		LOGGER.info("Audio capture started for window '{}' (handle=0x{}, pid={}, source={})",
			title, Long.toHexString(handle), track.resolvedPid, track.sourceStage);
		return true;
	}
	
	/**
	 * 每帧调用（由 WaylandCraft.tick 驱动）：逐窗口周期 poll PCM 并发送，
	 * 各窗口独立节流/序号/统计，互不阻塞。
	 */
	public void tick() {
		if(tracks.isEmpty() || clientMod == null || clientMod.bridge == null) return;

		// B1：统一连接守卫（判定收口 SharedWindowClientHandler.canSendToServer）。
		// 断线竞态窗（connection 已 null、executor 尚未 stopAll）整帧跳过——连
		// poll 都不做：拉回来的 PCM 已无处可发，native 环形缓冲自行丢弃。首个
		// 跳帧打一行 WARN 留痕，后续只计数（每 100ms 一帧，不能刷屏）。
		if(!SharedWindowClientHandler.canSendToServer(Minecraft.getInstance().getConnection() != null)) {
			noConnectionSkips++;
			if(noConnectionSkips == 1) {
				LOGGER.warn("Audio capture tick: no play connection (disconnect race window) — dropping polls/sends until stop, windows={}",
					tracks.keySet());
			}
			return;
		}

		long now = System.currentTimeMillis();
		for(CaptureTrack track : tracks.values()) {
			if(now - track.lastPollTime < POLL_INTERVAL_MS) continue;
			track.lastPollTime = now;

			// 周期同步 native 模式：watchdog 重连/降级/升级都会反映到这里
			if(now - track.lastNativeSync >= NATIVE_SYNC_INTERVAL_MS) {
				syncNativeStatus(track, false);
			}

			byte[] data;
			try {
				data = clientMod.bridge.audioCapturePoll(track.handle);
			} catch(Throwable t) {
				LOGGER.error("Audio capture poll failed for window 0x{}", Long.toHexString(track.handle), t);
				continue;
			}
			if(data == null || data.length <= 8) continue;

			ByteBuffer buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
			int sampleRate = buf.getInt();
			int channels = buf.getInt();
			byte[] pcm = new byte[data.length - 8];
			System.arraycopy(data, 8, pcm, 0, pcm.length);

			if(sampleRate <= 0 || channels <= 0 || pcm.length == 0) continue;

			if(!track.firstAudioLogged) {
				LOGGER.info("Audio capture: first PCM received for window 0x{} ({} bytes, {} Hz, {} ch) — capture pipeline LIVE",
					Long.toHexString(track.handle), pcm.length, sampleRate, channels);
				track.firstAudioLogged = true;
			}
			track.totalAudioBytes += pcm.length;
			if(track.totalAudioBytes >= track.nextAudioLogBytes) {
				LOGGER.info("Audio capture: window 0x{} {} bytes streamed so far ({} Hz, {} ch)",
					Long.toHexString(track.handle), track.totalAudioBytes, sampleRate, channels);
				track.nextAudioLogBytes += 1_000_000;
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
					track.handle, track.seqCounter++, sampleRate, channels, chunk, chunkCaptureTs);
				// B1：守卫后仍可能出现"取连接与发送之间"断线的微观竞态（连接在网络线程
				// 置 null）——发送本身也走统一收口，双保险且丢弃计入共享计数；
				// sentPackets 只统计真实发出，seq 允许空洞（接收端按 seq 排序本就容忍丢包）。
				if(SharedWindowClientHandler.sendIfConnected(payload, "audio frame")) {
					track.sentPackets++;
				}
			}
		}
	}
	
	/**
	 * 停止指定窗口的音频捕获（只停该窗口；其它窗口捕获轨不受影响）。
	 */
	public void stop(long handle) {
		if(handle == 0) return;
		CaptureTrack track = tracks.remove(handle);
		if(track == null) return;
		if(clientMod != null && clientMod.bridge != null) {
			try {
				clientMod.bridge.audioCaptureStop(handle);
			} catch(Throwable t) {
				LOGGER.warn("Audio capture stop failed for window 0x{}", Long.toHexString(handle), t);
			}
		}
		LOGGER.info("Audio capture stopped for window 0x{} (total {} bytes, {} packets)",
			Long.toHexString(handle), track.totalAudioBytes, track.sentPackets);
	}

	/**
	 * 停止全部窗口音频捕获（断线/退出清理；逐窗口幂等停止）。
	 */
	public void stopAll() {
		if(tracks.isEmpty()) return;
		List<Long> handles = new ArrayList<>(tracks.keySet());
		for(long handle : handles) {
			stop(handle);
		}
		LOGGER.info("Audio capture stopped all windows ({})", handles.size());
	}

	/**
	 * 读取并解析指定捕获轨的 native 状态 JSON（audio_capture.rs
	 * get_audio_capture_status_keyed）。失败不影响捕获本身，只是状态过期。
	 * force=true 忽略节流。
	 */
	private void syncNativeStatus(CaptureTrack track, boolean force) {
		if(clientMod == null || clientMod.bridge == null) return;
		long now = System.currentTimeMillis();
		if(!force && now - track.lastNativeSync < NATIVE_SYNC_INTERVAL_MS) return;
		try {
			String json = clientMod.bridge.audioCaptureStatus(track.handle);
			if(json == null || json.isEmpty()) return;
			JsonObject o = JsonParser.parseString(json).getAsJsonObject();
			String prev = track.nativeMode;
			track.nativeMode = strOr(o, "mode", "none");
			track.nativeTargetNode = o.has("target_node") && !o.get("target_node").isJsonNull()
				? o.get("target_node").getAsInt() : 0;
			track.nativeTargetName = strOr(o, "target_name", "");
			track.nativeFallbackReason = o.has("fallback_reason") && !o.get("fallback_reason").isJsonNull()
				? o.get("fallback_reason").getAsString() : null;
			track.nativeLastScan = o.has("last_scan") && !o.get("last_scan").isJsonNull()
				? o.get("last_scan").getAsString() : null;
			track.lastNativeSync = now;
			if(track.startedAt > 0 && !track.nativeMode.equals(prev)) {
				// 模式切换（watchdog 重连 / 退回 waiting / 出声绑定）值得单独一行日志
				LOGGER.info("Audio capture mode changed for window 0x{}: {} -> {} (node {} \"{}\"){}{}",
					Long.toHexString(track.handle), prev, track.nativeMode, track.nativeTargetNode, track.nativeTargetName,
					track.nativeFallbackReason != null ? " reason: " + track.nativeFallbackReason : "",
					track.nativeLastScan != null ? " scan: " + track.nativeLastScan : "");
			}
		} catch(Throwable t) {
			LOGGER.debug("Audio capture: native status sync failed for window 0x{}", Long.toHexString(track.handle), t);
		}
	}

	private static String strOr(JsonObject o, String key, String fallback) {
		return o.has(key) && !o.get(key).isJsonNull() ? o.get(key).getAsString() : fallback;
	}
	
	public boolean isStarted() {
		return !tracks.isEmpty();
	}

	/** 指定窗口是否已有捕获轨（供 WindowShareManager reconcile 幂等判断） */
	public boolean isStarted(long handle) {
		return tracks.containsKey(handle);
	}

	/** 当前活跃捕获轨数量（/wl audio status 与测试观测用） */
	public int getTrackCount() {
		return tracks.size();
	}
	
	/**
	 * 发送端全链路状态（供 /wl audio status 展示），逐窗口列出。
	 * 覆盖：来源(PID) → 捕获(是否已启动 native) → 接口(已发字节/包数) + native 侧状态。
	 */
	public String getStatusSummary() {
		long now = System.currentTimeMillis();
		StringBuilder sb = new StringBuilder();
		List<CaptureTrack> snapshot = new ArrayList<>(tracks.values());
		snapshot.sort((a, b) -> Long.compareUnsigned(a.handle, b.handle));
		sb.append("发送端 (capture) [").append(snapshot.size()).append(" window(s)]:\n");
		if(snapshot.isEmpty()) {
			sb.append("  started: false\n");
			sb.append("  windows: none\n");
		}
		for(CaptureTrack track : snapshot) {
			if(now - track.lastNativeSync > NATIVE_SYNC_INTERVAL_MS) {
				syncNativeStatus(track, false);
			}
			sb.append("  window: 0x").append(Long.toHexString(track.handle));
			if(track.title != null && !track.title.isEmpty()) {
				sb.append(" \"").append(track.title).append("\"");
			}
			sb.append("\n");
			sb.append("    started: true\n");
			sb.append("    pid: ").append(track.resolvedPid > 0 ? track.resolvedPid : "N/A").append("\n");
			sb.append("    pid source: ").append(track.sourceStage).append("\n");
			sb.append("    capture mode: ").append(track.nativeMode).append("\n");
			if(track.nativeTargetNode > 0) {
				sb.append("    capture node: ").append(track.nativeTargetNode)
					.append(" \"").append(track.nativeTargetName).append("\"\n");
			}
			if(track.nativeFallbackReason != null && !"waiting".equals(track.nativeMode)) {
				sb.append("    mode reason: ").append(track.nativeFallbackReason).append("\n");
			}
			if("waiting".equals(track.nativeMode)) {
				sb.append("    waiting: window stream not found yet — will bind when the app starts playing\n");
				if(track.nativeLastScan != null) {
					sb.append("    last scan: ").append(track.nativeLastScan).append("\n");
				}
			}
			sb.append("    bytes streamed: ").append(track.totalAudioBytes).append("\n");
			sb.append("    packets sent: ").append(track.sentPackets).append("\n");
			if(track.startedAt > 0) {
				sb.append("    uptime: ").append((now - track.startedAt) / 1000).append("s\n");
			}
			if(track.lastError != null) {
				sb.append("    last error: ").append(track.lastError).append("\n");
			}
			// native 侧链路状态（逐窗口 JSON）
			if(clientMod != null && clientMod.bridge != null) {
				try {
					String nativeStatus = clientMod.bridge.audioCaptureStatus(track.handle);
					sb.append("    native: ").append(nativeStatus).append("\n");
				} catch(Throwable t) {
					sb.append("    native: unavailable (").append(t.toString()).append(")\n");
				}
			}
		}
		if(noConnectionSkips > 0) {
			// B1：断线竞态窗内被守卫拦下的 tick 帧数（非零=发生过竞态，正常现象是每轮断线一次小数值）
			sb.append("  tick skips (no connection): ").append(noConnectionSkips).append("\n");
		}
		if(SharedWindowClientHandler.getNoConnectionDrops() > 0) {
			sb.append("  client send drops (disconnect races): ").append(SharedWindowClientHandler.getNoConnectionDrops()).append("\n");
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
	private int findPidForWindow(WindowAudioInfo info, CaptureTrack track) {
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
				track.sourceStage = "wayland(SO_PEERCRED)";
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
			track.sourceStage = "satellite(self)";
			return 0;
		}
		track.sourceStage = "x11(_NET_WM_PID)";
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
}
