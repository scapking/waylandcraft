package dev.evvie.waylandcraft.network;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import dev.evvie.waylandcraft.WaylandCraft;
import dev.evvie.waylandcraft.WindowAimMap;
import dev.evvie.waylandcraft.render.SharedWindowDisplay;
import dev.evvie.waylandcraft.shared.RemoteWindowRenderer;
import dev.evvie.waylandcraft.shared.WindowPermission;
import dev.evvie.waylandcraft.shared.WindowShareManager;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import dev.evvie.waylandcraft.network.PermissionResponsePayload;
import net.minecraft.client.Minecraft;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.world.phys.Vec3;

/**
 * 客户端窗口接收处理器
 * 处理从服务器接收的共享窗口数据
 */
public class SharedWindowClientHandler {
	
	private static final Logger LOGGER = LoggerFactory.getLogger("waylandcraft-client-handler");

	/**
	 * v1.6.21：远程控制暂时关闭接线（用户裁定：暂不连接但保留并继续扩展实现）。
	 * 置 false 时：观众端不发送任何交互/控制包、不进入共享 G/J 绑定、不吞键鼠；
	 * owner 端也不处理入站交互包；协议类型/注入/指针锁/相对位移代码原样保留，
	 * 后续改 true 即可重新启用。
	 */
	public static final boolean REMOTE_CONTROL_ENABLED = false;

	public static boolean isRemoteControlEnabled() {
		return REMOTE_CONTROL_ENABLED;
	}

	/** owner 侧：远程控制会话中且应用请求了 pointer lock 的共享窗口（仅客户端线程读写）。 */
	private static final java.util.Set<Long> remoteLockedPointerHandles = ConcurrentHashMap.newKeySet();

	// v1.6.21：无损大帧分片重组（按 windowHandle/frameSeq；全局总字节上限防恶意服务端 OOM）
	private static final int MAX_PARTIAL_FRAMES = 16;
	private static final long MAX_PARTIAL_BYTES = 128L * 1024 * 1024;
	private static final Map<Long, PartialImage> partialImages = new ConcurrentHashMap<>();
	private static final Object partialLock = new Object();
	private static long partialBytes = 0;
	private static final class PartialImage {
		final int frameSeq, chunkCount, totalBytes;
		final byte[] data;
		final boolean[] received;
		final long createdMs = System.currentTimeMillis();
		int receivedCount = 0;
		PartialImage(int frameSeq, int chunkCount, int totalBytes) {
			this.frameSeq = frameSeq;
			this.chunkCount = chunkCount;
			this.totalBytes = totalBytes;
			this.data = new byte[totalBytes];
			this.received = new boolean[chunkCount];
		}
	}
	private static void clearPartialImages() {
		synchronized(partialLock) {
			partialImages.clear();
			partialBytes = 0;
		}
	}
	private static void clearPartialImage(long handle) {
		synchronized(partialLock) {
			PartialImage removed = partialImages.remove(handle);
			if(removed != null) partialBytes -= removed.totalBytes;
			if(partialBytes < 0) partialBytes = 0;
		}
	}
	
	// 远程窗口缓存: windowHandle -> WindowInfo
	private static final Map<Long, WindowInfo> remoteWindows = new ConcurrentHashMap<>();
	
	// ⑦ 窗口列表到达前暂存的音频包（列表广播与音频包到达顺序不保证）：
	// TTL 15s、每窗口 100 包封顶，超时/超量丢最旧。
	private record HeldAudio(SharedWindowAudioPayload payload, long arrivalMs) {}
	private static final Map<Long, java.util.ArrayDeque<HeldAudio>> pendingAudio = new ConcurrentHashMap<>();
	private static final long PENDING_AUDIO_TTL_MS = 15_000;
	private static final int PENDING_AUDIO_MAX_PACKETS = 100;
	// P2-14：全局待放窗口数上限。旧实现只有"每窗口 100 包"的局部上限——
	// 恶意/异常服务端可用海量 windowHandle × 每 handle ≤100 包把 pendingAudio
	// 无界撑大（且 TTL 清扫只在列表更新时跑，列表不来就永久驻留）。
	private static final int PENDING_AUDIO_MAX_WINDOWS = 16;
	// P2-14：TTL 清扫节流间隔（挂在音频包到达路径上自跑，不再依赖列表更新到达）
	private static final long PENDING_SWEEP_INTERVAL_MS = 5_000;
	private static volatile long lastPendingAudioLogMs = 0;
	private static volatile long lastPendingSweepMs = 0;
	
	/** ⑥ /wl status：viewer 侧已知共享窗口句柄集合（只读视图） */
	public static java.util.Collection<Long> getKnownWindowHandles() {
		return remoteWindows.keySet();
	}
	
		/** ⑦ 音频范围衰减用：窗口在世界中的 pivot（未知返回 null，播放侧保持上次增益） */
	public static Vec3 getWindowPivot(long windowHandle) {
		WindowInfo info = remoteWindows.get(windowHandle);
		return info != null ? info.pivot() : null;
	}
	
	private static void holdAudio(SharedWindowAudioPayload payload) {
		holdAudioAt(payload, System.currentTimeMillis());
	}

	/** 可注入时间的 holdAudio（测试接缝；生产路径走 holdAudio 用真实时钟） */
	static void holdAudioAt(SharedWindowAudioPayload payload, long now) {
		// P2-14：TTL 清扫挂到包到达路径（节流 5s）——列表一直不更新也能回收，
		// 不再依赖 handleWindowListUpdate 触发 flushPendingAudio。
		if(now - lastPendingSweepMs >= PENDING_SWEEP_INTERVAL_MS) {
			sweepPendingAudioAt(now);
		}

		java.util.ArrayDeque<HeldAudio> q = pendingAudio.get(payload.windowHandle());
		if(q == null) {
			if(pendingAudio.size() >= PENDING_AUDIO_MAX_WINDOWS) {
				sweepPendingAudioAt(now); // 先强制清一轮过期项
				if(pendingAudio.size() >= PENDING_AUDIO_MAX_WINDOWS) {
					// 仍超限：新未知窗口丢包（宁缺一段音频，不无界泄漏）
					if(now - lastPendingAudioLogMs > 10_000) {
						lastPendingAudioLogMs = now;
						LOGGER.warn("[audio] pending-audio window cap {} reached, dropping packets for unknown window 0x{}",
							PENDING_AUDIO_MAX_WINDOWS, Long.toHexString(payload.windowHandle()));
					}
					return;
				}
			}
			q = pendingAudio.computeIfAbsent(payload.windowHandle(), h -> new java.util.ArrayDeque<>());
		}
		int size;
		synchronized(q) {
			q.addLast(new HeldAudio(payload, now));
			while(q.size() > PENDING_AUDIO_MAX_PACKETS) q.removeFirst();
			size = q.size();
		}
		// 首次暂存提示一次（10s 节流），便于定位"无声"是否为时序问题
		if(now - lastPendingAudioLogMs > 10_000) {
			lastPendingAudioLogMs = now;
			LOGGER.info("[audio] holding packets for not-yet-listed window 0x{} ({} pending) — list update not arrived yet",
				Long.toHexString(payload.windowHandle()), size);
		}
	}

	/**
	 * P2-14：清理"未出现在列表且队头已过期"的暂存队列。
	 * ⑧ v1.4.8：列表内窗口不再跳过——顺手补放。旧实现 flush 只挂在列表广播事件上，
	 * 竞态窗口（音频包在"列表未含"状态下被 netty 线程暂存，列表随后更新但再无广播）
	 * 的暂存包会一直压到 15s TTL 整批丢弃——观众中途进服首段音频消失的直接机制。
	 * 测试接缝：now 注入。返回被移除的窗口数。
	 */
	static int sweepPendingAudioAt(long now) {
		lastPendingSweepMs = now;
		int removed = 0;
		for(Long handle : new ArrayList<>(pendingAudio.keySet())) {
			if(remoteWindows.containsKey(handle)) {
				flushPendingAudioFor(handle, now);
				continue;
			}
			java.util.ArrayDeque<HeldAudio> q = pendingAudio.get(handle);
			if(q == null) continue;
			synchronized(q) {
				while(!q.isEmpty() && now - q.peekFirst().arrivalMs() > PENDING_AUDIO_TTL_MS) {
					q.removeFirst();
				}
				// 仅当 map 里仍是同一个队列才移除（与并发 holdAudio 的 addLast 竞争安全）
				if(q.isEmpty() && pendingAudio.remove(handle, q)) {
					removed++;
				}
			}
		}
		return removed;
	}

	/** 测试接缝：当前处于暂存状态的窗口数 */
	static int pendingAudioWindowCount() {
		return pendingAudio.size();
	}

	/** 测试接缝：某窗口当前暂存包数 */
	static int pendingAudioPacketCount(long windowHandle) {
		java.util.ArrayDeque<HeldAudio> q = pendingAudio.get(windowHandle);
		if(q == null) return -1;
		synchronized(q) {
			return q.size();
		}
	}

	/** 测试接缝：复位暂存状态（单例静态 map 跨用例隔离用） */
	static void resetPendingAudioForTest() {
		pendingAudio.clear();
		lastPendingSweepMs = 0;
		lastPendingAudioLogMs = 0;
	}
	
	/** 列表更新后补放暂存音频；过期整批丢弃 */
	private static void flushPendingAudio() {
		long now = System.currentTimeMillis();
		for(Long handle : new ArrayList<>(pendingAudio.keySet())) {
			if(!remoteWindows.containsKey(handle)) {
				java.util.ArrayDeque<HeldAudio> q = pendingAudio.get(handle);
				if(q != null) {
					synchronized(q) {
						while(!q.isEmpty() && now - q.peekFirst().arrivalMs() > PENDING_AUDIO_TTL_MS) q.removeFirst();
						if(q.isEmpty()) pendingAudio.remove(handle);
					}
				}
				continue;
			}
			flushPendingAudioFor(handle, now);
		}
	}
	
	/**
	 * ⑧ 单窗口补放（列表广播与周期 sweep 两条路径共用）：过期整批丢，
	 * 未过期的按序 enqueue。播放管理器缺席（单测/服务器侧）时不动队列。
	 */
	private static void flushPendingAudioFor(long handle, long now) {
		WaylandCraft wlc = WaylandCraft.instance;
		if(wlc == null || wlc.audioPlaybackManager == null) return;
		java.util.ArrayDeque<HeldAudio> q = pendingAudio.remove(handle);
		if(q == null) return;
		int flushed = 0;
		synchronized(q) {
			HeldAudio held;
			while((held = q.pollFirst()) != null) {
				if(now - held.arrivalMs() > PENDING_AUDIO_TTL_MS) continue;
				SharedWindowAudioPayload p = held.payload();
				wlc.audioPlaybackManager.enqueue(p.windowHandle(), p.sampleRate(), p.channels(), p.pcmData(), p.captureTimestampMs());
				flushed++;
			}
		}
		if(flushed > 0) {
			LOGGER.info("[audio] flushed {} held packets for window 0x{}", flushed, Long.toHexString(handle));
		}
	}
	
	/**
	 * 注册客户端网络处理器
	 */
	public static void register() {
		// 处理窗口列表更新
		ClientPlayNetworking.registerGlobalReceiver(SharedWindowListPayload.TYPE, (payload, ctx) -> {
			ctx.client().execute(() -> {
				handleWindowListUpdate(payload);
			});
		});
		
		// 处理窗口状态更新
		ClientPlayNetworking.registerGlobalReceiver(SharedWindowUpdatePayload.TYPE, (payload, ctx) -> {
			ctx.client().execute(() -> {
				handleWindowStateUpdate(payload);
			});
		});
		
		// 处理窗口图像更新
		ClientPlayNetworking.registerGlobalReceiver(SharedWindowImagePayload.TYPE, (payload, ctx) -> {
			ctx.client().execute(() -> {
				handleWindowImageUpdate(payload);
			});
		});

		// v1.6.21：无损大帧分片接收与重组
		ClientPlayNetworking.registerGlobalReceiver(SharedWindowImageChunkPayload.TYPE, (payload, ctx) -> {
			ctx.client().execute(() -> {
				handleWindowImageChunk(payload);
			});
		});
		
		// 处理共享窗口音频（OpenAL 流式播放；netty 线程收到 → enqueue 内部转主线程）
		ClientPlayNetworking.registerGlobalReceiver(SharedWindowAudioPayload.TYPE, (payload, ctx) -> {
			WaylandCraft wlc = WaylandCraft.instance;
			if(wlc != null && wlc.audioPlaybackManager != null) {
				// ⑦ 此前"窗口列表未到就丢音频包"是多人收不到声音的根因之一
				// （音频包往往先于列表广播到达）。现在暂存，列表更新时补放。
				if(remoteWindows.containsKey(payload.windowHandle())) {
					wlc.audioPlaybackManager.enqueue(
						payload.windowHandle(), payload.sampleRate(), payload.channels(),
						payload.pcmData(), payload.captureTimestampMs());
				}
				else {
					holdAudio(payload);
				}
			}
		});
		
		// 处理权限更新
		ClientPlayNetworking.registerGlobalReceiver(SharedWindowPermissionPayload.TYPE, (payload, ctx) -> {
			ctx.client().execute(() -> {
				handlePermissionUpdate(payload);
			});
		});

		// ACL-2：owner 收到新观众邀请请求——聊天行 + 可点击命令（最小可靠形态，
		// 不新增 GUI；点击即发出 /wl share invite accept/deny …）。
		ClientPlayNetworking.registerGlobalReceiver(ShareInviteRequestPayload.TYPE, (payload, ctx) -> {
			ctx.client().execute(() -> handleInviteRequest(payload));
		});
		
		// 处理权限命令响应
		ClientPlayNetworking.registerGlobalReceiver(PermissionResponsePayload.TYPE, (payload, ctx) -> {
			ctx.client().execute(() -> {
				var mc = net.minecraft.client.Minecraft.getInstance();
				if (mc.player != null) {
					mc.player.sendSystemMessage(net.minecraft.network.chat.Component.literal(payload.message()));
				}
			});
		});

		// 处理交互事件（窗口所有者侧）：服务器把玩家对共享窗口的操作转发给 owner，
		// owner 把事件注入到真实窗口。X11 窗口走 XTest 注入（wayland 注入后续接入）。
		ClientPlayNetworking.registerGlobalReceiver(SharedWindowInteractionPayload.TYPE, (payload, ctx) -> {
			ctx.client().execute(() -> {
				handleInteraction(payload);
			});
		});
		
		// 处理客户端断开：清空渲染器的待解码队列、解码线程池与纹理（避免资源泄漏）。
		// v1.6.1（退出加固 a）：两段式 + [shutdown] stage 留痕——状态段（流/结果队列/
		// 解码池带超时 join）在网络线程立即做（幂等，杜绝 cleared 后仍有帧入队）；
		// GL 纹理与 OpenAL 统一投递渲染线程释放（旧实现纹理 release 直接在网络线程
		// 跑，与渲染线程在提交 draw 构成释放后使用——S3 死在 cleared 之后无栈，
		// 该窗口首要嫌疑）。任务若因进程退出未能执行：泄漏随进程消亡，可接受。
		ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> {
			WaylandCraft wlc = WaylandCraft.instance;
			if(wlc != null) {
				dev.evvie.waylandcraft.utils.ShutdownTrace.stage(20, "观众侧 DISCONNECT 进入（网络线程）");
				if(wlc.remoteWindowRenderer != null) {
					wlc.remoteWindowRenderer.clearState();
				}
				pendingAudio.clear(); // ⑦ 断线清空暂存音频
				clearPartialImages();
				remoteWindows.clear();
				dev.evvie.waylandcraft.utils.ShutdownTrace.stage(21, "暂存音频/远程窗口表已清，纹理+OpenAL 释放已投递渲染线程");
				client.execute(() -> {
					// OpenAL 与 DynamicTexture 必须在主线程释放
					if(wlc.remoteWindowRenderer != null) {
						wlc.remoteWindowRenderer.releaseTextures();
					}
					if(wlc.audioPlaybackManager != null) {
						wlc.audioPlaybackManager.closeAll();
					}
					// remoteWindows 已清 → 重建共享显示表为**空**（渲染线程做，与
					// sharedDisplays 的既有单线程契约一致）：不留"纹理已释放还能
					// hover/曲面归属"的幽灵显示。
					updateSharedDisplays();
					dev.evvie.waylandcraft.utils.ShutdownTrace.stage(22, "观众侧 OpenAL 播放流已全部释放、共享显示表已重建为空（主线程）");
				});
			}
		});
		
		LOGGER.info("Shared window client handlers registered");
	}
	
	/**
	 * 处理窗口列表更新
	 */
	private static void handleWindowListUpdate(SharedWindowListPayload payload) {
		List<SharedWindowListPayload.WindowInfo> windowList = payload.windows();

		// v1.6.2（审计 P2）：逐条 INFO 降 debug——列表广播已被 P1-7 改为 tick 合并，
		// 但窗口增删频繁时仍是高频行（server 侧同款已降，客户端漏网）。
		LOGGER.debug("Received window list update: {} windows", windowList.size());
		
		// 清理已注销/消失窗口的纹理与解码队列（避免残留纹理与队列泄漏）
		WaylandCraft instance = WaylandCraft.instance;
		if(instance != null && instance.remoteWindowRenderer != null) {
			for(Long handle : remoteWindows.keySet()) {
				boolean stillListed = false;
				for(SharedWindowListPayload.WindowInfo w : windowList) {
					if(w.windowHandle() == handle) {
						stillListed = true;
						break;
					}
				}
				if(!stillListed) {
					clearPartialImage(handle);
					instance.remoteWindowRenderer.destroyTexture(handle);
					instance.remoteWindowRenderer.removeWindow(handle); // ⑦ 丢 playout 流与缓冲
					pendingAudio.remove(handle);
					if(instance.audioPlaybackManager != null) {
						instance.audioPlaybackManager.close(handle);
					}
				}
			}
		}
		
		// 更新远程窗口缓存
		remoteWindows.clear();
		for(SharedWindowListPayload.WindowInfo info : windowList) {
			remoteWindows.put(info.windowHandle(), new WindowInfo(
				info.windowHandle(),
				info.ownerUUID(),
				info.windowTitle(),
				info.permission()
			));
		}
		
		// 更新WaylandCraft的共享窗口显示；重建后重新对齐当前共享控制绑定
		updateSharedDisplays();
		if(instance != null) {
			instance.onSharedDisplaysRebuilt();
		}
		
		// ⑦ 列表就绪后补放此前因"窗口未知"被暂存的音频包
		flushPendingAudio();
	}
	
	/**
	 * 处理窗口状态更新
	 */
	private static void handleWindowStateUpdate(SharedWindowUpdatePayload payload) {
		WindowInfo info = remoteWindows.get(payload.windowHandle());
		if(info == null) {
			LOGGER.warn("Received state update for unknown window 0x{}", 
				Long.toHexString(payload.windowHandle()));
			return;
		}
		
		// 更新窗口状态
		info.updateState(payload.x(), payload.y(), payload.width(), payload.height(), payload.visible());
		
		// 更新对应的SharedWindowDisplay
		updateSharedDisplay(info);
	}
	
	/**
	 * v1.6.21：大无损帧分片重组（客户端线程执行）。同一窗口只保留一个在途
	 * frameSeq；收齐后转换为正常 SharedWindowImagePayload 走原更新路径。
	 */
	private static void handleWindowImageChunk(SharedWindowImageChunkPayload p) {
		if(!remoteWindows.containsKey(p.windowHandle())) return;
		int len = p.chunkData() == null ? 0 : p.chunkData().length;
		if(p.width() < 1 || p.width() > 8192 || p.height() < 1 || p.height() > 8192
				|| !SharedWindowImageChunkPayload.isChunkShapeValid(p.chunkIndex(), p.chunkCount(), p.chunkOffset(),
				p.totalBytes(), len, len)) {
			return;
		}
		byte[] assembled = null;
		synchronized(partialLock) {
			PartialImage part = partialImages.get(p.windowHandle());
			if(part == null || part.frameSeq != p.frameSeq() || part.chunkCount != p.chunkCount()
					|| part.totalBytes != p.totalBytes()) {
				if(part != null) {
					partialImages.remove(p.windowHandle());
					partialBytes -= part.totalBytes;
				}
				if(partialImages.size() >= MAX_PARTIAL_FRAMES || partialBytes + p.totalBytes() > MAX_PARTIAL_BYTES) {
					// 淘汰最旧/全部超额条目，保证有界
					var it = partialImages.entrySet().iterator();
					while(it.hasNext() && (partialImages.size() >= MAX_PARTIAL_FRAMES
							|| partialBytes + p.totalBytes() > MAX_PARTIAL_BYTES)) {
						var e = it.next();
						partialBytes -= e.getValue().totalBytes;
						it.remove();
					}
				}
				if(partialImages.size() >= MAX_PARTIAL_FRAMES || partialBytes + p.totalBytes() > MAX_PARTIAL_BYTES) {
					return;
				}
				part = new PartialImage(p.frameSeq(), p.chunkCount(), p.totalBytes());
				partialImages.put(p.windowHandle(), part);
				partialBytes += part.totalBytes;
			}
			int idx = p.chunkIndex();
			if(idx < 0 || idx >= part.chunkCount) return;
			if(!part.received[idx]) {
				if(p.chunkOffset() + len > part.data.length) return;
				System.arraycopy(p.chunkData(), 0, part.data, p.chunkOffset(), len);
				part.received[idx] = true;
				part.receivedCount++;
			}
			if(part.receivedCount == part.chunkCount) {
				partialImages.remove(p.windowHandle(), part);
				partialBytes -= part.totalBytes;
				if(partialBytes < 0) partialBytes = 0;
				assembled = part.data;
			}
		}
		if(assembled != null) {
			handleWindowImageUpdate(p.toImagePayload(assembled));
		}
	}

	/**
	 * 处理窗口图像更新
	 */
	private static void handleWindowImageUpdate(SharedWindowImagePayload payload) {
		WindowInfo info = remoteWindows.get(payload.windowHandle());
		if(info == null) {
			LOGGER.warn("[CLIENT] received image for unknown window 0x{} (remoteWindows has {} entries)",
				Long.toHexString(payload.windowHandle()), remoteWindows.size());
			return;
		}
		
		// 节流：仅在低延迟模式（D=0）保留 50ms 入队节流匹配 20fps。
		// ⑦ 预缓冲模式下绝不丢包——每一帧都是缓冲深度的来源，由 playout 时钟
		// 决定何时解码/显示；updateTexture 只 append 环形队列，主线程成本 O(1)。
		if(RemoteWindowRenderer.playoutDelayMs() <= 0) {
			long now = System.currentTimeMillis();
			if(now - info.lastImageProcessTime < 50) {
				return;
			}
			info.lastImageProcessTime = now;
		}
		
		// 更新图像数据
		info.updateImage(payload.imageData(), payload.width(), payload.height());
		
		// 同步更新窗口尺寸（payload.width/height是原始framebuffer尺寸，用于世界空间渲染）
		info.updateState(info.x(), info.y(), payload.width(), payload.height(), info.visible());
		
		// 记录 framebuffer 内容偏移（xoff/yoff），用于接收端 bufOffset 对齐
		info.setBufferOffset(payload.x(), payload.y());
		
		// 更新窗口变换（pivot/normal/down）
		info.updateTransform(
			payload.pivotX(), payload.pivotY(), payload.pivotZ(),
			payload.normalX(), payload.normalY(), payload.normalZ(),
			payload.downX(), payload.downY(), payload.downZ()
		);
		
		// 同步视觉缩放与 geometry 尺寸（与本地 WindowDisplay 渲染一致）
		info.updateViewScale(payload.viewScale());
		info.updateGeometrySize(payload.geometryWidth(), payload.geometryHeight());
		
		// 同步发送端 pixelsPerBlock（接收端用它渲染，保证世界尺寸与发送端一致）
		info.setSenderPixelsPerBlock(payload.senderPixelsPerBlock());
		
		// 更新RemoteWindowRenderer
		WaylandCraft instance = WaylandCraft.instance;
		if(instance != null && instance.remoteWindowRenderer != null) {
			instance.remoteWindowRenderer.updateTexture(
				payload.windowHandle(),
				payload.x(), payload.y(),
				payload.width(), payload.height(),
				payload.imageData(),
				payload.captureTimestampMs(), payload.frameSeq()
			);
		}
		
		// 更新SharedWindowDisplay位置
		updateSharedDisplay(info);
	}
	
	/**
	 * 处理权限更新。
	 * ACL-4：收到 NONE（revoke/到期/注销/owner 退出/同 handle 重建）时立即
	 * 销毁该窗口的显示与音频并对齐 removeWindow 清理路径——不能等下一次
	 * 列表合并广播才停（那一拍里旧画面还在渲染、音频还在放）。
	 */
	private static void handlePermissionUpdate(SharedWindowPermissionPayload payload) {
		WindowInfo info = remoteWindows.get(payload.windowHandle());
		if(info == null) {
			return;
		}

		// 更新权限
		info.setPermission(payload.permission());
		WaylandCraft instance = WaylandCraft.instance;
		if(instance != null) {
			for(SharedWindowDisplay display : instance.sharedDisplays) {
				if(display.getWindowHandle() == payload.windowHandle()) {
					display.setPermission(payload.permission());
				}
			}
			// 失去 INTERACT 立即退出该窗口的远程控制并释放按住输入
			instance.onSharedWindowPermissionChanged(payload.windowHandle(), payload.permission());
		}

		LOGGER.info("Permission updated for window 0x{}: {}",
			Long.toHexString(payload.windowHandle()), payload.permission());

		if(payload.permission() == WindowPermission.NONE) {
			dismantleWindow(payload.windowHandle());
		}
	}

	/**
	 * ACL-4：立即销毁某窗口的观众侧存在：纹理/解码队列/playout 流/暂存音频/
	 * 世界内显示。必须客户端线程调用（GL 资源约束，同 handleWindowListUpdate）。
	 */
	private static void dismantleWindow(long windowHandle) {
		remoteWindows.remove(windowHandle);
		clearPartialImage(windowHandle);
		WaylandCraft instance = WaylandCraft.instance;
		if(instance != null) {
			if(instance.remoteWindowRenderer != null) {
				instance.remoteWindowRenderer.destroyTexture(windowHandle);
				instance.remoteWindowRenderer.removeWindow(windowHandle);
			}
			if(instance.audioPlaybackManager != null) {
				instance.audioPlaybackManager.close(windowHandle);
			}
			if(instance.sharedKeyboardCapture != null && instance.sharedKeyboardCapture.getWindowHandle() == windowHandle) {
				instance.disableKeyboardCapture();
			}
			instance.onSharedWindowRemoved(windowHandle);
			instance.sharedDisplays.removeIf(d -> d.getWindowHandle() == windowHandle);
		}
		pendingAudio.remove(windowHandle);
		LOGGER.info("Window 0x{} dismantled locally (permission removed)", Long.toHexString(windowHandle));
	}

	// ===== ACL-2：邀请提示（owner 侧） =====

	/** owner 侧挂起邀请：requester 小写名 → 记录。TTL 10 分钟，容量封顶防服务端刷包。 */
	private record PendingInvite(long windowHandle, UUID requesterUUID, long receivedMs) {}
	private static final Map<String, PendingInvite> pendingInvites = new ConcurrentHashMap<>();
	private static final long PENDING_INVITE_TTL_MS = 600_000;
	private static final int PENDING_INVITE_MAX = 64;

	/**
	 * 处理服务端转来的邀请请求：聊天一行 + 三个可点击按钮
	 * （允许10m / 始终允许 / 拒绝）。点击即运行 /wl share invite 子命令。
	 * 旧服务端不会发到这里（payload 未注册），新服务端对旧 owner 客户端
	 * 会跳过发送（fail-closed，观众保持无权限）。
	 */
	private static void handleInviteRequest(ShareInviteRequestPayload payload) {
		long now = System.currentTimeMillis();
		pendingInvites.entrySet().removeIf(e -> now - e.getValue().receivedMs() > PENDING_INVITE_TTL_MS);
		if(pendingInvites.size() >= PENDING_INVITE_MAX) {
			LOGGER.warn("[invite] pending invite map full ({}), dropping prompt for {}",
				PENDING_INVITE_MAX, payload.requesterName());
			return;
		}
		pendingInvites.put(payload.requesterName().toLowerCase(),
			new PendingInvite(payload.windowHandle(), payload.requesterUUID(), now));

		var mc = net.minecraft.client.Minecraft.getInstance();
		if(mc.player == null) return;
		String h = "0x" + Long.toHexString(payload.windowHandle());
		String p = payload.requesterName();

		var line = net.minecraft.network.chat.Component.literal(
			"[WaylandCraft] " + p + " 请求查看你的窗口 " + h);
		var accept = net.minecraft.network.chat.Component.literal(" [允许10m]").withStyle(s ->
			s.withClickEvent(new net.minecraft.network.chat.ClickEvent.RunCommand("/wl share invite accept " + h + " " + p + " 10m")));
		var always = net.minecraft.network.chat.Component.literal(" [始终允许]").withStyle(s ->
			s.withClickEvent(new net.minecraft.network.chat.ClickEvent.RunCommand("/wl share invite accept " + h + " " + p)));
		var deny = net.minecraft.network.chat.Component.literal(" [拒绝]").withStyle(s ->
			s.withClickEvent(new net.minecraft.network.chat.ClickEvent.RunCommand("/wl share invite deny " + h + " " + p)));
		mc.player.sendSystemMessage(line.append(accept).append(always).append(deny));
	}

	/**
	 * 解析邀请应答目标：从挂起邀请表取 (handle, requesterUUID)；
	 * 找不到（过期/重启）返回 null，命令层回错误提示。
	 */
	static ShareInviteResponsePayload buildInviteResponse(long windowHandle, String requesterName,
			byte decision, byte permissionLevel, long durationSeconds, long nowMs) {
		PendingInvite inv = pendingInvites.get(requesterName.toLowerCase());
		if(inv == null || inv.windowHandle() != windowHandle) return null;
		if(nowMs - inv.receivedMs() > PENDING_INVITE_TTL_MS) return null;
		return new ShareInviteResponsePayload(windowHandle, inv.requesterUUID(), decision, permissionLevel, durationSeconds);
	}

	/** 发送邀请应答并移除挂起记录（一次性，防重复点击刷授权）。 */
	public static boolean sendInviteResponse(long windowHandle, String requesterName,
			byte decision, long durationSeconds) {
		ShareInviteResponsePayload payload = buildInviteResponse(windowHandle, requesterName,
			decision, (byte) WindowPermission.VIEW.getLevel(), durationSeconds, System.currentTimeMillis());
		if(payload == null) return false;
		// B1：改走统一收口（原内联 null 守卫无日志，丢弃现在留痕）
		if(!sendIfConnected(payload, "share invite response")) return false;
		pendingInvites.remove(requesterName.toLowerCase());
		return true;
	}

	/** 测试接缝：注入一条挂起邀请 */
	static void putPendingInviteForTest(String name, long windowHandle, UUID requester, long receivedMs) {
		pendingInvites.put(name.toLowerCase(), new PendingInvite(windowHandle, requester, receivedMs));
	}

	/** 测试接缝：清空挂起邀请 */
	static void resetPendingInvitesForTest() {
		pendingInvites.clear();
	}
	
	/**
	 * 更新共享窗口显示
	 */
	private static void updateSharedDisplays() {
		WaylandCraft instance = WaylandCraft.instance;
		if(instance == null) return;
		
		// 清理旧的显示
		instance.sharedDisplays.clear();
		
		// 创建新的显示
		for(WindowInfo info : remoteWindows.values()) {
			if(info.permission().hasPermission(WindowPermission.VIEW)) {
				SharedWindowDisplay display = new SharedWindowDisplay(
					info.windowHandle(),
					info.title(),
					info.ownerName(),
					instance.remoteWindowRenderer
				);
				display.setPermission(info.permission());
				instance.sharedDisplays.add(display);
			}
		}
		
		LOGGER.info("Updated shared displays: {} windows", instance.sharedDisplays.size());
	}
	
	/**
	 * 更新单个共享窗口显示
	 */
	private static void updateSharedDisplay(WindowInfo info) {
		WaylandCraft instance = WaylandCraft.instance;
		if(instance == null) return;
		
		// 查找对应的显示
		for(SharedWindowDisplay display : instance.sharedDisplays) {
			if(display.getWindowHandle() == info.windowHandle()) {
				display.updatePosition(info.x(), info.y());
				display.updateSize(info.width(), info.height());
				display.setBufferOffset(info.bufferXOff(), info.bufferYOff());
				display.setVisible(info.visible());
				// 传递窗口变换
				display.setTransform(info.pivot(), info.normal(), info.down());
				// 传递视觉缩放与 geometry 尺寸（与本地 WindowDisplay 一致）
				display.setViewScale(info.viewScale());
				display.setGeometrySize(info.geometryWidth(), info.geometryHeight());
				// 传递发送端 PPB（保证世界尺寸一致）
				display.setSenderPixelsPerBlock(info.senderPixelsPerBlock());
				display.setPermission(info.permission());
				break;
			}
		}
	}
	
	// ===== B1 (v1.5.3, issue8)：客户端→服务端发送统一收口 =====
	//
	// 断线竞态窗：DISCONNECT 事件在网络线程触发后，shareStates/音频 started 等
	// 状态由 executor/主线程异步清理——窗口期内任何裸 ClientPlayNetworking.send
	// 都会对空连接抛 IllegalStateException（P1-2 备注），上抛路径包括渲染线程
	// tick（update→audioCaptureManager.tick / finishEncodedFrame execute 回调）
	// 与命令/布局线程（register/unregister/perm）。全部发送口经 sendIfConnected
	// 收口：null 守卫 + 丢弃留痕（静默丢弃必须落日志是历次红线），判定条件抽成
	// 纯函数 canSendToServer 供单测。

	/** B1 纯函数（可单测）：安全发送 payload 的唯一判据——当前是否处于 play 会话。 */
	public static boolean canSendToServer(boolean hasPlayConnection) {
		return hasPlayConnection;
	}

	// 收口可能从渲染线程/网络线程/executor/命令线程并发进入——计数用原子类，
	// WARN 标志用 volatile（极端竞态至多双行 WARN，无正确性依赖）。
	private static final java.util.concurrent.atomic.AtomicLong noConnectionDrops = new java.util.concurrent.atomic.AtomicLong();
	private static volatile boolean noConnectionWarned = false;

	/**
	 * B1 统一发送口：无 play 连接时安全丢弃并计数；首个丢弃打一行 WARN，
	 * 同 episode 后续静默计数（帧级路径不能每帧刷日志），发送成功后复位——
	 * 每轮断线竞态至多一行 WARN。
	 * @param what 日志用途的载荷简述（定位发送口）
	 * @return true = 已发出
	 */
	public static boolean sendIfConnected(CustomPacketPayload payload, String what) {
		if(!canSendToServer(Minecraft.getInstance().getConnection() != null)) {
			long total = noConnectionDrops.incrementAndGet();
			if(!noConnectionWarned) {
				noConnectionWarned = true;
				LOGGER.warn("No play connection (disconnect race) — dropped {} send (drop total {}); same-episode further drops counted silently", what, total);
			}
			return false;
		}
		noConnectionWarned = false;
		ClientPlayNetworking.send(payload);
		return true;
	}

	/** ⑥ /wl status：断线竞态窗内被守卫拦下的发送总数 */
	public static long getNoConnectionDrops() {
		return noConnectionDrops.get();
	}

	/**
	 * 请求注册共享窗口
	 * @param targetPlayer 定向共享目标玩家名（null/空 = 公开共享给所有人）
	 */
	public static void requestWindowRegister(long windowHandle, String windowTitle, String targetPlayer) {
		SharedWindowRegisterPayload payload = new SharedWindowRegisterPayload(windowHandle, windowTitle, targetPlayer == null ? "" : targetPlayer);
		if(!sendIfConnected(payload, "shared-window register")) return;

		LOGGER.info("Requested window registration: 0x{} - {} (targeted={})",
			Long.toHexString(windowHandle), windowTitle, targetPlayer != null && !targetPlayer.isBlank());
	}

	/**
	 * 请求注册共享窗口（公开共享给所有人）
	 */
	public static void requestWindowRegister(long windowHandle, String windowTitle) {
		requestWindowRegister(windowHandle, windowTitle, null);
	}
	
	/**
	 * 请求注销共享窗口
	 */
	public static void requestWindowUnregister(long windowHandle) {
		SharedWindowUnregisterPayload payload = new SharedWindowUnregisterPayload(windowHandle);
		if(!sendIfConnected(payload, "shared-window unregister")) return;
		LOGGER.info("Requested window unregistration: 0x{}", Long.toHexString(windowHandle));
	}
	
	/**
	 * 发送窗口所有者授权管理命令（grant / revoke / list / acl）
	 */
	public static void sendWindowPermCommand(long windowHandle, byte action, String targetName) {
		sendWindowPermCommand(windowHandle, action, targetName, WindowPermission.VIEW, 0);
	}

	/** ACL-1：带等级与时长的授权命令（durationSeconds=0 → 永久） */
	public static void sendWindowPermCommand(long windowHandle, byte action, String targetName,
			WindowPermission level, long durationSeconds) {
		SharedWindowPermCommandPayload payload = new SharedWindowPermCommandPayload(
			windowHandle, action, targetName, (byte) level.getLevel(), durationSeconds);
		if(!sendIfConnected(payload, "window perm command")) return;
		LOGGER.info("Sent window perm command: action={} target={} level={} durS={} window=0x{}",
			action, targetName, level, durationSeconds, Long.toHexString(windowHandle));
	}

	/**
	 * 发送交互事件。
	 * P1-2：必须在 play 连接存在时发送——断线清理/重连间隙调用时
	 * ClientPlayNetworking.send 会抛 IllegalStateException（未注册通道的包在
	 * Fabric 0.11x 后对 null connection 直接抛错），这里以 no-op 方式安全丢弃。
	 * B1：守卫收口进 sendIfConnected（丢弃带计数与首个 WARN，不再纯静默）。
	 */
	public static void sendInteraction(long windowHandle, SharedWindowInteractionPayload.InteractionType type,
			double x, double y, int button, int key) {
		if(!REMOTE_CONTROL_ENABLED) return; // v1.6.21 远程控制未接线
		UUID senderUUID = Minecraft.getInstance().player != null ? Minecraft.getInstance().player.getUUID() : null;
		SharedWindowInteractionPayload payload = new SharedWindowInteractionPayload(
			windowHandle, type, x, y, button, key, senderUUID
		);
		sendIfConnected(payload, "window interaction");
	}

	/**
	 * P1-8 纯函数（可单测）：把不可信的窗口内坐标钳进 [0, max]。
	 * NaN/±Infinity → 0；max ≤ 0（尺寸未知的竞态）→ 0，绝不放行窗口外坐标。
	 */
	static double clampToWindow(double v, int max) {
		if(Double.isNaN(v) || Double.isInfinite(v)) return 0;
		if(max <= 0) return 0;
		return Math.min(Math.max(v, 0), max);
	}

	/**
	 * ⑨ viewer 像素 → owner 注入坐标的换算已收敛到共享纯函数
	 * {@link dev.evvie.waylandcraft.WindowAimMap#fromImage}（缺陷 3，v1.5.5）。
	 * 旧 surfaceCoord 的 "+geomOff" 是帧混用：SharedWindowDisplay 的 payload 是
	 * **帧 B**（相对图像左上角；其渲染 bufOffset=−xoff，图像原点即 root surface
	 * 左上角），本身不含 geometry 偏移——再补一次 geomOff 等于把 CSD inset 算了
	 * 两遍（用户实测 Chrome ≈ 26px 级偏差的来源）。真值表见 WindowAimMapTest
	 * 与 InteractionWaylandInjectTest（scale 1/1.5/2、CSD、subpos 参数化）。
	 */

	/**
	 * 窗口所有者侧：把远程玩家对共享窗口的操作注入到真实窗口。
	 * ⑨ v1.4.9 起双源支持：
	 * - X11 窗口：XTest 注入（既有路径，key 由本地 glfwKeyToKeysym 转换——
	 *   wire 上 key 字段已改为 GLFW keycode，两端同批交付）；
	 * - Wayland 窗口：自研 compositor 协议级注入（bridge.sendMotionRefocus/
	 *   sendButton/sendScroll/pressKey——本地路径 v1.4.5/1.4.6 已修稳的同一链路，
	 *   键盘先 focusSurface 幂等聚焦，REPEAT 走 bridge.repeatKey）。
	 *
	 * 坐标约定：payload.x/y 是窗口内像素坐标（0..geometryW/H 口径，viewer 端已按
	 * framebuffer 偏移修正），来源是远端玩家不可信，注入前必须钳位（P1-8）。
	 */
	private static void handleInteraction(SharedWindowInteractionPayload payload) {
		if(!REMOTE_CONTROL_ENABLED) return; // v1.6.21 远程控制未接线
		WaylandCraft wlc = WaylandCraft.instance;
		if(wlc == null || wlc.windowShareManager == null) {
			return;
		}

		WindowShareManager.ShareState state = wlc.windowShareManager.getShareState(payload.windowHandle());
		if(state == null) {
			if(remoteLockedPointerHandles.remove(payload.windowHandle()) && wlc.keyboardCaptureMode == WaylandCraft.KeyboardCaptureMode.NONE) {
				wlc.bridge.unlockPointer();
			}
			return; // 不是正在共享的窗口（可能已停止）
		}

		if(state.source == WindowShareManager.ShareState.Source.X11) {
			handleX11Interaction(wlc, state, payload);
		}
		else {
			handleWaylandInteraction(wlc, state, payload);
		}
	}
	
	/** X11 源：XTest 注入（既有路径，逻辑与 v1.4.x 一致；key 现为 GLFW keycode 本地转 keysym） */
	private static void handleX11Interaction(WaylandCraft wlc, WindowShareManager.ShareState state,
			SharedWindowInteractionPayload payload) {
		String display = state.x11Display;
		long xid = state.x11Xid;
		// P1-8（坐标钳位）：payload.x/y 是"窗口内像素坐标"，但来源是远端玩家，不可信。
		// 越界/NaN/负值经 x11RootX+x 直接变成屏幕根坐标——恶意 payload 可以把全局 X
		// 指针拽到窗口外（其他应用、终端、桌面）再点击。钳进共享窗口矩形内。
		int winW = state.x11Width;
		int winH = state.x11Height;
		double cx = clampToWindow(payload.x(), winW);
		double cy = clampToWindow(payload.y(), winH);
		int rootX = state.x11RootX + (int) Math.round(cx);
		int rootY = state.x11RootY + (int) Math.round(cy);

		switch(payload.interactionType()) {
			case MOUSE_MOVE -> {
				dev.evvie.waylandcraft.utils.X11Interaction.injectPointerMotion(display, rootX, rootY);
			}
			case MOUSE_CLICK -> {
				dev.evvie.waylandcraft.utils.X11Interaction.injectPointerMotion(display, rootX, rootY);
				if(isValidX11Button(payload.button())) {
					dev.evvie.waylandcraft.utils.X11Interaction.injectButton(display, payload.button(), true);
				}
			}
			case MOUSE_RELEASE -> {
				dev.evvie.waylandcraft.utils.X11Interaction.injectPointerMotion(display, rootX, rootY);
				if(isValidX11Button(payload.button())) {
					dev.evvie.waylandcraft.utils.X11Interaction.injectButton(display, payload.button(), false);
				}
			}
			case KEY_PRESS, KEY_REPEAT -> {
				// P1-8（按键越权）：XTest 键事件落在"当前输入焦点窗口"。注入前把焦点
				// 移到被共享窗口并回读验证；v1.6.20 起注入后恢复房主原焦点（不再长期
				// 抢占房主键盘，也不 raise 窗口）。
				// ⑨ KEY_REPEAT：X11 autorepeat = 重复 down（与 v1.4.x REPEAT 透传语义一致）。
				int keysym = WaylandCraft.glfwKeyToKeysym(payload.key());
				dev.evvie.waylandcraft.utils.X11Interaction.injectKeyToWindow(display, xid, keysym, true);
			}
			case KEY_RELEASE -> {
				int keysym = WaylandCraft.glfwKeyToKeysym(payload.key());
				dev.evvie.waylandcraft.utils.X11Interaction.injectKeyToWindow(display, xid, keysym, false);
			}
			case SCROLL -> {
				// 编码：低16位 = scrollX*100（符号位保留），高16位 = scrollY*100
				int data = payload.button();
				double scrollX = (short) (data & 0xFFFF) / 100.0;
				double scrollY = (short) ((data >> 16) & 0xFFFF) / 100.0;
				dev.evvie.waylandcraft.utils.X11Interaction.injectPointerMotion(display, rootX, rootY);
				dev.evvie.waylandcraft.utils.X11Interaction.injectScroll(display, scrollX, scrollY);
			}
			default -> {}
		}
	}
	
	/**
	 * ⑨ v1.4.9 Wayland 源：协议级注入（owner 本地操作同一 bridge 链路）。
	 *
	 * 关键点：
	 * - 坐标：payload（帧 B：图像像素，相对图像左上角）→ surface 注入坐标
	 *   （WindowAimMap.fromImage 共享纯函数，fbOff/subpos/scale owner 端实时取值；
	 *   v1.5.5 缺陷 3 收敛，见该函数 javadoc）；
	 * - 键盘：key 字段 = GLFW keycode → glfwGetKeyScancode → internalKeyUpdate
	 *   （compositor xkb_state 同步，修饰键/ Caps 由远端修饰键透传维护）+ press/release/repeat；
	 * - focusSurface 幂等（Rust "already focused" 短路），每次注入前调用——远端
	 *   注入与 owner 本地 hover 焦点可能不一致，前置聚焦防按键落错窗口（等价 X11
	 *   分支的 raiseAndFocusWindow 越权防线）。
	 */
	private static void handleWaylandInteraction(WaylandCraft wlc, WindowShareManager.ShareState state,
			SharedWindowInteractionPayload payload) {
		var bridge = wlc.bridge;
		if(bridge == null) return; // owner native 不可用：无法注入
		var toplevel = bridge.getToplevel(payload.windowHandle());
		if(toplevel == null || !toplevel.isMapped()) return; // 窗口已关/未映射：注入目标不存在
		var surface = toplevel.getSurfaceTree();
		if(surface == null) return;

		double fbOffX = toplevel.framebuffer != null ? toplevel.framebuffer.getXOff() : 0;
		double fbOffY = toplevel.framebuffer != null ? toplevel.framebuffer.getYOff() : 0;
		double rootSubX = surface.xSubpos;
		double rootSubY = surface.ySubpos;
		// 缺陷 3（v1.5.5）：payload 是帧 B（图像像素，0..atlas 尺寸）——钳位基准
		// 用 framebuffer 尺寸（viewer intersect 的同款口径），geometry 仅作 fb
		// 未就绪时的兜底；换算走与本地共用的 WindowAimMap.fromImage（不再叠加
		// geometry 偏移），整数 buffer_scale 应用除以 inputScale。
		int imgW = toplevel.framebuffer != null ? toplevel.framebuffer.getWidth() : toplevel.geometry.width();
		int imgH = toplevel.framebuffer != null ? toplevel.framebuffer.getHeight() : toplevel.geometry.height();
		double scale = surface.inputScale();
		double sx = WindowAimMap.fromImage(clampToWindow(payload.x(), imgW), fbOffX, rootSubX, scale);
		double sy = WindowAimMap.fromImage(clampToWindow(payload.y(), imgH), fbOffY, rootSubY, scale);
		if(dev.evvie.waylandcraft.utils.WcLogging.verbose()) {
			LOGGER.info(String.format(
					"[wlcraft][aimmap] owner-inject: q=(%.1f,%.1f) fbOff=(%.0f,%.0f) sub=(%.0f,%.0f) k=%.3f → px=(%.1f,%.1f)",
					payload.x(), payload.y(), fbOffX, fbOffY, rootSubX, rootSubY, scale, sx, sy));
		}

		switch(payload.interactionType()) {
			case CONTROL_START -> {
				// 远程控制会话开始：临时聚焦 + 建立指针焦点。只有 J 隐藏锁定模式
				// （button=1）才激活应用请求的 pointer lock；G 自由鼠标模式保持
				// 绝对鼠标（与本地 G/J 分流一致）。
				bridge.focusSurfaceTransient(toplevel);
				bridge.sendMotionRefocus(surface, sx, sy);
				boolean wantLock = payload.button() == 1;
				boolean locked = wantLock && bridge.maybeLockPointer(surface);
				if(locked) {
					remoteLockedPointerHandles.add(payload.windowHandle());
				} else {
					remoteLockedPointerHandles.remove(payload.windowHandle());
				}
				LOGGER.info("[remote] control start window 0x{} wantLock={} locked={}",
					Long.toHexString(payload.windowHandle()), wantLock, locked);
			}
			case CONTROL_END -> {
				boolean wasLocked = remoteLockedPointerHandles.remove(payload.windowHandle());
				if(wasLocked && wlc.keyboardCaptureMode == WaylandCraft.KeyboardCaptureMode.NONE) {
					bridge.unlockPointer();
				}
				LOGGER.info("[remote] control end window 0x{} wasLocked={}",
					Long.toHexString(payload.windowHandle()), wasLocked);
			}
			case RELATIVE_MOVE -> {
				if(remoteLockedPointerHandles.contains(payload.windowHandle())) {
					double dx = clampRelativeDelta(payload.x());
					double dy = clampRelativeDelta(payload.y());
					if(dx != 0.0 || dy != 0.0) {
						// 每次相对位移前 refocus 防 owner 本地操作/焦点刷新让 pointer focus 漂移
						bridge.sendMotionRefocus(surface, 0, 0);
						bridge.sendRelativeMotion(dx, dy);
					}
				}
			}
			case MOUSE_MOVE -> {
				if(!remoteLockedPointerHandles.contains(payload.windowHandle())) {
					bridge.sendMotionRefocus(surface, sx, sy);
				}
			}
			case MOUSE_CLICK -> {
				// wire 上 button = X11 按钮号（1 左 / 2 中 / 3 右…）；Wayland native
				// pointer_button 要 evdev 码（BTN_LEFT=0x110…），必须先转换。
				int evdev = x11ButtonToEvdev(payload.button());
				if(evdev > 0) {
					bridge.sendMotionRefocus(surface, sx, sy);
					bridge.sendButton(evdev, 1);
				}
			}
			case MOUSE_RELEASE -> {
				// 释放同样先 refocus：隐式 grab/焦点漂移后裸 release 可能丢在别的 surface。
				int evdev = x11ButtonToEvdev(payload.button());
				if(evdev > 0) {
					bridge.sendMotionRefocus(surface, sx, sy);
					bridge.sendButton(evdev, 0);
				}
			}
			case KEY_PRESS -> {
				// 临时聚焦（不改 Java focusOrder）＋ remote-input 专用注入：
				// 不依赖房主本地键盘捕获激活、不经房主输入法、不抢房主焦点。
				bridge.focusSurfaceTransient(toplevel);
				bridge.pressRemoteKey(glfwKeyToScancode(payload.key()));
			}
			case KEY_REPEAT -> {
				bridge.focusSurfaceTransient(toplevel);
				bridge.repeatRemoteKey(glfwKeyToScancode(payload.key()));
			}
			case KEY_RELEASE -> {
				bridge.focusSurfaceTransient(toplevel);
				bridge.releaseRemoteKey(glfwKeyToScancode(payload.key()));
			}
			case SCROLL -> {
				// 编码：低16位 = scrollX*100，高16位 = scrollY*100；
				// 轴序/符号与本地路径一致（sendScroll(0,-y) / sendScroll(1,-x)）
				int data = payload.button();
				double scrollX = (short) (data & 0xFFFF) / 100.0;
				double scrollY = (short) ((data >> 16) & 0xFFFF) / 100.0;
				bridge.sendMotionRefocus(surface, sx, sy);
				bridge.sendScroll(0, -scrollY);
				bridge.sendScroll(1, -scrollX);
			}
			default -> {}
		}
	}
	
	/** 纯函数（可单测）：远程相对位移钳制（非有限/过大值归 0/截断，防垃圾输入）。 */
	static double clampRelativeDelta(double value) {
		if(!Double.isFinite(value)) return 0.0;
		return Math.max(-10_000.0, Math.min(10_000.0, value));
	}

	/**
	 * 纯函数（可单测）：wire 上记录的 X11 鼠标按钮号 → Wayland evdev 按键码。
	 * X11 按钮约定 1=左 2=中 3=右 8=侧键 9=前进；evdev BTN_LEFT=0x110,
	 * BTN_RIGHT=0x111, BTN_MIDDLE=0x112, BTN_SIDE=0x113, BTN_EXTRA=0x114。
	 * 非法/未知按钮返回 -1（owner 侧丢弃，不注入垃圾按键码）。
	 */
	static int x11ButtonToEvdev(int x11Button) {
		return switch(x11Button) {
			case 1 -> 0x110; // left
			case 2 -> 0x112; // middle
			case 3 -> 0x111; // right
			case 8 -> 0x113; // back/side
			case 9 -> 0x114; // forward/extra
			default -> -1;
		};
	}

	/** 纯函数（可单测）：X11 按钮号合法性（XTest 可接受范围 1..31）。 */
	static boolean isValidX11Button(int x11Button) {
		return x11Button >= 1 && x11Button <= 31;
	}

	/**
	 * ⑨ 纯函数（可单测）：GLFW keycode → scancode（bridge 键盘链路参数）。
	 * GLFW 约定无效键返回 -1，但实测部分平台/headless 返回 0——scancode 0 本身
	 * 也不是合法物理码，一并视为"未解析"兜底原值（旧版桥接曾直接吃 keycode，
	 * 兜底保持该行为的容错性）。
	 */
	static int glfwKeyToScancode(int key) {
		int scancode = org.lwjgl.glfw.GLFW.glfwGetKeyScancode(key);
		return scancode > 0 ? scancode : key;
	}
	
	/**
	 * 获取远程窗口信息
	 */
	public static WindowInfo getRemoteWindow(long windowHandle) {
		return remoteWindows.get(windowHandle);
	}
	
	/**
	 * 获取所有远程窗口
	 */
	public static List<WindowInfo> getAllRemoteWindows() {
		return new ArrayList<>(remoteWindows.values());
	}
	
	/**
	 * 窗口信息内部类
	 */
	public static class WindowInfo {
		private final long windowHandle;
		private final UUID ownerUUID;
		private final String title;
		private WindowPermission permission;
		
		private int x, y;
		private int width, height;
		private boolean visible = true;
		
		// framebuffer 内容偏移（图像 payload 的 x/y 承载），用于接收端 bufOffset 对齐
		private int bufferXOff;
		private int bufferYOff;
		
		// 发送端 WindowDisplay 的视觉缩放倍数与 geometry 尺寸（本地渲染一致）
		private double viewScale = 1.0;
		private int geometryWidth;
		private int geometryHeight;
		
		// 发送端自己的 pixelsPerBlock（0=未收到）
		private int senderPixelsPerBlock = 0;
		
		private byte[] imageData;
		private int imageWidth, imageHeight;
		
		private long lastImageProcessTime = 0;   // 图像处理节流时间戳
		
		private Vec3 pivot = new Vec3(0, 0, 0);
		private Vec3 normal = new Vec3(0, 0, 1);
		private Vec3 down = new Vec3(0, -1, 0);
		
		public WindowInfo(long windowHandle, UUID ownerUUID, String title, WindowPermission permission) {
			this.windowHandle = windowHandle;
			this.ownerUUID = ownerUUID;
			this.title = title;
			this.permission = permission;
		}
		
		public long windowHandle() { return windowHandle; }
		public UUID ownerUUID() { return ownerUUID; }
		public String title() { return title; }
		public String ownerName() {
			var player = net.minecraft.client.Minecraft.getInstance().level;
			if(player != null) {
				var p = player.getPlayerByUUID(ownerUUID);
				if(p != null) return p.getName().getString();
			}
			return ownerUUID.toString().substring(0, 8);
		}
		public WindowPermission permission() { return permission; }
		public int x() { return x; }
		public int y() { return y; }
		public int width() { return width; }
		public int height() { return height; }
		public boolean visible() { return visible; }
		public byte[] imageData() { return imageData; }
		public int imageWidth() { return imageWidth; }
		public int imageHeight() { return imageHeight; }
		
		public Vec3 pivot() { return pivot; }
		public Vec3 normal() { return normal; }
		public Vec3 down() { return down; }
		public int bufferXOff() { return bufferXOff; }
		public int bufferYOff() { return bufferYOff; }
		public double viewScale() { return viewScale; }
		public int geometryWidth() { return geometryWidth; }
		public int geometryHeight() { return geometryHeight; }
		public int senderPixelsPerBlock() { return senderPixelsPerBlock; }
		
		public void setPermission(WindowPermission permission) {
			this.permission = permission;
		}
		
		public void setBufferOffset(int xoff, int yoff) {
			this.bufferXOff = xoff;
			this.bufferYOff = yoff;
		}
		
		public void updateViewScale(double viewScale) {
			this.viewScale = viewScale;
		}
		
		public void setSenderPixelsPerBlock(int ppb) {
			this.senderPixelsPerBlock = ppb;
		}
		
		public void updateGeometrySize(int width, int height) {
			this.geometryWidth = width;
			this.geometryHeight = height;
		}
		
		public void updateState(int x, int y, int width, int height, boolean visible) {
			this.x = x;
			this.y = y;
			this.width = width;
			this.height = height;
			this.visible = visible;
		}
		
		public void updateImage(byte[] imageData, int width, int height) {
			this.imageData = imageData;
			this.imageWidth = width;
			this.imageHeight = height;
		}
		
		public void updateTransform(double pivotX, double pivotY, double pivotZ,
				double normalX, double normalY, double normalZ,
				double downX, double downY, double downZ) {
			this.pivot = new Vec3(pivotX, pivotY, pivotZ);
			this.normal = new Vec3(normalX, normalY, normalZ);
			this.down = new Vec3(downX, downY, downZ);
		}
	}
}
