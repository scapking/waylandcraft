package dev.evvie.waylandcraft.network;

import java.util.UUID;

import dev.evvie.waylandcraft.WaylandCraftCommon;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;

public record SharedWindowInteractionPayload(long windowHandle, InteractionType interactionType, double x, double y, int button, int key, UUID senderUUID) implements CustomPacketPayload {
	
	public enum InteractionType {
		MOUSE_MOVE(0),
		MOUSE_CLICK(1),
		MOUSE_RELEASE(2),
		KEY_PRESS(3),
		KEY_RELEASE(4),
		SCROLL(5),
		/**
		 * ⑨ v1.4.9 键盘自动重复透传（wayland owner 走 wl_keyboard repeat 语义；
		 * X11 owner 降级为重复 down——与 v1.4.x REPEAT 透传需求一致）。
		 * 旧 owner 收到未知 id 回落 MOUSE_MOVE（fromId）安全忽略。
		 */
		KEY_REPEAT(6),
		/** v1.6.20 远程控制会话边界（x/y=进入时的窗口图像坐标）：owner 激活/释放指针锁。 */
		CONTROL_START(7),
		/** 退出远程控制（只释放 owner 侧远程指针锁，不发送按键/鼠标）。 */
		CONTROL_END(8),
		/** J 隐藏限定模式附加相对位移（x=dx, y=dy；仅 owner 指针锁应用消费）。 */
		RELATIVE_MOVE(9);
		
		private final int id;
		
		InteractionType(int id) {
			this.id = id;
		}
		
		public int getId() {
			return id;
		}
		
		public static InteractionType fromId(int id) {
			for (InteractionType type : values()) {
				if (type.id == id) return type;
			}
			return MOUSE_MOVE;
		}
	}

	public static final Identifier ID = Identifier.fromNamespaceAndPath(WaylandCraftCommon.MOD_ID, "shared_window_interaction");
	
	public static final CustomPacketPayload.Type<SharedWindowInteractionPayload> TYPE = new CustomPacketPayload.Type<>(ID);
	
	public static final StreamCodec<RegistryFriendlyByteBuf, SharedWindowInteractionPayload> CODEC = StreamCodec.of(
		(buf, payload) -> {
			buf.writeLong(payload.windowHandle);
			buf.writeVarInt(payload.interactionType.getId());
			buf.writeDouble(payload.x);
			buf.writeDouble(payload.y);
			buf.writeVarInt(payload.button);
			buf.writeVarInt(payload.key);
			buf.writeBoolean(payload.senderUUID != null);
			if (payload.senderUUID != null) {
				buf.writeUUID(payload.senderUUID);
			}
		},
		buf -> new SharedWindowInteractionPayload(
			buf.readLong(),
			InteractionType.fromId(buf.readVarInt()),
			buf.readDouble(),
			buf.readDouble(),
			buf.readVarInt(),
			buf.readVarInt(),
			buf.readBoolean() ? buf.readUUID() : null
		)
	);
	
	/**
	 * 创建带发送者UUID的副本
	 */
	public SharedWindowInteractionPayload withSender(UUID senderUUID) {
		return new SharedWindowInteractionPayload(windowHandle, interactionType, x, y, button, key, senderUUID);
	}
	
	@Override
	public Type<? extends CustomPacketPayload> type() {
		return TYPE;
	}
	
}
