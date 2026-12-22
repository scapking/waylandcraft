package dev.evvie.waylandcraft;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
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

	// ===== v1.6.14 精确宽度感知圆环求解（cube 旧交替顺序 / sphere 共用） =====

	@Test
	void alternatingSlotAnglesPreserveOldOrderAndFillFullCircle() {
		double[] a8 = WindowLayoutManager.alternatingSlotAngles(8);
		double[] expected8 = { 0, 45, -45, 90, -90, 135, -135, 180 };
		assertEquals(8, a8.length);
		for(int i = 0; i < 8; i++) {
			assertEquals(Math.toRadians(expected8[i]), a8[i], 1e-9, "8 槽旧顺序 idx=" + i);
		}
		double[] a4 = WindowLayoutManager.alternatingSlotAngles(4);
		assertEquals(4, a4.length);
		assertEquals(0, Math.toDegrees(a4[0]), 1e-9);
		assertEquals(90, Math.toDegrees(a4[1]), 1e-9);
		assertEquals(-90, Math.toDegrees(a4[2]), 1e-9);
		assertEquals(180, Math.toDegrees(a4[3]), 1e-9);
		// 少窗也铺满整圈（半圆不再空着）
		double[] a3 = WindowLayoutManager.alternatingSlotAngles(3);
		assertEquals(0, Math.toDegrees(a3[0]), 1e-9);
		assertEquals(120, Math.toDegrees(a3[1]), 1e-9);
		assertEquals(-120, Math.toDegrees(a3[2]), 1e-9);
	}

	@Test
	void cubePhysicalOrderMatchesOldAlternatingSlotsForEqualWidths() {
		int[] order = WindowLayoutManager.cubePhysicalAltOrder(8);
		int[] expectedOrder = { 0, 1, 3, 5, 7, 6, 4, 2 };
		for(int i = 0; i < 8; i++) assertEquals(expectedOrder[i], order[i], "physical order idx=" + i);
		double w = 10.24;
		double R = WindowLayoutManager.solveRingRadius(new double[] { w, w, w, w, w, w, w, w }, 0.4);
		assertTrue(R > 12.8 && R < 13.0, "8 窗真实半径=" + R);
		double[] physAngles = WindowLayoutManager.solvePhysicalAngles(new double[] { w, w, w, w, w, w, w, w }, R, 0.4);
		double[] altAngles = new double[8];
		for(int i = 0; i < 8; i++) altAngles[order[i]] = physAngles[i];
		double[] expectedDeg = { 0, 45, -45, 90, -90, 135, -135, -180 };
		for(int i = 0; i < 8; i++) {
			double deg = Math.toDegrees(altAngles[i]);
			double norm = ((deg + 180) % 360 + 360) % 360 - 180;
			assertEquals(expectedDeg[i], norm, 1e-6, "旧交替槽位 idx=" + i);
		}
		// 4 窗：物理顺序 [0,1,3,2] → 旧标签 0,+90,-90,180
		int[] order4 = WindowLayoutManager.cubePhysicalAltOrder(4);
		assertEquals(0, order4[0]);
		assertEquals(1, order4[1]);
		assertEquals(3, order4[2]);
		assertEquals(2, order4[3]);
	}

	@Test
	void equalWidthRingClosesAtExactConfiguredGap() {
		for(int n : new int[] { 3, 4, 6, 8 }) {
			double w = 10.24;
			double gap = 0.4;
			double[] widths = new double[n];
			java.util.Arrays.fill(widths, w);
			double R = WindowLayoutManager.solveRingRadius(widths, gap);
			double expected = switch(n) { case 3 -> 3.187; case 4 -> 5.403; case 6 -> 9.268; default -> 12.883; };
			assertEquals(expected, R, 0.01, "n=" + n + " radius");
			double[] angles = WindowLayoutManager.solvePhysicalAngles(widths, R, gap);
			assertEquals(Math.PI * 2, angles[n - 1] + Math.PI * 2 / n, 1e-4, "n=" + n + " 闭合 360°");
			for(int i = 0; i < n; i++) {
				double sep = i + 1 < n ? angles[i + 1] - angles[i] : Math.PI * 2 - angles[n - 1];
				double g = WindowLayoutManager.slotPairGap(R, sep, w, w);
				assertEquals(gap, g, 1e-3, "n=" + n + " i=" + i + " 实际净距");
			}
		}
	}

	@Test
	void mixedResolutionsGetWidthAwareAnglesAndExactGap() {
		// 自定义分辨率混合：宽窗占角大、窄窗占角小，但每对相邻净距都是 0.4 且整圈 360°
		double[] widths = { 8.0, 10.24, 12.0, 9.0, 10.56, 7.5, 11.0, 6.4 };
		double gap = 0.4;
		double R = WindowLayoutManager.solveRingRadius(widths, gap);
		double[] angles = WindowLayoutManager.solvePhysicalAngles(widths, R, gap);
		for(int i = 0; i < widths.length; i++) {
			double sep = i + 1 < widths.length ? angles[i + 1] - angles[i] : Math.PI * 2 - angles[widths.length - 1];
			double g = WindowLayoutManager.slotPairGap(R, sep, widths[i], widths[(i + 1) % widths.length]);
			assertEquals(gap, g, 1e-3, "mixed pair i=" + i);
		}
		double sep0 = angles[1] - angles[0];
		double wideSep = angles[2] - angles[1]; // 12.0 vs 8.0 更宽
		assertTrue(wideSep > sep0, "更宽的窗口应占更大角度: " + wideSep + " vs " + sep0);
		// gap=1.0 同样精确闭合
		double R1 = WindowLayoutManager.solveRingRadius(widths, 1.0);
		assertTrue(R1 > R, "间距 1.0 半径应更大");
		double[] angles1 = WindowLayoutManager.solvePhysicalAngles(widths, R1, 1.0);
		for(int i = 0; i < widths.length; i++) {
			double sep = i + 1 < widths.length ? angles1[i + 1] - angles1[i] : Math.PI * 2 - angles1[widths.length - 1];
			double g = WindowLayoutManager.slotPairGap(R1, sep, widths[i], widths[(i + 1) % widths.length]);
			assertEquals(1.0, g, 2e-3, "gap=1.0 pair i=" + i);
		}
	}

	@Test
	void sharedRadiusWidensSpacingUniformlyForSmallerLayer() {
		double[] big = { 10.24, 10.24, 10.24, 10.24, 10.24, 10.24, 10.24, 10.24 };
		double[] small = { 6.0, 6.0, 6.0, 6.0, 6.0, 6.0, 6.0, 6.0 };
		double R = WindowLayoutManager.solveRingRadius(big, 0.4);
		double widened = WindowLayoutManager.solveUniformGapAtRadius(small, R, 0.4);
		assertTrue(widened > 0.4, "共享半径下小窗圈均匀补足间距: " + widened);
		assertEquals(Math.PI * 2, WindowLayoutManager.totalAngleForGap(R, small, widened), 1e-3);
		// 限制圈本身保持 0.4
		assertEquals(0.4, WindowLayoutManager.solveUniformGapAtRadius(big, R, 0.4), 1e-4);
	}

	@Test
	void sphereOrderIsSequentialAroundCircle() {
		// sphere 使用同一求解器、物理顺序即 alt 顺序；8 等宽仍是完整一圈 0.4 净距
		int[] order = new int[8];
		for(int i = 0; i < 8; i++) order[i] = i;
		double w = 10.24;
		double R = WindowLayoutManager.solveRingRadius(new double[] { w, w, w, w, w, w, w, w }, 0.4);
		double[] angles = WindowLayoutManager.solvePhysicalAngles(new double[] { w, w, w, w, w, w, w, w }, R, 0.4);
		assertEquals(8, angles.length);
		for(int i = 0; i < 8; i++) {
			double sep = i + 1 < 8 ? angles[i + 1] - angles[i] : Math.PI * 2 - angles[7];
			assertEquals(0.4, WindowLayoutManager.slotPairGap(R, sep, w, w), 1e-3);
		}
	}

	@Test
	void layerVerticalSpacingIsExactFourTenths() {
		// 上层底边 = 下层最高顶边 + 0.4（中心距 = 半高 + 0.4 + 上层半高）
		assertEquals(11.4, WindowLayoutManager.stackLayerCenterY(10.0, 2.0, 0.4), 1e-9);
		assertEquals(0.4, WindowLayoutManager.stackLayerCenterY(10.0, 2.0, 0.4) - 1.0 - 10.0, 1e-9);
		assertEquals(11.0, WindowLayoutManager.stackLayerCenterY(10.0, 2.0, -5.0), 1e-9);
	}

	@Test
	void newWindowInsertsBeforeTargetOldShiftsVisible() {
		WindowLayoutManager m = new WindowLayoutManager(null);
		WindowDisplay a = new WindowDisplay(new TestToplevel(0, 0, 1024, 648));
		WindowDisplay b = new WindowDisplay(new TestToplevel(0, 0, 1024, 648));
		WindowDisplay c = new WindowDisplay(new TestToplevel(0, 0, 1024, 648));
		m.insertNewWindow(a, null);
		assertEquals(0, a.layoutAltIndex);
		m.insertNewWindow(b, a); // 新窗 B 替换 A 槽位，A 后移
		assertEquals(0, b.layoutAltIndex);
		assertEquals(1, a.layoutAltIndex);
		m.insertNewWindow(c, a); // 新窗 C 替换 A 槽位：B, C, A
		assertEquals(0, b.layoutAltIndex);
		assertEquals(1, c.layoutAltIndex);
		assertEquals(2, a.layoutAltIndex);
		// 释放/关闭顺序：Ctrl+方向键释放 C 让 A 回原槽（B,A,C）
		m.moveAfter(c, a);
		assertEquals(0, b.layoutAltIndex);
		assertEquals(1, a.layoutAltIndex);
		assertEquals(2, c.layoutAltIndex);
		assertTrue(m.containsOrdered(a));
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
