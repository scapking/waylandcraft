package dev.evvie.waylandcraft;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * 缺陷 3（v1.5.5）：瞄准→点击共享纯换算的参数化真值表。
 *
 * 场景锚点（1.5.4 真机取证）：
 * - Chrome CSD：geometry=(26,26,W,H) 阴影 inset；旧观众路径 surfaceCoord 再补
 *   一次 geomOff → 注入偏 +26（"命中点与画面所指有偏差"且 kb.log 无报错）；
 * - 整数 buffer_scale（HiDPI）：attach 的 width 是物理 px、客户端 motion 期望
 *   逻辑 px → 不除 scale 偏差随坐标线性放大；
 * - fractional（1.5）走 viewporter：dst 已覆盖 width → inputScale=1（由
 *   WLCSurfaceAimScaleTest 钉桩），纯函数层面 scale 参数仍须正确（观众端
 *   capture scale 透传/未来复用）。
 */
class WindowAimMapTest {

	@ParameterizedTest(name = "scale={0}")
	@DisplayName("帧 A/帧 B 等价性在任意 scale/偏移组合下成立")
	@org.junit.jupiter.params.provider.CsvSource({
			// g, geomOff, fbOff, subpos, scale
			"100, 0,   0,   0,   1",
			"100, 26,  0,   0,   1",     // Chrome CSD scale 1
			"100, 26,  12,  4.5, 1",     // CSD + fb 偏移 + 子面
			"100, 26,  8,   0,   2",     // 整数 HiDPI
			"137.5, 26, 8, -12,  1.5",   // fractional + 负 subpos
			"0, 0, 0, 0, 1",             // 原点
	})
	void framesAgree(double g, double geomOff, double fbOff, double subpos, double scale) {
		double a = WindowAimMap.fromGeometry(g, geomOff, subpos, scale);
		double b = WindowAimMap.fromImage(WindowAimMap.geometryToImage(g, geomOff, fbOff), fbOff, subpos, scale);
		assertEquals(a, b, 1e-9, "同一物理点两帧换算必须逐值相等");
	}

	@ParameterizedTest(name = "scale={0}")
	@DisplayName("scale 语义：注入坐标 = 平面逻辑值 / scale（乘除方向钉死）")
	@ValueSource(doubles = {1.0, 1.5, 2.0})
	void scaleDividesPlaneUnits(double scale) {
		// 物理 hit（帧 A 单位=渲染 px）100 + geomOff 0，subpos 0：
		// 客户端应收到 100/scale —— scale=2（HiDPI）时物理 100px = 逻辑 50px
		assertEquals(100.0 / scale, WindowAimMap.fromGeometry(100, 0, 0, scale), 1e-9);
	}

	@Test
	@DisplayName("CSD offset：本地路径 rel 含一次且仅一次 geomOff（旧观众路径算两遍的回归红线）")
	void csdOffsetCountedOnce() {
		// aim 平面坐标 g=74（geometry 内第 74px），geometry.x=26 → root surface
		// 逻辑坐标 = 100 —— 只加一次
		assertEquals(100.0, WindowAimMap.fromGeometry(74, 26, 0, 1), 1e-9);
		// 同一点观众侧（帧 B）：q = 74+26+0 = 100 → 100 − 0 − 0 = 100 ✓
		double q = WindowAimMap.geometryToImage(74, 26, 0);
		assertEquals(100.0, WindowAimMap.fromImage(q, 0, 0, 1), 1e-9);
	}

	@Test
	@DisplayName("多 surface subpos：命中子面按其 subpos 平移，负值同理")
	void subposShiftsBothSigns() {
		assertEquals(90.0, WindowAimMap.fromGeometry(100, 26, 36, 1), 1e-9);   // 子面右下偏 36
		assertEquals(136.0, WindowAimMap.fromGeometry(100, 26, -10, 1), 1e-9); // 子面左上偏（popup 伸出）
	}

	@Test
	@DisplayName("scale 非法输入防御：0/负/NaN → 按 1 处理，绝不放大坐标")
	void badScaleFallsBackToIdentity() {
		assertEquals(100.0, WindowAimMap.fromGeometry(100, 0, 0, 0), 1e-9);
		assertEquals(100.0, WindowAimMap.fromGeometry(100, 0, 0, -2), 1e-9);
		assertEquals(100.0, WindowAimMap.fromGeometry(100, 0, 0, Double.NaN), 1e-9);
	}

	@Test
	@DisplayName("命中边界判据：within 含端点、负值拒绝（scale≠1 时边界传 logical 尺寸）")
	void withinBounds() {
		assertTrue(WindowAimMap.within(0, 100));
		assertTrue(WindowAimMap.within(100, 100));
		assertTrue(WindowAimMap.within(50.5, 100));
		assertFalse(WindowAimMap.within(-0.5, 100), "负坐标不是命中");
		assertFalse(WindowAimMap.within(100.5, 100), "越界不得命中（旧代码用物理 width 判界，scale=2 时命中域放大一倍的入口）");
	}
}
