package dev.evvie.waylandcraft.ime;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import dev.evvie.waylandcraft.ime.ImeCandidateLayout.Frame;
import dev.evvie.waylandcraft.ime.ImeCandidateLayout.Rect;

/**
 * 世界形态候选窗纯函数单测（sync14）：锚定映射（ti3 光标 rect / surface 局部
 * → 窗口平面局部像素）、命中回传（平面局部 → popup 表面像素）、显隐状态机。
 *
 * 全部为 {@link ImeCandidateLayout} 的静态纯函数，零 MC/GL 依赖——锚定与命中
 * 的坐标链在这里逐条锁死，渲染侧（ImeCandidateWorld）只做数据搬运。与既有
 * ImeCandidateLayoutTest（GUI 形态）平行，不改动任何既有断言。
 */
class ImeCandidateWorldTest {

	// ── positionWorldPopup：锚定映射 ──

	@Test
	void worldAnchorsBelowCursorRectWhenFits() {
		// 窗口 400x300 像素；光标矩形在 (50,120) 尺寸 2x18；候选窗 120x30。
		Rect r = ImeCandidateLayout.positionWorldPopup(
				new Rect(50, 120, 2, 18), 400, 300, 120, 30, 4);
		assertNotNull(r);
		assertEquals(50, r.x());               // 水平左对齐光标 x
		assertEquals(120 + 18 + 4, r.y());     // 光标下方 + 间距
		assertEquals(120, r.w());
		assertEquals(30, r.h());
	}

	@Test
	void worldFlipsAboveCursorRectWhenNoRoomBelow() {
		// 光标贴窗口底：下方放不下 → 翻到光标上方（ay - gap - popH）。
		Rect r = ImeCandidateLayout.positionWorldPopup(
				new Rect(100, 290, 2, 8), 400, 300, 120, 30, 4);
		assertNotNull(r);
		assertEquals(290 - 4 - 30, r.y());  // 上方
		assertTrue(r.y() < 290);
	}

	@Test
	void worldFallsBackToWindowBottomWhenNoCursorRect() {
		// 无 ti3 光标矩形（null）：回退锚窗口 quad 底部中央。
		Rect r = ImeCandidateLayout.positionWorldPopup(null, 400, 300, 120, 30, 4);
		assertNotNull(r);
		assertEquals((400 - 120) / 2, r.x());  // 水平居中
		assertEquals(300 + 4, r.y());          // 窗口底 + 间距
	}

	@Test
	void worldTreatsZeroSizeCursorRectAsMissing() {
		// 退化 0x0 光标矩形（应用发了事件但没填尺寸）→ 与 null 同款回退。
		Rect a = ImeCandidateLayout.positionWorldPopup(new Rect(50, 60, 0, 0), 400, 300, 120, 30, 4);
		Rect fallback = ImeCandidateLayout.positionWorldPopup(null, 400, 300, 120, 30, 4);
		assertEquals(fallback, a);
	}

	@Test
	void worldRejectsNonPositiveFrameSize() {
		assertNull(ImeCandidateLayout.positionWorldPopup(new Rect(1, 1, 2, 2), 400, 300, 0, 30, 4));
		assertNull(ImeCandidateLayout.positionWorldPopup(new Rect(1, 1, 2, 2), 400, 300, 120, 0, 4));
		assertNull(ImeCandidateLayout.positionWorldPopup(new Rect(1, 1, 2, 2), 0, 300, 120, 30, 4));
	}

	@Test
	void worldClampsCursorXIntoWindowWhenOffscreen() {
		// 光标 x 越界（超出窗口宽）→ 收回窗口右缘内，保证候选窗贴在窗口上。
		Rect r = ImeCandidateLayout.positionWorldPopup(
				new Rect(10000, 50, 2, 10), 400, 300, 120, 30, 4);
		assertNotNull(r);
		assertTrue(r.x() >= 0);
		assertTrue(r.x() + r.w() <= 400);
	}

	@Test
	void worldAnchorsWiderThanWindowKeepsFrameSize() {
		// 候选窗比窗口还宽：世界空间不做宽度收缩（无屏幕边界），保持帧 1:1，
		// 只是水平起点收回 0（越界部分浮进世界，仍可点选）。
		Rect r = ImeCandidateLayout.positionWorldPopup(null, 100, 300, 200, 30, 4);
		assertNotNull(r);
		assertEquals(200, r.w());
		assertEquals((100 - 200) / 2, r.x()); // 可为负：浮进世界
	}

	// ── surfaceLocalToPlaneLocal：坐标空间换算（intersect 正变换的逆）──

	@Test
	void surfaceLocalToPlaneLocalMatchesIntersectForwardTransform() {
		// WindowDisplay.intersect 正变换（v1.5.5 起含 /inputScale）：
		// rel = (geometryLocal + (geom.x, geom.y) − (xSubpos, ySubpos)) / scale。
		// 逆（WindowAimMap.toGeometry）：plane = rel·scale + (xSubpos, ySubpos) − (geom.x, geom.y)。
		// 用一组非零偏移锁死符号方向（根因风险：geometry 偏移符号搞反→候选窗偏移窗口一截）。
		// scale=1：与 v1.5.3 逐值一致（IME 候选回归基线红线）。
		double[] p = ImeCandidateLayout.surfaceLocalToPlaneLocal(30, 40, 10, 20, 5, 8, 1.0);
		assertArrayEquals(new double[] { 30 + 10 - 5, 40 + 20 - 8 }, p, 1e-9);
		// scale=2：注入 px ×2 回平面 px（v1.5.5 回归点：漏乘 k 即锚定与命中分叉）。
		double[] p2 = ImeCandidateLayout.surfaceLocalToPlaneLocal(30, 40, 10, 20, 5, 8, 2.0);
		assertArrayEquals(new double[] { 60 + 10 - 5, 80 + 20 - 8 }, p2, 1e-9);
	}

	@Test
	void surfaceLocalIdentityWhenNoOffsets() {
		double[] p = ImeCandidateLayout.surfaceLocalToPlaneLocal(12.5, 7.25, 0, 0, 0, 0, 1.0);
		assertArrayEquals(new double[] { 12.5, 7.25 }, p, 1e-9);
	}

	// ── worldHitToPopupLocal：命中 → popup 表面像素 ──

	@Test
	void worldHitMapsToPopupLocalPixel() {
		Rect popup = new Rect(100, 138, 120, 30);
		// 命中点平面局部 (110.7, 140.2) → popup 局部 (10, 2)。
		int[] local = ImeCandidateLayout.worldHitToPopupLocal(popup, 110.7, 140.2);
		assertNotNull(local);
		assertArrayEquals(new int[] { 10, 2 }, local);
	}

	@Test
	void worldHitClampsToFrameInteriorAtEdges() {
		Rect popup = new Rect(0, 0, 120, 30);
		// 右/下边界命中点 floor 后恰落在框内最后一像素（contains 是开区间，
		// 边界内 0.001 处命中应映射到 popW-1 / popH-1）。
		int[] local = ImeCandidateLayout.worldHitToPopupLocal(popup, 119.99, 29.99);
		assertNotNull(local);
		assertArrayEquals(new int[] { 119, 29 }, local);
	}

	@Test
	void worldHitOutsideReturnsNull() {
		Rect popup = new Rect(100, 100, 50, 20);
		assertNull(ImeCandidateLayout.worldHitToPopupLocal(popup, 99.9, 110));  // 左外
		assertNull(ImeCandidateLayout.worldHitToPopupLocal(popup, 150, 110));   // 右外（开区间）
		assertNull(ImeCandidateLayout.worldHitToPopupLocal(popup, 120, 99.5));  // 上外
		assertNull(ImeCandidateLayout.worldHitToPopupLocal(popup, 120, 120));   // 下外
		assertNull(ImeCandidateLayout.worldHitToPopupLocal(null, 120, 110));
	}

	// ── decideShowingWorld / shouldReshowCurrentWorld：显隐（GUI 语境参数化）──

	@Test
	void worldHidesWhenWindowGoneEvenIfVisible() {
		// 目标窗口销毁/失焦 → 立即隐藏（对齐 GUI 的"无聚焦框即隐藏"）。
		Frame vis = new Frame(10, 10, 1, true, new byte[400]);
		assertFalse(ImeCandidateLayout.decideShowingWorld(true, vis, false));
	}

	@Test
	void worldKeepsStateWhenNoNewFrameAndWindowInPlace() {
		assertTrue(ImeCandidateLayout.decideShowingWorld(true, null, true));
		assertFalse(ImeCandidateLayout.decideShowingWorld(false, null, true));
	}

	@Test
	void worldFollowsNativeVisibilityWhenWindowInPlace() {
		Frame vis = new Frame(10, 10, 1, true, new byte[400]);
		Frame inv = new Frame(0, 0, 2, false, null);
		assertTrue(ImeCandidateLayout.decideShowingWorld(false, vis, true));
		assertFalse(ImeCandidateLayout.decideShowingWorld(true, inv, true));
	}

	@Test
	void worldReshowCurrentMatchesGuiSemantics() {
		Frame vis = new Frame(10, 10, 1, true, new byte[400]);
		// 窗口在场、无新帧、保留帧可见 → 补显（与 GUI 焦点恢复补显同款）。
		assertTrue(ImeCandidateLayout.shouldReshowCurrentWorld(false, null, true, vis));
		// 窗口不在场 → 绝不补显。
		assertFalse(ImeCandidateLayout.shouldReshowCurrentWorld(false, null, false, vis));
	}

	// ═══ v1.6.2 报障①：候选 rect → 整窗弧参数（贴弧渲染 ↔ 命中还原一致性）═══

	@Test
	void rectToArcBoxAlignsWithBufferWhenOffsetsZero() {
		// 最简帧：geometry=(0,0)、xoff=yoff=0、buffer 1920x1080。
		// 候选 rect 与 buffer 完全重合 → u/v 恰 [0,1]。
		ImeCandidateLayout.ArcBox b = ImeCandidateLayout.rectToArcBox(
				new Rect(0, 0, 1920, 1080), 0, 0, 0, 0, 1920, 1080);
		assertNotNull(b);
		assertEquals(0.0, b.u0(), 1e-12);
		assertEquals(1.0, b.u1(), 1e-12);
		assertEquals(0.0, b.v0(), 1e-12);
		assertEquals(1.0, b.v1(), 1e-12);
	}

	@Test
	void rectToArcBoxAccountsGeometryAndFbOffsets() {
		// 窗口像素空间：geometry.x()=−7、xoff=3（buffer 图像相对平面原点偏移
		// = −(geom+xoff)）；候选左上角平面 px (100,138) → 图像 px = 100−7+3=96。
		// u0 = (p + geomOff + fbOff)/buf = (100 + (−7) + 3)/1920 = 96/1920 = 0.05。
		ImeCandidateLayout.ArcBox b = ImeCandidateLayout.rectToArcBox(
				new Rect(100, 138, 120, 30), -7, 5, 3, -2, 1920, 1080);
		assertNotNull(b);
		assertEquals(96.0 / 1920.0, b.u0(), 1e-12);
		assertEquals(216.0 / 1920.0, b.u1(), 1e-12);
		// v0 = (138 + 5 − 2)/1080；v1 = 再 +30
		assertEquals(141.0 / 1080.0, b.v0(), 1e-12);
		assertEquals(171.0 / 1080.0, b.v1(), 1e-12);
	}

	@Test
	void rectToArcBoxRoundTripsWithHitRestore() {
		// hitPopup 展开系一致性锁死：命中链还原（WindowDisplay.intersectCurved /
		// intersectUnwrappedLocal 用的 imageFractionToPlaneLocal）与候选渲染映射
		//（rectToArcBox 用的 planeLocalToImageFraction）必须互逆——弧上任何一点的
		// 平面 px 经两条路径回到同一 u，所见候选即所点候选。
		int geomX = -7, geomY = 5, xoff = 3, yoff = -2, bufW = 1920, bufH = 1080;
		Rect r = new Rect(100, 138, 120, 30);
		ImeCandidateLayout.ArcBox b = ImeCandidateLayout.rectToArcBox(r, geomX, geomY, xoff, yoff, bufW, bufH);
		assertNotNull(b);
		double gx = dev.evvie.waylandcraft.render.WindowSurfaceGeometry
				.imageFractionToPlaneLocal(b.u0(), geomX, xoff, bufW);
		double gy = dev.evvie.waylandcraft.render.WindowSurfaceGeometry
				.imageFractionToPlaneLocal(b.v0(), geomY, yoff, bufH);
		assertEquals(100.0, gx, 1e-9);
		assertEquals(138.0, gy, 1e-9);
		gx = dev.evvie.waylandcraft.render.WindowSurfaceGeometry
				.imageFractionToPlaneLocal(b.u1(), geomX, xoff, bufW);
		gy = dev.evvie.waylandcraft.render.WindowSurfaceGeometry
				.imageFractionToPlaneLocal(b.v1(), geomY, yoff, bufH);
		assertEquals(220.0, gx, 1e-9);
		assertEquals(168.0, gy, 1e-9);

		// 命中点（候选中心 px）→ 世界形态回传像素（worldHitToPopupLocal）与弧
		// 参数中心 u 同址：u=center 时还原的 g 落在 rect 正中。
		double uMid = (b.u0() + b.u1()) / 2.0;
		double gMid = dev.evvie.waylandcraft.render.WindowSurfaceGeometry
				.imageFractionToPlaneLocal(uMid, geomX, xoff, bufW);
		int[] popupLocal = ImeCandidateLayout.worldHitToPopupLocal(r, gMid, 153.0);
		assertNotNull(popupLocal);
		assertEquals(60, popupLocal[0]); // 候选宽 120 的中点
	}

	@Test
	void rectToArcBoxAllowsExtrapolationOutsideBuffer() {
		// 回退锚（窗口底部之下）与候选比窗口宽：v1>1、u0<0 —— 贴弧沿圆柱延伸面
		// 外推（与窗口边缘连续），不钳制（钳制会让候选在弧边缘被截断/错位）。
		ImeCandidateLayout.ArcBox b = ImeCandidateLayout.rectToArcBox(
				new Rect(-50, 1084, 2020, 30), 0, 0, 0, 0, 1920, 1080);
		assertNotNull(b);
		assertTrue(b.u0() < 0);
		assertTrue(b.u1() > 1);
		assertTrue(b.v0() > 1); // 1084/1080
		assertEquals((1084.0 + 30) / 1080.0, b.v1(), 1e-12);
	}

	@Test
	void rectToArcBoxRejectsInvalidBuffer() {
		// buffer 尺寸 ≤0（无缓冲/未就绪）→ null：调用方回退平面渲染（红线分支）。
		assertNull(ImeCandidateLayout.rectToArcBox(new Rect(0, 0, 10, 10), 0, 0, 0, 0, 0, 100));
		assertNull(ImeCandidateLayout.rectToArcBox(new Rect(0, 0, 10, 10), 0, 0, 0, 0, 100, -1));
		assertNull(ImeCandidateLayout.rectToArcBox(null, 0, 0, 0, 0, 100, 100));
		assertNull(ImeCandidateLayout.rectToArcBox(new Rect(0, 0, 0, 10), 0, 0, 0, 0, 100, 100));
	}
}
