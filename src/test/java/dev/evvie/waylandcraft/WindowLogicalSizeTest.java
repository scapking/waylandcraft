package dev.evvie.waylandcraft;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import dev.evvie.waylandcraft.WindowDisplay.DisplayHitResult;
import dev.evvie.waylandcraft.WindowSizePolicy.Resolution;
import dev.evvie.waylandcraft.bridge.WLCAbstractWindow.SurfaceGeometry;
import dev.evvie.waylandcraft.bridge.WLCToplevel;
import dev.evvie.waylandcraft.capture.VirtualCaptureWindow;
import dev.evvie.waylandcraft.render.RenderUtils;
import dev.evvie.waylandcraft.render.WindowSurfaceGeometry;
import dev.evvie.waylandcraft.render.WindowSurfaceGeometry.ArcFrame;
import dev.evvie.waylandcraft.render.WindowSurfaceGeometry.ArcHit;
import net.minecraft.world.phys.Vec3;

/**
 * v1.6.7（用户项 3：100% 遵守分辨率）纯函数/显示层单测：
 * - 逻辑目标尺寸策略（优先级、auto/身份/边界防御）；
 * - WindowDisplay 逻辑尺寸应用/清除/虚拟窗永不覆盖；
 * - 直屏/曲面命中与显示↔geometry 像素换算一致；
 * - 曲面逻辑帧（center/宽/高/整弧 0..1）与纹理 UV 裁切重映射；
 * - 无覆盖（buffer 弧 + geometry 参数子弧裁切）旧数学不变。
 */
class WindowLogicalSizeTest {

	private static Resolution logical(int preferredWidth, int preferredHeight,
			String global, int geometryWidth, int geometryHeight) {
		return WindowSizePolicy.resolveLogicalDisplaySize(
				preferredWidth, preferredHeight, global, geometryWidth, geometryHeight);
	}

	private static final class TestToplevel extends WLCToplevel {
		TestToplevel(int geometryX, int geometryY, int geometryWidth, int geometryHeight) {
			super(1L);
			this.geometry = new SurfaceGeometry(geometryX, geometryY, geometryWidth, geometryHeight);
		}
	}

	private static DisplayHitResult rayHit(WindowDisplay display, double localX, double localY) {
		Vec3 point = display.origin()
				.add(display.localX().scale(localX))
				.add(display.localY().scale(localY));
		Vec3 camera = point.add(display.normal().scale(10.0));
		return display.intersect(camera, display.normal().scale(-1.0));
	}

	// ═══════════════════════ 1. 逻辑目标尺寸策略 ═══════════════════════

	@Test
	@DisplayName("策略：终端 geometry 1024x647 + 全局 1024x648 → 逻辑 1024x648")
	void terminalGlobalTargetOverride() {
		Resolution r = logical(0, 0, "1024x648", 1024, 647);
		assertNotNull(r);
		assertEquals(1024, r.width());
		assertEquals(648, r.height());
	}

	@Test
	@DisplayName("策略：/wl resize 首选 800x600（geometry 800x599）优先于全局（全局不同也取首选）")
	void perWindowPreferredWinsOverGlobal() {
		Resolution r = logical(800, 600, "1024x648", 800, 599);
		assertNotNull(r);
		assertEquals(800, r.width());
		assertEquals(600, r.height());

		// 全局恰好=geometry，但首选不同 → 首选
		Resolution r2 = logical(800, 600, "800x599", 800, 599);
		assertNotNull(r2);
		assertEquals(800, r2.width());
		assertEquals(600, r2.height());
	}

	@Test
	@DisplayName("策略：global auto/非法 + 无首选 → null；auto+首选→首选；显式+首选→首选")
	void autoAndPreferenceFallback() {
		assertNull(logical(0, 0, "auto", 1024, 647));
		assertNull(logical(0, 0, null, 1024, 647));
		assertNull(logical(0, 0, "garbage", 1024, 647));
		assertNull(logical(-1, 0, "auto", 1024, 647));

		Resolution prefAuto = logical(800, 600, "auto", 800, 599);
		assertNotNull(prefAuto);
		assertEquals(800, prefAuto.width());
		assertEquals(600, prefAuto.height());

		Resolution prefExplicit = logical(800, 600, "1024x648", 800, 599);
		assertNotNull(prefExplicit);
		assertEquals(800, prefExplicit.width());
		assertEquals(600, prefExplicit.height());
	}

	@Test
	@DisplayName("策略：目标等于 physical geometry → null（无身份缩放）；畸形/越界防御")
	void identityAndDefensiveBounds() {
		// 身份缩放不覆盖
		assertNull(logical(0, 0, "1024x648", 1024, 648));
		assertNull(logical(800, 600, "1024x648", 800, 600));

		// 单维首选缺失 → 视为无 per-window 尺寸，走全局
		Resolution partial = logical(800, 0, "1024x648", 800, 599);
		assertNotNull(partial);
		assertEquals(1024, partial.width());
		assertEquals(648, partial.height());

		// geometry 无效 → null
		assertNull(logical(0, 0, "1024x648", 0, 648));
		assertNull(logical(0, 0, "1024x648", 1024, 0));
		assertNull(logical(0, 0, "1024x648", -1, 648));

		// 首选越界逐维 clamp
		Resolution clampedPref = logical(99999, 20000, "auto", 100, 100);
		assertNotNull(clampedPref);
		assertEquals(10000, clampedPref.width());
		assertEquals(10000, clampedPref.height());

		// 全局越界逐维 clamp
		Resolution clampedGlobal = logical(0, 0, "0x99999", 800, 599);
		assertNotNull(clampedGlobal);
		assertEquals(1, clampedGlobal.width());
		assertEquals(10000, clampedGlobal.height());
	}

	// ═══════════════════════ 2. WindowDisplay 逻辑尺寸状态 ═══════════════════════

	@Test
	@DisplayName("WindowDisplay：setLogicalSize 覆盖/清除/identity/几何变更后保持/虚拟窗不覆盖")
	void displayLogicalSizeLifecycle() {
		TestToplevel toplevel = new TestToplevel(26, 23, 1024, 647);
		WindowDisplay display = new WindowDisplay(toplevel);
		assertEquals(1024, display.width());
		assertEquals(647, display.height());
		assertFalse(display.logicalOverrideActive());
		assertEquals(0, display.logicalWidth());
		assertEquals(0, display.logicalHeight());

		display.setLogicalSize(1024, 648);
		assertTrue(display.logicalOverrideActive());
		assertEquals(1024, display.width());
		assertEquals(648, display.height());
		assertEquals(1024, display.logicalWidth());
		assertEquals(648, display.logicalHeight());
		assertEquals(1024 / 500.0, display.widthBlocks(), 1e-5);
		assertEquals(648 / 500.0, display.heightBlocks(), 1e-5);

		// 几何变化后 updateGeometry 仍维持逻辑目标（终端持续 snap 的场景）
		toplevel.geometry = new SurfaceGeometry(26, 23, 1024, 647);
		display.updateGeometry();
		assertEquals(1024, display.width());
		assertEquals(648, display.height());

		// 目标等于 geometry → 视为无覆盖
		toplevel.geometry = new SurfaceGeometry(26, 23, 1024, 648);
		display.setLogicalSize(1024, 648);
		assertFalse(display.logicalOverrideActive());
		assertEquals(0, display.logicalWidth());
		assertEquals(0, display.logicalHeight());
		assertEquals(1024, display.width());
		assertEquals(648, display.height());

		// 清除覆盖 → 回到 physical geometry
		toplevel.geometry = new SurfaceGeometry(26, 23, 1024, 647);
		display.setLogicalSize(0, 0);
		assertEquals(1024, display.width());
		assertEquals(647, display.height());
		assertFalse(display.logicalOverrideActive());

		// 半维/负值清除；正维越界 clamp
		display.setLogicalSize(-1, 600);
		assertFalse(display.logicalOverrideActive());
		assertEquals(1024, display.width());
		display.setLogicalSize(20000, 0);
		assertFalse(display.logicalOverrideActive());
		display.setLogicalSize(20000, 600);
		assertEquals(10000, display.width());
		assertEquals(600, display.height());

		// /wl resize 800x600 + geometry 800x599 → 逻辑 800x600
		WindowDisplay resized = new WindowDisplay(new TestToplevel(26, 23, 800, 599));
		resized.setLogicalSize(800, 600);
		assertTrue(resized.logicalOverrideActive());
		assertEquals(800, resized.width());
		assertEquals(600, resized.height());

		// 虚拟捕获窗永不接受覆盖
		VirtualCaptureWindow virtual = new VirtualCaptureWindow(7, "cap", null);
		virtual.setSize(1000, 500);
		WindowDisplay virtualDisplay = new WindowDisplay(virtual);
		virtualDisplay.setLogicalSize(800, 600);
		assertFalse(virtualDisplay.logicalOverrideActive());
		assertEquals(0, virtualDisplay.logicalWidth());
		assertEquals(0, virtualDisplay.logicalHeight());
		assertEquals(1000, virtualDisplay.width());
		assertEquals(500, virtualDisplay.height());
	}

	// ═══════════════════════ 3. 显示↔geometry 换算与命中 ═══════════════════════

	@Test
	@DisplayName("缩放纯函数：logicalToGeometry/geometryToLogical 互逆 + 非法尺寸防御")
	void scalingPureHelpers() {
		assertEquals(512.0, WindowDisplay.logicalToGeometry(512.0, 1024, 1024), 1e-12);
		assertEquals(323.5, WindowDisplay.logicalToGeometry(324.0, 648, 647), 1e-12);
		assertEquals(324.0, WindowDisplay.geometryToLogical(323.5, 648, 647), 1e-12);
		assertEquals(400.0, WindowDisplay.logicalToGeometry(200.0, 800, 1600), 1e-12);
		assertEquals(200.0, WindowDisplay.geometryToLogical(400.0, 800, 1600), 1e-12);

		// 恒等：displaySize == geometrySize
		assertEquals(123.45, WindowDisplay.logicalToGeometry(123.45, 1024, 1024), 0.0);
		assertEquals(123.45, WindowDisplay.geometryToLogical(123.45, 1024, 1024), 0.0);
		// 非法尺寸不除零/不放大，原样返回
		assertEquals(123.45, WindowDisplay.logicalToGeometry(123.45, 0, 647), 0.0);
		assertEquals(123.45, WindowDisplay.logicalToGeometry(123.45, 1024, 0), 0.0);
		assertEquals(123.45, WindowDisplay.geometryToLogical(123.45, -1, 647), 0.0);
	}

	@Test
	@DisplayName("直屏命中：按逻辑 [0,width]×[0,height] 校验，再换算 geometryLocal 实际 geometry px")
	void flatHitMapping() {
		TestToplevel toplevel = new TestToplevel(26, 23, 1024, 647);
		WindowDisplay display = new WindowDisplay(toplevel);
		display.setLogicalSize(1024, 648);

		// 逻辑中心 (512,324) → geometry (512, 323.5)
		DisplayHitResult center = rayHit(display, 512, 324);
		assertNotNull(center);
		assertEquals(512.0, center.geometryLocal.x(), 1e-6);
		assertEquals(323.5, center.geometryLocal.y(), 1e-6);

		// 逻辑近底边 647.5 → geometry 647.5*647/648
		DisplayHitResult nearBottom = rayHit(display, 512, 647.5);
		assertNotNull(nearBottom);
		assertEquals(647.5 * 647 / 648.0, nearBottom.geometryLocal.y(), 1e-6);
		assertTrue(nearBottom.geometryLocal.y() <= 647.0);

		// 逻辑越界 → 拒绝（含刚超 0.5px）
		assertNull(rayHit(display, 512, 648.5));
		assertNull(rayHit(display, -0.5, 100));
		assertNull(rayHit(display, 1025, 100));

		// 无覆盖时逐值 geometry px，边界仍以 geometry 为准
		WindowDisplay plain = new WindowDisplay(new TestToplevel(26, 23, 800, 599));
		DisplayHitResult plainHit = rayHit(plain, 400, 299.5);
		assertNotNull(plainHit);
		assertEquals(400.0, plainHit.geometryLocal.x(), 1e-6);
		assertEquals(299.5, plainHit.geometryLocal.y(), 1e-6);
		assertNull(rayHit(plain, 400, 600.5));

		// /wl resize 800x600 覆盖 geometry 800x599：中心/底部同口径
		WindowDisplay resized = new WindowDisplay(new TestToplevel(26, 23, 800, 599));
		resized.setLogicalSize(800, 600);
		DisplayHitResult resizedHit = rayHit(resized, 400, 300);
		assertNotNull(resizedHit);
		assertEquals(400.0, resizedHit.geometryLocal.x(), 1e-6);
		assertEquals(299.5, resizedHit.geometryLocal.y(), 1e-6);
	}

	// ═══════════════════════ 4. 曲面逻辑帧 / UV 裁切数学 ═══════════════════════

	@Test
	@DisplayName("曲面逻辑帧：center=显示中心（矢高后移）、宽高=逻辑像素×perPixel、整弧 0..1")
	void logicalCurvedFrameMath() {
		Vec3 localX = new Vec3(0.002, 0, 0);   // 1/500 世界单位每像素，right=+X
		Vec3 localY = new Vec3(0, -0.002, 0);  // down=-Y
		Vec3 normal = new Vec3(0, 0, 1);
		Vec3 down = new Vec3(0, -1, 0);
		int displayWidth = 1024;
		int displayHeight = 648;
		double angle = 45.0;

		ArcFrame frame = WindowDisplay.logicalArcFrame(
				localX, localY, normal, down, displayWidth, displayHeight, angle);
		double widthWorld = localX.scale(displayWidth).length();
		double heightWorld = localY.scale(displayHeight).length();
		assertEquals(2.048, widthWorld, 1e-12);
		assertEquals(1.296, heightWorld, 1e-12);
		assertEquals(widthWorld, frame.width(), 1e-12);
		assertEquals(heightWorld, frame.height(), 1e-12);
		assertEquals(angle, frame.angleDeg(), 0.0);

		Vec3 expectCenter = localX.scale(displayWidth / 2.0).add(localY.scale(displayHeight / 2.0));
		double sag = WindowSurfaceGeometry.sagitta(widthWorld, angle);
		Vec3 expectAnchored = expectCenter.subtract(normal.normalize().scale(sag));
		assertEquals(expectAnchored.x, frame.center().x, 1e-12);
		assertEquals(expectAnchored.y, frame.center().y, 1e-12);
		assertEquals(expectAnchored.z, frame.center().z, 1e-12);

		// 整弧 0..1 几何：首段 tl=arcPoint(0,0)、末段 br=arcPoint(1,1)
		double[] segs = new double[WindowSurfaceGeometry.MAX_SEGMENTS * WindowSurfaceGeometry.SEG_STRIDE];
		int n = WindowSurfaceGeometry.stripWindow(frame, 0.0, 1.0, 0.0, 1.0, 0.0, segs);
		assertEquals(WindowSurfaceGeometry.segments(angle), n);
		int stride = WindowSurfaceGeometry.SEG_STRIDE;
		int last = (n - 1) * stride;
		Vec3 expectTl = frame.arcPoint(0.0, 0.0, 0.0);
		Vec3 expectBr = frame.arcPoint(1.0, 1.0, 0.0);
		assertEquals(expectTl.x, segs[WindowSurfaceGeometry.SEG_OFF_TL], 1e-12);
		assertEquals(expectTl.y, segs[WindowSurfaceGeometry.SEG_OFF_TL + 1], 1e-12);
		assertEquals(expectTl.z, segs[WindowSurfaceGeometry.SEG_OFF_TL + 2], 1e-12);
		assertEquals(expectBr.x, segs[last + WindowSurfaceGeometry.SEG_OFF_BR], 1e-12);
		assertEquals(expectBr.y, segs[last + WindowSurfaceGeometry.SEG_OFF_BR + 1], 1e-12);
		assertEquals(expectBr.z, segs[last + WindowSurfaceGeometry.SEG_OFF_BR + 2], 1e-12);
		assertEquals(0.0, segs[WindowSurfaceGeometry.SEG_OFF_U0], 1e-12);
		assertEquals(1.0, segs[last + WindowSurfaceGeometry.SEG_OFF_U1], 1e-12);
	}

	@Test
	@DisplayName("曲面逻辑帧 + geometry 裁切 UV：纹理子矩形铺满整条逻辑弧（端点/中点映射）")
	void logicalCurvedCropUvRemap() {
		Vec3 localX = new Vec3(0.002, 0, 0);
		Vec3 localY = new Vec3(0, -0.002, 0);
		Vec3 normal = new Vec3(0, 0, 1);
		Vec3 down = new Vec3(0, -1, 0);
		ArcFrame frame = WindowDisplay.logicalArcFrame(localX, localY, normal, down, 1024, 648, 45.0);

		double[] segs = new double[WindowSurfaceGeometry.MAX_SEGMENTS * WindowSurfaceGeometry.SEG_STRIDE];
		int n = WindowSurfaceGeometry.stripWindow(frame, 0.0, 1.0, 0.0, 1.0, 0.0, segs);
		int stride = WindowSurfaceGeometry.SEG_STRIDE;
		int last = (n - 1) * stride;

		float[] crop = WindowDisplay.geometryCropUv(26, 23, 1024, 647, 0, 0, 1076, 699);
		assertNotNull(crop);
		float u0 = crop[0], v0 = crop[1], u1 = crop[2], v1 = crop[3];
		assertEquals(26f / 1076f, u0, 1e-7f);
		assertEquals(23f / 699f, v0, 1e-7f);
		assertEquals(1050f / 1076f, u1, 1e-7f);
		assertEquals(670f / 699f, v1, 1e-7f);

		// 首段纹理 U 起点 = crop 左缘；末段 U 终点 = crop 右缘；中点线性
		assertEquals(u0, RenderUtils.remapCurvedCropU((float) segs[WindowSurfaceGeometry.SEG_OFF_U0], u0, u1), 1e-7f);
		assertEquals(u1, RenderUtils.remapCurvedCropU((float) segs[last + WindowSurfaceGeometry.SEG_OFF_U1], u0, u1), 1e-7f);
		assertEquals((u0 + u1) / 2f, RenderUtils.remapCurvedCropU(0.5f, u0, u1), 1e-7f);
		// 纹理 V 直接用 crop v0..v1（渲染 quad 顶/底顶点 v0/v1）
		assertTrue(v0 > 0f && v1 < 1f && v1 > v0);
	}

	@Test
	@DisplayName("曲面命中：同一逻辑帧命中中心 u=v=0.5 → 逻辑 (512,324) → geometry (512,323.5)")
	void curvedHitMappingAgreesWithFlat() {
		Vec3 localX = new Vec3(0.002, 0, 0);
		Vec3 localY = new Vec3(0, -0.002, 0);
		Vec3 normal = new Vec3(0, 0, 1);
		Vec3 down = new Vec3(0, -1, 0);
		ArcFrame frame = WindowDisplay.logicalArcFrame(localX, localY, normal, down, 1024, 648, 45.0);

		Vec3 viewer = frame.center().add(normal.scale(10.0));
		ArcHit arc = WindowSurfaceGeometry.hitArc(viewer, normal.scale(-1.0),
				frame.center(), frame.normal(), frame.down(), frame.width(), frame.height(), frame.angleDeg());
		assertNotNull(arc);
		assertEquals(0.5, arc.u(), 1e-9);
		assertEquals(0.5, arc.v(), 1e-9);

		// 逻辑帧 u/v 映射到逻辑显示 px，再按统一换算回 geometry px（与直屏路径同式）
		double logicalX = arc.u() * 1024;
		double logicalY = arc.v() * 648;
		assertEquals(512.0, logicalX, 1e-9);
		assertEquals(324.0, logicalY, 1e-9);
		assertEquals(512.0, WindowDisplay.logicalToGeometry(logicalX, 1024, 1024), 1e-9);
		assertEquals(323.5, WindowDisplay.logicalToGeometry(logicalY, 648, 647), 1e-9);
	}

	@Test
	@DisplayName("无覆盖曲面旧数学不变：整 buffer 弧 + geometry 参数子弧裁切（UV 重映射）")
	void nonOverrideBufferCurveCropUnchanged() {
		Vec3 localX = new Vec3(0.002, 0, 0);
		Vec3 localY = new Vec3(0, -0.002, 0);
		Vec3 normal = new Vec3(0, 0, 1);
		Vec3 down = new Vec3(0, -1, 0);
		double angle = 45.0;
		// 旧路径：geometry(26,23,1024,647) @ buffer 1076x699（xoff/yoff=0）
		int geomX = 26, geomY = 23, bufWidth = 1076, bufHeight = 699;
		float[] crop = WindowDisplay.geometryCropUv(geomX, geomY, 1024, 647, 0, 0, bufWidth, bufHeight);
		assertNotNull(crop);
		double u0 = crop[0], v0 = crop[1], u1 = crop[2], v1 = crop[3];

		Vec3 bufOffset = localX.scale(-geomX).add(localY.scale(-geomY));
		Vec3 center = bufOffset.add(localX.scale(bufWidth / 2.0)).add(localY.scale(bufHeight / 2.0));
		double bufWidthWorld = localX.scale(bufWidth).length();
		double bufHeightWorld = localY.scale(bufHeight).length();
		ArcFrame bufferFrame = ArcFrame.anchored(center, normal, down, bufWidthWorld, bufHeightWorld, angle);

		double[] segs = new double[WindowSurfaceGeometry.MAX_SEGMENTS * WindowSurfaceGeometry.SEG_STRIDE];
		int n = WindowSurfaceGeometry.stripWindow(bufferFrame, u0, u1, v0, v1, 0.0, segs);
		int stride = WindowSurfaceGeometry.SEG_STRIDE;
		int last = (n - 1) * stride;

		Vec3 expectTl = bufferFrame.arcPoint(u0, v0, 0.0);
		Vec3 expectBr = bufferFrame.arcPoint(u1, v1, 0.0);
		assertEquals(expectTl.x, segs[WindowSurfaceGeometry.SEG_OFF_TL], 1e-12);
		assertEquals(expectTl.y, segs[WindowSurfaceGeometry.SEG_OFF_TL + 1], 1e-12);
		assertEquals(expectTl.z, segs[WindowSurfaceGeometry.SEG_OFF_TL + 2], 1e-12);
		assertEquals(expectBr.x, segs[last + WindowSurfaceGeometry.SEG_OFF_BR], 1e-12);
		assertEquals(expectBr.y, segs[last + WindowSurfaceGeometry.SEG_OFF_BR + 1], 1e-12);
		assertEquals(expectBr.z, segs[last + WindowSurfaceGeometry.SEG_OFF_BR + 2], 1e-12);

		// 子弧段局部 U 0→1，渲染层 remap 回整纹理 [u0,u1]
		assertEquals(0.0, segs[WindowSurfaceGeometry.SEG_OFF_U0], 1e-12);
		assertEquals(1.0, segs[last + WindowSurfaceGeometry.SEG_OFF_U1], 1e-12);
		assertEquals(u0, RenderUtils.remapCurvedCropU((float) segs[WindowSurfaceGeometry.SEG_OFF_U0], (float) u0, (float) u1), 1e-7f);
		assertEquals(u1, RenderUtils.remapCurvedCropU((float) segs[last + WindowSurfaceGeometry.SEG_OFF_U1], (float) u0, (float) u1), 1e-7f);

		// 未覆盖时策略返回 null（identity），仍走 buffer 弧（宽度≠geometry 弧帧）
		assertNull(logical(0, 0, "auto", 1024, 647));
		ArcFrame geometryFrame = WindowDisplay.logicalArcFrame(
				localX, localY, normal, down, 1024, 647, angle);
		assertTrue(bufferFrame.width() > geometryFrame.width(),
				"buffer 弧帧宽含 CSD 阴影（1076 > 1024），旧路径不得被逻辑帧替换");
	}
}
