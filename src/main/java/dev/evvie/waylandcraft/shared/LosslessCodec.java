package dev.evvie.waylandcraft.shared;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

import org.jetbrains.annotations.Nullable;

/**
 * v1.6.21 一比一共享像素的无损编解码器（WCL1）。
 *
 * 目标：远程窗口像素与本地 framebuffer 逐像素一致（RGBA8，含 alpha），
 * 不走 JPEG 有损/色度抽样；同时避免旧 ImageIO/PNG 路径的 BufferedImage+int[]
 * 巨型中间对象。
 *
 * 格式：魔数 'WCL1' + 宽/高（大端 int）+ zlib 流。每行原始 RGBA 字节经
 * PNG Paeth 滤波（行首 1 字节滤波类型=4）后流式喂给 Deflater；解码用
 * Inflater 逐行还原，输出 top-down RGBA byte[]。编码端 flipY=true 可把
 * PBO 的 bottom-up 行序翻成 top-down（只读原始行，不复制整帧）。
 * 内存：编码仅 3 个行缓冲 + 压缩输出；解码仅输出 byte[] + 2 个行缓冲，
 * 不分配 BufferedImage/int[]。
 */
public final class LosslessCodec {

	public static final int MAGIC = 0x57434C31; // "WCL1"
	public static final int MAX_DIMENSION = 8192;
	public static final long MAX_PIXELS = 17_700_000L;
	private static final int FILTER_PAETH = 4;

	private LosslessCodec() {}

	public record Decoded(int width, int height, byte[] rgba) {}

	/** 是否为 WCL1 无损帧（用于与旧 JPEG/PNG 兼容解码分流）。 */
	public static boolean isLossless(@Nullable byte[] data) {
		return data != null && data.length >= 12
			&& (data[0] & 0xFF) == 'W' && (data[1] & 0xFF) == 'C'
			&& (data[2] & 0xFF) == 'L' && (data[3] & 0xFF) == '1';
	}

	/**
	 * 编码 RGBA 像素为 WCL1 无损字节。
	 * @param rgba 原始 RGBA 字节（每像素 [R,G,B,A, ...]）
	 * @param flipY true 表示输入为 bottom-up（PBO 行序），输出按 top-down 编码/解码
	 */
	@Nullable
	public static byte[] encode(@Nullable ByteBuffer rgba, int width, int height, boolean flipY) {
		if(rgba == null || !dimensionsAllowed(width, height)) return null;
		int rowLen = Math.multiplyExact(width, 4);
		int total = Math.multiplyExact(rowLen, height);
		if(rgba.capacity() < total) return null;
		ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(total / 4 + 1024, 4 * 1024 * 1024));
		writeInt(out, MAGIC);
		writeInt(out, width);
		writeInt(out, height);

		Deflater deflater = new Deflater(Deflater.DEFAULT_COMPRESSION);
		byte[] outBuf = new byte[64 * 1024];
		byte[] prev = new byte[rowLen];
		byte[] cur = new byte[rowLen];
		byte[] filtered = new byte[rowLen + 1];
		ByteBuffer dup = rgba.duplicate();
		dup.clear();
		try {
			for(int y = 0; y < height; y++) {
				int srcRow = flipY ? (height - 1 - y) : y;
				dup.position(srcRow * rowLen);
				dup.get(cur, 0, rowLen);
				filtered[0] = FILTER_PAETH;
				for(int i = 0; i < rowLen; i++) {
					int raw = cur[i] & 0xFF;
					int a = i >= 4 ? cur[i - 4] & 0xFF : 0;
					int b = prev[i] & 0xFF;
					int c = i >= 4 ? prev[i - 4] & 0xFF : 0;
					int pred = paeth(a, b, c);
					filtered[i + 1] = (byte)(raw - pred);
				}
				deflater.setInput(filtered, 0, rowLen + 1);
				while(!deflater.needsInput()) {
					int n = deflater.deflate(outBuf);
					if(n <= 0) break;
					out.write(outBuf, 0, n);
				}
				byte[] tmp = prev;
				prev = cur;
				cur = tmp;
			}
			deflater.finish();
			while(!deflater.finished()) {
				int n = deflater.deflate(outBuf);
				if(n <= 0) break;
				out.write(outBuf, 0, n);
			}
			return out.toByteArray();
		} catch(OutOfMemoryError | RuntimeException e) {
			return null;
		} finally {
			deflater.end();
		}
	}

	/** 解码 WCL1 为 top-down RGBA byte[]；非法/截断/超限返回 null。 */
	@Nullable
	public static Decoded decode(@Nullable byte[] data) {
		if(!isLossless(data) || data == null || data.length < 12) return null;
		int width = readInt(data, 4);
		int height = readInt(data, 8);
		if(!dimensionsAllowed(width, height)) return null;
		int rowLen = width * 4;
		int total = rowLen * height;
		byte[] out = new byte[total];
		byte[] prev = new byte[rowLen];
		byte[] cur = new byte[rowLen];
		byte[] filtered = new byte[rowLen + 1];
		Inflater inflater = new Inflater();
		inflater.setInput(data, 12, data.length - 12);
		int filled = 0;
		int outRow = 0;
		try {
			while(outRow < height) {
				if(filled < rowLen + 1) {
					int n = inflater.inflate(filtered, filled, rowLen + 1 - filled);
					filled += n;
					if(filled < rowLen + 1) {
						if(n == 0 || inflater.finished() || inflater.needsInput() || inflater.needsDictionary()) {
							return null;
						}
						continue;
					}
				}
				int filter = filtered[0] & 0xFF;
				switch(filter) {
					case 0 -> System.arraycopy(filtered, 1, cur, 0, rowLen);
					case 1 -> {
						for(int i = 0; i < rowLen; i++) {
							int a = i >= 4 ? cur[i - 4] & 0xFF : 0;
							cur[i] = (byte)((filtered[i + 1] & 0xFF) + a);
						}
					}
					case 2 -> {
						for(int i = 0; i < rowLen; i++) {
							cur[i] = (byte)((filtered[i + 1] & 0xFF) + (prev[i] & 0xFF));
						}
					}
					case 3 -> {
						for(int i = 0; i < rowLen; i++) {
							int a = i >= 4 ? cur[i - 4] & 0xFF : 0;
							int b = prev[i] & 0xFF;
							cur[i] = (byte)((filtered[i + 1] & 0xFF) + ((a + b) >>> 1));
						}
					}
					case 4 -> {
						for(int i = 0; i < rowLen; i++) {
							int a = i >= 4 ? cur[i - 4] & 0xFF : 0;
							int b = prev[i] & 0xFF;
							int c = i >= 4 ? prev[i - 4] & 0xFF : 0;
							cur[i] = (byte)((filtered[i + 1] & 0xFF) + paeth(a, b, c));
						}
					}
					default -> {
						return null;
					}
				}
				System.arraycopy(cur, 0, out, outRow * rowLen, rowLen);
				byte[] tmp = prev;
				prev = cur;
				cur = tmp;
				outRow++;
				filled = 0;
			}
			return new Decoded(width, height, out);
		} catch(java.util.zip.DataFormatException | RuntimeException | OutOfMemoryError e) {
			return null;
		} finally {
			inflater.end();
		}
	}

	static boolean dimensionsAllowed(int width, int height) {
		if(width <= 0 || height <= 0) return false;
		if(width > MAX_DIMENSION || height > MAX_DIMENSION) return false;
		return (long) width * (long) height <= MAX_PIXELS;
	}

	private static int paeth(int a, int b, int c) {
		int p = a + b - c;
		int pa = Math.abs(p - a);
		int pb = Math.abs(p - b);
		int pc = Math.abs(p - c);
		if(pa <= pb && pa <= pc) return a;
		if(pb <= pc) return b;
		return c;
	}

	private static void writeInt(ByteArrayOutputStream out, int v) {
		out.write((v >>> 24) & 0xFF);
		out.write((v >>> 16) & 0xFF);
		out.write((v >>> 8) & 0xFF);
		out.write(v & 0xFF);
	}

	private static int readInt(byte[] data, int off) {
		return ((data[off] & 0xFF) << 24)
			| ((data[off + 1] & 0xFF) << 16)
			| ((data[off + 2] & 0xFF) << 8)
			| (data[off + 3] & 0xFF);
	}
}
