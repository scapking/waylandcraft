package dev.evvie.waylandcraft.render;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import dev.evvie.waylandcraft.WindowAimMap;
import dev.evvie.waylandcraft.math.WorldPlane;
import net.minecraft.world.phys.Vec3;

/**
 * v1.6 曲面/直屏共享纯几何真值表。
 *
 * 统一测试帧（与渲染/命中调用方口径一致）：
 * center C=(1,2,3)，normal=+Z（指向观看者），down=−Y（向下），
 * right = normal×down = +X；宽 W=8（世界单位=像素×pixelScale×viewScale），
 * 高 H=4。
 *
 * 红线：angle=0 与现行四边形路径逐值等价（quadStrip flat 退化四角/深度，
 * hitArc flat 退化与 WorldPlane 公式同构）——既有平面行为零扰动。
 */
class WindowSurfaceGeometryTest {

	private static final Vec3 C = new Vec3(1, 2, 3);
	private static final Vec3 N = new Vec3(0, 0, 1);   // 正面法线，朝观看者
	private static final Vec3 D = new Vec3(0, -1, 0);  // 向下
	private static final double W = 8.0;
	private static final double H = 4.0;

	private static final int STRIDE = WindowSurfaceGeometry.SEG_STRIDE;

	private static double[] newBuf() {
		return new double[WindowSurfaceGeometry.MAX_SEGMENTS * STRIDE];
	}

	private static Vec3 corner(double[] out, int seg, int off) {
		return new Vec3(out[seg * STRIDE + off], out[seg * STRIDE + off + 1], out[seg * STRIDE + off + 2]);
	}

	private static double u0(double[] out, int seg) { return out[seg * STRIDE + WindowSurfaceGeometry.SEG_OFF_U0]; }
	private static double u1(double[] out, int seg) { return out[seg * STRIDE + WindowSurfaceGeometry.SEG_OFF_U1]; }

	// ===== 半径/段数公式 =====

	@Test
	@DisplayName("半径公式数值锚点：R = width/θ_rad（半圆 π 半径 1；100° 宽 100 → 180/π）")
	void radiusAnchors() {
		// 弧长 = width：180° 半圆弧长 πR = width → width=π 时 R=1（精确）
		assertEquals(1.0, WindowSurfaceGeometry.radius(Math.PI, 180.0), 1e-12);
		assertEquals(180.0 / Math.PI, WindowSurfaceGeometry.radius(100.0, 100.0), 1e-12);
		// flat = 零曲率极限
		assertEquals(Double.POSITIVE_INFINITY, WindowSurfaceGeometry.radius(100, 0));
		assertEquals(Double.POSITIVE_INFINITY, WindowSurfaceGeometry.radius(100, -5));
	}

	@Test
	@DisplayName("段数公式 N=clamp(round(θ/10),4,12)：边界 40→4、45→5、90→9、120→12、200→12")
	void segmentsFormula() {
		assertEquals(4, WindowSurfaceGeometry.segments(0));
		assertEquals(4, WindowSurfaceGeometry.segments(44));     // round(4.4)=4
		assertEquals(5, WindowSurfaceGeometry.segments(45));     // round(4.5)=5（每段恰 9°≤10°）
		assertEquals(9, WindowSurfaceGeometry.segments(90));
		assertEquals(12, WindowSurfaceGeometry.segments(119));
		assertEquals(12, WindowSurfaceGeometry.segments(120));
		assertEquals(12, WindowSurfaceGeometry.segments(200));   // 钳上限
		assertEquals(4, WindowSurfaceGeometry.segments(-30));    // 负角钳下限
		assertEquals(4, WindowSurfaceGeometry.segments(Double.NaN));
	}

	@Test
	@DisplayName("角度防御钳制：NaN/负→0（flat），120 封顶")
	void clampAngleDefense() {
		assertEquals(0.0, WindowSurfaceGeometry.clampAngle(Double.NaN), 0.0);
		assertEquals(0.0, WindowSurfaceGeometry.clampAngle(-5.0), 0.0);
		assertEquals(0.0, WindowSurfaceGeometry.clampAngle(0.0), 0.0);
		assertEquals(60.0, WindowSurfaceGeometry.clampAngle(60.0), 1e-12);
		assertEquals(120.0, WindowSurfaceGeometry.clampAngle(150.0), 1e-12);
	}

	// ===== quadStrip =====

	@Test
	@DisplayName("红线：angle=0 的 quadStrip 退化四角与现行单 quad 逐值等价（深度恒 0、端点 u=0/1）")
	void flatStripEqualsQuadRedLine() {
		double[] out = newBuf();
		int n = WindowSurfaceGeometry.quadStrip(C, N, D, W, H, 0.0, out);
		assertEquals(WindowSurfaceGeometry.segments(0), n);

		// 现行 flat 四边形（WindowDisplay.render）：tl = c − right·W/2 − down·H/2…
		Vec3 rgt = N.cross(D);
		Vec3 tl0 = C.add(rgt.scale(-W / 2)).add(D.scale(-H / 2)); // (−3, 4, 3)
		Vec3 bl0 = tl0.add(D.scale(H));                            // (−3, 0, 3)
		Vec3 brN = C.add(rgt.scale(W / 2)).add(D.scale(H / 2));    // (5, 0, 3)
		Vec3 trN = C.add(rgt.scale(W / 2)).add(D.scale(-H / 2));   // (5, 4, 3)

		Vec3 sTl0 = corner(out, 0, WindowSurfaceGeometry.SEG_OFF_TL);
		Vec3 sBl0 = corner(out, 0, WindowSurfaceGeometry.SEG_OFF_BL);
		Vec3 sBrN = corner(out, n - 1, WindowSurfaceGeometry.SEG_OFF_BR);
		Vec3 sTrN = corner(out, n - 1, WindowSurfaceGeometry.SEG_OFF_TR);
		assertEquals(tl0.x, sTl0.x, 1e-12); assertEquals(tl0.y, sTl0.y, 1e-12); assertEquals(tl0.z, sTl0.z, 1e-12);
		assertEquals(bl0.x, sBl0.x, 1e-12); assertEquals(bl0.y, sBl0.y, 1e-12); assertEquals(bl0.z, sBl0.z, 1e-12);
		assertEquals(brN.x, sBrN.x, 1e-12); assertEquals(brN.y, sBrN.y, 1e-12); assertEquals(brN.z, sBrN.z, 1e-12);
		assertEquals(trN.x, sTrN.x, 1e-12); assertEquals(trN.y, sTrN.y, 1e-12); assertEquals(trN.z, sTrN.z, 1e-12);

		// 深度恒 0：所有角 z ≡ 3（原平面位置）
		for(int i = 0; i < n; i++) {
			for(int off : new int[]{WindowSurfaceGeometry.SEG_OFF_TL, WindowSurfaceGeometry.SEG_OFF_BL,
					WindowSurfaceGeometry.SEG_OFF_BR, WindowSurfaceGeometry.SEG_OFF_TR}) {
				assertEquals(3.0, corner(out, i, off).z, 1e-12, "flat 段 " + i + " 不应有任何包绕深度");
			}
		}
		// u 端点与连续
		assertEquals(0.0, u0(out, 0), 1e-12);
		assertEquals(1.0, u1(out, n - 1), 1e-12);
	}

	@ParameterizedTest(name = "θ={0}°")
	@DisplayName("曲面段：u 线性单调、端点 0/1、相邻段共用边界 u 与几何")
	@ValueSource(doubles = {10, 45, 90, 120})
	void stripUMonotonicAndContinuous(double angle) {
		double[] out = newBuf();
		int n = WindowSurfaceGeometry.quadStrip(C, N, D, W, H, angle, out);
		assertEquals(WindowSurfaceGeometry.segments(angle), n);
		assertEquals(0.0, u0(out, 0), 1e-12);
		assertEquals(1.0, u1(out, n - 1), 1e-12);
		Vec3 rgt = N.cross(D);
		double prevX = Double.NEGATIVE_INFINITY;
		for(int i = 0; i < n; i++) {
			if(i < n - 1) {
				assertEquals(u1(out, i), u0(out, i + 1), 1e-12, "相邻段边界 u 必须共享");
			}
			assertTrue(u1(out, i) > u0(out, i));
			// 沿窗口局部 x 升序排布（right 分量严格递增）
			Vec3 tl = corner(out, i, WindowSurfaceGeometry.SEG_OFF_TL).subtract(C);
			double x = tl.dot(rgt);
			assertTrue(x > prevX, "段 " + i + " 弧向 x 必须严格递增");
			prevX = x;
			// 竖直方向不弯：每段 tl→bl 恰沿 down、长度 H
			Vec3 bl = corner(out, i, WindowSurfaceGeometry.SEG_OFF_BL);
			Vec3 d = bl.subtract(corner(out, i, WindowSurfaceGeometry.SEG_OFF_TL));
			assertEquals(0.0, d.dot(rgt), 1e-9, "竖直不得带横向分量");
			assertEquals(H, d.length(), 1e-9);
		}
	}

	@ParameterizedTest(name = "θ={0}°")
	@DisplayName("内凹方向：边缘沿 +normal（观看者侧）包绕——边缘比中心更近前方观看者")
	@ValueSource(doubles = {10, 45, 90, 120})
	void concaveWrapsTowardViewer(double angle) {
		double[] out = newBuf();
		int n = WindowSurfaceGeometry.quadStrip(C, N, D, W, H, angle, out);

		// 深度锚点：边缘角 a=±θ/2 处 depth = R(1−cos(θ/2)) > 0（+normal 方向）
		double R = WindowSurfaceGeometry.radius(W, angle);
		double expectedDepth = R * (1.0 - Math.cos(Math.toRadians(angle) / 2.0));
		Vec3 firstTl = corner(out, 0, WindowSurfaceGeometry.SEG_OFF_TL).subtract(C);
		Vec3 lastTr = corner(out, n - 1, WindowSurfaceGeometry.SEG_OFF_TR).subtract(C);
		assertEquals(expectedDepth, firstTl.dot(N), 1e-9, "左边缘必须向观看者（+normal）弯");
		assertEquals(expectedDepth, lastTr.dot(N), 1e-9, "右边缘必须向观看者（+normal）弯");
		assertTrue(expectedDepth > 0);

		// 直观判据：对前方观看者，弯曲后的边缘比「同一局部位置的平面点」更近
		// （边缘向人包绕的本质：同 x/y、深度 0 的 flat 位置被拉近了 depth）。
		Vec3 viewer = C.add(N.scale(10));
		Vec3 rgt = N.cross(D);
		// firstTl/lastTr 已是相对 C 的局部向量；绝对弧点 = +C
		Vec3 flatE = C.add(rgt.scale(firstTl.dot(rgt))).add(D.scale(firstTl.dot(D))); // 平面原位（depth=0）
		assertTrue(viewer.distanceTo(firstTl.add(C)) < viewer.distanceTo(flatE),
				"IMAX 内凹：边缘必须比其平面原位更近观看者");

		// 弧长守恒：端点弦距 ≤ width（弯曲不拉伸内容）
		Vec3 firstBl = corner(out, 0, WindowSurfaceGeometry.SEG_OFF_BL);
		Vec3 lastBr = corner(out, n - 1, WindowSurfaceGeometry.SEG_OFF_BR);
		assertTrue(firstBl.subtract(lastBr).length() <= W + 1e-9);
	}

	// ===== hitArc =====

	@Test
	@DisplayName("hitArc 中心射线：命中 u=0.5、v=0.5、世界点=中心、dist=几何距离")
	void hitArcCenterRay() {
		double angle = 90.0;
		Vec3 viewer = C.add(new Vec3(0, 0, 10)); // 正前方 10 格
		Vec3 dir = new Vec3(0, 0, -1);           // 看向 −Z（弧中心）
		WindowSurfaceGeometry.ArcHit hit = WindowSurfaceGeometry.hitArc(viewer, dir, C, N, D, W, H, angle);
		assertNotNull(hit);
		assertEquals(0.5, hit.u(), 1e-9);
		assertEquals(0.5, hit.v(), 1e-9);
		assertEquals(1.0, hit.world().x, 1e-9); assertEquals(2.0, hit.world().y, 1e-9); assertEquals(3.0, hit.world().z, 1e-9); // = C
		assertEquals(10.0, hit.dist(), 1e-9); // 中心弧点即 C：dist == 视线距离
	}

	@ParameterizedTest(name = "a={0}°")
	@DisplayName("轴上观看者：弧上任一点距离恒为 R（IMAX 坐在轴上），角度带内/带外命中性")
	@ValueSource(doubles = {-44, -20, 0, 20, 44})
	void axisViewerDistanceIsRadius(double aDeg) {
		double angle = 90.0;
		double R = WindowSurfaceGeometry.radius(W, angle);
		double theta = Math.toRadians(angle);
		double a = Math.toRadians(aDeg);
		Vec3 axis = C.add(N.scale(R));
		// 弧点 P = K − n·R·cos a + r·R·sin a（竖直不弯，取中心高度）
		Vec3 rgt = N.cross(D);
		Vec3 p = axis.add(N.scale(-R * Math.cos(a))).add(rgt.scale(R * Math.sin(a)));
		Vec3 dir = p.subtract(axis).normalize();
		WindowSurfaceGeometry.ArcHit hit = WindowSurfaceGeometry.hitArc(axis, dir, C, N, D, W, H, angle);
		assertNotNull(hit, "带内角 " + aDeg + "° 必须命中");
		assertEquals(R, hit.dist(), 1e-9, "轴上到弧距离恒 = R（弧长不拉伸的几何本质）");
		assertEquals(a / theta + 0.5, hit.u(), 1e-9);
		assertEquals(0.5, hit.v(), 1e-9);
	}

	@Test
	@DisplayName("角度带界：θ=90 时 ±44° 命中、±46° 即 miss（越界拒绝）")
	void angularBandBounds() {
		double angle = 90.0;
		double R = WindowSurfaceGeometry.radius(W, angle);
		Vec3 axis = C.add(N.scale(R));
		Vec3 rgt = N.cross(D);
		for(double aDeg : new double[]{46, -46, 80}) {
			double a = Math.toRadians(aDeg);
			Vec3 dir = rgt.scale(Math.sin(a)).add(N.scale(-Math.cos(a))).normalize();
			assertNull(WindowSurfaceGeometry.hitArc(axis, dir, C, N, D, W, H, angle),
					"带外角 " + aDeg + "° 不得命中（弧只覆盖 θ）");
		}
	}

	@Test
	@DisplayName("掠射/高度带外：从窗口上方水平扫过 → miss（v 越界）")
	void grazingAboveTopMisses() {
		double angle = 90.0;
		Vec3 above = C.add(new Vec3(0, H / 2 + 1, 3)); // 顶边以上 1 格，前方 3 格
		Vec3 dir = new Vec3(0, 0, -1);
		assertNull(WindowSurfaceGeometry.hitArc(above, dir, C, N, D, W, H, angle));
		// 尺寸非法一律 miss
		assertNull(WindowSurfaceGeometry.hitArc(above, dir, C, N, D, 0, H, angle));
		assertNull(WindowSurfaceGeometry.hitArc(above, dir, C, N, D, W, -1, angle));
	}

	@Test
	@DisplayName("背面入射 dist 为负（与 WorldPlane 同约定，hover 的 dist≥0 过滤剔除）")
	void backsideHitHasNegativeDist() {
		double angle = 90.0;
		Vec3 behind = C.add(new Vec3(0, 0, -3));
		Vec3 dir = new Vec3(0, 0, 1); // 从背面朝弧中心
		WindowSurfaceGeometry.ArcHit hit = WindowSurfaceGeometry.hitArc(behind, dir, C, N, D, W, H, angle);
		assertNotNull(hit);
		assertEquals(0.5, hit.u(), 1e-9);
		assertTrue(hit.dist() < 0, "背面命中必须给负 dist，否则观众隔着背板也能点窗");
	}

	// ===== flat 退化红线 =====

	@Test
	@DisplayName("红线：hitArc(angle=0) 与 WorldPlane.intersect 公式逐值同构（dist 精确、u/v 还原平面坐标）")
	void flatDegenerateMatchesWorldPlane() {
		// WorldPlane 取单位基（local 坐标 = 世界单位），中心锚点 = C
		WorldPlane plane = new WorldPlane(C, N.cross(D), D, N);
		// 瞄准点取平面 z=C.z 上的带内局部像素（+C 的 z 分量已是 3，再 +3 就跑到观众平面了）
		Vec3[][] rays = {
				{C.add(new Vec3(0, 0, 10)), new Vec3(0, 0, -1)},
				{C.add(new Vec3(0, 0, 10)), p2u(C.add(new Vec3(2, 0.5, 0)), C.add(new Vec3(0, 0, 10)))},
				{C.add(new Vec3(0, 0, 10)), p2u(C.add(new Vec3(-3.9, -1.9, 0)), C.add(new Vec3(0, 0, 10)))},
		};
		for(Vec3[] ray : rays) {
			Vec3 pos = ray[0], dir = ray[1];
			WorldPlane.Intersection wp = plane.intersect(pos, dir);
			WindowSurfaceGeometry.ArcHit arc = WindowSurfaceGeometry.hitArc(pos, dir, C, N, D, W, H, 0.0);
			assertNotNull(wp);
			assertNotNull(arc, "平面带内射线曲面 flat 退化也必须命中");
			assertEquals(wp.dist(), arc.dist(), 1e-12);
			// 帧 A 局部坐标还原：g = u·W − W/2（本帧 geomOff/fbOff 均在 center 锚系）
			assertEquals(wp.local().x, arc.u() * W - W / 2, 1e-9);
			assertEquals(wp.local().y, arc.v() * H - H / 2, 1e-9);
			assertEquals(wp.world().x, arc.world().x, 1e-9);
			assertEquals(wp.world().y, arc.world().y, 1e-9);
			assertEquals(wp.world().z, arc.world().z, 1e-9);
		}

		// 带外（平面可交、矩形界外）：hitArc 按契约 miss——调用方（WindowDisplay）
		// 此时回退既有平面路径，「命中平面未命中 surface」的 miss 语义保留。
		Vec3 pos = C.add(new Vec3(0, 0, 10));
		Vec3 dir = p2u(C.add(new Vec3(9.9, 0, 0)), pos); // 指向窗口外 ~2px（平面 z 上，右缘外）
		assertNotNull(plane.intersect(pos, dir), "平面版仍相交");
		assertNull(WindowSurfaceGeometry.hitArc(pos, dir, C, N, D, W, H, 0.0), "矩形界外必须 miss");
	}

	private static Vec3 p2u(Vec3 target, Vec3 from) {
		return target.subtract(from).normalize();
	}

	// ===== 曲面 u·width ↔ 注入像素往返（WindowAimMap 回归）=====

	@Test
	@DisplayName("曲面往返：瞄准图像像素 q → hitArc → u·width 还原 q（误差<1e-8 px），fromImage 注入坐标不变")
	void curvedArcRoundTripsImagePixels() {
		double angle = 60.0;
		double bufW = 1920, bufH = 1080;
		double R = WindowSurfaceGeometry.radius(bufW, angle);
		double theta = Math.toRadians(angle);
		Vec3 rgt = N.cross(D);
		Vec3 axis = C.add(N.scale(R));
		Vec3 viewer = C.add(new Vec3(0, 0, R)); // 坐在圆柱轴上（IMAX 皇帝位）

		for(double q : new double[]{0.01 * bufW, 0.25 * bufW, 0.5 * bufW, 0.9 * bufW}) {
			for(double v0 : new double[]{0.02, 0.5, 0.98}) {
				double u0 = q / bufW;
				double a = (u0 - 0.5) * theta;
				Vec3 target = axis
						.add(N.scale(-R * Math.cos(a)))
						.add(rgt.scale(R * Math.sin(a)))
						.add(D.scale((v0 - 0.5) * bufH));
				WindowSurfaceGeometry.ArcHit hit = WindowSurfaceGeometry.hitArc(viewer, target.subtract(viewer).normalize(),
						C, N, D, bufW, bufH, angle);
				assertNotNull(hit, "皇帝位瞄准弧上像素 (" + u0 + "," + v0 + ") 必须命中");
				assertEquals(q, hit.u() * bufW, 1e-8, "u·width 必须还原图像像素 q（注入链帧 B 口径）");
				assertEquals(v0, hit.v(), 1e-9);
				// 与 WindowAimMap 的合成：还原 px 经 fromImage 与直接用 q 注入逐值一致
				assertEquals(WindowAimMap.fromImage(q, 20, 40, 2),
						WindowAimMap.fromImage(hit.u() * bufW, 20, 40, 2), 1e-6);
			}
		}
	}

	// ===== 段数×双面 quad 上界（性能锚点）=====

	@Test
	@DisplayName("120° 曲面 = 12 段（24 quad/窗双面），不超过性能预算")
	void segmentBudget() {
		assertEquals(12, WindowSurfaceGeometry.MAX_SEGMENTS);
		assertEquals(12, WindowSurfaceGeometry.segments(WindowSurfaceGeometry.MAX_ANGLE_DEG));
		double[] out = newBuf();
		// 缓冲容量必须覆盖满段数（渲染侧线程局部复用同尺寸）
		int n = WindowSurfaceGeometry.quadStrip(C, N, D, W, H, WindowSurfaceGeometry.MAX_ANGLE_DEG, out);
		assertEquals(n, 12);
		assertTrue(n * STRIDE <= out.length);
	}
}
