package dev.evvie.waylandcraft;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import net.minecraft.world.phys.Vec3;

class WindowCursorMathTest {

	private static final double EPS = 1e-6;

	@Test
	@DisplayName("屏幕中心光标 → 相机 forward")
	void centerCursorIsForward() {
		Vec3 dir = WindowCursorMath.rayDirection(new Vec3(0, 0, -1), new Vec3(0, 1, 0), new Vec3(-1, 0, 0),
				800, 450, 1600, 900, 70);
		assertEquals(0, dir.x, EPS);
		assertEquals(0, dir.y, EPS);
		assertEquals(-1, dir.z, EPS);
	}

	@Test
	@DisplayName("右侧光标偏向屏幕右（-left），上方光标偏向 up")
	void rightAndTopDirections() {
		Vec3 fwd = new Vec3(0, 0, -1);
		Vec3 up = new Vec3(0, 1, 0);
		Vec3 left = new Vec3(-1, 0, 0); // 面向 -Z 时屏幕左侧为 -X；右侧为 +X
		Vec3 right = WindowCursorMath.rayDirection(fwd, up, left, 1200, 450, 1600, 900, 70);
		assertTrue(right.x > 0.1, "光标在右半屏 → 射线应偏向 +X 屏幕右侧");
		assertEquals(0, right.y, EPS);
		Vec3 top = WindowCursorMath.rayDirection(fwd, up, left, 800, 100, 1600, 900, 70);
		assertTrue(top.y > 0.1, "光标在上半屏 → 射线应偏向 up");
		assertEquals(0, top.x, EPS);
	}

	@Test
	@DisplayName("NDC ↔ 屏幕像素换算往返")
	void ndcScreenRoundTrip() {
		assertEquals(-1, WindowCursorMath.ndcX(0, 1600), EPS);
		assertEquals(1, WindowCursorMath.ndcX(1600, 1600), EPS);
		assertEquals(1, WindowCursorMath.ndcY(0, 900), EPS);
		assertEquals(-1, WindowCursorMath.ndcY(900, 900), EPS);
		double[] px = WindowCursorMath.screenFromNdc(0.25, -0.5, 1600, 900);
		assertEquals(1000, px[0], EPS);
		assertEquals(675, px[1], EPS);
	}

	@Test
	@DisplayName("屏幕点钳制不越界，退化尺寸安全")
	void clampAndDegenerate() {
		double[] in = WindowCursorMath.clampToScreen(-10, 2000, 1600, 900);
		assertEquals(0, in[0], EPS);
		assertEquals(899, in[1], EPS);
		Vec3 fallback = WindowCursorMath.rayDirection(new Vec3(0, 0, -1), new Vec3(0, 1, 0), new Vec3(-1, 0, 0),
				0, 0, 0, 0, Double.NaN);
		assertEquals(1.0, fallback.length(), EPS);
	}

	@Test
	@DisplayName("look-at 欧拉角与 Minecraft yaw/pitch 约定一致")
	void lookAtAngles() {
		Vec3 eye = new Vec3(0, 0, 0);
		assertEquals(0, WindowCursorMath.yawToLookAt(eye, new Vec3(0, 0, 10)), EPS);
		assertEquals(-90, WindowCursorMath.yawToLookAt(eye, new Vec3(10, 0, 0)), EPS);
		assertEquals(90, WindowCursorMath.yawToLookAt(eye, new Vec3(-10, 0, 0)), EPS);
		assertTrue(WindowCursorMath.pitchToLookAt(eye, new Vec3(0, 5, 10)) < 0, "目标在上方 → pitch 为负（抬头）");
		assertTrue(WindowCursorMath.pitchToLookAt(eye, new Vec3(0, -5, 10)) > 0, "目标在下方 → pitch 为正（低头）");
	}

	@Test
	@DisplayName("归一化坐标钳制")
	void clamp01() {
		assertEquals(0, WindowCursorMath.clamp01(-0.2), EPS);
		assertEquals(0.35, WindowCursorMath.clamp01(0.35), EPS);
		assertEquals(1, WindowCursorMath.clamp01(2.0), EPS);
		assertEquals(0, WindowCursorMath.clamp01(Double.NaN), EPS);
	}
}
