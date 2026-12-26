package dev.evvie.waylandcraft.network;

import dev.evvie.waylandcraft.WaylandCraftCommon;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.SkipPacketDecoderException;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;

/**
 * v1.6.21：一比一无损大帧分片。WCL1 无损压缩后若超过 MC 单包安全上限
 * （1.9MB），发送端按块拆分；服务端按窗口整帧缓存并整帧转发各分片；
 * 观众端按 frameSeq 重组为完整 imageData 后走正常无损解码/上传。
 * 分片大小有独立上限与总字节守卫，避免恶意包无界分配。
 */
public record SharedWindowImageChunkPayload(
		long windowHandle, int frameSeq, int chunkIndex, int chunkCount,
		int chunkOffset, int totalBytes, int width, int height, int x, int y,
		byte[] chunkData,
		double pivotX, double pivotY, double pivotZ,
		double normalX, double normalY, double normalZ,
		double downX, double downY, double downZ,
		double viewScale, int geometryWidth, int geometryHeight,
		int senderPixelsPerBlock, long captureTimestampMs) implements CustomPacketPayload {

	public static final Identifier ID = Identifier.fromNamespaceAndPath(WaylandCraftCommon.MOD_ID, "shared_window_image_chunk_v1");
	public static final CustomPacketPayload.Type<SharedWindowImageChunkPayload> TYPE = new CustomPacketPayload.Type<>(ID);

	/** 单片上限（低于 MC 自定义包安全上限 2MB，留出包头/其它字段余量）。 */
	public static final int MAX_CHUNK_BYTES = 1_500_000;
	public static final int MAX_CHUNKS = 128;
	public static final int MAX_TOTAL_BYTES = 64 * 1024 * 1024;

	static final StreamCodec<RegistryFriendlyByteBuf, SharedWindowImageChunkPayload> CODEC = StreamCodec.of(
		(buf, p) -> {
			buf.writeLong(p.windowHandle);
			buf.writeVarInt(p.frameSeq);
			buf.writeVarInt(p.chunkIndex);
			buf.writeVarInt(p.chunkCount);
			buf.writeVarInt(p.chunkOffset);
			buf.writeVarInt(p.totalBytes);
			buf.writeVarInt(p.width);
			buf.writeVarInt(p.height);
			buf.writeVarInt(p.x);
			buf.writeVarInt(p.y);
			buf.writeVarInt(p.chunkData.length);
			buf.writeBytes(p.chunkData);
			buf.writeDouble(p.pivotX);
			buf.writeDouble(p.pivotY);
			buf.writeDouble(p.pivotZ);
			buf.writeDouble(p.normalX);
			buf.writeDouble(p.normalY);
			buf.writeDouble(p.normalZ);
			buf.writeDouble(p.downX);
			buf.writeDouble(p.downY);
			buf.writeDouble(p.downZ);
			buf.writeDouble(p.viewScale);
			buf.writeVarInt(p.geometryWidth);
			buf.writeVarInt(p.geometryHeight);
			buf.writeVarInt(p.senderPixelsPerBlock);
			buf.writeLong(p.captureTimestampMs);
		},
		buf -> {
			long windowHandle = buf.readLong();
			int frameSeq = buf.readVarInt();
			int chunkIndex = buf.readVarInt();
			int chunkCount = buf.readVarInt();
			int chunkOffset = buf.readVarInt();
			int totalBytes = buf.readVarInt();
			int width = buf.readVarInt();
			int height = buf.readVarInt();
			int x = buf.readVarInt();
			int y = buf.readVarInt();
			int chunkLength = buf.readVarInt();
			if(!isChunkShapeValid(chunkIndex, chunkCount, chunkOffset, totalBytes, chunkLength, buf.readableBytes())) {
				throw new SkipPacketDecoderException("shared_window_image_chunk: invalid chunk metadata");
			}
			byte[] chunkData = new byte[chunkLength];
			buf.readBytes(chunkData);
			double pivotX = buf.readDouble();
			double pivotY = buf.readDouble();
			double pivotZ = buf.readDouble();
			double normalX = buf.readDouble();
			double normalY = buf.readDouble();
			double normalZ = buf.readDouble();
			double downX = buf.readDouble();
			double downY = buf.readDouble();
			double downZ = buf.readDouble();
			double viewScale = buf.readDouble();
			int geometryWidth = buf.readVarInt();
			int geometryHeight = buf.readVarInt();
			int senderPixelsPerBlock = buf.readVarInt();
			long captureTimestampMs = buf.readLong();
			return new SharedWindowImageChunkPayload(windowHandle, frameSeq, chunkIndex, chunkCount,
				chunkOffset, totalBytes, width, height, x, y, chunkData,
				pivotX, pivotY, pivotZ, normalX, normalY, normalZ, downX, downY, downZ,
				viewScale, geometryWidth, geometryHeight, senderPixelsPerBlock, captureTimestampMs);
		}
	);

	/** 纯函数：分片元数据合法性（解码/服务端入口/观众重组共用；防越界分配）。 */
	public static boolean isChunkShapeValid(int chunkIndex, int chunkCount, int chunkOffset,
			int totalBytes, int chunkLength, int readableBytes) {
		if(chunkCount < 1 || chunkCount > MAX_CHUNKS) return false;
		if(chunkIndex < 0 || chunkIndex >= chunkCount) return false;
		if(totalBytes < 1 || totalBytes > MAX_TOTAL_BYTES) return false;
		if(chunkLength < 1 || chunkLength > MAX_CHUNK_BYTES || chunkLength > readableBytes) return false;
		if(chunkOffset < 0 || chunkOffset > totalBytes - chunkLength) return false;
		return true;
	}

	/** 纯函数：由完整帧元数据重建 payload（观众端重组完成后）。 */
	public SharedWindowImagePayload toImagePayload(byte[] assembled) {
		return new SharedWindowImagePayload(windowHandle, 0, x, y, width, height, assembled,
			pivotX, pivotY, pivotZ, normalX, normalY, normalZ, downX, downY, downZ,
			viewScale, geometryWidth, geometryHeight, senderPixelsPerBlock, captureTimestampMs, frameSeq);
	}

	@Override
	public Type<? extends CustomPacketPayload> type() {
		return TYPE;
	}
}
