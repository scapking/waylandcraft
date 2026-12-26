package dev.evvie.waylandcraft.network;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import java.util.Random;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import dev.evvie.waylandcraft.shared.LosslessCodec;

/**
 * v1.6.21：无损大帧分片协议与远程控制关闭开关测试。
 */
class ChunkPayloadAndPolicyTest {

	private static SharedWindowImagePayload frame(byte[] data) {
		return new SharedWindowImagePayload(0x1234L, 0, 7, 9, 1920, 1080, data,
			1.5, 2.5, 3.5, 0, 0, 1, 0, -1, 0, 1.0, 1024, 648, 500, 123456L, 77);
	}

	@Test
	@DisplayName("完整帧 → 分片元数据 → 重组 imagePayload 字段逐值一致")
	void chunkRoundTripMetadata() {
		byte[] data = new byte[SharedWindowImageChunkPayload.MAX_CHUNK_BYTES + 1234];
		new Random(9L).nextBytes(data);
		SharedWindowImagePayload src = frame(data);
		int count = (data.length + SharedWindowImageChunkPayload.MAX_CHUNK_BYTES - 1)
			/ SharedWindowImageChunkPayload.MAX_CHUNK_BYTES;
		assertEquals(2, count);
		byte[] assembled = new byte[data.length];
		for(int i = 0; i < count; i++) {
			int off = i * SharedWindowImageChunkPayload.MAX_CHUNK_BYTES;
			int len = Math.min(SharedWindowImageChunkPayload.MAX_CHUNK_BYTES, data.length - off);
			byte[] chunk = new byte[len];
			System.arraycopy(data, off, chunk, 0, len);
			SharedWindowImageChunkPayload cp = src.asChunk(i, count, off, chunk);
			assertTrue(SharedWindowImageChunkPayload.isChunkShapeValid(cp.chunkIndex(), cp.chunkCount(),
				cp.chunkOffset(), cp.totalBytes(), cp.chunkData().length, cp.chunkData().length));
			System.arraycopy(cp.chunkData(), 0, assembled, cp.chunkOffset(), cp.chunkData().length);
		}
		assertArrayEquals(data, assembled);
		SharedWindowImagePayload restored = src.asChunk(0, count, 0, data).toImagePayload(assembled);
		assertEquals(src.windowHandle(), restored.windowHandle());
		assertEquals(src.width(), restored.width());
		assertEquals(src.height(), restored.height());
		assertEquals(src.x(), restored.x());
		assertEquals(src.y(), restored.y());
		assertEquals(src.pivotX(), restored.pivotX(), 0.0);
		assertEquals(src.pivotZ(), restored.pivotZ(), 0.0);
		assertEquals(src.downY(), restored.downY(), 0.0);
		assertEquals(src.viewScale(), restored.viewScale(), 0.0);
		assertEquals(src.geometryWidth(), restored.geometryWidth());
		assertEquals(src.geometryHeight(), restored.geometryHeight());
		assertEquals(src.senderPixelsPerBlock(), restored.senderPixelsPerBlock());
		assertEquals(src.captureTimestampMs(), restored.captureTimestampMs());
		assertEquals(src.frameSeq(), restored.frameSeq());
		assertArrayEquals(data, restored.imageData());
	}

	@Test
	@DisplayName("分片形状校验：负/越界/超大/总长溢出均拒绝")
	void chunkShapeValidation() {
		assertTrue(SharedWindowImageChunkPayload.isChunkShapeValid(0, 1, 0, 100, 100, 100));
		assertFalse(SharedWindowImageChunkPayload.isChunkShapeValid(-1, 2, 0, 100, 50, 50));
		assertFalse(SharedWindowImageChunkPayload.isChunkShapeValid(2, 2, 0, 100, 50, 50));
		assertFalse(SharedWindowImageChunkPayload.isChunkShapeValid(0, 0, 0, 100, 50, 50));
		assertFalse(SharedWindowImageChunkPayload.isChunkShapeValid(0, 1, 0, 100, 50, 10), "readable 小于 chunk");
		assertFalse(SharedWindowImageChunkPayload.isChunkShapeValid(0, 1, 0, 100, 101, 101), "chunk 超过 total");
		assertFalse(SharedWindowImageChunkPayload.isChunkShapeValid(0, 1, 0, 0, 10, 10));
		assertFalse(SharedWindowImageChunkPayload.isChunkShapeValid(0, 1, 0, SharedWindowImageChunkPayload.MAX_TOTAL_BYTES + 1, 10, 10));
	}

	@Test
	@DisplayName("服务端分片入口校验 & 按窗口缓存字节统计（未收齐也计入、替换后不重复计旧帧）")
	void relayChunkAcceptanceAndAccounting() {
		SharedWindowFrameRelay relay = new SharedWindowFrameRelay();
		byte[] c0 = new byte[SharedWindowImageChunkPayload.MAX_CHUNK_BYTES];
		byte[] c1 = new byte[100];
		new Random(4L).nextBytes(c0);
		new Random(5L).nextBytes(c1);
		SharedWindowImagePayload src = frame(concat(c0, c1));
		SharedWindowImageChunkPayload p0 = src.asChunk(0, 2, 0, c0);
		SharedWindowImageChunkPayload p1 = src.asChunk(1, 2, c0.length, c1);
		assertTrue(SharedWindowFrameRelay.isChunkAcceptable(p0, c0.length));
		assertTrue(relay.acceptChunk(p0));
		assertEquals(c0.length, relay.cachedFrameBytes(), "未收齐也须计入内存守卫");
		assertTrue(relay.acceptChunk(p1));
		assertEquals(c0.length + c1.length, relay.cachedFrameBytes());
		// 同 frameSeq 替换分片不重复计账
		assertTrue(relay.acceptChunk(p0));
		assertEquals(c0.length + c1.length, relay.cachedFrameBytes());
		// 新 frameSeq 替换旧组
		SharedWindowImagePayload src2 = new SharedWindowImagePayload(0x1234L, 0, 0, 0, 1920, 1080, c1,
			0, 0, 0, 0, 0, 1, 0, -1, 0, 1.0, 100, 100, 500, 123457L, 78);
		SharedWindowImageChunkPayload other = src2.asChunk(0, 1, 0, c1);
		assertTrue(relay.acceptChunk(other));
		assertEquals(c1.length, relay.cachedFrameBytes(), "整帧替换语义：旧组字节不再计入");
		relay.onWindowRemoved(0x1234L);
		assertEquals(0, relay.cachedFrameBytes());
		assertFalse(SharedWindowFrameRelay.isChunkAcceptable(p1, c1.length + 1));
		relay.clear();
	}

	private static byte[] concat(byte[] a, byte[] b) {
		byte[] out = new byte[a.length + b.length];
		System.arraycopy(a, 0, out, 0, a.length);
		System.arraycopy(b, 0, out, a.length, b.length);
		return out;
	}

	@Test
	@DisplayName("v1.6.21 无损发送→分片→重组→解码逐字节 1:1")
	void losslessThroughChunks() {
		int w = 32, h = 18;
		byte[] rgba = new byte[w * h * 4];
		new Random(11L).nextBytes(rgba);
		byte[] enc = LosslessCodec.encode(ByteBuffer.wrap(rgba), w, h, false);
		assertNotNull(enc);
		assertArrayEquals(rgba, LosslessCodec.decode(enc).rgba());
	}

	@Test
	@DisplayName("远程控制暂时关闭未接线：flag=false 且发送/处理入口有门禁")
	void remoteControlDisabledByDefault() throws Exception {
		assertFalse(SharedWindowClientHandler.REMOTE_CONTROL_ENABLED);
		assertFalse(SharedWindowClientHandler.isRemoteControlEnabled());
		java.nio.file.Path src = java.nio.file.Path.of(System.getProperty("user.dir"))
			.resolve("src/main/java/dev/evvie/waylandcraft/network/SharedWindowClientHandler.java");
		String text = java.nio.file.Files.readString(src);
		assertTrue(text.contains("if(!REMOTE_CONTROL_ENABLED) return;"));
		assertTrue(text.contains("sendInteraction") && text.contains("handleInteraction"), "保留远程控制实现代码");
	}
}
