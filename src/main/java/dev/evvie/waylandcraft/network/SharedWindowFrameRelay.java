package dev.evvie.waylandcraft.network;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import dev.evvie.waylandcraft.WaylandCraftCommon;
import dev.evvie.waylandcraft.shared.SharedWindowEntry;
import dev.evvie.waylandcraft.shared.SharedWindowManager;
import dev.evvie.waylandcraft.shared.WindowPermission;
import dev.evvie.waylandcraft.utils.ServerWarnThrottle;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

/**
 * 共享窗口"最新帧缓存 + 多线程批量转发"器（v0.2.31：转发按窗口分片多线程）。
 *
 * 背景：
 * - v0.2.30 把 send 从 Server thread 挪到独立转发线程，但仍是单线程：
 *   多窗口同时共享时帧转发串行排队，一个慢接收端会拖慢其它窗口。
 * - v0.2.31 把转发线程池化：按 windowHandle hash 分片到 N 个线程
 *   （N = clamp(cpu/2, 2..4)）。同一窗口永远落在同一线程 → 帧序不丢；
 *   不同窗口并行转发 → 多窗口共享互不拖累。
 *
 * 方案：
 * - receiver（netty 线程）只做权限校验，把最新帧放入缓存，绝不 send。
 * - 服务端 tick 每 2 tick（约 50ms）只做"轻量收集"：取出待转发帧 + 复制
 *   players 快照（主线程上读取玩家列表绝对安全），然后按窗口 hash 分片提交。
 * - 实际 send 全部在 waylandcraft-frame-relay-N 线程执行，Server thread 零负担。
 * - 缓存按 windowHandle 覆盖旧帧 = 丢中间帧；迭代器逐个 remove 取出，
 *   不用 clear()，避免并发 put 的新帧被误删，保证不丢"最新帧"。
 *
 * 服务端加固（server-polish）：
 * - P1-1：每轮收集时对玩家快照做 ServerPlayNetworking.canSend 过滤（结果本轮缓存），
 *   无能力者不发送并计入统计（grantViewToNewPlayer 的授权语义不变：能力 ≠ 权限）。
 * - P1-2：发送前检查 netty channel isWritable，不可写跳帧；连续 >1s 记一次
 *   slow_viewer 事件（见 {@link SlowViewerTracker}）。
 * - P1-3：转发线程池惰性重建——SERVER_STOPPING 后（断线重进世界、退出单人存档
 *   再进）executor 已 shutdown，旧实现永久 RejectedExecutionException → 共享黑屏。
 * - P2-1：超大帧在 acceptFrame 入口即检即丢（不进缓存），限频告警。
 */
public class SharedWindowFrameRelay {

	/** 按 windowHandle 缓存每个窗口的最新帧；put 覆盖旧帧 = 丢中间帧 */
	private final Map<Long, SharedWindowImagePayload> latestFrames = new ConcurrentHashMap<>();
	/** v1.6.21：按 windowHandle 缓存最新无损大帧分片组（整帧转发；新帧/单包帧互斥替换） */
	private final Map<Long, ChunkFrame> latestChunkFrames = new ConcurrentHashMap<>();
	/** 准入/替换/分片累计串行化（netty 线程可能多连接并发；仅包级临界区，不阻塞转发） */
	private final Object acceptLock = new Object();
	private static final long CHUNK_FRAME_STALE_MS = 120_000;

	/** 一个待转发大帧的分片集合（完整覆盖后才进入转发；新帧到达整体替换）。 */
	private static final class ChunkFrame {
		final long frameSeq;
		final int chunkCount;
		final int totalBytes;
		final long createdMs = System.currentTimeMillis();
		final SharedWindowImageChunkPayload[] chunks;
		long bufferedBytes;
		ChunkFrame(long frameSeq, int chunkCount, int totalBytes) {
			this.frameSeq = frameSeq;
			this.chunkCount = chunkCount;
			this.totalBytes = totalBytes;
			this.chunks = new SharedWindowImageChunkPayload[chunkCount];
		}
		boolean complete() {
			long sum = 0;
			for(SharedWindowImageChunkPayload p : chunks) {
				if(p == null) return false;
				sum += p.chunkData().length;
			}
			return sum == totalBytes;
		}
	}

	/** MC CustomPacketPayload 约 2MB 包大小上限保护：超过该字节数入口即丢 */
	static final int MAX_FRAME_BYTES = 1_900_000;

	/** P2-3：帧尺寸合法上界（客户端 NativeImage 分配防御） */
	static final int MAX_FRAME_DIM = 8192;

	/** 转发间隔：每 2 tick 转发一次（约 50ms = 20fps 批次） */
	private static final int RELAY_INTERVAL_TICKS = 2;

	/**
	 * 转发线程数：2..4（CPU 一半，clamp）。按窗口 hash 分片：
	 * 同窗口同线程（保序），异窗口并行（多窗口共享互不拖累）。
	 */
	private static final int RELAY_THREADS = Math.max(2, Math.min(4, Runtime.getRuntime().availableProcessors() / 2));

	/**
	 * P1-3：分片转发线程池。惰性创建/重建——SERVER_STOPPING 置 null，
	 * 下一次 tick（新会话）重新创建，修复退出世界重进后转发线程池永久失效。
	 */
	private volatile ExecutorService[] relayExecutors;

	/** P1-3：线程池被拒的一次性 WARN 标志（每次重建复位） */
	private final AtomicBoolean shutdownWarned = new AtomicBoolean(false);

	/** v1.6.21：事件驱动转发——receiver 入缓存即 signal 服务端线程立即 drain（不再等 2 tick/20fps 批） */
	private volatile MinecraftServer serverRef;
	private final AtomicBoolean pendingSignal = new AtomicBoolean(false);
	/** 保留 tick 仅作兜底（serverRef 尚未建立/不完整分片过期清理） */
	private int tickCounter = 0;

	/** P1-2：慢观察者追踪（转发线程读写） */
	private final SlowViewerTracker slowTracker = new SlowViewerTracker();

	// ===== overload-guard：累计统计（供 SharedWindowDebug 状态报告），跨会话在 clear() 归零 =====
	private final AtomicLong totalFrames = new AtomicLong();
	private final AtomicLong totalBytes = new AtomicLong();
	private final AtomicLong totalSends = new AtomicLong();
	private final AtomicLong droppedOversized = new AtomicLong();
	private final AtomicLong droppedBadDimensions = new AtomicLong();
	private final AtomicLong droppedNoCapability = new AtomicLong();
	private final AtomicLong skippedUnwritable = new AtomicLong();
	private final AtomicLong slowViewerEvents = new AtomicLong();
	private final AtomicLong skippedNotSubscribed = new AtomicLong();
	private final AtomicLong skippedLoadLevel = new AtomicLong();
	private final AtomicLong skippedOverLimit = new AtomicLong();
	private final AtomicLong droppedMemoryGuard = new AtomicLong();

	public SharedWindowFrameRelay() {
		// 任务A-3：把视频缓存字节数注册进全局内存守卫（求和来源，无增量计数器）
		RelayMemoryGuard.bindVideoSource(this::cachedFrameBytes);
	}

	/**
	 * P2-1/P2-3：入口帧校验（纯函数，可单测）：
	 * 尺寸 ∈ [1, 8192]、字节数 ∈ [0, MAX_FRAME_BYTES]。
	 */
	public static boolean isFrameAcceptable(int width, int height, int dataLength) {
		return width >= 1 && width <= MAX_FRAME_DIM
			&& height >= 1 && height <= MAX_FRAME_DIM
			&& dataLength >= 0 && dataLength <= MAX_FRAME_BYTES;
	}

	/**
	 * v1.6.21 纯函数：分片入口元数据校验（尺寸/分片形状/总字节/单片长度）。
	 */
	static boolean isChunkAcceptable(SharedWindowImageChunkPayload p, int chunkLength) {
		if(p == null || p.chunkData() == null || chunkLength != p.chunkData().length) return false;
		if(p.width() < 1 || p.width() > MAX_FRAME_DIM || p.height() < 1 || p.height() > MAX_FRAME_DIM) return false;
		if(p.totalBytes() < 1 || p.totalBytes() > SharedWindowImageChunkPayload.MAX_TOTAL_BYTES) return false;
		return SharedWindowImageChunkPayload.isChunkShapeValid(p.chunkIndex(), p.chunkCount(), p.chunkOffset(),
			p.totalBytes(), chunkLength, chunkLength);
	}

	/** 只在服务端线程读写 */
	private boolean executorsReady() {
		return relayExecutors != null;
	}

	private synchronized void ensureExecutors() {
		if (relayExecutors != null) return;
		ExecutorService[] executors = new ExecutorService[RELAY_THREADS];
		for (int i = 0; i < RELAY_THREADS; i++) {
			final int idx = i;
			executors[i] = Executors.newSingleThreadExecutor(r -> {
				Thread t = new Thread(r, "waylandcraft-frame-relay-" + idx);
				t.setDaemon(true);
				return t;
			});
		}
		shutdownWarned.set(false);
		relayExecutors = executors;
	}

	private synchronized void shutdownExecutors() {
		ExecutorService[] executors = relayExecutors;
		relayExecutors = null;
		if (executors != null) {
			for (ExecutorService executor : executors) {
				executor.shutdownNow();
			}
		}
	}

	/**
	 * 注册服务端 tick 转发。必须在初始化流程里与 receiver 注册一起调用。
	 * P1-3：线程池改为 tick 时惰性创建，SERVER_STOPPING 只 shutdown，
	 * 新会话首个 tick 自动重建——断线重进世界不再永久黑屏。
	 */
	public void register() {
		ServerLifecycleEvents.SERVER_STARTING.register(server -> serverRef = server);
		ServerTickEvents.END_SERVER_TICK.register(this::onServerTick);
		ServerLifecycleEvents.SERVER_STOPPING.register(server -> {
			serverRef = null;
			pendingSignal.set(false);
			shutdownExecutors();
		});
		// P2-5：会话完全停止后清缓存与统计，不跨会话残留
		ServerLifecycleEvents.SERVER_STOPPED.register(server -> clear());
	}

	/** v1.6.21：入缓存后立即调度一次服务端 drain（coalesce 同批到达；不等 50ms tick）。 */
	private void signalDrain() {
		MinecraftServer server = serverRef;
		if(server == null) return;
		if(pendingSignal.compareAndSet(false, true)) {
			try {
				server.execute(this::drainFromSignal);
			} catch(Throwable t) {
				pendingSignal.set(false);
			}
		}
	}

	private void drainFromSignal() {
		pendingSignal.set(false);
		MinecraftServer server = serverRef;
		if(server != null) drainNow(server);
	}

	/**
	 * netty 线程调用：仅把最新帧放入缓存，这里绝不调用 ServerPlayNetworking.send。
	 * 由调用方（receiver）保证权限校验已通过。
	 * P2-1：超大/坏尺寸帧在入口即检即丢（不进缓存），限频告警。
	 *
	 * @return true = 已入缓存；false = 校验失败被丢弃
	 */
	public boolean acceptFrame(SharedWindowImagePayload payload) {
		int dataLength = payload.imageData().length;
		if (!isFrameAcceptable(payload.width(), payload.height(), dataLength)) {
			boolean oversized = dataLength > MAX_FRAME_BYTES || dataLength < 0;
			if (oversized) {
				droppedOversized.incrementAndGet();
			} else {
				droppedBadDimensions.incrementAndGet();
			}
			if (ServerWarnThrottle.allow("frame-reject:" + payload.windowHandle(), 5000)) {
				WaylandCraftCommon.LOGGER.warn("[SERVER] image frame rejected at intake: handle=0x{} w={} h={} bytes={} (oversized={})",
					Long.toHexString(payload.windowHandle()), payload.width(), payload.height(), dataLength, oversized);
			}
			return false;
		}
		synchronized(acceptLock) {
			SharedWindowImagePayload prev = latestFrames.get(payload.windowHandle());
			ChunkFrame oldChunks = latestChunkFrames.get(payload.windowHandle());
			long prevLen = (prev == null ? 0 : prev.imageData().length) + (oldChunks == null ? 0 : oldChunks.bufferedBytes);
			if (!RelayMemoryGuard.videoAcceptAllowed(RelayMemoryGuard.totalBufferedBytes(), prevLen, dataLength)) {
				droppedMemoryGuard.incrementAndGet();
				if (ServerWarnThrottle.allow("frame-memory-guard:" + payload.windowHandle(), 5000)) {
					WaylandCraftCommon.LOGGER.warn("[SERVER] frame dropped by global memory guard: handle=0x{} bytes={} buffered={}/{}",
						Long.toHexString(payload.windowHandle()), dataLength,
						RelayMemoryGuard.totalBufferedBytes(), RelayMemoryGuard.GLOBAL_BUFFER_BYTES_LIMIT);
				}
				return false;
			}
			// 同一窗口最新表示互斥：单包帧替换掉未完成分片组
			if (oldChunks != null) latestChunkFrames.remove(payload.windowHandle());
			latestFrames.put(payload.windowHandle(), payload);
		}
		signalDrain();
		return true;
	}

	/**
	 * v1.6.21：接收发送端无损大帧分片。按窗口累计同一 frameSeq；新 frameSeq 或
	 * 单包帧到达会替换旧组；总字节受全局内存守卫约束。
	 */
	public boolean acceptChunk(SharedWindowImageChunkPayload payload) {
		int chunkLen = payload.chunkData() == null ? 0 : payload.chunkData().length;
		if(!isChunkAcceptable(payload, chunkLen)) {
			droppedBadDimensions.incrementAndGet();
			if(ServerWarnThrottle.allow("chunk-reject:" + payload.windowHandle(), 5000)) {
				WaylandCraftCommon.LOGGER.warn("[SERVER] image chunk rejected at intake: handle=0x{} idx={}/{} total={} len={}",
					Long.toHexString(payload.windowHandle()), payload.chunkIndex(), payload.chunkCount(), payload.totalBytes(), chunkLen);
			}
			return false;
		}
		synchronized(acceptLock) {
			SharedWindowImagePayload image = latestFrames.get(payload.windowHandle());
			ChunkFrame existing = latestChunkFrames.get(payload.windowHandle());
			boolean sameFrame = existing != null && existing.frameSeq == payload.frameSeq()
				&& existing.chunkCount == payload.chunkCount() && existing.totalBytes == payload.totalBytes();
			int idx = payload.chunkIndex();
			long oldSlotLen = sameFrame && existing.chunks[idx] != null ? existing.chunks[idx].chunkData().length : 0;
			long newWindowBytes = sameFrame ? existing.bufferedBytes - oldSlotLen + chunkLen : chunkLen;
			long prevWindowBytes = (image == null ? 0 : image.imageData().length)
				+ (existing != null ? existing.bufferedBytes : 0);
			if(!RelayMemoryGuard.videoAcceptAllowed(RelayMemoryGuard.totalBufferedBytes(), prevWindowBytes, newWindowBytes)) {
				droppedMemoryGuard.incrementAndGet();
				if(ServerWarnThrottle.allow("chunk-memory-guard:" + payload.windowHandle(), 5000)) {
					WaylandCraftCommon.LOGGER.warn("[SERVER] chunk dropped by global memory guard: handle=0x{} bytes={} buffered={}/{}",
						Long.toHexString(payload.windowHandle()), chunkLen,
						RelayMemoryGuard.totalBufferedBytes(), RelayMemoryGuard.GLOBAL_BUFFER_BYTES_LIMIT);
				}
				return false;
			}
			ChunkFrame target;
			if(sameFrame) {
				target = existing;
			} else {
				if(image != null) latestFrames.remove(payload.windowHandle());
				if(existing != null) latestChunkFrames.remove(payload.windowHandle());
				target = new ChunkFrame(payload.frameSeq(), payload.chunkCount(), payload.totalBytes());
				latestChunkFrames.put(payload.windowHandle(), target);
				newWindowBytes = chunkLen;
			}
			target.chunks[idx] = payload;
			target.bufferedBytes = newWindowBytes;
		}
		signalDrain();
		return true;
	}

	/** 当前所有窗口最新帧缓存总字节（全局内存守卫的求和来源；O(窗口数)，只读 length） */
	public long cachedFrameBytes() {
		long total = 0;
		for (SharedWindowImagePayload p : latestFrames.values()) {
			total += p.imageData().length;
		}
		for (ChunkFrame f : latestChunkFrames.values()) {
			total += f.bufferedBytes;
		}
		return total;
	}

	/** 窗口注销时立即清掉缓存帧（防旧帧泄露给下一个复用 handle 的窗口） */
	public void onWindowRemoved(long windowHandle) {
		synchronized(acceptLock) {
			latestFrames.remove(windowHandle);
			latestChunkFrames.remove(windowHandle);
		}
	}

	/**
	 * Server thread 回调：只做轻量收集 + 分片提交，绝不 send。
	 */
	private void onServerTick(MinecraftServer server) {
		serverRef = server;
		// 事件驱动路径：正常已由 signalDrain 即时处理；tick 仅兜底（如 serverRef 刚建立）。
		if(!pendingSignal.get() && (!latestFrames.isEmpty() || !latestChunkFrames.isEmpty())) {
			if(pendingSignal.compareAndSet(false, true)) drainFromSignal();
			return;
		}
		// 不完整分片过期清理（无新帧到达也要回收，防 64MB 缓存滞留）
		long now = System.currentTimeMillis();
		synchronized(acceptLock) {
			Iterator<Map.Entry<Long, ChunkFrame>> it = latestChunkFrames.entrySet().iterator();
			while(it.hasNext()) {
				Map.Entry<Long, ChunkFrame> e = it.next();
				ChunkFrame cf = e.getValue();
				if(!cf.complete() && now - cf.createdMs > CHUNK_FRAME_STALE_MS) it.remove();
			}
		}
	}

	/** 服务端线程：收集待转发（整帧/完整分片组）+ 玩家快照并分片提交（零 send）。 */
	private void drainNow(MinecraftServer server) {
		if(latestFrames.isEmpty() && latestChunkFrames.isEmpty()) return;
		if (!executorsReady()) ensureExecutors();
		ExecutorService[] executors = relayExecutors;
		if (executors == null) return;

		List<ServerPlayer> players = new ArrayList<>(server.getPlayerList().getPlayers());

		Map<UUID, Boolean> capabilityCache = new HashMap<>();
		List<ServerPlayer> capable = RelaySinks.selectCapable(
			players,
			ServerPlayer::getUUID,
			capabilityCache,
			player -> ServerPlayNetworking.canSend(player, SharedWindowImagePayload.TYPE));
		long incapable = players.size() - capable.size();
		if (incapable > 0) droppedNoCapability.addAndGet(incapable);
		List<ServerPlayer> chunkCapable = null;
		if(!latestChunkFrames.isEmpty()) {
			chunkCapable = RelaySinks.selectCapable(
				players,
				ServerPlayer::getUUID,
				new HashMap<>(),
				player -> ServerPlayNetworking.canSend(player, SharedWindowImageChunkPayload.TYPE));
		}

		Map<UUID, ServerPlayer> online = new HashMap<>();
		for (ServerPlayer player : players) online.put(player.getUUID(), player);
		slowTracker.retainOnly(online.keySet());
		ViewerLoadController.retainOnly(online.keySet());

		List<SharedWindowImagePayload> frames = new ArrayList<>();
		List<ChunkFrame> chunkFrames = new ArrayList<>();
		List<Long> chunkHandles = new ArrayList<>();
		long nowCollect = System.currentTimeMillis();
		synchronized(acceptLock) {
			Iterator<Map.Entry<Long, SharedWindowImagePayload>> it = latestFrames.entrySet().iterator();
			while (it.hasNext()) {
				Map.Entry<Long, SharedWindowImagePayload> frameEntry = it.next();
				it.remove();
				frames.add(frameEntry.getValue());
			}
			Iterator<Map.Entry<Long, ChunkFrame>> cit = latestChunkFrames.entrySet().iterator();
			while (cit.hasNext()) {
				Map.Entry<Long, ChunkFrame> ce = cit.next();
				ChunkFrame cf = ce.getValue();
				if(cf.complete()) {
					cit.remove();
					chunkFrames.add(cf);
					chunkHandles.add(ce.getKey());
				} else if(nowCollect - cf.createdMs > CHUNK_FRAME_STALE_MS) {
					cit.remove();
				}
			}
		}
		if (frames.isEmpty() && chunkFrames.isEmpty()) return;

		for (SharedWindowImagePayload payload : frames) {
			int shard = (int) (payload.windowHandle() & 0x7fffffff) % RELAY_THREADS;
			try {
				executors[shard].execute(() -> relayFrame(server, capable, payload));
			} catch (RejectedExecutionException e) {
				handleRejected();
			}
		}
		final List<ServerPlayer> chunkTargets = chunkCapable == null ? List.of() : chunkCapable;
		for(int i = 0; i < chunkFrames.size(); i++) {
			final long handle = chunkHandles.get(i);
			final ChunkFrame cf = chunkFrames.get(i);
			int shard = (int) (handle & 0x7fffffff) % RELAY_THREADS;
			try {
				executors[shard].execute(() -> relayChunkFrame(server, chunkTargets, handle, cf));
			} catch (RejectedExecutionException e) {
				handleRejected();
			}
		}
	}

	/** P1-3：线程池已随会话停止——一次性 WARN，下个 tick 惰性重建。 */
	private void handleRejected() {
		if (shutdownWarned.compareAndSet(false, true)) {
			WaylandCraftCommon.LOGGER.warn("[SERVER] frame relay executor rejected tasks (server session stopping); pool will be rebuilt lazily on next tick");
		}
		shutdownExecutors();
	}

	/**
	 * 转发线程：发送单帧。绝不阻塞 Server thread。
	 * capable 列表已由 tick 收集阶段过滤 canSend；这里再做权限 + 背压判定。
	 */
	private void relayFrame(MinecraftServer server, List<ServerPlayer> capable, SharedWindowImagePayload payload) {
		SharedWindowManager manager = WaylandCraftCommon.instance.sharedWindowManager;

		// 转发前再次确认窗口仍存在（可能已注销）
		SharedWindowEntry entry = manager.getWindow(payload.windowHandle());
		if (entry == null) {
			return;
		}
		UUID senderUUID = entry.getOwnerUUID();

		// 批量转发给所有有 VIEW 权限且本轮 canSend 通过的在线玩家（跳过发送者本人）
		int forwarded = 0;
		long now = System.currentTimeMillis();
		boolean overLimit = RelayMemoryGuard.isOverLimit();
		for (ServerPlayer player : capable) {
			UUID uuid = player.getUUID();
			if (uuid.equals(senderUUID)) continue;
			// ACL-3：VIEW 门走合成判定（owner 恒可、黑名单/过期即刻失效）。
			// 转发线程读 PermissionManager 的并发表（ConcurrentHashMap/volatile），无锁安全。
			if (!manager.effectivePermission(entry, uuid, now).hasPermission(WindowPermission.VIEW)) continue;

			// P1-2 背压 + 任务A-2 分级观测：可写性探测必须对所有 VIEW 观众执行
			//（包括被订阅/分级门跳过的）——暂停中的观众也只有持续探测才能拿到
			// 恢复证据，否则分级永远无法回落。
			if (!RelaySinks.isChannelWritable(player)) {
				skippedUnwritable.incrementAndGet();
				boolean slowEvent = slowTracker.observeUnwritable(uuid, now);
				ViewerLoadController.observeUnwritable(uuid, now, slowEvent);
				if (slowEvent) {
					slowViewerEvents.incrementAndGet();
					WaylandCraftCommon.LOGGER.info("[SERVER] slow viewer {} on window 0x{}: unwritable >1s, frames being skipped",
						uuid, Long.toHexString(payload.windowHandle()));
				}
				continue;
			}
			slowTracker.observeWritable(uuid);
			ViewerLoadController.observeWritable(uuid, now);

			// 任务A-1：订阅上限——未登记交付的窗口不转发（列表广播为权威，fail-open）
			if (!ViewerSubscriptions.isDelivered(uuid, payload.windowHandle())) {
				skippedNotSubscribed.incrementAndGet();
				continue;
			}
			// 任务A-2：分级推送（L1 减半 / L2 每秒 1 帧心跳 / L3 暂停，画面冻结，
			// 缓存只存最新帧故恢复即追上最新画面）
			if (!ViewerLoadController.trySendVideo(uuid, now)) {
				skippedLoadLevel.incrementAndGet();
				continue;
			}
			// 任务A-3：全局内存守卫联动——超限时先对已降级观众（level ≥ 1，优先级
			// 最低）跳帧：他们的 channel 大概率本就不可写，危机时刻优先保全 L0
			// 观众与 owner 链路；恢复 L0 后自动重新获得全量转发。
			if (overLimit && ViewerLoadController.levelOf(uuid) > ViewerLoadController.LEVEL_NORMAL) {
				skippedOverLimit.incrementAndGet();
				continue;
			}
			ServerPlayNetworking.send(player, payload);
			forwarded++;
		}
		// ⑥ 帧级日志降为 debug（24fps×多窗口下这是最大的日志洪水源）；
		// INFO 改为 1s 聚合摘要，保留吞吐可观测性
		WaylandCraftCommon.LOGGER.debug("[SERVER] forwarded image from {} to {} players ({} bytes)",
			senderUUID, forwarded, payload.imageData().length);
		totalFrames.incrementAndGet();
		totalBytes.addAndGet(payload.imageData().length);
		totalSends.addAndGet(forwarded);
		synchronized (statsLock) {
			statsFrames++;
			statsBytes += payload.imageData().length;
			statsReceivers += forwarded;
			long nowMs = System.currentTimeMillis();
			if (nowMs - statsWindowStartMs >= 1000) {
				if (statsFrames > 0 && dev.evvie.waylandcraft.utils.WcLogging.verbose()) {
					// 分级=细节（服务端 relay 每秒聚合 stats 行）→ verbose 档；
					// 计数照常推进。拒绝（oversized WARN）/慢观众行保留。
					WaylandCraftCommon.LOGGER.info("[SERVER] relay stats ({}ms): {} frames, {} KB/s, {} sends, skip_unwritable={} slow_viewers={}",
						nowMs - statsWindowStartMs, statsFrames, String.format("%.1f", statsBytes / 1024.0), statsReceivers,
						skippedUnwritable.get(), slowViewerEvents.get());
				}
				statsWindowStartMs = nowMs;
				statsFrames = 0; statsBytes = 0; statsReceivers = 0;
			}
		}
	}

	/** v1.6.21：转发完整大帧的所有分片（同窗口同分片线程内顺序发送；整帧替换语义不变）。 */
	private void relayChunkFrame(MinecraftServer server, List<ServerPlayer> capable, long windowHandle, ChunkFrame frame) {
		SharedWindowManager manager = WaylandCraftCommon.instance.sharedWindowManager;
		SharedWindowEntry entry = manager.getWindow(windowHandle);
		if(entry == null) return;
		UUID senderUUID = entry.getOwnerUUID();
		int forwarded = 0;
		long now = System.currentTimeMillis();
		boolean overLimit = RelayMemoryGuard.isOverLimit();
		for (ServerPlayer player : capable) {
			UUID uuid = player.getUUID();
			if (uuid.equals(senderUUID)) continue;
			if (!manager.effectivePermission(entry, uuid, now).hasPermission(WindowPermission.VIEW)) continue;
			if (!RelaySinks.isChannelWritable(player)) {
				skippedUnwritable.incrementAndGet();
				boolean slowEvent = slowTracker.observeUnwritable(uuid, now);
				ViewerLoadController.observeUnwritable(uuid, now, slowEvent);
				if (slowEvent) {
					slowViewerEvents.incrementAndGet();
					WaylandCraftCommon.LOGGER.info("[SERVER] slow viewer {} on window 0x{}: unwritable >1s, frames being skipped",
						uuid, Long.toHexString(windowHandle));
				}
				continue;
			}
			slowTracker.observeWritable(uuid);
			ViewerLoadController.observeWritable(uuid, now);
			if (!ViewerSubscriptions.isDelivered(uuid, windowHandle)) {
				skippedNotSubscribed.incrementAndGet();
				continue;
			}
			if (!ViewerLoadController.trySendVideo(uuid, now)) {
				skippedLoadLevel.incrementAndGet();
				continue;
			}
			if (overLimit && ViewerLoadController.levelOf(uuid) > ViewerLoadController.LEVEL_NORMAL) {
				skippedOverLimit.incrementAndGet();
				continue;
			}
			for(SharedWindowImageChunkPayload chunk : frame.chunks) {
				ServerPlayNetworking.send(player, chunk);
			}
			forwarded++;
		}
		totalFrames.incrementAndGet();
		totalBytes.addAndGet(frame.totalBytes);
		totalSends.addAndGet(forwarded);
		synchronized (statsLock) {
			statsFrames++;
			statsBytes += frame.totalBytes;
			statsReceivers += forwarded;
			long nowMs = System.currentTimeMillis();
			if (nowMs - statsWindowStartMs >= 1000) {
				if (statsFrames > 0 && dev.evvie.waylandcraft.utils.WcLogging.verbose()) {
					WaylandCraftCommon.LOGGER.info("[SERVER] relay stats ({}ms): {} frames, {} KB/s, {} sends, skip_unwritable={} slow_viewers={}",
						nowMs - statsWindowStartMs, statsFrames, String.format("%.1f", statsBytes / 1024.0), statsReceivers,
						skippedUnwritable.get(), slowViewerEvents.get());
				}
				statsWindowStartMs = nowMs;
				statsFrames = 0; statsBytes = 0; statsReceivers = 0;
			}
		}
		WaylandCraftCommon.LOGGER.debug("[SERVER] forwarded chunked image from {} to {} players ({} chunks, {} bytes)",
			senderUUID, forwarded, frame.chunkCount, frame.totalBytes);
	}

	/** ⑥ 1 秒聚合转发统计 */
	private final Object statsLock = new Object();
	private long statsWindowStartMs = System.currentTimeMillis();
	private long statsFrames;
	private long statsBytes;
	private int statsReceivers;

	// ===== P3：统计读取接口（SharedWindowDebug 状态报告用） =====

	public long getTotalFrames() { return totalFrames.get(); }
	public long getTotalBytes() { return totalBytes.get(); }
	public long getTotalSends() { return totalSends.get(); }
	public long getDroppedOversized() { return droppedOversized.get(); }
	public long getDroppedBadDimensions() { return droppedBadDimensions.get(); }
	public long getDroppedNoCapability() { return droppedNoCapability.get(); }
	public long getSkippedUnwritable() { return skippedUnwritable.get(); }
	public long getSlowViewerEvents() { return slowViewerEvents.get(); }
	public long getSkippedNotSubscribed() { return skippedNotSubscribed.get(); }
	public long getSkippedLoadLevel() { return skippedLoadLevel.get(); }
	public long getSkippedOverLimit() { return skippedOverLimit.get(); }
	public long getDroppedMemoryGuard() { return droppedMemoryGuard.get(); }

	/** P2-5：SERVER_STOPPED 清缓存与统计，防止跨会话残留 */
	public void clear() {
		synchronized(acceptLock) {
			latestFrames.clear();
			latestChunkFrames.clear();
		}
		slowTracker.clear();
		tickCounter = 0;
		totalFrames.set(0);
		totalBytes.set(0);
		totalSends.set(0);
		droppedOversized.set(0);
		droppedBadDimensions.set(0);
		droppedNoCapability.set(0);
		skippedUnwritable.set(0);
		slowViewerEvents.set(0);
		skippedNotSubscribed.set(0);
		skippedLoadLevel.set(0);
		skippedOverLimit.set(0);
		droppedMemoryGuard.set(0);
		synchronized (statsLock) {
			statsFrames = 0; statsBytes = 0; statsReceivers = 0;
			statsWindowStartMs = System.currentTimeMillis();
		}
	}
}
