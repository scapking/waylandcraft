package dev.evvie.waylandcraft.render;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import dev.evvie.waylandcraft.render.WindowCloseButton.BoxPx;

/**
 * v1.6.7 任务4 纯函数测试：关闭按钮尺寸钳制、右上角矩形布局与命中判定。
 */
class WindowCloseButtonTest {

	@Test
	@DisplayName("sizeBlocks：高度×0.24 且钳制在 0.28–0.40；非法高度回落下限")
	void sizeClamped() {
		assertEquals(WindowCloseButton.MIN_SIZE_BLOCKS, WindowCloseButton.sizeBlocks(0.5), 1e-12);
		assertEquals(WindowCloseButton.MIN_SIZE_BLOCKS, WindowCloseButton.sizeBlocks(0.0), 1e-12);
		assertEquals(WindowCloseButton.MIN_SIZE_BLOCKS, WindowCloseButton.sizeBlocks(-3.0), 1e-12);
		assertEquals(WindowCloseButton.MIN_SIZE_BLOCKS, WindowCloseButton.sizeBlocks(Double.NaN), 1e-12);
		double mid = WindowCloseButton.sizeBlocks(1.5);
		assertEquals(1.5 * WindowCloseButton.SIZE_HEIGHT_RATIO, mid, 1e-12);
		assertTrue(mid >= 0.28 && mid <= 0.40);
		assertEquals(WindowCloseButton.MAX_SIZE_BLOCKS, WindowCloseButton.sizeBlocks(5.0), 1e-12);
		assertEquals(WindowCloseButton.MAX_SIZE_BLOCKS, WindowCloseButton.sizeBlocks(100.0), 1e-12);
		// 默认 1024x648 @500ppb：高度 1.296 格 → 0.311 格（在区间内）
		double def = WindowCloseButton.sizeBlocks(648.0 / 500.0);
		assertTrue(def > 0.28 && def < 0.40);
	}

	@Test
	@DisplayName("geometryRectPx：位于右上角内侧，宽高相等，上/右留边距，完全在窗口内")
	void rectTopRightInsideWindow() {
		double gw = 1024, gh = 648, pxPerBlock = 1.0 / 500.0;
		BoxPx box = WindowCloseButton.geometryRectPx(gw, gh, pxPerBlock);
		assertNotNull(box);
		assertEquals(box.width(), box.height(), 1e-9);
		double expectedSizePx = WindowCloseButton.sizeBlocks(gh * pxPerBlock) / pxPerBlock;
		assertEquals(expectedSizePx, box.width(), 1e-9);
		double marginPx = expectedSizePx * WindowCloseButton.MARGIN_RATIO;
		assertEquals(gw - marginPx, box.x1(), 1e-9, "右边距");
		assertEquals(marginPx, box.y0(), 1e-9, "上边距");
		assertEquals(box.x1() - box.width(), box.x0(), 1e-9);
		assertTrue(box.x0() > 0 && box.x0() < gw);
		assertTrue(box.x1() <= gw && box.y0() > 0 && box.y1() < gh);
		// 大显示器：尺寸封顶 0.40 格
		BoxPx big = WindowCloseButton.geometryRectPx(4000, 4000, 1.0 / 500.0);
		assertNotNull(big);
		assertEquals(WindowCloseButton.MAX_SIZE_BLOCKS / (1.0 / 500.0), big.width(), 1e-9);
		// 极小窗口：按钮不超过窗口半宽/半高
		BoxPx tiny = WindowCloseButton.geometryRectPx(10, 10, 1.0 / 500.0);
		assertNotNull(tiny);
		assertEquals(5.0, tiny.width(), 1e-9);
		assertTrue(tiny.x0() >= 0 && tiny.y1() <= 10);
	}

	@Test
	@DisplayName("geometryRectPx：尺寸/比例非法返回 null")
	void invalidGeometryReturnsNull() {
		assertNull(WindowCloseButton.geometryRectPx(0, 648, 0.002));
		assertNull(WindowCloseButton.geometryRectPx(1024, 0, 0.002));
		assertNull(WindowCloseButton.geometryRectPx(-10, 648, 0.002));
		assertNull(WindowCloseButton.geometryRectPx(1024, 648, 0));
		assertNull(WindowCloseButton.geometryRectPx(1024, 648, -0.002));
		assertNull(WindowCloseButton.geometryRectPx(1024, 648, Double.NaN));
		assertNull(WindowCloseButton.geometryRectPx(Double.POSITIVE_INFINITY, 648, 0.002));
	}

	@Test
	@DisplayName("hit：矩形内/边界/slop 内命中，矩形外+slop 外不命中")
	void hitTesting() {
		BoxPx box = new BoxPx(800, 40, 960, 200); // 160x160
		double slop = box.width() * WindowCloseButton.HIT_SLOP_FRACTION;
		assertTrue(WindowCloseButton.hit(box, 880, 120), "中心命中");
		assertTrue(WindowCloseButton.hit(box, 800, 40), "左上角命中");
		assertTrue(WindowCloseButton.hit(box, 960, 200), "右下角命中");
		assertTrue(WindowCloseButton.hit(box, 800 - slop * 0.5, 40 - slop * 0.5), "slop 内命中");
		assertTrue(WindowCloseButton.hit(box, 960 + slop, 200 + slop), "slop 边界命中");
		assertFalse(WindowCloseButton.hit(box, 800 - slop * 1.5, 120), "左外不命中");
		assertFalse(WindowCloseButton.hit(box, 960 + slop * 1.5, 120), "右外不命中");
		assertFalse(WindowCloseButton.hit(box, 880, 40 - slop * 1.5), "上外不命中");
		assertFalse(WindowCloseButton.hit(box, 880, 200 + slop * 1.5), "下外不命中");
		assertFalse(WindowCloseButton.hit(box, 500, 120), "窗口左侧远离不命中");
		assertFalse(WindowCloseButton.hit((BoxPx) null, 100, 100), "null 矩形不命中");
	}
}
