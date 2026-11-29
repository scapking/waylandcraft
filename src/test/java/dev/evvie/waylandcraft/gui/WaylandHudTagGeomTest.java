package dev.evvie.waylandcraft.gui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * B2/B3 HUD 纯几何函数证明（issue7 提示仍嫌大 / issue6 准星过大）。
 *
 * drawWarningTag/extractSmallCrosshair 本体触碰 GuiGraphicsExtractor，无法在
 * 单测环境构造；几何决策已抽成静态纯函数，这里覆盖缩放后的边距与钳制语义，
 * pose 应用部分由 WaylandHudRenderer.extractDNDIconRenderState 同款先例保障
 * （pushMatrix→translate→scale→draw→popMatrix）。
 */
class WaylandHudTagGeomTest {

	@Test
	@DisplayName("B2 常规分辨率：锚点=左下角内缩 margin，屏高足够时不触发钳制")
	void normalScreenAnchorsBottomLeft() {
		int[] g = WaylandHudRenderer.warningTagGeom(240, 90, 9, 0.62f, 4);
		assertEquals(4, g[0], "左边距 = margin（缩放前屏幕 px，不随缩放漂）");
		assertEquals(236, g[1], "底边距 = margin");
		assertEquals(98, g[2], "localW = textW + 2*padX");
		assertEquals(13, g[3], "localH = lineH + 2*padY");
		// 缩后顶部不越屏
		assertTrue(g[1] - g[3] * 0.62f > 0);
	}

	@Test
	@DisplayName("B2 极端矮屏：缩后整条仍完整可见（锚点钳到上缘 + scaledH + margin）")
	void tinyGuiHeightClampsInsideScreen() {
		int scale = Math.round(13 * 0.62f); // 8
		int[] g = WaylandHudRenderer.warningTagGeom(10, 90, 9, 0.62f, 4);
		assertEquals(4 + scale, g[1], "钳制生效：anchorY = margin + scaledH");
		assertTrue(g[1] - g[3] * 0.62f >= 0, "顶边不出屏");
	}

	@Test
	@DisplayName("B2 缩放语义：局部框尺寸与字号无关地等比收缩（0.62 高度 < 未缩放高度）")
	void scaledHeightShrinksProportionally() {
		int[] g = WaylandHudRenderer.warningTagGeom(240, 60, 9, 0.62f, 4);
		double scaledH = g[3] * 0.62;
		assertTrue(scaledH < g[3], "缩后视觉高度必须小于未缩放值");
		assertTrue(Math.abs(scaledH - (9 + 4) * 0.62) < 1e-6, "等比收缩（fill/text 同处缩放坐标系）");
	}

	@Test
	@DisplayName("B3 小准星：两臂中心对齐屏幕中心，1px 宽、2*arm 长")
	void smallCrosshairCenteredOnePxArms() {
		int[] r = WaylandHudRenderer.smallCrosshairRects(320, 240, 4);
		assertEquals(156, r[0]); assertEquals(120, r[1]);
		assertEquals(164, r[2]); assertEquals(121, r[3]);
		assertEquals(160, r[4]); assertEquals(116, r[5]);
		assertEquals(161, r[6]); assertEquals(124, r[7]);
		// 臂长与宽度
		assertEquals(8, r[2] - r[0]);
		assertEquals(1, r[3] - r[1]);
		assertEquals(1, r[6] - r[4]);
		assertEquals(8, r[7] - r[5]);
		// 中心对齐（水平臂穿过屏幕中线所在像素行/列）
		assertTrue(r[0] <= 160 && 160 <= r[2]);
		assertTrue(r[1] <= 120 && 120 <= r[3]);
	}

	@Test
	@DisplayName("B3 奇数尺寸（176x144 半屏）仍中心对齐")
	void oddSizeStillCentered() {
		int[] r = WaylandHudRenderer.smallCrosshairRects(176, 144, 4);
		assertEquals((176 / 2) - 4, r[0]);
		assertEquals(144 / 2, r[1]);
	}

	// ===== B3v2（用户裁定 2026-11-30）：常画门——原版 extractCrosshair 可见性时机复刻 =====
	// B3v3（v1.5.5）：本组用例（firstPerson/旁观/调试 3D 门）语义不变、场景不删——
	// 修订的是 useSmallCrosshair 的取消条件（默认全取消，仅 HIDE 与 grab-active
	// 的 sprite 通道例外，真值表见 WaylandCraftHoverDedupTest）。

	@Test
	@DisplayName("B3v2 常规第一人称：画（全程固定最小，判定里已无绑定维度）")
	void firstPersonVisible() {
		assertTrue(WaylandHudRenderer.smallCrosshairVisible(true, false, false, false));
	}

	@Test
	@DisplayName("B3v2 第三人称/侧视：不画（原版 extractCrosshair 同款首道门）")
	void thirdPersonHidden() {
		assertFalse(WaylandHudRenderer.smallCrosshairVisible(false, false, false, false));
		// 第三人称下旁观目标/调试开关都不能翻案
		assertFalse(WaylandHudRenderer.smallCrosshairVisible(false, true, true, false));
	}

	@Test
	@DisplayName("B3v2 旁观模式：仅准星指着可打开菜单的目标才画（canRenderCrosshairForSpectator 语义）")
	void spectatorGatedOnMenuTarget() {
		assertFalse(WaylandHudRenderer.smallCrosshairVisible(true, true, false, false), "旁观无菜单目标→无准星");
		assertTrue(WaylandHudRenderer.smallCrosshairVisible(true, true, true, false), "旁观瞄准菜单方块/实体→有准星");
	}

	@Test
	@DisplayName("B3v2 调试 3D 准星开启：2D 小准星让位（原版同款末道门）")
	void debug3dCrosshairSuppresses2d() {
		assertFalse(WaylandHudRenderer.smallCrosshairVisible(true, false, false, true));
		assertFalse(WaylandHudRenderer.smallCrosshairVisible(true, true, true, true));
	}
}
