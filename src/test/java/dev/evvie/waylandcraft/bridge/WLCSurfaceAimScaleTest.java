package dev.evvie.waylandcraft.bridge;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 缺陷 3（v1.5.5）：WLCSurface 注入换算因子的真值表。
 * 不触 GL/attach（attachShmBuffer 会建纹理，headless 下不可用）——
 * setBufferScale/setViewportDst/setViewportSrc 均为纯字段更新，可直接驱动。
 */
class WLCSurfaceAimScaleTest {

	@Test
	@DisplayName("默认（无 scale 事件、无 viewport）：inputScale=1，与 v1.5.4 逐值一致")
	void defaultIsIdentity() {
		WLCSurface s = new WLCSurface(1L);
		assertEquals(1.0, s.inputScale(), 1e-9);
	}

	@Test
	@DisplayName("整数 buffer_scale=2（无 viewporter）：注入换算除以 2（物理→逻辑）")
	void bufferScaleDividesInjection() {
		WLCSurface s = new WLCSurface(2L);
		s.setBufferScale(2);
		assertEquals(2.0, s.inputScale(), 1e-9);
	}

	@Test
	@DisplayName("viewporter 应用：dst/src 已是逻辑口径，inputScale=1——bufferScale 残留值不再叠加")
	void viewportOverridesBufferScale() {
		WLCSurface s = new WLCSurface(3L);
		s.setBufferScale(2);
		s.setViewportDst(800, 600); // fractional 1.5 客户端：dst 即逻辑尺寸
		assertEquals(1.0, s.inputScale(), 1e-9, "viewport 在场时不得二次除");
		// 只有 src 的 crop 场景同样按逻辑口径处理
		WLCSurface t = new WLCSurface(4L);
		t.setBufferScale(3);
		t.setViewportSrc(0, 0, 640, 480);
		assertEquals(1.0, t.inputScale(), 1e-9);
	}

	@Test
	@DisplayName("非法 buffer_scale（0/负，协议非法值）：钳到 1，绝不放大坐标")
	void illegalScaleClamped() {
		WLCSurface s = new WLCSurface(5L);
		s.setBufferScale(0);
		assertEquals(1.0, s.inputScale(), 1e-9);
		s.setBufferScale(-2);
		assertEquals(1.0, s.inputScale(), 1e-9);
	}

	@Test
	@DisplayName("logicalWidth/Height = width/inputScale（命中边界口径）")
	void logicalSizes() {
		WLCSurface s = new WLCSurface(6L);
		// 未 attach：width=0，任何 scale 都是 0
		s.setBufferScale(2);
		assertEquals(0.0, s.logicalWidth(), 1e-9);
	}
}
