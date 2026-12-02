package dev.evvie.waylandcraft.shared;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * P1-7 修复证明（v1.6.2 审计收紧版）：
 * 1) 解码尺寸守卫（纯函数）：恶意 JPEG 头声称的超大尺寸在像素分配前被拒绝——
 *    单边 ≤8192（对齐中继 SharedWindowFrameRelay.MAX_FRAME_DIM，旧 16384 档与
 *    relay 不同步形同虚设）且总像素 ≤17.7M（≈2×4096×2160：挡 8192²=67M 面积炸弹，
 *    放行 5K 屏 5120×2880=14.7M 真实大窗，取舍论证见 RemoteWindowRenderer 字段注释）；
 * 2) 活跃 playout 流的全局 handle 上限：未知窗口超限后丢帧不建流；
 * 3) P2#14 decoded 字节预算选靶纯函数。
 */
class RemoteWindowRendererGuardTest {

	@Test
	@DisplayName("decodedDimensionsAllowed：常规窗口尺寸放行（含 5K 屏 14.7M px）")
	void normalSizesAllowed() {
		assertTrue(RemoteWindowRenderer.decodedDimensionsAllowed(1920, 1080));
		assertTrue(RemoteWindowRenderer.decodedDimensionsAllowed(3840, 2160));
		// 收紧后仍放行：5K 显示器是真实共享场景（14.7M < 17.7M 总像素档）
		assertTrue(RemoteWindowRenderer.decodedDimensionsAllowed(5120, 2880));
	}

	@Test
	@DisplayName("decodedDimensionsAllowed：40000×40000（1KB 炸弹）与超限单边拒绝")
	void decompressionBombsRejected() {
		assertFalse(RemoteWindowRenderer.decodedDimensionsAllowed(40000, 40000),
			"1KB JPEG 解出 40000x40000 → int[] 6.4GB，必须拒");
		// v1.6.2 收紧：单边上限 16384 → 8192（对齐 relay），16385 必须拒
		assertFalse(RemoteWindowRenderer.decodedDimensionsAllowed(16385, 1));
		assertFalse(RemoteWindowRenderer.decodedDimensionsAllowed(1, 999999));
	}

	@Test
	@DisplayName("decodedDimensionsAllowed：非法/退化尺寸拒绝")
	void degenerateSizesRejected() {
		assertFalse(RemoteWindowRenderer.decodedDimensionsAllowed(0, 100));
		assertFalse(RemoteWindowRenderer.decodedDimensionsAllowed(100, 0));
		assertFalse(RemoteWindowRenderer.decodedDimensionsAllowed(-1, -1));
	}

	@Test
	@DisplayName("边界值（收紧后）：8192 单边通过/8193 拒绝；8192×2160=17.69M 放行、8192×2161 超总像素拒绝；旧 16384² 炸弹拒绝")
	void capBoundary() {
		assertTrue(RemoteWindowRenderer.decodedDimensionsAllowed(8192, 1));
		assertTrue(RemoteWindowRenderer.decodedDimensionsAllowed(1, 8192));
		assertFalse(RemoteWindowRenderer.decodedDimensionsAllowed(8193, 1));
		assertFalse(RemoteWindowRenderer.decodedDimensionsAllowed(1, 8193));
		// 总像素档 ≈2×4096×2160：8192×2160=17,694,720 恰在限内
		assertTrue(RemoteWindowRenderer.decodedDimensionsAllowed(8192, 2160));
		assertFalse(RemoteWindowRenderer.decodedDimensionsAllowed(8192, 2161));
		// 旧档漏洞的回归锁：16384² 与 8192×8192（67M）现在都必须拒
		assertFalse(RemoteWindowRenderer.decodedDimensionsAllowed(16384, 16384));
		assertFalse(RemoteWindowRenderer.decodedDimensionsAllowed(8192, 8192));
	}

	@Test
	@DisplayName("P2#14 pickEvictionIndex：预算内不逐出；超限逐最早 captureTs；空槽跳过；全空 -1；同刻取先出现")
	void evictionIndexSelection() {
		long cap = RemoteWindowRenderer.DECODED_BYTES_CAP;
		// 预算内：-1
		assertEquals(-1, RemoteWindowRenderer.pickEvictionIndex(new long[]{500, 100, 300}, cap, cap));
		assertEquals(-1, RemoteWindowRenderer.pickEvictionIndex(new long[]{500, 100, 300}, cap - 1, cap));
		// 超限：最早（100）在下标 1
		assertEquals(1, RemoteWindowRenderer.pickEvictionIndex(new long[]{500, 100, 300}, cap + 1, cap));
		// 空槽（MIN_VALUE 标记）跳过
		assertEquals(2, RemoteWindowRenderer.pickEvictionIndex(
			new long[]{Long.MIN_VALUE, Long.MIN_VALUE, 42}, cap + 1, cap));
		// 全空 → -1（无账可扣）
		assertEquals(-1, RemoteWindowRenderer.pickEvictionIndex(
			new long[]{Long.MIN_VALUE, Long.MIN_VALUE}, cap + 1, cap));
		// 同刻取先出现者（确定性）
		assertEquals(0, RemoteWindowRenderer.pickEvictionIndex(new long[]{7, 7, 9}, cap + 1, cap));
	}

	@Test
	@DisplayName("活跃流上限：未知 handle 超过 64 后新窗口不建流（丢帧）")
	void activeStreamCap() {
		// 不触发纹理路径（无 GL/MC 运行时）：updateTexture 只做入队与调度判断，
		// D=4000ms 未到点 → 不解码不建纹理。流状态是实例字段，用例结束自然丢弃；
		// 故意不调 clear()——它会触碰 Minecraft.getInstance()。
		RemoteWindowRenderer r = new RemoteWindowRenderer();
		long now = System.currentTimeMillis();
		byte[] tiny = new byte[]{(byte) 0xFF, (byte) 0xD8, 1}; // 占位"压缩帧"，不真解码
		for (int i = 0; i < RemoteWindowRenderer.MAX_ACTIVE_STREAMS; i++) {
			r.updateTexture(0x1000 + i, 0, 0, 64, 64, tiny, now, 0);
		}
		assertTrue(r.getBufferedFrames(0x1000) >= 1, "首窗口应建流并缓冲");
		assertTrue(r.getBufferedFrames(0x1000 + RemoteWindowRenderer.MAX_ACTIVE_STREAMS - 1) >= 1);

		// 第 65 个未知 handle：不建流、丢帧
		long extra = 0x9000;
		r.updateTexture(extra, 0, 0, 64, 64, tiny, now, 0);
		assertEquals(0, r.getBufferedFrames(extra), "超限后新窗口句柄不得建流");

		// 已存在的流不受影响，还能继续收帧
		r.updateTexture(0x1000, 0, 0, 64, 64, tiny, now, 1);
		assertTrue(r.getBufferedFrames(0x1000) >= 2, "已有流在超限后仍可正常追加");
	}
}
