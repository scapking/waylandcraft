package dev.evvie.waylandcraft.network;

import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import dev.evvie.waylandcraft.WaylandCraftCommon;
import dev.evvie.waylandcraft.shared.SharedWindowEntry;
import dev.evvie.waylandcraft.shared.SharedWindowManager;
import dev.evvie.waylandcraft.shared.WindowPermission;
import dev.evvie.waylandcraft.utils.ServerWarnThrottle;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.server.level.ServerPlayer;

/**
 * 交互转发器
 * 处理远程窗口交互的转发逻辑
 *
 * P1-6（server-polish）：调用点已移入 ctx.server().execute（服务端线程）。
 * 越权/幽灵窗口的 WARN 按玩家限频（5s 一条），防恶意客户端刷交互包洪泛日志。
 * P1-1：转发前 canSend 过滤（owner 旧客户端未注册接收器时不白写）。
 */
public class InteractionForwarder {

	private static final Logger LOGGER = LoggerFactory.getLogger("waylandcraft-interaction-forwarder");

	/** 越权 warn 的每玩家限频窗口 */
	static final long DENY_WARN_INTERVAL_MS = 5000;

	/**
	 * 转发交互事件给窗口所有者
	 */
	public static void forwardInteraction(SharedWindowInteractionPayload payload, ServerPlayer sender) {
		UUID senderUUID = sender.getUUID();
		SharedWindowManager manager = WaylandCraftCommon.instance.sharedWindowManager;

		SharedWindowEntry entry = manager.getWindow(payload.windowHandle());
		if(entry == null) {
			if (ServerWarnThrottle.allow("interact-ghost:" + senderUUID, DENY_WARN_INTERVAL_MS)) {
				LOGGER.warn("Player {} attempted to interact with non-existent window 0x{}",
					senderUUID, Long.toHexString(payload.windowHandle()));
			}
			return;
		}

		// ACL-3：交互权限走合成判定（黑名单/过期记录即刻失效；owner 恒可交互自己的窗口）。
		// 原 entry.hasPermission 快查在"记录未及 sweep"的窗口里会让过期授权多活最多 1s。
		if(!manager.effectivePermission(entry, senderUUID, System.currentTimeMillis()).hasPermission(WindowPermission.INTERACT)) {
			if (ServerWarnThrottle.allow("interact-denied:" + senderUUID, DENY_WARN_INTERVAL_MS)) {
				LOGGER.warn("Player {} denied interaction with window 0x{}",
					senderUUID, Long.toHexString(payload.windowHandle()));
				// 审计行与 WARN 同节流（否则恶意刷包把 P1-6 日志洪泛修复打回原形）；
				// 计数不受节流影响，保持可观测。
				dev.evvie.waylandcraft.shared.ShareAclAudit.logDeny("interact", payload.windowHandle(), senderUUID);
				// ⑨ v1.4.9 观众侧回执：拒绝不再只落在服务端日志——观众点共享窗口
				// 无反应时能直接看到原因（同 5s 节流，不做洪泛放大）。
				sender.sendSystemMessage(net.minecraft.network.chat.Component.literal(
					"§7[WLC] §fInteraction denied for window 0x" + Long.toHexString(payload.windowHandle())));
			}
			dev.evvie.waylandcraft.shared.ShareAclAudit.deniedInteract.incrementAndGet();
			// v1.6.20：权限被撤销/断线时仍放行 release/control-end 清理包，避免房主窗口卡键卡鼠标；
			// 其它交互（move/click/key-press/scroll 等）继续严格拒绝。
			if(!isReleaseCleanupType(payload.interactionType())) {
				return;
			}
		}

		// 获取窗口所有者
		UUID ownerUUID = entry.getOwnerUUID();
		ServerPlayer owner = sender.level().getServer().getPlayerList().getPlayer(ownerUUID);
		if(owner == null) {
			LOGGER.debug("Window owner {} is offline, ignoring interaction", ownerUUID);
			return;
		}

		// P1-1：owner 客户端没有注册该 payload 的接收器时跳过（避免无效写出/报错噪音）
		if (!ServerPlayNetworking.canSend(owner, SharedWindowInteractionPayload.TYPE)) {
			LOGGER.debug("Window owner {} cannot receive interactions, ignoring", ownerUUID);
			return;
		}

		// 转发交互给所有者，附带发送者UUID
		ServerPlayNetworking.send(owner, payload.withSender(senderUUID));

		LOGGER.debug("Forwarded interaction from player {} to window owner {} for window 0x{}",
			senderUUID, ownerUUID, Long.toHexString(payload.windowHandle()));
	}

	/**
	 * 纯函数（可单测）：拒绝路径也允许转发给 owner 的"释放清理"类型——
	 * 松键/松鼠标/结束控制会话不会产生新操作，只用于解除远端残留按下状态。
	 */
	static boolean isReleaseCleanupType(SharedWindowInteractionPayload.InteractionType type) {
		if(type == null) return false;
		return type == SharedWindowInteractionPayload.InteractionType.MOUSE_RELEASE
			|| type == SharedWindowInteractionPayload.InteractionType.KEY_RELEASE
			|| type == SharedWindowInteractionPayload.InteractionType.CONTROL_END;
	}

	/** P2-5：会话停止清本子系统的限频状态（全量 reset 由 clearSessionState 兜底） */
	public static void reset() {
		ServerWarnThrottle.removePrefix("interact-");
	}
	
	/**
	 * 处理鼠标移动
	 */
	public static void handleMouseMove(long windowHandle, double x, double y, ServerPlayer sender) {
		SharedWindowInteractionPayload payload = new SharedWindowInteractionPayload(
			windowHandle,
			SharedWindowInteractionPayload.InteractionType.MOUSE_MOVE,
			x, y, 0, 0, null
		);
		forwardInteraction(payload, sender);
	}
	
	/**
	 * 处理鼠标点击
	 */
	public static void handleMouseClick(long windowHandle, double x, double y, int button, ServerPlayer sender) {
		SharedWindowInteractionPayload payload = new SharedWindowInteractionPayload(
			windowHandle,
			SharedWindowInteractionPayload.InteractionType.MOUSE_CLICK,
			x, y, button, 0, null
		);
		forwardInteraction(payload, sender);
	}
	
	/**
	 * 处理鼠标释放
	 */
	public static void handleMouseRelease(long windowHandle, double x, double y, int button, ServerPlayer sender) {
		SharedWindowInteractionPayload payload = new SharedWindowInteractionPayload(
			windowHandle,
			SharedWindowInteractionPayload.InteractionType.MOUSE_RELEASE,
			x, y, button, 0, null
		);
		forwardInteraction(payload, sender);
	}
	
	/**
	 * 处理键盘按下
	 */
	public static void handleKeyPress(long windowHandle, int key, int modifiers, ServerPlayer sender) {
		SharedWindowInteractionPayload payload = new SharedWindowInteractionPayload(
			windowHandle,
			SharedWindowInteractionPayload.InteractionType.KEY_PRESS,
			0, 0, key, modifiers, null
		);
		forwardInteraction(payload, sender);
	}
	
	/**
	 * 处理键盘释放
	 */
	public static void handleKeyRelease(long windowHandle, int key, int modifiers, ServerPlayer sender) {
		SharedWindowInteractionPayload payload = new SharedWindowInteractionPayload(
			windowHandle,
			SharedWindowInteractionPayload.InteractionType.KEY_RELEASE,
			0, 0, key, modifiers, null
		);
		forwardInteraction(payload, sender);
	}
	
	/**
	 * 处理滚轮事件
	 */
	public static void handleScroll(long windowHandle, double x, double y, double scrollX, double scrollY, ServerPlayer sender) {
		// 将滚轮数据编码到button和key字段
		int scrollData = (int)(scrollX * 100) | ((int)(scrollY * 100) << 16);
		SharedWindowInteractionPayload payload = new SharedWindowInteractionPayload(
			windowHandle,
			SharedWindowInteractionPayload.InteractionType.SCROLL,
			x, y, scrollData, 0, null
		);
		forwardInteraction(payload, sender);
	}
	
	/**
	 * 检查玩家是否可以交互指定窗口
	 */
	public static boolean canInteract(UUID playerUUID, long windowHandle) {
		SharedWindowManager manager = WaylandCraftCommon.instance.sharedWindowManager;
		return manager.canInteract(playerUUID, windowHandle);
	}
	
	/**
	 * 获取窗口所有者
	 */
	public static UUID getWindowOwner(long windowHandle) {
		SharedWindowManager manager = WaylandCraftCommon.instance.sharedWindowManager;
		SharedWindowEntry entry = manager.getWindow(windowHandle);
		return entry != null ? entry.getOwnerUUID() : null;
	}
}
