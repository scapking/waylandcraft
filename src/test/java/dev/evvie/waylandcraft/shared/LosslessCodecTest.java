package dev.evvie.waylandcraft.shared;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import java.util.Random;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * v1.6.21 无损画质护栏：RGBA（含 alpha）逐字节往返一致，PBO bottom-up flipY
 * 正确翻转为 top-down，压缩数据损坏/超限安全拒绝。
 */
class LosslessCodecTest {

	@Test
	@DisplayName("随机 RGBA（含 alpha）无损往返逐字节一致")
	void randomRoundTripExact() {
		int w = 67, h = 43;
		byte[] src = new byte[w * h * 4];
		new Random(123456L).nextBytes(src);
		byte[] enc = LosslessCodec.encode(ByteBuffer.wrap(src), w, h, false);
		assertNotNull(enc);
		assertTrue(LosslessCodec.isLossless(enc));
		LosslessCodec.Decoded dec = LosslessCodec.decode(enc);
		assertNotNull(dec);
		assertEquals(w, dec.width());
		assertEquals(h, dec.height());
		assertArrayEquals(src, dec.rgba(), "必须逐字节 1:1 还原");
	}

	@Test
	@DisplayName("flipY=true：PBO bottom-up 输入 → top-down 输出精确翻转")
	void flipYRoundTrip() {
		int w = 5, h = 4;
		byte[] bottomUp = new byte[w * h * 4];
		for(int y = 0; y < h; y++) {
			for(int x = 0; x < w; x++) {
				int p = (y * w + x) * 4;
				int v = y * 10 + x;
				bottomUp[p] = (byte)v;
				bottomUp[p + 1] = (byte)(255 - v);
				bottomUp[p + 2] = (byte)(v * 3);
				bottomUp[p + 3] = (byte)(200 + y);
			}
		}
		byte[] enc = LosslessCodec.encode(ByteBuffer.wrap(bottomUp), w, h, true);
		LosslessCodec.Decoded dec = LosslessCodec.decode(enc);
		assertNotNull(dec);
		byte[] expected = new byte[bottomUp.length];
		int rowLen = w * 4;
		for(int y = 0; y < h; y++) {
			System.arraycopy(bottomUp, (h - 1 - y) * rowLen, expected, y * rowLen, rowLen);
		}
		assertArrayEquals(expected, dec.rgba(), "行序必须翻转且像素值精确");
	}

	@Test
	@DisplayName("纯色/渐变高压缩且无损；非法/截断/超限安全返回 null")
	void solidCompressionAndRejects() {
		int w = 256, h = 128;
		byte[] solid = new byte[w * h * 4];
		for(int i = 0; i < solid.length; i += 4) {
			solid[i] = 0x12; solid[i + 1] = 0x34; solid[i + 2] = 0x56; solid[i + 3] = (byte)0x80;
		}
		byte[] enc = LosslessCodec.encode(ByteBuffer.wrap(solid), w, h, false);
		assertNotNull(enc);
		assertTrue(enc.length < solid.length / 8, "纯色应高度压缩: " + enc.length + " vs " + solid.length);
		assertArrayEquals(solid, LosslessCodec.decode(enc).rgba());

		assertNull(LosslessCodec.decode(new byte[]{1, 2, 3}));
		assertNull(LosslessCodec.decode(new byte[]{'W', 'C', 'L', 'X', 0, 0, 0, 1, 0, 0, 0, 1}));
		byte[] truncated = new byte[enc.length / 2];
		System.arraycopy(enc, 0, truncated, 0, truncated.length);
		assertNull(LosslessCodec.decode(truncated), "截断 zlib 流必须拒绝");
		assertFalse(LosslessCodec.isLossless(new byte[0]));
		assertNull(LosslessCodec.encode(ByteBuffer.allocate(3), 1, 1, false), "容量不足拒绝");
	}
}
