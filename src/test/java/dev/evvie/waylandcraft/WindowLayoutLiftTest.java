package dev.evvie.waylandcraft;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

import dev.evvie.waylandcraft.bridge.WLCAbstractWindow.SurfaceGeometry;
import dev.evvie.waylandcraft.bridge.WLCToplevel;
import net.minecraft.world.phys.Vec3;

/**
 * ⑨ v1.4.9/1.5.0 布局高度基准测试。
 * - layerLiftDelta（用户裁定：居中对齐最高窗，不再逐窗参考底部方块）：
 *   整层统一防插地兜底，只有层内最低渲染底边低于 地面+净空 时补齐差额——
 *   层内所有窗被同一 delta 抬升，居中对齐关系保持不变；只抬不压。
 * - cubeLayerOf（用户实测"向上堆叠时窗口重叠"）：cube 模板序号 → 层号。
 *   红线场景：窗口关闭后序号保留（空洞），新窗口复用低序号 → list（创建序）
 *   ≠ 序号序，applyLayerHeights 若按 list 顺序切层 = 层错乱 = 垂直重叠。
 *   修复 = 排序对齐后再切层，本测试钉死层号语义（与水平摆位分组同口径）。
 */
class WindowLayoutLiftTest {

	private static final class TestToplevel extends WLCToplevel {
		TestToplevel(int geometryX, int geometryY, int geometryWidth, int geometryHeight) {
			super(1L);
			this.geometry = new SurfaceGeometry(geometryX, geometryY, geometryWidth, geometryHeight);
		}
	}
	
	// ===== 整层防插地兜底 =====
	
	@Test
	void noLiftWhenBottomAboveGround() {
		// 层中心 70、最高窗半高 3 → 最低底边 67；地面 60+净空 0.4 → 无需抬
		assertEquals(0.0, WindowLayoutManager.layerLiftDelta(67.0, 60, 0.4), 1e-9);
	}
	
	@Test
	void liftCoversGapExactly() {
		// 底边 58.5、地面 60、净空 0.4 → 整层抬 1.9（差额精确，不多不少）
		assertEquals(1.9, WindowLayoutManager.layerLiftDelta(58.5, 60, 0.4), 1e-9);
	}
	
	@Test
	void tallWindowDrivesLiftForWholeLayer() {
		// 场景还原：同层高低两窗（中心对齐同一水平线 64）
		// 高窗半高 6 → 底边 58（会插地）；矮窗半高 1.5 → 底边 62.5（不插地）
		// 整层兜底按**最低底边**（高窗的 58）计算 → 抬 2.9，两窗一起抬、对齐关系不变
		assertEquals(2.9, WindowLayoutManager.layerLiftDelta(58.0, 60, 0.9), 1e-9);
	}
	
	@Test
	void deepUndergroundLiftsFully() {
		// 极端：窗底深埋（-10），地面 0 净空 0.4 → 抬 10.4
		assertEquals(10.4, WindowLayoutManager.layerLiftDelta(-10.0, 0, 0.4), 1e-9);
	}
	
	// ===== cube 层号（堆叠重叠修复） =====
	
	@Test
	void cubeLayerBoundaries() {
		int layerSize = 8; // perFace=2 的默认场景
		assertEquals(0, WindowLayoutManager.cubeLayerOf(0, layerSize));
		assertEquals(0, WindowLayoutManager.cubeLayerOf(layerSize - 1, layerSize), "首层最后一个序号");
		assertEquals(1, WindowLayoutManager.cubeLayerOf(layerSize, layerSize), "进入第二层");
		assertEquals(2, WindowLayoutManager.cubeLayerOf(layerSize * 2 + 3, layerSize));
	}
	
	@Test
	void negativeAltIndexClampsToFirstLayer() {
		// layoutAltIndex=-1（未参与 cube 排布的窗口）：钳 0，与分组循环同口径
		assertEquals(0, WindowLayoutManager.cubeLayerOf(-1, 8));
		assertEquals(0, WindowLayoutManager.cubeLayerOf(-7, 8));
	}
	
	@Test
	void holeReuseScenarioKeepsLayerOrder() {
		// 红线复现：4 窗 perFace×4=16/层。w0..w2 序号 0,1,2（层0）；关闭 w0 后
		// 新窗复用序号 0 → list 创建序 [w1(1), w2(2), w3(0)]。
		// 层号必须按**序号**而非 list 位置：w1/w2/w3 全是层 0（16/层时序号 0..2 都在首层）。
		// 用 layerSize=2 演示跨层错位修复语义：序号 1,2,0 → 层 0,1,0（排序后层0组在前）
		assertEquals(0, WindowLayoutManager.cubeLayerOf(1, 2));
		assertEquals(1, WindowLayoutManager.cubeLayerOf(2, 2));
		assertEquals(0, WindowLayoutManager.cubeLayerOf(0, 2));
	}

	// ===== v1.6.9 布局世界尺寸/中心偏移改按显示逻辑尺寸 =====

	@Test
	void worldSizeUsesDisplayLogicalDimensionsNotFramebuffer() {
		// 模拟带 CSD 阴影的窗口：geometry 1048x673（旧实现还会用更大 framebuffer 1076x699），
		// 逻辑目标 1024x648；布局世界尺寸必须与屏幕实际可见矩形一致。
		WindowDisplay d = new WindowDisplay(new TestToplevel(26, 23, 1048, 673));
		assertEquals(1048 / 500.0, WindowLayoutManager.worldWidth(d), 1e-6);
		assertEquals(673 / 500.0, WindowLayoutManager.worldHeight(d), 1e-6);
		d.setLogicalSize(1024, 648);
		assertEquals(1024 / 500.0, WindowLayoutManager.worldWidth(d), 1e-6, "终端逻辑宽 1024 → 2.048 格");
		assertEquals(648 / 500.0, WindowLayoutManager.worldHeight(d), 1e-6, "终端逻辑高 648 → 1.296 格");
		assertEquals(d.widthBlocks(), WindowLayoutManager.worldWidth(d), 0.0);
		assertEquals(d.heightBlocks(), WindowLayoutManager.worldHeight(d), 0.0);
	}

	// ===== v1.6.11 旧槽位布局：真实矩形最近点间距半径 + 层间垂直间距 =====

	private static List<WindowLayoutManager.RingSlot> oldSlots(int count, double width) {
		double[] alt = { 0, 45, -45, 90, -90, 135, -135, 180 };
		List<WindowLayoutManager.RingSlot> slots = new java.util.ArrayList<>();
		for(int i = 0; i < count; i++) {
			slots.add(new WindowLayoutManager.RingSlot(Math.toRadians(alt[i]), width));
		}
		return slots;
	}

	@Test
	void ringMinGapUsesRealRectanglesNotFixedSlotFormula() {
		// 默认 1024x648 @100px/block → 窗宽 10.24 格；旧公式半径 13.90 时实际最近净距 ≈1.18，不是 1 格间距设计值
		List<WindowLayoutManager.RingSlot> slots8 = oldSlots(8, 10.24);
		double oldFormulaRadius = (10.24 + 0.4) / (2 * Math.sin(Math.toRadians(22.5)));
		assertEquals(13.9018, oldFormulaRadius, 0.001);
		assertEquals(1.178, WindowLayoutManager.ringMinGap(slots8, oldFormulaRadius), 0.02);
		// 真正要 0.4 净距时的最小半径 ≈12.88，且该半径下最近点距离正好 ≥0.4
		double r = WindowLayoutManager.requiredRingRadius(slots8, 0.4);
		assertTrue(r > 12.7 && r < 13.0, "radius=" + r);
		assertTrue(WindowLayoutManager.ringMinGap(slots8, r) >= 0.4 - 1e-9);
	}

	@Test
	void ringRadiusGrowsWithWindowCountAndWidth() {
		// 均分整圈（新示意）：4 窗 90° 间隔所需半径明显小于 8 窗 45° 间隔
		List<WindowLayoutManager.RingSlot> even4 = new java.util.ArrayList<>();
		List<WindowLayoutManager.RingSlot> even8 = new java.util.ArrayList<>();
		for(int i = 0; i < 4; i++) even4.add(new WindowLayoutManager.RingSlot(Math.toRadians(i * 90), 10.24));
		for(int i = 0; i < 8; i++) even8.add(new WindowLayoutManager.RingSlot(Math.toRadians(i * 45), 10.24));
		double r4 = WindowLayoutManager.requiredRingRadius(even4, 0.4);
		double r8 = WindowLayoutManager.requiredRingRadius(even8, 0.4);
		assertTrue(r4 < r8, "4 窗均分只需更小半径: " + r4 + " < " + r8);
		assertTrue(r4 > 5.0, "4 窗仍需容纳窗宽: " + r4);
		// 旧交替槽位始终包含 0°/45° 相邻对，故 2..8 窗的最小半径相同（这正是旧算法用不满整圈、
		// 却总用同一大半径的原因；保留旧顺序时这是几何结果，不是 bug）
		assertEquals(WindowLayoutManager.requiredRingRadius(oldSlots(4, 10.24), 0.4),
				WindowLayoutManager.requiredRingRadius(oldSlots(8, 10.24), 0.4), 1e-9);
		// 第二层若有更宽窗口，全局半径必须按它增大（旧实现只看首层 → 第二层水平重叠）
		List<WindowLayoutManager.RingSlot> mixed = oldSlots(8, 10.24);
		mixed.set(7, new WindowLayoutManager.RingSlot(mixed.get(7).angleRad(), 24.0));
		assertTrue(WindowLayoutManager.requiredRingRadius(mixed, 0.4)
				> WindowLayoutManager.requiredRingRadius(oldSlots(8, 10.24), 0.4));
		// 单窗无边距需求
		assertEquals(Double.POSITIVE_INFINITY, WindowLayoutManager.ringMinGap(oldSlots(1, 10.24), 6.0));
		assertEquals(0.0, WindowLayoutManager.requiredRingRadius(oldSlots(1, 10.24), 0.4));
	}

	@Test
	void layerStackSpacingIsExactAndNeverOverlaps() {
		// 上一层最高点 10、本层最高窗高 2、间距 0.4 → 本层中心 11.4，底边 10.4 = 顶 + 0.4
		assertEquals(11.4, WindowLayoutManager.stackLayerCenterY(10.0, 2.0, 0.4), 1e-9);
		assertEquals(10.4, WindowLayoutManager.stackLayerCenterY(10.0, 2.0, 0.4) - 1.0, 1e-9);
		// 负间距钳 0：不反向重叠
		assertEquals(11.0, WindowLayoutManager.stackLayerCenterY(10.0, 2.0, -3.0), 1e-9);
	}

	@Test
	void coreHandleKeptForReplacementTakeover() {
		// v1.6.10：新窗口直接替换核心时，新窗被布局排除但仍须保持核心身份，不能被保底改回旧窗
		assertTrue(WindowLayoutManager.coreHandleStillValid(true, false));
		assertTrue(WindowLayoutManager.coreHandleStillValid(false, true));
		assertFalse(WindowLayoutManager.coreHandleStillValid(false, false));
	}

	@Test
	void renderCenterOffsetIsZero() {
		// v1.6.6 几何裁切后渲染中心就是 pivot；旧 framebuffer 差值补偿会把窗错移、破坏层对齐与 0.4 间距。
		WindowDisplay d = new WindowDisplay(new TestToplevel(26, 23, 1024, 647));
		assertEquals(Vec3.ZERO, WindowLayoutManager.renderCenterOffset(d));
		d.setLogicalSize(1024, 648);
		assertEquals(Vec3.ZERO, WindowLayoutManager.renderCenterOffset(d));
	}
}
