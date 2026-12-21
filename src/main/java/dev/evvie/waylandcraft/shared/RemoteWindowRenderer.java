package dev.evvie.waylandcraft.shared;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.imageio.ImageIO;

import org.jetbrains.annotations.Nullable;
import org.lwjgl.system.MemoryUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.mojang.blaze3d.platform.NativeImage;

import dev.evvie.waylandcraft.WaylandCraft;
import dev.evvie.waylandcraft.WaylandCraftCommon;
import dev.evvie.waylandcraft.render.WindowBrightness;
import dev.evvie.waylandcraft.utils.ShutdownTrace;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.resources.Identifier;

/**
 * 远程窗口渲染器（⑦ playout 缓冲版 → ⑧ v1.4.8 共享时钟 + 自适应深度版）
 *
 * JPEG 路径架构：
 *   updateTexture() [任意线程] ──压缩帧环形队列──▶ 解码调度按 playout 时钟出队
 *     ──▶ 单线程解码 executor（工作线程：JPEG→ARGB）──▶ 每窗口解码结果队列（容量 3）
 *     ──▶ 客户端 tick（渲染线程）按像素预算轮转选择"已到播放时刻的最新帧"→ GL 上传
 *
 * playout 模型（预缓冲换流畅；深度 D 与传输下界 X 全部由 SharePlayoutController
 * 统一管理——视频与音频两轨共享同一个 X（旧逐轨估计差 = 音画恒定错拍的根因）；
 * sharePlayoutDelayMs：-1=auto（按负载 14–32s 自适应，新默认）、0=低延迟、>0=手动）：
 * - 每帧携带发送端 captureTs（⑧ 发送端语义改为内容时刻）；transit 样本
 *   （本地到达 − captureTs）喂每窗口共享 min-tracking 估计。
 * - 帧播放时刻 = captureTs + X(窗口) + D。解码只在播放时刻前 DECODE_LOOKAHEAD_MS
 *   窗口内进行，不为"看了就丢"的帧浪费解码。
 * - 网络抖动/中继批量到达由缓冲吸收；D 由拥塞证据（容量截断/解码卡死/
 *   音频迟到/占用逼近）自动加深，30s 干净才缓降——延迟换流畅，尺寸绝不动。
 * - 欠载（帧未到期而队列空）时画面冻结在上一帧自然追平，不做撕裂式跳帧追赶。
 * - 压缩缓冲上限 = 目标深度 × 实测码率 EMA × 2.5（钳 [48,192]MB/窗）+
 *   全局总额 384MB 封顶：超限丢帧，绝不 OOM。
 *
 * 关键约束：
 * 1. 解码线程绝不碰 GL：createTexture/destroyTexture/upload 只允许在客户端（渲染）线程执行
 * 2. updateTextureRGBA（Portal 本地捕获）仍为同步路径，调用方必须保证在渲染线程
 * 3. 每窗口至多一个解码任务在途（decodeInFlight），完成后续调度，多窗口公平轮转
 * 4. 流状态（环形队列）与纹理生命周期解耦：纹理因尺寸变化重建不动流；时钟估计
 *    归 SharePlayoutController（窗口注销 removeWindow / 断线 clear 时同步失效）；
 *    窗口注销由 removeWindow() 显式清理（handleWindowListUpdate / clear）
 * 5. ⑧ 上传像素预算 UPLOAD_PIXEL_BUDGET_PER_TICK + 轮转：N 窗同 tick 到点不再
 *    钉死渲染线程；像素写入从逐像素 memPutInt 改为 scratch+memCopy（bulk）
 */
public class RemoteWindowRenderer {
	
	private static final Logger LOGGER = LoggerFactory.getLogger("waylandcraft-remote-renderer");
	
	private final Map<Long, TextureEntry> textureCache = new ConcurrentHashMap<>();
	
	/**
	 * v1.6.7：受保护的活动纹理句柄（Portal/PipeWire 捕获会话存活期间）。
	 * cleanupOldTextures 绝不逐出这些句柄——捕获画面静止（无新帧）时 lastUpdate
	 * 不变，旧逻辑 30s 后误删纹理 → 虚拟窗变 invisible，直到下一个事件产生新帧
	 * 才重建（用户"窗口不见，动一下才出现"根因）。另由 CaptureSession 每 tick
	 * 调 {@link #touch(long)} 刷新 lastUpdate，双保险。
	 */
	private final Set<Long> protectedTextures = ConcurrentHashMap.newKeySet();
	
	private static final int MAX_CACHED_TEXTURES = 50;
	private static final int CLEANUP_INTERVAL = 600;
	private int tickCounter = 0;
	
	// === ⑦ playout 缓冲状态 ===
	/** 每窗口一个压缩帧环形队列 + playout 时钟估计。锁：synchronized(stream) */
	private final Map<Long, BufferedStream> streamsByWindow = new ConcurrentHashMap<>();
	/** 每窗口解码结果队列（容量 DECODED_QUEUE_CAPACITY，满则丢最旧） */
	private final Map<Long, ArrayDeque<DecodedFrame>> decodedByWindow = new ConcurrentHashMap<>();
	private static final int DECODED_QUEUE_CAPACITY = 3;
	/**
	 * P2#14（v1.6.2）：decoded 队列的**字节**预算。旧实现只按条数封顶（3×N 窗），
	 * 无字节账：64 条流 × 3 × 单帧上限 ~71MB ≈ 理论 13.6GB int[] 驻留。现在入队
	 * 记字节、超预算跨窗丢全局最旧帧（pickEvictionIndex 纯函数），出队/注销同步扣账。
	 * 256MB ≈ 单帧上限的 3.5 倍 / 1080p 帧（8MB）的 32 倍——多窗短队列场景宽松，
	 * 巨帧轰炸场景有界。
	 */
	static final long DECODED_BYTES_CAP = 256L * 1024 * 1024;
	private final java.util.concurrent.atomic.AtomicLong totalDecodedBytes = new java.util.concurrent.atomic.AtomicLong();
	// ⑧ v1.4.8：单窗口缓冲上限不再是固定 48MB——那会把自适应深度（14–32s）
	// 在高码率下钳回浅缓冲（超限丢最旧=缓冲变浅=更卡，自伤）。现在由
	// SharePlayoutController.videoBufferCapBytes(目标深度, 实测码率EMA) 动态计算，
	// 另设全局总额上限（VIDEO_TOTAL_CAP_BYTES）拒绝 OOM。
	/**
	 * P1-7（v1.6.2 审计收紧）：解码尺寸守卫。JPEG 头可以声称任意尺寸：1KB 恶意
	 * 文件解出超大图，getRGB/NativeImage 分配即 OOM。解码出尺寸后、分配像素数组
	 * 前先校验。
	 *
	 * 旧档（单边 16384 / 总 16384²=268M px）与中继 SharedWindowFrameRelay.
	 * MAX_FRAME_DIM=8192 不同步，形同虚设：8192×8192~16384² 区间的炸弹照样通过，
	 * 16384² 单帧 int[]≈1.07GB + 纹理 1GB = viewer OOM。
	 *
	 * 收紧（取舍论证）：
	 * - 单边 ≤8192：**对齐中继闸门**（协议上不可能有更大声明尺寸通过 relay，本地
	 *   门只应更早拒绝，不应比 relay 宽松）。
	 * - 总像素 ≤17,700,000（≈ 2×4096×2160）：既挡 8192×8192（67M）这类面积炸弹，
	 *   又放过真实大屏——5K 显示器 5120×2880（14.7M）与 4096×4096 方窗（16.8M）
	 *   仍放行（保留既有 GuardTest 的 5120×2880 断言，5K 屏是真实用户场景；
	 *   单帧 int[] 上限 ≈71MB，旧档 1GB 的 1/14）。
	 *   若取更严的 8.85M（1×4096×2160）会误杀 5K 共享，故不取。
	 */
	static final int MAX_DECODED_DIMENSION = 8192;
	static final long MAX_DECODED_PIXELS = 17_700_000L;
	/**
	 * P1-7：活跃 playout 流的全局上限（= 每 viewer 接受的"不同 windowHandle"上限）。
	 * 恶意/异常服务端可用海量 handle 撑爆 streamsByWindow（每条流含环形队列，
	 * 单窗口压缩缓冲最高 48MB），超限的新 handle 直接丢帧，不影响已建立的流。
	 */
	static final int MAX_ACTIVE_STREAMS = 64;
	/**
	 * v1.6.4 任务2：观众侧共享窗口亮度刷新所需的「上一帧源像素」保留上限。
	 * 每窗只保留最近上传的一帧源数据（ARGB int[] 或 RGBA byte[]），用于 /wl brightness
	 * 变更后立即按新亮度重传；超限时清掉其他窗口源缓存，绝不无限增长内存。
	 */
	private static final long MAX_RETAINED_SOURCE_BYTES = 64L * 1024L * 1024L;
	private long retainedSourceBytes = 0L;
	/** stream 上限告警节流（10s 一条，避免丢帧风暴刷屏） */
	private volatile long lastStreamCapWarnMs = 0;
	/** ⑧ 全局缓冲总额封顶告警节流 */
	private volatile long lastGlobalCapWarnMs = 0;
	/** 允许在播放时刻前多久预解码（ms）：更远的帧不占解码线程 */
	private static final long DECODE_LOOKAHEAD_MS = 150;
	/**
	 * ⑧ v1.4.8：每渲染 tick 上传像素预算（≈4 路 1080p）。start all 后 N 条流
	 * 同 tick 全部到点时，逐窗 2M 像素循环 + GL 上传会把渲染线程钉死——
	 * 预算内的窗上传，预算外的留到下一 tick（decoded 队列丢最旧兜底），
	 * 表现从"整帧冻结一下"变成"个别窗低一两帧"，公平轮转不饿死。
	 */
	private static final long UPLOAD_PIXEL_BUDGET_PER_TICK = 8_000_000L;
	/** ⑧ 上传轮转起点（防饿死游标） */
	private int uploadRotation = 0;
	/** ⑧ 自适应采样驱动（1Hz）与上一样本周计数器快照 */
	private long lastPlayoutSampleMs = 0;
	private long lastSampleCapDrops = 0;
	private long lastSampleDecodeStalls = 0;
	private long lastSampleAudioStale = 0;
	/** 全局压缩缓冲总额（所有流之和；SharePlayoutController.VIDEO_TOTAL_CAP_BYTES 封顶） */
	private final java.util.concurrent.atomic.AtomicLong totalBufferedBytes = new java.util.concurrent.atomic.AtomicLong();
	
	private final Object executorLock = new Object();
	private ExecutorService decodeExecutor;
	
	private static final AtomicBoolean TICK_HOOK_REGISTERED = new AtomicBoolean(false);
	
	public RemoteWindowRenderer() {
		LOGGER.info("RemoteWindowRenderer initialized (playout buffer)");
		// 客户端 tick 运行在渲染/GL 线程：在这里推进解码调度并上传
		if(TICK_HOOK_REGISTERED.compareAndSet(false, true)) {
			ClientTickEvents.END_CLIENT_TICK.register(mc -> tick());
		}
	}
	
	/**
	 * 当前预缓冲深度（ms）。⑧ 语义：settings -1 = AUTO（按负载 14–32s 自适应）、
	 * 0 = 低延迟模式（上传最新帧，行为与旧版一致）、>0 = 手动档。
	 * 两轨（视频/音频）都经此单一入口 → 深度切换天然同刻生效。
	 */
	public static long playoutDelayMs() {
		WaylandCraft wlc = WaylandCraft.instance;
		if(wlc != null && wlc.settings != null) return SharePlayoutController.resolveDelayMs(wlc.settings.getSharePlayoutDelayMs());
		return SharePlayoutController.resolveDelayMs(SharePlayoutController.AUTO);
	}
	
	private Identifier getTextureLocation(long windowHandle) {
		return Identifier.fromNamespaceAndPath(WaylandCraftCommon.MOD_ID, "remote_" + windowHandle);
	}
	
	/**
	 * 更新远程窗口纹理（JPEG 路径：环形缓冲 + 按播放时刻调度解码）
	 * 
	 * 只把压缩帧 append 到该窗口的环形队列后立即返回（任意线程可调）。
	 * 解码在后台工作线程按 playout 时钟出队执行；渲染线程在 tick 上传"已到点
	 * 的最新帧"（见 flushPendingUploads）。
	 */
	public void updateTexture(long windowHandle, int x, int y, int width, int height, byte[] jpegData, long captureTimestampMs, int frameSeq) {
		if(jpegData == null || jpegData.length == 0) return;

		// P1-7：handle 数不设限 → 活跃流全局上限。超限的新窗口句柄不建流、直接丢帧
		//（已建立的流不受影响；陈旧流由 cleanupOldTextures 的 60s 无流量兜底回收）。
		BufferedStream stream = streamsByWindow.get(windowHandle);
		if(stream == null) {
			if(streamsByWindow.size() >= MAX_ACTIVE_STREAMS) {
				long now2 = System.currentTimeMillis();
				if(now2 - lastStreamCapWarnMs > 10_000) {
					lastStreamCapWarnMs = now2;
					LOGGER.warn("Drop frame for unknown window 0x{}: active stream cap {} reached",
						Long.toHexString(windowHandle), MAX_ACTIVE_STREAMS);
				}
				return;
			}
			stream = streamsByWindow.computeIfAbsent(windowHandle, BufferedStream::new);
		}
		long now = System.currentTimeMillis();
		boolean shouldSchedule = false;
		boolean droppedIncoming = false;
		long delay = playoutDelayMs();
		synchronized(stream) {
			long prevArrival = stream.lastArrivalMs;
			stream.lastArrivalMs = now;
			long transit = now - captureTimestampMs;
			if(transit < 0) transit = 0; // 发送端时钟超前：按 0 处理，损失缓冲深度不破坏平滑
			// ⑧ 统一 playout 时钟：transit 样本喂给每窗口共享估计（音频轨喂同一条），
			// 两轨 dueAt = captureTs + 同一个 X + D → 音视频同刻播（旧逐轨估计差=恒定错拍）。
			SharePlayoutController.observeTransit(windowHandle, transit, now);
			// 实测码率 EMA（1/16）：动态容量公式的输入；异常间隔（心跳/长期静止）不采样
			long gap = now - prevArrival;
			if(gap > 0 && gap < 5000) {
				long inst = jpegData.length * 1000L / gap;
				stream.rateEmaBytesPerSec = stream.rateEmaBytesPerSec <= 0
					? inst
					: (15 * stream.rateEmaBytesPerSec + inst) / 16;
			}
			
			// 全局总额封顶：超限时新帧整体丢弃（保各流已有深度不被互抢清空）
			if(totalBufferedBytes.get() + jpegData.length > SharePlayoutController.VIDEO_TOTAL_CAP_BYTES) {
				stream.droppedByCap++;
				droppedIncoming = true;
			}
			else {
				stream.queue.addLast(new CompressedFrame(captureTimestampMs, frameSeq, x, y, width, height, jpegData));
				stream.bufferedBytes += jpegData.length;
				totalBufferedBytes.addAndGet(jpegData.length);
				// 低延迟模式（D=0）：等价旧"单槽覆盖"语义——只保留最新 2 帧
				// （1 帧在解码在途 + 1 帧待解），多余压缩帧直接丢弃，不浪费解码。
				if(delay <= 0) {
					while(stream.queue.size() > 2) {
						CompressedFrame dropped = stream.queue.removeFirst();
						stream.bufferedBytes -= dropped.jpegData.length;
						totalBufferedBytes.addAndGet(-dropped.jpegData.length);
						stream.droppedByCap++;
					}
				}
				// ⑧ 动态单窗上限：目标深度 × 实测码率（自适应缓冲的内存配套）
				long cap = SharePlayoutController.videoBufferCapBytes(delay, stream.rateEmaBytesPerSec);
				while(stream.bufferedBytes > cap && stream.queue.size() > 1) {
					CompressedFrame dropped = stream.queue.removeFirst();
					stream.bufferedBytes -= dropped.jpegData.length;
					totalBufferedBytes.addAndGet(-dropped.jpegData.length);
					stream.droppedByCap++;
				}
			}
			shouldSchedule = !stream.decodeInFlight;
		}
		if(droppedIncoming) {
			long warnAt = lastGlobalCapWarnMs;
			if(now - warnAt > 10_000) {
				lastGlobalCapWarnMs = now;
				LOGGER.warn("Drop incoming frame for window 0x{}: global buffer cap {} MB reached",
					Long.toHexString(windowHandle), SharePlayoutController.VIDEO_TOTAL_CAP_BYTES / (1024 * 1024));
			}
		}
		// 到达即尝试推进调度（帧可能已到期；未到期的由 tick 泵兜底）
		if(shouldSchedule) pumpStreamDecode(stream, now);
	}
	
	/**
	 * 解码调度（调用方保证逻辑上单窗口串行；内部以 stream 锁 + decodeInFlight 防重入）：
	 * 队头帧到达"播放时刻 − lookahead"时出队并提交解码；每窗口至多一个在途任务。
	 */
	private void pumpStreamDecode(BufferedStream stream, long now) {
		CompressedFrame next = null;
		synchronized(stream) {
			if(stream.decodeInFlight || stream.queue.isEmpty()) return;
			CompressedFrame head = stream.queue.peekFirst();
			// ⑧ 共享 playout 时钟（音频轨的样本也参与收敛——首包尖峰后两轨一起收敛）
			long offset = SharePlayoutController.transitMs(stream.windowHandle);
			if(offset < 0) offset = 0;
			long dueAt = head.captureTimestampMs + offset + playoutDelayMs() - DECODE_LOOKAHEAD_MS;
			if(now < dueAt) return;
			next = stream.queue.removeFirst();
			stream.bufferedBytes -= next.jpegData.length;
			totalBufferedBytes.addAndGet(-next.jpegData.length);
			stream.decodeInFlight = true;
		}
		final CompressedFrame job = next;
		try {
			ensureExecutor().submit(() -> decodeWindow(stream, job));
		} catch(RejectedExecutionException e) {
			try {
				ensureExecutor().submit(() -> decodeWindow(stream, job));
			} catch(RejectedExecutionException e2) {
				LOGGER.warn("Failed to submit JPEG decode for window 0x{}", Long.toHexString(stream.windowHandle));
				synchronized(stream) {
					stream.decodeInFlight = false;
				}
			}
		}
	}
	
	/**
	 * 工作线程：解码一帧 JPEG → ARGB，结果（带 captureTs）放入该窗口解码结果队列。
	 * 结束后续调度本流（若仍是当前流），让多个窗口在单线程 executor 上公平轮转。
	 * 全程不碰 GL。
	 */
	private void decodeWindow(BufferedStream stream, CompressedFrame job) {
		long decodeStartMs = System.currentTimeMillis();
		try {
			int[] argbPixels;
			int decodedW, decodedH;
			try {
				BufferedImage bufferedImage = ImageIO.read(new ByteArrayInputStream(job.jpegData));
				if(bufferedImage == null) {
					LOGGER.warn("ImageIO.read returned null ({} bytes)", job.jpegData.length);
					return;
				}
				decodedW = bufferedImage.getWidth();
				decodedH = bufferedImage.getHeight();
				// P1-7：恶意 JPEG 头可声称 40000×40000（1KB 文件 → 解出 16 亿像素）。
				// 在分配 int[]/纹理前拒绝超限尺寸（getRGB 与 createTexture 都不做尺寸校验）。
				if(!decodedDimensionsAllowed(decodedW, decodedH)) {
					LOGGER.warn("Reject decoded frame {}x{} (over pixel cap) from window stream", decodedW, decodedH);
					return;
				}
				// 批量获取所有像素（1次调用）
				argbPixels = bufferedImage.getRGB(0, 0, decodedW, decodedH, null, 0, decodedW);
			} catch(Exception e) {
				LOGGER.error("Failed to decode JPEG ({} bytes) on worker thread", job.jpegData.length, e);
				return;
			}
			
			offerDecoded(stream, new DecodedFrame(stream.windowHandle, job.x, job.y, decodedW, decodedH, argbPixels, job.captureTimestampMs, job.frameSeq));
		} finally {
			// ⑧ 解码卡死观测（>1.5s 一帧）：viewer 机器解码跟不上 → 自适应加深信号
			long decodeMs = System.currentTimeMillis() - decodeStartMs;
			if(streamsByWindow.get(stream.windowHandle) == stream) {
				boolean hadWork;
				synchronized(stream) {
					if(decodeMs > 1500) stream.decodeStalls++;
					stream.decodeInFlight = false;
					hadWork = !stream.queue.isEmpty();
				}
				if(hadWork) pumpStreamDecode(stream, System.currentTimeMillis());
			}
		}
	}
	
	/**
	 * P1-7 纯函数（可单测）：解码结果尺寸是否允许进入像素分配。
	 * 拒绝条件：非正尺寸、单边超过 GL 纹理上限、总像素超过 MAX_DECODED_PIXELS。
	 */
	static boolean decodedDimensionsAllowed(int width, int height) {
		if(width <= 0 || height <= 0) return false;
		if(width > MAX_DECODED_DIMENSION || height > MAX_DECODED_DIMENSION) return false;
		return (long) width * (long) height <= MAX_DECODED_PIXELS;
	}

	/** 解码帧的堆内字节（int[] 像素主体；对象头/元数据忽略不计）。 */
	private static long decodedFrameBytes(DecodedFrame f) {
		return (long) f.argbPixels.length * 4L;
	}

	/**
	 * 把解码结果放入该窗口的结果队列；窗口已注销/重建则丢弃。
	 * 队列满（容量 DECODED_QUEUE_CAPACITY）时丢最旧帧。
	 * P2#14（v1.6.2）：条数上限之外加全局**字节**预算——入队记账，超限跨窗丢
	 * 全局最旧帧（各队列头中 captureTs 最小者），直到回到预算内或全部清空。
	 */
	private void offerDecoded(BufferedStream stream, DecodedFrame frame) {
		if(streamsByWindow.get(stream.windowHandle) != stream) return;

		ArrayDeque<DecodedFrame> queue = decodedByWindow.computeIfAbsent(stream.windowHandle, h -> new ArrayDeque<>());
		synchronized(queue) {
			while(queue.size() >= DECODED_QUEUE_CAPACITY) {
				DecodedFrame oldest = queue.poll(); // 丢最旧
				if(oldest != null) totalDecodedBytes.addAndGet(-decodedFrameBytes(oldest));
			}
			queue.offer(frame);
			totalDecodedBytes.addAndGet(decodedFrameBytes(frame));
		}
		while(totalDecodedBytes.get() > DECODED_BYTES_CAP) {
			DecodedFrame victim = evictGlobalOldestDecoded();
			if(victim == null) break; // 全部队列已空（单帧即超预算的极端档：尺寸门已封顶，放行）
			totalDecodedBytes.addAndGet(-decodedFrameBytes(victim));
		}
	}

	/**
	 * P2#14 跨窗逐出：各队列头中 captureTs 最早的帧。选靶逻辑抽成纯函数
	 * {@link #pickEvictionIndex}（可单测）；本方法只做加锁采集与摘除。
	 */
	private @Nullable DecodedFrame evictGlobalOldestDecoded() {
		java.util.List<ArrayDeque<DecodedFrame>> queues = new ArrayList<>(decodedByWindow.values());
		long[] ts = new long[queues.size()];
		java.util.Arrays.fill(ts, Long.MIN_VALUE); // 空队列标记（不参与选靶）
		for(int i = 0; i < queues.size(); i++) {
			ArrayDeque<DecodedFrame> q = queues.get(i);
			synchronized(q) {
				DecodedFrame head = q.peekFirst();
				if(head != null) ts[i] = head.captureTimestampMs;
			}
		}
		int idx = pickEvictionIndex(ts, totalDecodedBytes.get(), DECODED_BYTES_CAP);
		if(idx < 0) return null;
		ArrayDeque<DecodedFrame> q = queues.get(idx);
		synchronized(q) {
			return q.pollFirst();
		}
	}

	/**
	 * P2#14 纯函数（可单测）：字节预算逐出选靶。
	 * 总额未超预算 → -1（不逐出）；否则返回 captureTs 最小（最早）的队列头下标；
	 * 时间戳相同取先出现者（确定性）；Long.MIN_VALUE 标记的空槽位跳过；
	 * 全空 → -1（调用方已无账可扣）。
	 */
	static int pickEvictionIndex(long[] headCaptureTs, long totalBytes, long cap) {
		if(totalBytes <= cap) return -1;
		int best = -1;
		for(int i = 0; i < headCaptureTs.length; i++) {
			if(headCaptureTs[i] == Long.MIN_VALUE) continue;
			if(best < 0 || headCaptureTs[i] < headCaptureTs[best]) best = i;
		}
		return best;
	}

	/** 注销窗口时清 decoded 队列并扣账（P2#14 账本一致性）。 */
	private void dropDecodedAccounting(long windowHandle) {
		ArrayDeque<DecodedFrame> q = decodedByWindow.remove(windowHandle);
		if(q == null) return;
		synchronized(q) {
			for(DecodedFrame f : q) {
				totalDecodedBytes.addAndGet(-decodedFrameBytes(f));
			}
			q.clear();
		}
	}
	
	/**
	 * 渲染线程：按 playout 时钟选择每窗口"已到播放时刻的最新帧"上传（必须在 GL/客户端线程调用）。
	 * D=0 时退化为旧行为（只传最新、丢弃中间）。D>0 时未到点不动纹理（冻结即平滑的一部分）。
	 * ⑧ 每 tick 像素预算 + 轮转起点（start all 多流同刻到点时渲染线程不再被钉死）。
	 */
	private void flushPendingUploads() {
		if(decodedByWindow.isEmpty()) return;
		long now = System.currentTimeMillis();
		long delay = playoutDelayMs();
		java.util.List<UploadCandidate> candidates = new ArrayList<>();
		for(long windowHandle : new ArrayList<>(decodedByWindow.keySet())) {
			ArrayDeque<DecodedFrame> queue = decodedByWindow.get(windowHandle);
			if(queue == null) continue;
			// ⑧ 共享 playout 时钟（与解码调度、音频轨同一个估计 → 音画同刻）
			long offset = SharePlayoutController.transitMs(windowHandle);
			if(offset < 0) offset = 0;
			DecodedFrame chosen = null;
			synchronized(queue) {
				if(delay <= 0) {
					chosen = queue.pollLast();
					if(chosen != null) totalDecodedBytes.addAndGet(-decodedFrameBytes(chosen));
					while(!queue.isEmpty()) { // P2#14：clear 前逐帧扣账
						DecodedFrame stale = queue.poll();
						if(stale != null) totalDecodedBytes.addAndGet(-decodedFrameBytes(stale));
					}
				}
				else {
					// 队列按 captureTs 升序（单流顺序解码）。吃掉所有已到点帧，
					// 取最后一个到点帧上传（中间的到点过期帧丢弃——它们已过播放时刻）。
					// P2#14：所有出队帧（chosen 与过期丢弃帧）都扣账。
					while(true) {
						DecodedFrame head = queue.peekFirst();
						if(head == null || head.captureTimestampMs + offset + delay > now) break;
						queue.pollFirst();
						totalDecodedBytes.addAndGet(-decodedFrameBytes(head));
						chosen = head;
					}
				}
			}
			if(chosen != null) {
				candidates.add(new UploadCandidate(windowHandle, (long)chosen.width * chosen.height, chosen));
			}
		}
		if(candidates.isEmpty()) return;
		int start = uploadRotation % candidates.size();
		uploadRotation = (uploadRotation + 1) % Math.max(1, candidates.size());
		for(DecodedFrame frame : pickUploads(candidates, start, UPLOAD_PIXEL_BUDGET_PER_TICK)) {
			applyDecodedFrame(frame);
		}
	}
	
	/** ⑧ 上传候选（窗口、像素量、待传帧） */
	record UploadCandidate(long windowHandle, long pixels, DecodedFrame frame) {}
	
	/**
	 * ⑧ 纯函数（可单测）：轮转起点 + 像素预算内选取本轮上传帧。
	 * 从 rotateStart 起环形扫描；预算不足则跳过该窗（留到下一 tick）；
	 * 但至少保证一个（单窗像素 > 预算时也要有画面，防整屏冻结）。
	 * 返回顺序即上传顺序。
	 */
	static java.util.List<DecodedFrame> pickUploads(java.util.List<UploadCandidate> candidates, int rotateStart, long pixelBudget) {
		java.util.List<DecodedFrame> selected = new ArrayList<>();
		int n = candidates.size();
		if(n == 0) return selected;
		long used = 0;
		for(int i = 0; i < n; i++) {
			UploadCandidate c = candidates.get(Math.floorMod(rotateStart + i, n));
			if(!selected.isEmpty() && used + c.pixels() > pixelBudget) continue;
			selected.add(c.frame());
			used += c.pixels();
		}
		return selected;
	}
	
	/**
	 * 渲染线程：把解码好的 ARGB 帧写入纹理并上传（原地内存写入 + upload）。
	 * 纹理尺寸随帧变化时重建（不动流状态——尺寸变化是合法事件）。
	 * v1.6.4 任务2：写入前按 /wl brightness（WindowBrightness.current()）缩放 RGB，
	 * 保留源帧引用以支持亮度变更即时重传（覆盖 Iris 回退与自定义管线两条显示路径）。
	 */
	private void applyDecodedFrame(DecodedFrame frame) {
		long windowHandle = frame.windowHandle;
		int decodedW = frame.width;
		int decodedH = frame.height;
		double brightness = WindowBrightness.current();
		
		TextureEntry entry = textureCache.get(windowHandle);
		
		// 尺寸变化或首次创建
		if(entry == null || entry.width != decodedW || entry.height != decodedH) {
			destroyTexture(windowHandle);
			entry = createTexture(windowHandle, decodedW, decodedH);
			if(entry == null) return;
		}
		
		// === 原地更新：直接写入 NativeImage 原生内存 ===
		try {
			NativeImage nativeImage = entry.texture.getPixels();
			if(nativeImage == null || nativeImage.isClosed()) {
				// NativeImage 无效，重建
				destroyTexture(windowHandle);
				entry = createTexture(windowHandle, decodedW, decodedH);
				if(entry == null) return;
				nativeImage = entry.texture.getPixels();
				if(nativeImage == null) return;
			}
			
			// 通过 getPointer() 直接访问原生内存
			long ptr = nativeImage.getPointer();
			if(ptr == 0L) {
				LOGGER.warn("NativeImage pointer is null for window 0x{}", Long.toHexString(windowHandle));
				return;
			}
			
			// NativeImage 内存布局：每像素 4 字节，通道字节序 = A,B,G,R（pixel offset 0 = A 字节）
			// 必须用 memPutByte 逐字节写入 — putInt 会按 JVM LE 字节序把 int 写为 [R,G,B,A],
			// 索引 0 是 A 而不是 R，等于把通道对调，渲染出来全花。逐字节写 A,B,G,R 才行。
			writeArgbPixelsToNative(ptr, frame.argbPixels, brightness);
			
			// 上传到 GPU（不重建纹理对象，不重新 register）
			entry.texture.upload();
			entry.lastUpdate = System.currentTimeMillis();
			entry.appliedBrightness = brightness;
			retainSource(entry, frame.argbPixels, null);
			
		} catch(Exception e) {
			LOGGER.error("Failed to update texture in-place for window 0x{}", Long.toHexString(windowHandle), e);
			// 回退：完全重建
			destroyTexture(windowHandle);
			entry = createTexture(windowHandle, decodedW, decodedH);
			if(entry != null) {
				try {
					writePixelsAndUpload(entry, frame.argbPixels, brightness);
					entry.appliedBrightness = brightness;
					retainSource(entry, frame.argbPixels, null);
				} catch(Exception e2) {
					LOGGER.error("Fallback also failed", e2);
				}
			}
		}
	}
	
	/**
	 * 直接上传 RGBA 像素（用于 Portal ScreenCast 原始帧，不经过 JPEG 解码）
	 * 字节顺序为 R,G,B,A（与 NativeImage Format.RGBA 内存布局一致，直接写入）
	 */
	public void updateTextureRGBA(long windowHandle, int width, int height, byte[] rgbaData) {
		updateTextureRGBA(windowHandle, width, height, rgbaData, 0);
	}

	/**
	 * v1.6.6（Portal 捕获性能）：带源偏移的 RGBA 上传入口——native 帧
	 * `[width(4), height(4), rgba...]` 直接整体传入，offset=8 跳过头部，
	 * 不再每个新帧都 `System.arraycopy` 出一份等大像素数组。
	 *
	 * <p>亮度 = 1.0（{@link WindowBrightness#DEFAULT}）时输入字节已是 [R,G,B,A]
	 * 且与 NativeImage Format.RGBA 内存布局逐字节相同 → 复用直接 ByteBuffer
	 * scratch + 一次 `MemoryUtil.memCopy` 批量拷贝（避免逐像素 LUT+memPutInt 循环）；
	 * 亮度 ≠1 仍走 LUT 路径（按 offset 读取源像素）。
	 */
	public void updateTextureRGBA(long windowHandle, int width, int height, byte[] rgbaData, int offset) {
		if(width <= 0 || height <= 0 || rgbaData == null || offset < 0) return;
		long pixelBytesLong = (long) width * (long) height * 4L;
		if(pixelBytesLong <= 0L || pixelBytesLong > Integer.MAX_VALUE) return;
		int pixelBytes = (int) pixelBytesLong;
		if(offset > rgbaData.length || rgbaData.length - offset < pixelBytes) {
			LOGGER.warn("RGBA data too small: {} bytes at offset {} for {}x{} (need {})",
				rgbaData.length, offset, width, height, pixelBytes);
			return;
		}
		
		TextureEntry entry = textureCache.get(windowHandle);
		if(entry == null || entry.width != width || entry.height != height) {
			destroyTexture(windowHandle);
			entry = createTexture(windowHandle, width, height);
			if(entry == null) return;
		}
		double brightness = WindowBrightness.current();
		
		try {
			NativeImage nativeImage = entry.texture.getPixels();
			if(nativeImage == null || nativeImage.isClosed()) {
				destroyTexture(windowHandle);
				entry = createTexture(windowHandle, width, height);
				if(entry == null) return;
				nativeImage = entry.texture.getPixels();
				if(nativeImage == null) return;
			}
			
			long ptr = nativeImage.getPointer();
			if(ptr == 0L) {
				LOGGER.warn("NativeImage pointer is null for window 0x{}", Long.toHexString(windowHandle));
				return;
			}
			
			// NativeImage Format.RGBA 内存布局 = [R,G,B,A]（byte0 = R）
			// Portal 帧字节序已是 R,G,B,A。
			if(brightness == WindowBrightness.DEFAULT) {
				// 恒等亮度：源字节与 NativeImage 布局完全一致 → 一次原生 memcpy（零转换）
				try {
					bulkCopyRgbaToNative(ptr, rgbaData, offset, pixelBytes);
				} catch(OutOfMemoryError e) {
					// scratch 分配失败兜底：旧逐像素路径（语义不变）
					writeRgbaBytesToNative(ptr, rgbaData, offset, width * height, WindowBrightness.brightnessLut(brightness));
				}
			}
			else {
				writeRgbaBytesToNative(ptr, rgbaData, offset, width * height, WindowBrightness.brightnessLut(brightness));
			}
			
			entry.texture.upload();
			entry.lastUpdate = System.currentTimeMillis();
			entry.appliedBrightness = brightness;
			// 源帧引用 + 偏移一起保留（亮度切换时按同一 offset 重传，不再拷贝切片）
			retainSource(entry, null, rgbaData, offset);
		} catch(Exception e) {
			LOGGER.error("Failed to update RGBA texture for window 0x{}", Long.toHexString(windowHandle), e);
		}
	}

	/**
	 * v1.6.7（Portal 捕获零拷贝快路径）：从直接 ByteBuffer 上传 RGBA 帧到纹理。
	 * 源缓冲由 CaptureSession 持有并复用（native portalCaptureFrameInto 直接写入，
	 * 帧头 8 字节在 offset 处跳过），不产生 4.2MB/帧的 Java 堆 byte[] 垃圾。
	 * 亮度 = 1.0 时单次 memCopy（源布局 [R,G,B,A] 与 NativeImage 一致）；
	 * 亮度 ≠1 走 LUT 路径。只保留原生纹理，不保留源缓冲引用（调用方会话负责生命周期）。
	 */
	public void updateTextureRGBADirect(long windowHandle, int width, int height, ByteBuffer direct) {
		updateTextureRGBADirect(windowHandle, width, height, direct, 0);
	}

	public void updateTextureRGBADirect(long windowHandle, int width, int height, ByteBuffer direct, int offset) {
		if(direct == null || !direct.isDirect()) return;
		if(!directRgbaFits(width, height, offset, direct.capacity())) {
			LOGGER.warn("Direct RGBA buffer too small: cap {} offset {} for {}x{}",
				direct == null ? 0 : direct.capacity(), offset, width, height);
			return;
		}
		long pixelBytesLong = (long) width * (long) height * 4L;
		int pixelBytes = (int) pixelBytesLong;
		
		TextureEntry entry = textureCache.get(windowHandle);
		if(entry == null || entry.width != width || entry.height != height) {
			destroyTexture(windowHandle);
			entry = createTexture(windowHandle, width, height);
			if(entry == null) return;
		}
		double brightness = WindowBrightness.current();
		
		try {
			NativeImage nativeImage = entry.texture.getPixels();
			if(nativeImage == null || nativeImage.isClosed()) {
				destroyTexture(windowHandle);
				entry = createTexture(windowHandle, width, height);
				if(entry == null) return;
				nativeImage = entry.texture.getPixels();
				if(nativeImage == null) return;
			}
			
			long ptr = nativeImage.getPointer();
			if(ptr == 0L) {
				LOGGER.warn("NativeImage pointer is null for window 0x{}", Long.toHexString(windowHandle));
				return;
			}
			
			if(brightness == WindowBrightness.DEFAULT) {
				// 恒等亮度：直接源缓冲基址 + offset（帧头之后）一次原生 memcpy
				MemoryUtil.memCopy(MemoryUtil.memAddress(direct, offset), ptr, (long) pixelBytes);
			}
			else {
				writeRgbaDirectToNative(ptr, direct, offset, width * height, WindowBrightness.brightnessLut(brightness));
			}
			
			entry.texture.upload();
			entry.lastUpdate = System.currentTimeMillis();
			entry.appliedBrightness = brightness;
			// 源缓冲是会话复用的直接内存：不 retain；清掉可能残留的旧堆源帧。
			releaseSource(entry);
		} catch(Exception e) {
			LOGGER.error("Failed to update direct RGBA texture for window 0x{}", Long.toHexString(windowHandle), e);
		}
	}

	/** 纯函数（可单测）：直接 RGBA 缓冲范围合法性（非溢出）。 */
	static boolean directRgbaFits(int width, int height, int offset, int capacity) {
		if(width <= 0 || height <= 0 || offset < 0 || capacity < 0) return false;
		long pixels = (long) width * (long) height;
		if(pixels <= 0L || pixels > Integer.MAX_VALUE / 4) return false;
		long pixelBytes = pixels * 4L;
		if(offset > capacity) return false;
		return pixelBytes <= (long) capacity - (long) offset;
	}

	/**
	 * v1.6.7 纯函数（可单测）：捕获帧是否需要上传纹理。
	 * 只在「已有帧 + 已放置显示 +（帧脏 / 纹理缺失 / 亮度变化）」时上传；
	 * 物品未放置或画面静止无新帧时跳过 GPU 上传（避免无效带宽）。
	 */
	public static boolean captureUploadNeeded(boolean hasFrame, boolean displayPresent, boolean texturePresent,
			boolean frameDirty, boolean brightnessChanged) {
		if(!hasFrame || !displayPresent) return false;
		return frameDirty || !texturePresent || brightnessChanged;
	}

	/** 直接缓冲 RGBA（[R,G,B,A]）按亮度 LUT 写入 NativeImage 原生内存（单次 memCopy）。 */
	private static void writeRgbaDirectToNative(long ptr, ByteBuffer direct, int sourceOffset, int pixelCount, int[] lut) {
		int pixelBytes = pixelCount * 4;
		try {
			if(rgbaBulkScratch == null || rgbaBulkScratch.capacity() < pixelBytes) {
				if(rgbaBulkScratch != null) {
					MemoryUtil.memFree(rgbaBulkScratch);
					rgbaBulkScratch = null;
				}
				rgbaBulkScratch = MemoryUtil.memAlloc(pixelBytes);
			}
			ByteBuffer out = rgbaBulkScratch;
			long srcBase = MemoryUtil.memAddress(direct, sourceOffset);
			long outBase = MemoryUtil.memAddress(out, 0);
			int base = 0;
			for(int i = 0; i < pixelCount; i++) {
				int r = lut[Byte.toUnsignedInt(MemoryUtil.memGetByte(srcBase + base))];
				int g = lut[Byte.toUnsignedInt(MemoryUtil.memGetByte(srcBase + base + 1))];
				int b = lut[Byte.toUnsignedInt(MemoryUtil.memGetByte(srcBase + base + 2))];
				int a = Byte.toUnsignedInt(MemoryUtil.memGetByte(srcBase + base + 3));
				long o = outBase + i * 4L;
				MemoryUtil.memPutByte(o, (byte) r);
				MemoryUtil.memPutByte(o + 1, (byte) g);
				MemoryUtil.memPutByte(o + 2, (byte) b);
				MemoryUtil.memPutByte(o + 3, (byte) a);
				base += 4;
			}
			MemoryUtil.memCopy(outBase, ptr, (long) pixelBytes);
		} catch(OutOfMemoryError e) {
			// scratch 分配失败：直接逐像素写目标（慢但可用）
			long srcBase = MemoryUtil.memAddress(direct, sourceOffset);
			long dst = ptr;
			int base = 0;
			for(int i = 0; i < pixelCount; i++) {
				int r = lut[Byte.toUnsignedInt(MemoryUtil.memGetByte(srcBase + base))];
				int g = lut[Byte.toUnsignedInt(MemoryUtil.memGetByte(srcBase + base + 1))];
				int b = lut[Byte.toUnsignedInt(MemoryUtil.memGetByte(srcBase + base + 2))];
				int a = Byte.toUnsignedInt(MemoryUtil.memGetByte(srcBase + base + 3));
				MemoryUtil.memPutByte(dst, (byte) r);
				MemoryUtil.memPutByte(dst + 1, (byte) g);
				MemoryUtil.memPutByte(dst + 2, (byte) b);
				MemoryUtil.memPutByte(dst + 3, (byte) a);
				dst += 4;
				base += 4;
			}
		}
	}

	/** v1.6.6 批量 RGBA 拷贝 scratch（仅渲染线程触碰，无同步）。 */
	private static java.nio.ByteBuffer rgbaBulkScratch;

	/**
	 * v1.6.6：源 RGBA 字节（[R,G,B,A]）→ NativeImage 原生内存，单次 bulk copy。
	 * 复用直接 ByteBuffer（必要时扩容），copy 后一次 memCopy；scratch 容量不足/失败
	 * 抛 OutOfMemoryError 由调用方回退逐像素路径。仅渲染线程调用。
	 */
	private static void bulkCopyRgbaToNative(long ptr, byte[] rgbaData, int offset, int pixelBytes) {
		if(rgbaBulkScratch == null || rgbaBulkScratch.capacity() < pixelBytes) {
			if(rgbaBulkScratch != null) {
				MemoryUtil.memFree(rgbaBulkScratch);
				rgbaBulkScratch = null; // 分配失败时保持 null（调用方 OOM 回退，不悬空复用）
			}
			rgbaBulkScratch = MemoryUtil.memAlloc(pixelBytes);
		}
		rgbaBulkScratch.clear();
		rgbaBulkScratch.put(rgbaData, offset, pixelBytes);
		// 显式取基址（put 后 position=pixelBytes；不依赖 memAddress(ByteBuffer) 是否含 position）
		MemoryUtil.memCopy(MemoryUtil.memAddress(rgbaBulkScratch, 0), ptr, (long) pixelBytes);
	}
	
	/**
	 * 惰性获取解码线程池（clear() 关闭后重建，保证重连后仍可用）
	 */
	private ExecutorService ensureExecutor() {
		synchronized(executorLock) {
			if(decodeExecutor == null || decodeExecutor.isShutdown() || decodeExecutor.isTerminated()) {
				decodeExecutor = Executors.newSingleThreadExecutor(r -> {
					Thread t = new Thread(r, "waylandcraft-jpeg-decode");
					t.setDaemon(true); // 守护线程：Minecraft 退出时不阻塞 JVM
					return t;
				});
			}
			return decodeExecutor;
		}
	}
	
	private void shutdownExecutor() {
		synchronized(executorLock) {
			if(decodeExecutor != null) {
				decodeExecutor.shutdownNow();
				// v1.6.1（退出加固）：带超时 join——守护线程不拖 JVM 退出，但调用方
				// 需要"在飞解码任务已终止"的证据才能宣布 stage 40 完成；2s 未退出
				// （卡死在巨型 JPEG/OOM 边缘）记 WARN 放行，绝不无限等。
				try {
					if(!decodeExecutor.awaitTermination(2, java.util.concurrent.TimeUnit.SECONDS)) {
						LOGGER.warn("[shutdown] stage=40 JPEG 解码线程 2s 未退出（daemon，放行）");
					}
				} catch(InterruptedException e) {
					Thread.currentThread().interrupt();
				}
				decodeExecutor = null;
			}
		}
	}
	
	/**
	 * 写入像素并上传（用于首次创建和回退）
	 */
	private void writePixelsAndUpload(TextureEntry entry, int[] argbPixels, double brightness) {
		NativeImage nativeImage = entry.texture.getPixels();
		if(nativeImage == null) return;
		
		long ptr = nativeImage.getPointer();
		if(ptr == 0L) return;
		
		writeArgbPixelsToNative(ptr, argbPixels, brightness);
		entry.texture.upload();
	}
	
	/**
	 * 把 ARGB int 像素数组写入 NativeImage 原生内存（通过绝对 ptr）
	 *
	 * MC 26.x NativeImage（new NativeImage(w,h,false) → Format.RGBA）的内存布局：
	 *   redOffset=0, greenOffset=8, blueOffset=16, alphaOffset=24
	 * 即 little-endian 内存 [R, G, B, A]（byte0 = R），
	 * 目标 int 值 = (a<<24)|(b<<16)|(g<<8)|r。
	 *
	 * ⑧ v1.4.8 重写：旧实现逐像素 memPutInt（1080p 每帧 ≈2M 次调用），
	 * start all 后 N 窗同 tick 上传直接钉死渲染线程。现在单次变换进共享
	 * scratch + 一次 memCopy——数组变换是普通 int 位运算（JIT 友好），
	 * 拷贝走原生 memcpy。scratch 只在渲染线程触碰（applyDecodedFrame 唯一
	 * 调用方，flushPendingUploads 由 tick 串行驱动），无需同步。
	 * OOM（窗口极大时 scratch 分配失败）自动回退逐像素旧路径。
	 */
	private static int[] bulkConvScratch;
	private static java.nio.ByteBuffer bulkConvBuf;
	private static java.nio.IntBuffer bulkConvView;
	
	/** ⑧ 纯函数（可单测）：ARGB → NativeImage int 布局（字节 [R,G,B,A]） */
	static int argbToNativeInt(int argb) {
		return (argb & 0xFF00FF00) | ((argb & 0xFF) << 16) | ((argb >>> 16) & 0xFF);
	}
	
	private static void writeArgbPixelsToNative(long ptr, int[] argbPixels, double brightness) {
		int n = argbPixels.length;
		int[] lut = WindowBrightness.brightnessLut(brightness);
		boolean identity = brightness == WindowBrightness.DEFAULT;
		try {
			if(bulkConvScratch == null || bulkConvScratch.length < n) {
				bulkConvScratch = new int[n];
			}
			int[] conv = bulkConvScratch;
			if(identity) {
				for(int i = 0; i < n; i++) {
					conv[i] = argbToNativeInt(argbPixels[i]);
				}
			}
			else {
				for(int i = 0; i < n; i++) {
					int argb = argbPixels[i];
					int a = argb & 0xFF000000;
					int r = lut[(argb >>> 16) & 0xFF];
					int g = lut[(argb >>> 8) & 0xFF];
					int b = lut[argb & 0xFF];
					conv[i] = argbToNativeInt(a | (r << 16) | (g << 8) | b);
				}
			}
			if(bulkConvBuf == null || bulkConvBuf.capacity() < n * 4) {
				if(bulkConvBuf != null) MemoryUtil.memFree(bulkConvBuf);
				bulkConvBuf = MemoryUtil.memAlloc(n * 4 + 4096);
				bulkConvView = bulkConvBuf.asIntBuffer();
			}
			bulkConvView.put(0, conv, 0, n);
			MemoryUtil.memCopy(MemoryUtil.memAddress(bulkConvBuf), ptr, (long)n * 4);
		} catch(OutOfMemoryError e) {
			// 极端大帧：释放 scratch 回退逐像素（慢但可用的旧行为），下帧再试 bulk
			if(bulkConvBuf != null) MemoryUtil.memFree(bulkConvBuf);
			bulkConvBuf = null;
			bulkConvView = null;
			bulkConvScratch = null;
			writeArgbPixelsToNativeScalar(ptr, argbPixels, lut);
		}
	}
	
	/** 旧逐像素路径：仅作 OOM 回退保留（语义与 v1.4.7 完全一致；亮度经同一 LUT） */
	private static void writeArgbPixelsToNativeScalar(long ptr, int[] argbPixels, int[] lut) {
		long offset = ptr;
		for(int i = 0; i < argbPixels.length; i++) {
			int argb = argbPixels[i];
			int a = (argb >>> 24) & 0xFF;
			int r = lut[(argb >>> 16) & 0xFF];
			int g = lut[(argb >>> 8) & 0xFF];
			int b = lut[argb & 0xFF];
			MemoryUtil.memPutInt(offset, (a << 24) | (b << 16) | (g << 8) | r);
			offset += 4;
		}
	}
	
	/** Portal/本地采集 RGBA 字节流 → NativeImage 内存布局（[R,G,B,A]），按亮度 LUT 缩放 RGB。 */
	private static void writeRgbaBytesToNative(long ptr, byte[] rgbaData, int pixelCount, int[] lut) {
		writeRgbaBytesToNative(ptr, rgbaData, 0, pixelCount, lut);
	}

	/** v1.6.6：带源偏移版本（Portal 帧头 8 字节跳过，不额外拷贝像素数组）。 */
	private static void writeRgbaBytesToNative(long ptr, byte[] rgbaData, int sourceOffset, int pixelCount, int[] lut) {
		long offset = ptr;
		int base = sourceOffset;
		for(int i = 0; i < pixelCount; i++) {
			int r = lut[rgbaData[base] & 0xFF];
			int g = lut[rgbaData[base + 1] & 0xFF];
			int b = lut[rgbaData[base + 2] & 0xFF];
			int a = rgbaData[base + 3] & 0xFF;
			MemoryUtil.memPutInt(offset, (a << 24) | (b << 16) | (g << 8) | r);
			offset += 4;
			base += 4;
		}
	}
	
	/**
	 * v1.6.4 任务2：亮度变更即时刷新——遍历已缓存共享/Portal 纹理，若其上帧
	 * 上传时使用的亮度与当前 /wl brightness 不同，则用保留的源帧像素按新亮度
	 * 重写 NativeImage 并 upload。无源帧（超大帧未保留/已淘汰）时等下一帧
	 * 到达自动按新亮度上传。
	 */
	private void refreshBrightnessIfNeeded() {
		if(textureCache.isEmpty()) return;
		double current = WindowBrightness.current();
		for(TextureEntry entry : textureCache.values()) {
			if(Double.compare(entry.appliedBrightness, current) == 0) continue;
			try {
				if(entry.sourceArgb != null) {
					uploadSourceArgb(entry, entry.sourceArgb, current);
					entry.appliedBrightness = current;
				} else if(entry.sourceRgba != null) {
					uploadSourceRgba(entry, entry.sourceRgba, entry.sourceRgbaOffset, entry.width, entry.height, current);
					entry.appliedBrightness = current;
				} else {
					// 未保留源帧：标记为已尝试，下一帧 applyDecodedFrame/updateTextureRGBA
					// 会用当前亮度重新上传。
					entry.appliedBrightness = current;
				}
			} catch(Exception e) {
				LOGGER.warn("Failed to refresh brightness for remote texture {} ({}x{})",
					entry.location, entry.width, entry.height, e);
			}
		}
	}

	private static boolean uploadSourceArgb(TextureEntry entry, int[] argb, double brightness) {
		NativeImage nativeImage = entry.texture.getPixels();
		if(nativeImage == null || nativeImage.isClosed()) return false;
		long ptr = nativeImage.getPointer();
		if(ptr == 0L) return false;
		writeArgbPixelsToNative(ptr, argb, brightness);
		entry.texture.upload();
		entry.lastUpdate = System.currentTimeMillis();
		return true;
	}

	private static boolean uploadSourceRgba(TextureEntry entry, byte[] rgba, int offset, int width, int height, double brightness) {
		NativeImage nativeImage = entry.texture.getPixels();
		if(nativeImage == null || nativeImage.isClosed()) return false;
		long ptr = nativeImage.getPointer();
		if(ptr == 0L) return false;
		writeRgbaBytesToNative(ptr, rgba, offset, width * height, WindowBrightness.brightnessLut(brightness));
		entry.texture.upload();
		entry.lastUpdate = System.currentTimeMillis();
		return true;
	}

	/**
	 * 保留某窗口最近一帧源像素用于亮度变更重传（每窗仅 1 帧，全局上限
	 * {@link #MAX_RETAINED_SOURCE_BYTES}）：超限时清掉其它窗口源缓存；单帧
	 * 本身超限则不保留（下次该窗帧到达即用新亮度，仅静态画面延迟生效）。
	 */
	private void retainSource(TextureEntry entry, int[] argb, byte[] rgba) {
		retainSource(entry, argb, rgba, 0);
	}

	/** v1.6.6：源 RGBA 可带 offset（Portal 帧头）——记录偏移，亮度切换重传按同偏移读取，不拷贝切片。 */
	private void retainSource(TextureEntry entry, int[] argb, byte[] rgba, int rgbaOffset) {
		releaseSource(entry);
		long bytes = argb != null ? (long) argb.length * 4L : (rgba != null ? rgba.length : 0L);
		if(bytes <= 0L || bytes > MAX_RETAINED_SOURCE_BYTES) return;
		if(retainedSourceBytes + bytes > MAX_RETAINED_SOURCE_BYTES) {
			for(TextureEntry other : textureCache.values()) {
				if(other == entry) continue;
				if(other.sourceArgb != null || other.sourceRgba != null) releaseSource(other);
				if(retainedSourceBytes + bytes <= MAX_RETAINED_SOURCE_BYTES) break;
			}
		}
		if(retainedSourceBytes + bytes > MAX_RETAINED_SOURCE_BYTES) return;
		entry.sourceArgb = argb;
		entry.sourceRgba = rgba;
		entry.sourceRgbaOffset = rgba != null ? rgbaOffset : 0;
		retainedSourceBytes += bytes;
	}

	private void releaseSource(TextureEntry entry) {
		if(entry.sourceArgb != null) {
			retainedSourceBytes -= (long) entry.sourceArgb.length * 4L;
			entry.sourceArgb = null;
		}
		if(entry.sourceRgba != null) {
			retainedSourceBytes -= entry.sourceRgba.length;
			entry.sourceRgba = null;
			entry.sourceRgbaOffset = 0;
		}
		if(retainedSourceBytes < 0L) retainedSourceBytes = 0L;
	}

	@Nullable
	private TextureEntry createTexture(long windowHandle, int width, int height) {
		try {
			if(textureCache.size() >= MAX_CACHED_TEXTURES) {
				cleanupOldTextures();
			}
			
			NativeImage image = new NativeImage(width, height, false);
			DynamicTexture texture = new DynamicTexture(() -> "remote_window_" + Long.toHexString(windowHandle), image);
			
			Identifier location = getTextureLocation(windowHandle);
			TextureManager textureManager = Minecraft.getInstance().getTextureManager();
			textureManager.register(location, texture);
			
			TextureEntry entry = new TextureEntry(texture, location, width, height);
			textureCache.put(windowHandle, entry);
			
			LOGGER.debug("Created texture for window 0x{} ({}x{})", Long.toHexString(windowHandle), width, height);
			return entry;
		} catch(Exception e) {
			LOGGER.error("Failed to create texture for window 0x{}", Long.toHexString(windowHandle), e);
			return null;
		}
	}
	
	public void destroyTexture(long windowHandle) {
		// 只清纹理侧状态：playout 流与在途解码跨纹理重建保留（尺寸变化是合法事件，
		// 缓冲/时钟估计不应因此清零）。窗口真正注销走 removeWindow()。
		// P2#14：队列移除必须同步扣 decoded 字节账（dropDecodedAccounting）。
		dropDecodedAccounting(windowHandle);
		
		TextureEntry entry = textureCache.remove(windowHandle);
		if(entry != null) {
			releaseSource(entry);
			TextureManager textureManager = Minecraft.getInstance().getTextureManager();
			textureManager.release(entry.location);
			LOGGER.debug("Destroyed texture for window 0x{}", Long.toHexString(windowHandle));
		}
	}
	
	/**
	 * ⑦ 窗口注销（共享列表不再包含该窗口）：丢流、丢结果队列；在途任务经身份校验自行丢弃。
	 */
	public void removeWindow(long windowHandle) {
		BufferedStream stream = streamsByWindow.remove(windowHandle);
		if(stream != null) {
			synchronized(stream) {
				totalBufferedBytes.addAndGet(-stream.bufferedBytes);
				stream.queue.clear();
				stream.bufferedBytes = 0;
			}
		}
		dropDecodedAccounting(windowHandle); // P2#14：扣 decoded 字节账
		// ⑧ 共享 playout 时钟随流注销（音频侧经此句柄的观测一并失效，重建流时重新收敛）
		SharePlayoutController.forgetWindow(windowHandle);
	}
	
	@Nullable
	public Identifier getTextureLocation_obj(long windowHandle) {
		TextureEntry entry = textureCache.get(windowHandle);
		return entry != null ? entry.location : null;
	}
	
	public boolean hasTexture(long windowHandle) {
		return textureCache.containsKey(windowHandle);
	}

	/**
	 * v1.6.7：标记活动捕获纹理受保护（cleanupOldTextures 永不逐出）。
	 * 会话结束时必须调用 {@link #unprotectTexture(long)}。
	 */
	public void protectTexture(long windowHandle) {
		protectedTextures.add(windowHandle);
	}

	/** 解除活动捕获纹理保护（会话停止后再显式 destroyTexture）。 */
	public void unprotectTexture(long windowHandle) {
		protectedTextures.remove(windowHandle);
	}

	/** 刷新纹理最后活动时间（活动捕获会话每 tick 调用；无纹理时 no-op）。 */
	public void touch(long windowHandle) {
		TextureEntry entry = textureCache.get(windowHandle);
		if(entry != null) entry.lastUpdate = System.currentTimeMillis();
	}
	
	public int[] getTextureDimensions(long windowHandle) {
		TextureEntry entry = textureCache.get(windowHandle);
		if(entry == null) return null;
		return new int[]{entry.width, entry.height};
	}
	
	/** ⑦ 诊断：该窗口当前缓冲的压缩字节数与帧数（buffering 状态展示用） */
	public long getBufferedBytes(long windowHandle) {
		BufferedStream stream = streamsByWindow.get(windowHandle);
		if(stream == null) return 0;
		synchronized(stream) {
			return stream.bufferedBytes;
		}
	}
	
	public int getBufferedFrames(long windowHandle) {
		BufferedStream stream = streamsByWindow.get(windowHandle);
		if(stream == null) return 0;
		synchronized(stream) {
			return stream.queue.size();
		}
	}
	
	private void cleanupOldTextures() {
		long now = System.currentTimeMillis();
		long threshold = 30000;
		
		// 同步清理无流量的陈旧流（发送端停发/注销未走 removeWindow 的兜底）
		long streamThreshold = 60000;
		for(Map.Entry<Long, BufferedStream> e : new ArrayList<>(streamsByWindow.entrySet())) {
			BufferedStream stream = e.getValue();
			long lastActivity;
			synchronized(stream) {
				lastActivity = stream.lastArrivalMs;
			}
			if(now - lastActivity > streamThreshold) {
				removeWindow(e.getKey());
			}
		}
		
		textureCache.entrySet().removeIf(entry -> {
			// v1.6.7：活动捕获会话的纹理豁免（静止画面无新帧不等于窗口消亡）
			if(protectedTextures.contains(entry.getKey())) return false;
			if(now - entry.getValue().lastUpdate > threshold) {
				releaseSource(entry.getValue());
				TextureManager textureManager = Minecraft.getInstance().getTextureManager();
				textureManager.release(entry.getValue().location);
				LOGGER.debug("Cleaned up old texture for window 0x{}", Long.toHexString(entry.getKey()));
				return true;
			}
			return false;
		});
	}
	
	public void tick() {
		// 渲染线程：推进各流解码调度（帧到期不依赖新包到达），再上传到点帧
		long now = System.currentTimeMillis();
		// v1.6.4 任务2：/wl brightness 变更后，用保留的上一帧源像素立即按新亮度重传
		// （否则静态共享窗口要等下一帧到达才变亮/变暗）。
		refreshBrightnessIfNeeded();
		for(BufferedStream stream : new ArrayList<>(streamsByWindow.values())) {
			if(stream.decodeInFlight) continue;
			pumpStreamDecode(stream, now);
		}
		flushPendingUploads();
		
		// ⑧ 1Hz 自适应采样（目标深度 14–32s 由负载证据伸缩；含过期共享时钟清扫）
		if(now - lastPlayoutSampleMs >= 1000) {
			lastPlayoutSampleMs = now;
			samplePlayoutMetrics(now);
		}
		
		tickCounter++;
		if(tickCounter >= CLEANUP_INTERVAL) {
			tickCounter = 0;
			cleanupOldTextures();
		}
	}
	
	/**
	 * ⑧ 汇总各流拥塞证据（周期增量）喂自适应控制器。信号选择刻意保守：
	 * 只有"缓冲容量截断丢帧/解码卡死/音频迟到丢弃/占用逼近上限"这类
	 * **卡顿的直接证据**才计拥塞；静止画面无帧到达（diff+心跳语义）不算。
	 */
	private void samplePlayoutMetrics(long now) {
		long capDrops = 0;
		long stalls = 0;
		double maxFill = 0;
		long delay = playoutDelayMs();
		for(BufferedStream stream : streamsByWindow.values()) {
			synchronized(stream) {
				capDrops += stream.droppedByCap;
				stalls += stream.decodeStalls;
				long cap = SharePlayoutController.videoBufferCapBytes(delay, stream.rateEmaBytesPerSec);
				if(cap > 0) maxFill = Math.max(maxFill, (double)stream.bufferedBytes / cap);
			}
		}
		long audioStale = 0;
		WaylandCraft wlc = WaylandCraft.instance;
		if(wlc != null && wlc.audioPlaybackManager != null) {
			audioStale = wlc.audioPlaybackManager.lateDroppedPackets();
		}
		SharePlayoutController.sample(now, new SharePlayoutController.PlayoutMetrics(
			capDrops - lastSampleCapDrops,
			stalls - lastSampleDecodeStalls,
			audioStale - lastSampleAudioStale,
			maxFill));
		lastSampleCapDrops = capDrops;
		lastSampleDecodeStalls = stalls;
		lastSampleAudioStale = audioStale;
	}
	
	/**
	 * 断线清理·状态段（任何线程可调，网络线程安全）：丢 playout 流、结果队列、
	 * 共享时钟，并有界回收解码池。<b>不碰纹理</b>——GL 对象释放只允许渲染线程
	 * （类头约束 1）。v1.6.1 拆段根因：旧 clear() 把 texture release 也放在网络
	 * 线程 DISCONNECT 里执行，与渲染线程"正在提交的共享窗 draw"构成释放后使用
	 * 窗口——真机 S3 正死在 cleared 行之后且无栈（native 段错误在 VM 退出尾段
	 * 不写 hs_err），该窗口是首要嫌疑之一。
	 * 幂等：重复调用（双 DISCONNECT/重连竞态）在首次之后皆为空操作。
	 */
	public void clearState() {
		ShutdownTrace.stage(40, "RemoteWindowRenderer.clearState 进入 streams=" + streamsByWindow.size()
				+ " textures=" + textureCache.size());
		streamsByWindow.clear();
		decodedByWindow.clear();
		totalBufferedBytes.set(0);
		totalDecodedBytes.set(0); // P2#14：decoded 字节账随流全清
		SharePlayoutController.forgetAllWindows(); // 断线重连：所有窗口共享时钟清零重新收敛
		shutdownExecutor();
	}

	/**
	 * 断线清理·纹理段（<b>必须渲染/主线程</b>，经 client.execute 投递）：
	 * 释放全部 DynamicTexture。进程若在投递前退出则跳过（泄漏随进程消亡，
	 * 远好于在错误线程上释放）。幂等。
	 */
	public void releaseTextures() {
		int n = textureCache.size();
		if(n == 0) return;
		TextureManager textureManager = Minecraft.getInstance().getTextureManager();
		textureCache.values().forEach(entry -> {
			releaseSource(entry);
			textureManager.release(entry.location);
		});
		textureCache.clear();
		protectedTextures.clear();
		retainedSourceBytes = 0L;
		ShutdownTrace.stage(41, "RemoteWindowRenderer 纹理释放 x" + n + "（渲染线程）");
		LOGGER.info("RemoteWindowRenderer textures released ({})", n);
	}

	/** 兼容入口：两段连做（调用方须已在渲染线程；DISCONNECT 路径已改用分段版本）。 */
	public void clear() {
		clearState();
		releaseTextures();
		LOGGER.info("RemoteWindowRenderer cleared");
	}
	
	/**
	 * ⑦ 每窗口压缩帧环形队列 + playout 时钟估计。所有字段在 synchronized(this) 下访问
	 * （lastArrivalMs 除外：写线程在锁内更新，读方可容忍旧值）。
	 */
	private static class BufferedStream {
		final long windowHandle;
		final ArrayDeque<CompressedFrame> queue = new ArrayDeque<>();
		long bufferedBytes;
		boolean decodeInFlight;
		// ⑧ v1.4.8：transit 估计移交 SharePlayoutController 的每窗口共享时钟
		// （视频+音频两轨喂同一个估计 → 音画同锚；旧的逐轨 minTransitMs 是错拍根因）
		/** 实测码率 EMA（bytes/s，1/16）：动态缓冲容量公式输入 */
		long rateEmaBytesPerSec;
		/** ⑧ 解码超 1.5s 的次数（viewer 解码能力信号 → 自适应输入） */
		long decodeStalls;
		long droppedByCap;
		long lastArrivalMs = System.currentTimeMillis();
		
		BufferedStream(long windowHandle) {
			this.windowHandle = windowHandle;
		}
	}
	
	/** 环形队列元素：压缩帧 + playout 时钟信息 */
	private static class CompressedFrame {
		final long captureTimestampMs;
		final int frameSeq;
		final int x, y, width, height;
		final byte[] jpegData;
		CompressedFrame(long captureTimestampMs, int frameSeq, int x, int y, int width, int height, byte[] jpegData) {
			this.captureTimestampMs = captureTimestampMs;
			this.frameSeq = frameSeq;
			this.x = x;
			this.y = y;
			this.width = width;
			this.height = height;
			this.jpegData = jpegData;
		}
	}
	
	/** 工作线程解码结果（ARGB + captureTs），交由渲染线程按 playout 时钟上传。⑧ 包可见：上传选取纯函数单测 */
	static class DecodedFrame {
		final long windowHandle;
		final int x, y;
		final int width, height;
		final int[] argbPixels;
		final long captureTimestampMs;
		final int frameSeq;
		DecodedFrame(long windowHandle, int x, int y, int width, int height, int[] argbPixels, long captureTimestampMs, int frameSeq) {
			this.windowHandle = windowHandle;
			this.x = x;
			this.y = y;
			this.width = width;
			this.height = height;
			this.argbPixels = argbPixels;
			this.captureTimestampMs = captureTimestampMs;
			this.frameSeq = frameSeq;
		}
	}
	
	private static class TextureEntry {
		DynamicTexture texture;
		final Identifier location;
		final int width;
		final int height;
		volatile long lastUpdate;
		/** v1.6.4 任务2：上帧上传时实际使用的窗口亮度（用于 /wl brightness 变更检测）。 */
		double appliedBrightness = WindowBrightness.DEFAULT;
		/** 最近一帧源像素（ARGB int[] 或 RGBA byte[]，二者其一），用于亮度变更即时重传。 */
		int[] sourceArgb;
		byte[] sourceRgba;
		/** v1.6.6：sourceRgba 中有效像素起始偏移（Portal 帧头 8 字节；其余路径为 0）。 */
		int sourceRgbaOffset;
		
		TextureEntry(DynamicTexture texture, Identifier location, int width, int height) {
			this.texture = texture;
			this.location = location;
			this.width = width;
			this.height = height;
			this.lastUpdate = System.currentTimeMillis();
		}
	}
}
