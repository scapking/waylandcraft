package dev.evvie.waylandcraft;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import dev.evvie.waylandcraft.render.WindowSurfaceGeometry;
import net.minecraft.world.phys.Vec3;

/**
 * v1.6.6 裁切纯函数测试：本地窗口 world 渲染按 xdg geometry 矩形裁掉 CSD 阴影边，
 * UV 子矩形换算必须与 framebuffer xoff/yoff/geometry 偏移完全一致；非法/越界
 * 返回 null 走旧整 buffer 路径。虚拟捕获窗 geometry==buffer（0 偏移）恒为
 * [0,0,1,1]（裁切 no-op）。
 */
class WindowDisplayCropTest {

	private static float[] uv(int geomX, int geomY, int geomW, int geomH,
			int xoff, int yoff, int bufW, int bufH) {
		return WindowDisplay.geometryCropUv(geomX, geomY, geomW, geomH, xoff, yoff, bufW, bufH);
	}

	@Test
	@DisplayName("真机场景：terminal geometry(26,23,1024,647) @ buffer 1076x699 → 子矩形 UV")
	void terminalGeometryCropUv() {
		float[] r = uv(26, 23, 1024, 647, 0, 0, 1076, 699);
		assertNotNull(r);
		assertEquals(26f / 1076f, r[0], 1e-7f);
		assertEquals(23f / 699f, r[1], 1e-7f);
		assertEquals(1050f / 1076f, r[2], 1e-7f);
		assertEquals(670f / 699f, r[3], 1e-7f);
		// 裁掉阴影后不再是整 buffer
		assertEquals(true, r[0] > 0 && r[1] > 0 && r[2] < 1 && r[3] < 1);
	}

	@Test
	@DisplayName("xoff/yoff 偏移参与换算：geometry origin 在 buffer 像素 = geom + off")
	void offsetsShiftCropRect() {
		float[] r = uv(10, 20, 100, 50, 5, 7, 200, 100);
		assertNotNull(r);
		assertEquals(15f / 200f, r[0], 1e-7f);
		assertEquals(27f / 100f, r[1], 1e-7f);
		assertEquals(115f / 200f, r[2], 1e-7f);
		assertEquals(77f / 100f, r[3], 1e-7f);
	}

	@Test
	@DisplayName("红界：geometry 负偏移/越出 buffer/尺寸≤0/buffer≤0 → null（回退整 buffer 旧路径）")
	void invalidCropFallsBack() {
		// 左边/上边越界
		assertNull(uv(-1, 0, 100, 100, 0, 0, 200, 200));
		assertNull(uv(0, -1, 100, 100, 0, 0, 200, 200));
		// 右/下越界（含恰好超出 1 像素）
		assertNull(uv(101, 0, 100, 100, 0, 0, 200, 200));
		assertNull(uv(0, 101, 100, 100, 0, 0, 200, 200));
		// 尺寸非法
		assertNull(uv(0, 0, 0, 100, 0, 0, 200, 200));
		assertNull(uv(0, 0, 100, 0, 0, 0, 200, 200));
		assertNull(uv(0, 0, -5, 100, 0, 0, 200, 200));
		// buffer 无效
		assertNull(uv(0, 0, 10, 10, 0, 0, 0, 200));
		assertNull(uv(0, 0, 10, 10, 0, 0, 200, -1));
		// 偏移负导致 origin 越界
		assertNull(uv(0, 0, 100, 100, -1, 0, 200, 200));
		assertNull(uv(0, 0, 100, 100, 0, -1, 200, 200));
	}

	@Test
	@DisplayName("边界恰好贴合 buffer（起点 0 / 终点 = buf）合法；虚拟窗 geometry==buffer 恒 0,0,1,1")
	void exactBoundsAndVirtualNoOp() {
		float[] full = uv(0, 0, 200, 100, 0, 0, 200, 100);
		assertNotNull(full);
		assertEquals(0f, full[0], 0f);
		assertEquals(0f, full[1], 0f);
		assertEquals(1f, full[2], 0f);
		assertEquals(1f, full[3], 0f);

		float[] edge = uv(50, 20, 150, 80, 0, 0, 200, 100);
		assertNotNull(edge);
		assertEquals(1f, edge[2], 0f);
		assertEquals(1f, edge[3], 0f);

		// 虚拟捕获窗（geometry=(0,0,w,h)、buffer=(w,h)、无 xoff/yoff）→ 裁切 no-op
		float[] virtual = uv(0, 0, 1366, 768, 0, 0, 1366, 768);
		assertNotNull(virtual);
		assertEquals(0f, virtual[0], 0f);
		assertEquals(0f, virtual[1], 0f);
		assertEquals(1f, virtual[2], 0f);
		assertEquals(1f, virtual[3], 0f);
	}

	@Test
	@DisplayName("曲面裁切数学：整窗弧参数子窗口 [u0,u1]×[v0,v1] 端点=arcPoint(u,v)，纹理 UV 重映射回整窗分数")
	void curvedCropSubStripMatchesArcParamWindow() {
		// 整窗弧（已后移锚的 center 由调用方传入；几何公式对给定 center 恒等）
		Vec3 center = new Vec3(1, 2, 3);
		Vec3 normal = new Vec3(0, 0, 1);
		Vec3 down = new Vec3(0, -1, 0);
		double width = 10.0, height = 4.0, angle = 45.0;
		WindowSurfaceGeometry.ArcFrame frame = new WindowSurfaceGeometry.ArcFrame(center, normal, down, width, height, angle);
		double u0 = 0.1, u1 = 0.9, v0 = 0.15, v1 = 0.85;
		double[] segs = new double[WindowSurfaceGeometry.MAX_SEGMENTS * WindowSurfaceGeometry.SEG_STRIDE];
		int n = WindowSurfaceGeometry.stripWindow(frame, u0, u1, v0, v1, 0.0, segs);
		assertTrue(n >= 4);

		// 首段 tl == arcPoint(u0,v0)、末段 br == arcPoint(u1,v1)：裁切渲染覆盖的
		// 世界几何 = 整窗弧上 geometry 对应的参数子窗口（命中/u,v 口径不变）
		Vec3 expectTl = frame.arcPoint(u0, v0, 0.0);
		Vec3 expectBr = frame.arcPoint(u1, v1, 0.0);
		int stride = WindowSurfaceGeometry.SEG_STRIDE;
		assertEquals(expectTl.x, segs[WindowSurfaceGeometry.SEG_OFF_TL], 1e-12);
		assertEquals(expectTl.y, segs[WindowSurfaceGeometry.SEG_OFF_TL + 1], 1e-12);
		assertEquals(expectTl.z, segs[WindowSurfaceGeometry.SEG_OFF_TL + 2], 1e-12);
		int last = (n - 1) * stride;
		assertEquals(expectBr.x, segs[last + WindowSurfaceGeometry.SEG_OFF_BR], 1e-12);
		assertEquals(expectBr.y, segs[last + WindowSurfaceGeometry.SEG_OFF_BR + 1], 1e-12);
		assertEquals(expectBr.z, segs[last + WindowSurfaceGeometry.SEG_OFF_BR + 2], 1e-12);

		// stripWindow 输出本片局部 u 0→1（连续）；渲染层按 full = u0 + local*(u1-u0)
		// 重映射回整纹理分数（首段 0→u0、末段 1→u1，区间完整覆盖 geometry）
		assertEquals(0.0, segs[WindowSurfaceGeometry.SEG_OFF_U0], 1e-12);
		assertEquals(1.0, segs[last + WindowSurfaceGeometry.SEG_OFF_U1], 1e-12);
		for(int i = 0; i + 1 < n; i++) {
			int a = i * stride;
			int b = a + stride;
			assertEquals(segs[a + WindowSurfaceGeometry.SEG_OFF_U1],
					segs[b + WindowSurfaceGeometry.SEG_OFF_U0], 1e-12, "相邻段 U 边界连续");
		}
		double du = u1 - u0;
		assertEquals(u0, u0 + segs[WindowSurfaceGeometry.SEG_OFF_U0] * du, 1e-12);
		assertEquals(u1, u0 + segs[last + WindowSurfaceGeometry.SEG_OFF_U1] * du, 1e-12);
	}
}
