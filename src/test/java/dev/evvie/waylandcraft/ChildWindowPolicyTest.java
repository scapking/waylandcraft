package dev.evvie.waylandcraft;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import dev.evvie.waylandcraft.ChildWindowPolicy.Candidate;
import dev.evvie.waylandcraft.ChildWindowPolicy.FollowResult;
import dev.evvie.waylandcraft.ChildWindowPolicy.Placement;
import dev.evvie.waylandcraft.render.WindowSurfaceGeometry;
import net.minecraft.world.phys.Vec3;

/**
 * v1.6.4 任务2 + 追加双方案纯函数测试：auto-child 判定真值表、初始摆放
 * （above/left/right/auto + overlay 兼容别名 + 多子窗堆叠 + 曲面矢高安全余量
 * 与曲面无关性）、父窗刚性跟随 delta（平移/旋转/跨 ±180° 环绕/父不变零漂移/
 * 用户拖拽偏移保留）、物品过滤。
 */
class ChildWindowPolicyTest {

	private static Candidate cand(long handle, long parent, boolean parentExists, boolean parentDisplay,
			boolean mapped, boolean alreadyAuto, boolean hidden) {
		return new Candidate(handle, parent, parentExists, parentDisplay, mapped, alreadyAuto, hidden);
	}

	@Test
	@DisplayName("auto-child 判定：父存在且有 display、子 mapped、未处理、未隐藏 → true")
	void autoCreateAllConditionsMet() {
		assertTrue(ChildWindowPolicy.shouldAutoCreateChild(
				cand(0x20, 0x10, true, true, true, false, false)));
	}

	@Test
	@DisplayName("auto-child 判定：无父/自父/父不存在/父无 display/未 mapped/已处理/用户隐藏 全部 false")
	void autoCreateRejectsEveryMissingCondition() {
		assertFalse(ChildWindowPolicy.shouldAutoCreateChild(null));
		assertFalse(ChildWindowPolicy.shouldAutoCreateChild(cand(0, 0x10, true, true, true, false, false)), "handle=0");
		assertFalse(ChildWindowPolicy.shouldAutoCreateChild(cand(0x20, 0, true, true, true, false, false)), "无父");
		assertFalse(ChildWindowPolicy.shouldAutoCreateChild(cand(0x20, 0x20, true, true, true, false, false)), "自父防御");
		assertFalse(ChildWindowPolicy.shouldAutoCreateChild(cand(0x20, 0x10, false, true, true, false, false)), "父已关闭");
		assertFalse(ChildWindowPolicy.shouldAutoCreateChild(cand(0x20, 0x10, true, false, true, false, false)), "父未显示→回退物品");
		assertFalse(ChildWindowPolicy.shouldAutoCreateChild(cand(0x20, 0x10, true, true, false, false, false)), "未 mapped");
		assertFalse(ChildWindowPolicy.shouldAutoCreateChild(cand(0x20, 0x10, true, true, true, true, false)), "已 auto-child 不重复");
		assertFalse(ChildWindowPolicy.shouldAutoCreateChild(cand(0x20, 0x10, true, true, true, false, true)), "/wl hide 尊重隐藏");
	}

	@Test
	@DisplayName("默认/above 摆位：父窗正上方同 x/z，Y = 父半高 + 0.40 间距 + 子半高（世界方块计）")
	void defaultPlacementAbove() {
		Vec3 pivot = new Vec3(1, 2, 3);
		Vec3 normal = new Vec3(0, 0, 1);
		Vec3 right = new Vec3(1, 0, 0);
		Vec3 down = new Vec3(0, -1, 0);
		// 父宽 4 高 2、子宽 2 高 1，间距 PLACE_GAP=0.40 → lift = 1 + 0.40 + 0.5 = 1.90
		double expectedY = 2.0 + 2.0 / 2.0 + ChildWindowPolicy.PLACE_GAP + 1.0 / 2.0;
		Vec3 got = ChildWindowPolicy.placeChild(Placement.ABOVE,
				pivot, normal, right, down, 4.0, 2.0, 2.0, 1.0, 0);
		assertEquals(1.0, got.x, 1e-9, "above 同父 x");
		assertEquals(expectedY, got.y, 1e-9);
		assertEquals(3.0, got.z, 1e-9, "above 同父 z");
		// v1.6.9：垂直净间距固定 0.40 格（用户反馈"距离下面的窗口 0.4 个方块"）
		assertEquals(0.40, ChildWindowPolicy.PLACE_GAP, 1e-12);
		// 默认模式（null）与显式 above 完全一致：垂直上方堆叠、0.40 格间距
		assertEquals("above", ChildWindowPolicy.DEFAULT_PLACEMENT);
		Vec3 defaultGot = ChildWindowPolicy.placeChild(null,
				pivot, normal, right, down, 4.0, 2.0, 2.0, 1.0, 0);
		assertEquals(got, defaultGot);
		assertEquals(pivot.x, defaultGot.x, 1e-9);
		assertEquals(pivot.z, defaultGot.z, 1e-9);
		assertEquals(expectedY, defaultGot.y, 1e-9);
		// AUTO 且窄子窗（< 父宽×0.6）同样落 above（显式 auto 语义保留）
		assertEquals(got, ChildWindowPolicy.placeChild(Placement.AUTO,
				pivot, normal, right, down, 4.0, 2.0, 2.0, 1.0, 0));
	}

	@Test
	@DisplayName("v1.6.9 overlay 兼容别名：与 above 完全一致（父窗正上方垂直堆叠，同 x/z、0.40 间距，不再居中重合）")
	void overlayPlacementBehavesAsAbove() {
		Vec3 pivot = new Vec3(1, 2, 3);
		Vec3 normal = new Vec3(0, 0, 1);
		Vec3 right = new Vec3(1, 0, 0);
		Vec3 down = new Vec3(0, -1, 0);
		Vec3 above = ChildWindowPolicy.placeChild(Placement.ABOVE,
				pivot, normal, right, down, 4.0, 2.0, 2.0, 1.0, 0, 0.0);
		Vec3 first = ChildWindowPolicy.placeChild(Placement.OVERLAY,
				pivot, normal, right, down, 4.0, 2.0, 2.0, 1.0, 0, 0.0);
		assertEquals(above, first, "overlay 兼容别名必须与 above 逐值一致");
		assertEquals(pivot.x, first.x, 1e-9);
		assertEquals(pivot.z, first.z, 1e-9, "不再沿法线偏移/与父窗重合");
		assertEquals(pivot.y + 2.0 / 2.0 + 0.40 + 1.0 / 2.0, first.y, 1e-9);
		// 多子窗按 siblingIndex 垂直逐层堆叠（每层多抬 子高+0.40）；负数/0 同层
		Vec3 second = ChildWindowPolicy.placeChild(Placement.OVERLAY,
				pivot, normal, right, down, 4.0, 2.0, 2.0, 1.0, 1, 0.0);
		assertEquals(first.y + 1.0 + 0.40, second.y, 1e-9);
		assertEquals(first.x, second.x, 1e-9);
		assertEquals(first.z, second.z, 1e-9);
		assertEquals(first, ChildWindowPolicy.placeChild(Placement.OVERLAY,
				pivot, normal, right, down, 4.0, 2.0, 2.0, 1.0, -2, 0.0));
		// 父窗法线倾斜/曲面角不影响：overlay 兼容仍固定世界 +Y 抬升
		Vec3 tiltedNormal = new Vec3(0.3, 0.4, 0.8).normalize();
		Vec3 tilted = ChildWindowPolicy.placeChild(Placement.OVERLAY,
				pivot, tiltedNormal, right, down, 4.0, 2.0, 2.0, 1.0, 0, 45.0);
		assertEquals(first, tilted);
		// 显式解析：OVERLAY 兼容归一为 ABOVE；null 默认同样 ABOVE
		assertEquals(Placement.ABOVE, ChildWindowPolicy.resolvePlacement(Placement.OVERLAY, 10.0, 6.0, 45.0));
		assertEquals(Placement.ABOVE, ChildWindowPolicy.resolvePlacement(null, 10.0, 6.0, 45.0));
	}

	@Test
	@DisplayName("above 曲面兼容：固定世界 +Y 抬升，与曲面角/父窗倾斜法线无关（不按矢高后移中心混算）")
	void abovePlacementIsCurveIndependent() {
		Vec3 pivot = new Vec3(1, 2, 3);
		Vec3 normal = new Vec3(0, 0, 1);
		Vec3 right = new Vec3(1, 0, 0);
		Vec3 down = new Vec3(0, -1, 0);
		Vec3 flat = ChildWindowPolicy.placeChild(Placement.ABOVE,
				pivot, normal, right, down, 4.0, 2.0, 2.0, 1.0, 0, 0.0);
		// 45° 曲面核心父窗（等距补偿后弧中心后移 s、边缘钉回原平面）：above 仍用 pivot+世界半高，
		// 不读取 sagitta，也不读弧面顶点 → 坐标与平面逐值一致（父窗顶边高度不变，不重叠不悬空）。
		Vec3 curved = ChildWindowPolicy.placeChild(Placement.ABOVE,
				pivot, normal, right, down, 4.0, 2.0, 2.0, 1.0, 0, 45.0);
		assertEquals(flat, curved);
		assertEquals(pivot.x, curved.x, 1e-12);
		assertEquals(pivot.z, curved.z, 1e-12);
		assertTrue(curved.y > pivot.y + 2.0 / 2.0, "子窗底高于父窗顶 + 间距");
		// 即使法线/下向量带非竖直分量，above 也只沿世界 +Y（曲面/透视不影响垂直摆位）
		Vec3 skewed = ChildWindowPolicy.placeChild(Placement.ABOVE,
				pivot, new Vec3(0.3, 0.4, 0.8).normalize(), right,
				new Vec3(0.5, -0.5, 0.0).normalize(), 4.0, 2.0, 2.0, 1.0, 0, 90.0);
		assertEquals(flat, skewed);
	}

	@Test
	@DisplayName("left/right 摆位：父中心 ± right×(父半宽+间距+子半宽)，Y 与父中心同高")
	void leftAndRightPlacementSameHeight() {
		Vec3 pivot = new Vec3(1, 2, 3);
		Vec3 normal = new Vec3(0, 0, 1);
		Vec3 right = new Vec3(1, 0, 0);
		Vec3 down = new Vec3(0, -1, 0);
		// 父宽 4、子宽 2，间距 0.40 → 3.40
		double offset = 4.0 / 2.0 + ChildWindowPolicy.PLACE_GAP + 2.0 / 2.0;
		Vec3 rightGot = ChildWindowPolicy.placeChild(Placement.RIGHT,
				pivot, normal, right, down, 4.0, 2.0, 2.0, 1.0, 0);
		assertEquals(1.0 + offset, rightGot.x, 1e-9);
		assertEquals(2.0, rightGot.y, 1e-9, "同父窗中心高度");
		assertEquals(3.0, rightGot.z, 1e-9);
		Vec3 leftGot = ChildWindowPolicy.placeChild(Placement.LEFT,
				pivot, normal, right, down, 4.0, 2.0, 2.0, 1.0, 0);
		assertEquals(1.0 - offset, leftGot.x, 1e-9);
		assertEquals(2.0, leftGot.y, 1e-9);
		assertEquals(3.0, leftGot.z, 1e-9);
		// 旋转父窗：right = (0,0,-1)（normal=(1,0,0), down=(0,-1,0) 的 cross）
		Vec3 rotatedRight = new Vec3(0, 0, -1);
		Vec3 rotated = ChildWindowPolicy.placeChild(Placement.RIGHT,
				pivot, new Vec3(1, 0, 0), rotatedRight, down, 4.0, 2.0, 2.0, 1.0, 0);
		assertEquals(1.0, rotated.x, 1e-9);
		assertEquals(2.0, rotated.y, 1e-9);
		assertEquals(3.0 - offset, rotated.z, 1e-9);
	}

	@Test
	@DisplayName("多子窗堆叠 above：siblingIndex 0/1/2 每层多抬 1×(子高+间距)")
	void aboveSiblingStacking() {
		Vec3 pivot = new Vec3(0, 2, 0);
		Vec3 normal = new Vec3(0, 0, 1);
		Vec3 right = new Vec3(1, 0, 0);
		Vec3 down = new Vec3(0, -1, 0);
		double base = 2.0 / 2.0 + ChildWindowPolicy.PLACE_GAP + 1.0 / 2.0; // 1.90
		double step = 1.0 + ChildWindowPolicy.PLACE_GAP;                   // 1.40
		for(int i = 0; i < 3; i++) {
			Vec3 got = ChildWindowPolicy.placeChild(Placement.ABOVE,
					pivot, normal, right, down, 4.0, 2.0, 2.0, 1.0, i);
			assertEquals(0.0, got.x, 1e-12);
			assertEquals(2.0 + base + i * step, got.y, 1e-9, "index=" + i);
			assertEquals(0.0, got.z, 1e-12);
		}
		// 负 siblingIndex 防御性按 0 处理
		assertEquals(ChildWindowPolicy.placeChild(Placement.ABOVE, pivot, normal, right, down, 4.0, 2.0, 2.0, 1.0, 0),
				ChildWindowPolicy.placeChild(Placement.ABOVE, pivot, normal, right, down, 4.0, 2.0, 2.0, 1.0, -3));
	}

	@Test
	@DisplayName("多子窗堆叠 left/right：siblingIndex 0/1/2 每个多偏 1×(子宽+间距)，同高度")
	void sideSiblingStacking() {
		Vec3 pivot = new Vec3(0, 2, 0);
		Vec3 normal = new Vec3(0, 0, 1);
		Vec3 right = new Vec3(1, 0, 0);
		Vec3 down = new Vec3(0, -1, 0);
		double base = 4.0 / 2.0 + ChildWindowPolicy.PLACE_GAP + 2.0 / 2.0; // 3.40
		double step = 2.0 + ChildWindowPolicy.PLACE_GAP;                   // 2.40
		for(int i = 0; i < 3; i++) {
			Vec3 r = ChildWindowPolicy.placeChild(Placement.RIGHT,
					pivot, normal, right, down, 4.0, 2.0, 2.0, 1.0, i);
			Vec3 l = ChildWindowPolicy.placeChild(Placement.LEFT,
					pivot, normal, right, down, 4.0, 2.0, 2.0, 1.0, i);
			double expected = base + i * step;
			assertEquals(expected, r.x, 1e-9, "right index=" + i);
			assertEquals(-expected, l.x, 1e-9, "left index=" + i);
			assertEquals(2.0, r.y, 1e-9);
			assertEquals(2.0, l.y, 1e-9);
		}
	}

	@Test
	@DisplayName("siblingIndex 计数：同父已存在 auto-child 数量（按创建顺序值集合），忽略其它父/0")
	void nextSiblingIndexCountsSameParent() {
		List<Long> creationOrderParents = Arrays.asList(0x10L, 0x20L, 0x10L, 0x30L, 0x10L);
		assertEquals(3, ChildWindowPolicy.nextSiblingIndex(creationOrderParents, 0x10L));
		assertEquals(1, ChildWindowPolicy.nextSiblingIndex(creationOrderParents, 0x20L));
		assertEquals(0, ChildWindowPolicy.nextSiblingIndex(creationOrderParents, 0x99L));
		assertEquals(0, ChildWindowPolicy.nextSiblingIndex(creationOrderParents, 0L));
		assertEquals(0, ChildWindowPolicy.nextSiblingIndex(null, 0x10L));
		assertEquals(0, ChildWindowPolicy.nextSiblingIndex(List.of(), 0x10L));
	}

	@Test
	@DisplayName("auto 启发式：子宽≥父宽×0.6→右，否则上；父窗处于曲面核心时优先上")
	void autoPlacementHeuristic() {
		// 父宽 10：子宽 6.0 恰在阈值 → RIGHT；5.99 → ABOVE
		assertEquals(Placement.RIGHT, ChildWindowPolicy.resolvePlacement(Placement.AUTO, 10.0, 6.0));
		assertEquals(Placement.ABOVE, ChildWindowPolicy.resolvePlacement(Placement.AUTO, 10.0, 5.99));
		// 父窗当前曲面核心（曲面角 >0）→ 即使宽子窗也优先 ABOVE，避免弧面左右压叠
		assertEquals(Placement.ABOVE, ChildWindowPolicy.resolvePlacement(Placement.AUTO, 10.0, 6.0, 45.0));
		assertEquals(Placement.RIGHT, ChildWindowPolicy.resolvePlacement(Placement.AUTO, 10.0, 6.0, 0.0));
		// 显式 left/right/above 不被 auto 启发式改写
		assertEquals(Placement.LEFT, ChildWindowPolicy.resolvePlacement(Placement.LEFT, 10.0, 6.0, 45.0));
		assertEquals(Placement.RIGHT, ChildWindowPolicy.resolvePlacement(Placement.RIGHT, 10.0, 6.0, 45.0));
		// placeChild(AUTO, ...) 实际落点：阈值以上在右、阈值以下在上；曲面核心父窗落上方
		Vec3 pivot = new Vec3(0, 0, 0);
		Vec3 normal = new Vec3(0, 0, 1);
		Vec3 right = new Vec3(1, 0, 0);
		Vec3 down = new Vec3(0, -1, 0);
		// parentW=10,parentH=8,childW=6,childH=2：right offset = 5+0.4+3 = 8.4
		Vec3 side = ChildWindowPolicy.placeChild(Placement.AUTO,
				pivot, normal, right, down, 10.0, 8.0, 6.0, 2.0, 0, 0.0);
		assertEquals(8.4, side.x, 1e-9);
		assertEquals(0.0, side.y, 1e-9);
		// 曲面核心父窗（45°）：above lift = 4+0.4+1 = 5.4，且不再叠加 sagitta
		Vec3 over = ChildWindowPolicy.placeChild(Placement.AUTO,
				pivot, normal, right, down, 10.0, 8.0, 6.0, 2.0, 0, 45.0);
		assertEquals(0.0, over.x, 1e-12);
		assertEquals(5.4, over.y, 1e-9);
		assertEquals(0.0, over.z, 1e-12);
		// 窄子窗（6 → 5）平面下也落 above：lift = 4+0.4+1 = 5.4（childH 2）
		Vec3 small = ChildWindowPolicy.placeChild(Placement.AUTO,
				pivot, normal, right, down, 10.0, 8.0, 5.0, 2.0, 0, 0.0);
		assertEquals(0.0, small.x, 1e-12);
		assertEquals(5.4, small.y, 1e-9);
	}

	@Test
	@DisplayName("left/right 曲面安全余量：额外 ≥ sagitta(父世界宽, 曲面角)，flat/非法角余量 0")
	void curvedSideMarginUsesSagitta() {
		double parentW = 4.0;
		double angle = 45.0;
		double sagitta = WindowSurfaceGeometry.sagitta(parentW, angle);
		assertTrue(sagitta > 0.0);
		assertEquals(sagitta, ChildWindowPolicy.curvedSideMargin(parentW, angle), 1e-12);
		assertEquals(0.0, ChildWindowPolicy.curvedSideMargin(parentW, 0.0), 0.0);
		assertEquals(0.0, ChildWindowPolicy.curvedSideMargin(parentW, -10.0), 0.0);
		assertEquals(0.0, ChildWindowPolicy.curvedSideMargin(parentW, Double.NaN), 0.0);
		assertEquals(WindowSurfaceGeometry.sagitta(parentW, 120.0),
				ChildWindowPolicy.curvedSideMargin(parentW, 180.0), 1e-12, "角度上限按 sagitta 既有 clamp");
		// 父子窗宽各 4/2：flat offset=3.4；45° 曲面额外 sagitta；LEFT/RIGHT 对称
		Vec3 pivot = new Vec3(0, 0, 0);
		Vec3 normal = new Vec3(0, 0, 1);
		Vec3 right = new Vec3(1, 0, 0);
		Vec3 down = new Vec3(0, -1, 0);
		double flatOffset = 4.0 / 2.0 + ChildWindowPolicy.PLACE_GAP + 2.0 / 2.0;
		Vec3 flatRight = ChildWindowPolicy.placeChild(Placement.RIGHT,
				pivot, normal, right, down, parentW, 2.0, 2.0, 1.0, 0, 0.0);
		Vec3 curvedRight = ChildWindowPolicy.placeChild(Placement.RIGHT,
				pivot, normal, right, down, parentW, 2.0, 2.0, 1.0, 0, angle);
		Vec3 curvedLeft = ChildWindowPolicy.placeChild(Placement.LEFT,
				pivot, normal, right, down, parentW, 2.0, 2.0, 1.0, 0, angle);
		assertEquals(flatOffset, flatRight.x, 1e-9);
		assertEquals(flatOffset + sagitta, curvedRight.x, 1e-9);
		assertEquals(-(flatOffset + sagitta), curvedLeft.x, 1e-9);
		assertEquals(0.0, curvedRight.y, 1e-9);
		assertEquals(0.0, curvedLeft.y, 0.0);
		// 多子窗时 sagitta 只加在父-首子之间一次，后续子窗按 (子宽+间距) 步进
		Vec3 curvedRight1 = ChildWindowPolicy.placeChild(Placement.RIGHT,
				pivot, normal, right, down, parentW, 2.0, 2.0, 1.0, 1, angle);
		assertEquals(flatOffset + sagitta + (2.0 + ChildWindowPolicy.PLACE_GAP), curvedRight1.x, 1e-9);
	}

	@Test
	@DisplayName("像素→方块换算：dimensionBlocks = px × pixelScale × viewScale（与 localX/clampVertical 同口径）")
	void dimensionBlocksConversion() {
		assertEquals(1.0, ChildWindowPolicy.dimensionBlocks(500, 1.0 / 500, 1.0), 1e-12);
		assertEquals(2.0, ChildWindowPolicy.dimensionBlocks(500, 1.0 / 500, 2.0), 1e-12);
		assertEquals(0.5, ChildWindowPolicy.dimensionBlocks(500, 1.0 / 500, 0.5), 1e-12);
		assertEquals(4.32, ChildWindowPolicy.dimensionBlocks(1080, 1.0 / 500, 2.0), 1e-12);
		// 尺寸差异直接进入摆位量：宽 1000px@500ppb,scale1 = 2 格；高 500px = 1 格
		double parentW = ChildWindowPolicy.dimensionBlocks(1000, 1.0 / 500, 1.0);
		double parentH = ChildWindowPolicy.dimensionBlocks(500, 1.0 / 500, 1.0);
		Vec3 got = ChildWindowPolicy.placeChild(Placement.ABOVE,
				new Vec3(0, 0, 0), new Vec3(0, 0, 1), new Vec3(1, 0, 0), new Vec3(0, -1, 0),
				parentW, parentH, parentW, parentH, 0);
		// 0.5 + 0.4 + 0.5 = 1.4
		assertEquals(1.4, got.y, 1e-9);
	}

	@Test
	@DisplayName("摆位字符串规范化：overlay|above|left|right|auto（大小写/空白容错），非法/空白/null 回退 above")
	void normalizeAndParsePlacement() {
		assertEquals("overlay", ChildWindowPolicy.normalizePlacement("overlay"));
		assertEquals("above", ChildWindowPolicy.normalizePlacement("above"));
		assertEquals("left", ChildWindowPolicy.normalizePlacement("left"));
		assertEquals("right", ChildWindowPolicy.normalizePlacement("right"));
		assertEquals("auto", ChildWindowPolicy.normalizePlacement("auto"));
		assertEquals("left", ChildWindowPolicy.normalizePlacement("  LEFT "));
		assertEquals("auto", ChildWindowPolicy.normalizePlacement("Auto\n"));
		assertEquals("overlay", ChildWindowPolicy.normalizePlacement("  OVERLAY "));
		assertEquals("above", ChildWindowPolicy.normalizePlacement("garbage"));
		assertEquals("above", ChildWindowPolicy.normalizePlacement(""));
		assertEquals("above", ChildWindowPolicy.normalizePlacement("   "));
		assertEquals("above", ChildWindowPolicy.normalizePlacement(null));
		assertEquals(Placement.OVERLAY, Placement.fromId("overlay"));
		assertEquals(Placement.RIGHT, Placement.fromId("right"));
		assertEquals(Placement.AUTO, Placement.fromId(" auto "));
		assertEquals(null, Placement.fromId("top"));
		assertEquals(null, Placement.fromId(null));
		assertEquals(Placement.ABOVE, ChildWindowPolicy.resolvePlacement(null, 4.0, 2.0));
		assertEquals("overlay", ChildWindowPolicy.PLACEMENT_OVERLAY);
		assertEquals("above", ChildWindowPolicy.PLACEMENT_ABOVE);
		assertEquals("left", ChildWindowPolicy.PLACEMENT_LEFT);
		assertEquals("right", ChildWindowPolicy.PLACEMENT_RIGHT);
		assertEquals("auto", ChildWindowPolicy.PLACEMENT_AUTO);
		assertEquals("above", ChildWindowPolicy.DEFAULT_PLACEMENT);
	}

	@Test
	@DisplayName("跟随：父平移 → 子平移同 delta，yaw 不变；父不动 → 原样返回（零漂移）")
	void followTranslationAndNoop() {
		FollowResult moved = ChildWindowPolicy.followParent(
				new Vec3(1, 71, 2), 30.0,
				new Vec3(0, 70, 0), 30.0,
				new Vec3(2, 70, -3), 30.0);
		assertEquals(3.0, moved.pivot().x, 1e-9);
		assertEquals(71.0, moved.pivot().y, 1e-9);
		assertEquals(-1.0, moved.pivot().z, 1e-9);
		assertEquals(30.0, moved.yawDeg(), 1e-9);

		Vec3 child = new Vec3(5, 6, 7);
		FollowResult same = ChildWindowPolicy.followParent(child, -12.0,
				new Vec3(1, 2, 3), 45.0, new Vec3(1, 2, 3), 45.0);
		assertEquals(child, same.pivot(), "父未变不得引入浮点漂移");
		assertEquals(-12.0, same.yawDeg(), 0.0);
	}

	@Test
	@DisplayName("跟随：父绕 Y 旋转 90° → 子相对偏移同角度旋转且子 yaw+delta")
	void followRigidRotation() {
		// 父在原点 yaw 0→90；子相对父 (+1,0,0) yaw 0。
		// rotateBy 约定 x' = x·cos + z·sin, z' = -x·sin + z·cos → (1,0)→(0,-1)。
		FollowResult r = ChildWindowPolicy.followParent(
				new Vec3(1, 0, 0), 0.0,
				new Vec3(0, 0, 0), 0.0,
				new Vec3(0, 0, 0), 90.0);
		assertEquals(0.0, r.pivot().x, 1e-9);
		assertEquals(0.0, r.pivot().y, 1e-9);
		assertEquals(-1.0, r.pivot().z, 1e-9);
		assertEquals(90.0, r.yawDeg(), 1e-9);
	}

	@Test
	@DisplayName("跟随：父 yaw 跨 ±180° 环绕（170→-170）delta=+20 而非 -340")
	void followYawWraparound() {
		assertEquals(20.0, ChildWindowPolicy.wrapYawDeg(-170.0 - 170.0), 1e-9);
		assertEquals(-20.0, ChildWindowPolicy.wrapYawDeg(170.0 - (-170.0)), 1e-9);
		assertEquals(0.0, ChildWindowPolicy.wrapYawDeg(Double.NaN), 0.0);

		FollowResult r = ChildWindowPolicy.followParent(
				new Vec3(1, 0, 0), 0.0,
				new Vec3(0, 0, 0), 170.0,
				new Vec3(0, 0, 0), -170.0);
		// +20° 旋转：cos20≈0.9397, sin20≈0.342 → x=0.9397, z=-0.342
		assertEquals(Math.cos(Math.toRadians(20)), r.pivot().x, 1e-9);
		assertEquals(-Math.sin(Math.toRadians(20)), r.pivot().z, 1e-9);
		assertEquals(20.0, r.yawDeg(), 1e-9);
	}

	@Test
	@DisplayName("跟随：用户单独拖拽子窗后的相对偏移保留（只叠加父窗后续 delta）")
	void userDraggedChildOffsetPreserved() {
		// 父移动 delta (0,0,+1)；用户已把子窗从初始位拖到 (5,70,0)
		FollowResult r = ChildWindowPolicy.followParent(
				new Vec3(5, 70, 0), 10.0,
				new Vec3(0, 70, 0), 0.0,
				new Vec3(0, 70, 1), 0.0);
		assertEquals(5.0, r.pivot().x, 1e-9);
		assertEquals(70.0, r.pivot().y, 1e-9);
		assertEquals(1.0, r.pivot().z, 1e-9);
		assertEquals(10.0, r.yawDeg(), 1e-9);
	}

	@Test
	@DisplayName("物品过滤：auto-child（含当帧新判定）被排除，父窗/普通窗保留；null 安全")
	void itemGiveFiltering() {
		List<Long> mapped = Arrays.asList(0x10L, 0x20L, 0x30L, 0x40L);
		List<Long> filtered = ChildWindowPolicy.filterItemGiveTargets(
				mapped, Long::longValue, Set.of(0x20L, 0x30L));
		assertEquals(List.of(0x10L, 0x40L), filtered);
		// 空集合/null 集合不改变候选
		assertEquals(mapped, ChildWindowPolicy.filterItemGiveTargets(mapped, Long::longValue, Set.of()));
		assertEquals(mapped, ChildWindowPolicy.filterItemGiveTargets(mapped, Long::longValue, null));
		// null 输入返回空列表，不抛
		assertTrue(ChildWindowPolicy.filterItemGiveTargets(null, Long::longValue, Set.of(1L)).isEmpty());
	}
}
