package dev.evvie.waylandcraft.gui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import dev.evvie.waylandcraft.EscExitSequence;
import dev.evvie.waylandcraft.WaylandCraft.KeyboardCaptureMode;

/**
 * v1.6.4 任务1 / v1.6.5：左下角 ESC 进度提示的纯函数单测
 * （默认 n/3、自定义次数 n/N、显示区间 + 不增大提示条高度；J 单次无进度）。
 */
class WaylandHudEscProgressTest {

	@Test
	@DisplayName("非捕获态不显示任何 tag")
	void noneModeHasNoTag() {
		assertNull(WaylandHudRenderer.captureTagText(KeyboardCaptureMode.NONE, 0));
		assertNull(WaylandHudRenderer.captureTagText(KeyboardCaptureMode.NONE, 3));
		assertNull(WaylandHudRenderer.captureTagText(KeyboardCaptureMode.NONE, 3, 8));
		assertNull(WaylandHudRenderer.captureTagText(null, 3));
	}

	@Test
	@DisplayName("未计数时恢复原文字：CAPTURE/HARD 均为 ESC（J 单次退出无进度）")
	void idleRestoresOriginalTags() {
		assertEquals("[键鼠捕获] ESC", WaylandHudRenderer.captureTagText(KeyboardCaptureMode.CAPTURE, 0));
		assertEquals("[键鼠捕获] ESC", WaylandHudRenderer.captureTagText(KeyboardCaptureMode.HARD_CAPTURE, 0));
		assertEquals("[键鼠捕获] ESC", WaylandHudRenderer.captureTagText(KeyboardCaptureMode.CAPTURE, 4),
				"4 已触发退出/越界值不显示进度，回退原文字");
		assertEquals("[键鼠捕获] ESC", WaylandHudRenderer.captureTagText(KeyboardCaptureMode.CAPTURE, -1));
		assertEquals("[键鼠捕获] ESC", WaylandHudRenderer.captureTagText(KeyboardCaptureMode.CAPTURE, 8, 8),
				"自定义次数达到 N 后不显示 N/N");
	}

	@Test
	@DisplayName("默认次数 3：仅 CAPTURE 显示进度；HARD_CAPTURE 单次 ESC 固定显示 ESC")
	void defaultThreeProgressShows() {
		assertEquals(3, EscExitSequence.DEFAULT_PRESSES);
		for(int n = 1; n <= 2; n++) {
			String expected = "[键鼠捕获] ESC " + n + "/3";
			assertEquals(expected, WaylandHudRenderer.captureTagText(KeyboardCaptureMode.CAPTURE, n));
			assertEquals("[键鼠捕获] ESC", WaylandHudRenderer.captureTagText(KeyboardCaptureMode.HARD_CAPTURE, n),
				"HARD_CAPTURE(J) 单次 ESC 退出，不显示进度");
			assertTrue(WaylandHudRenderer.showsEscProgress(n));
			assertTrue(WaylandHudRenderer.showsEscProgress(n, 3));
		}
		assertEquals("[键鼠捕获] ESC 1/4", WaylandHudRenderer.captureTagText(KeyboardCaptureMode.CAPTURE, 1, 4));
	}

	@Test
	@DisplayName("自定义次数：total=8 → ESC n/8；total=2 → ESC 1/2；total=20 → ESC n/20")
	void customTotalProgressShows() {
		for(int n = 1; n <= 7; n++) {
			assertEquals("[键鼠捕获] ESC " + n + "/8",
					WaylandHudRenderer.captureTagText(KeyboardCaptureMode.CAPTURE, n, 8));
			assertTrue(WaylandHudRenderer.showsEscProgress(n, 8));
		}
		assertEquals("[键鼠捕获] ESC 1/2", WaylandHudRenderer.captureTagText(KeyboardCaptureMode.CAPTURE, 1, 2));
		assertEquals("[键鼠捕获] ESC 19/20", WaylandHudRenderer.captureTagText(KeyboardCaptureMode.CAPTURE, 19, 20));
		// 越界 total clamp 到 2..20
		assertEquals("[键鼠捕获] ESC 1/2", WaylandHudRenderer.captureTagText(KeyboardCaptureMode.CAPTURE, 1, 1));
		assertEquals("[键鼠捕获] ESC 19/20", WaylandHudRenderer.captureTagText(KeyboardCaptureMode.CAPTURE, 19, 99));
	}

	@Test
	@DisplayName("显示判定：仅 1..N-1 为真，0/N/负数/越界为假")
	void showsProgressRange() {
		assertFalse(WaylandHudRenderer.showsEscProgress(-1));
		assertFalse(WaylandHudRenderer.showsEscProgress(0));
		assertTrue(WaylandHudRenderer.showsEscProgress(1));
		assertTrue(WaylandHudRenderer.showsEscProgress(2));
		assertFalse(WaylandHudRenderer.showsEscProgress(3));
		assertFalse(WaylandHudRenderer.showsEscProgress(4));
		assertFalse(WaylandHudRenderer.showsEscProgress(99));

		assertFalse(WaylandHudRenderer.showsEscProgress(-1, 8));
		assertTrue(WaylandHudRenderer.showsEscProgress(7, 8));
		assertFalse(WaylandHudRenderer.showsEscProgress(8, 8));
		assertTrue(WaylandHudRenderer.showsEscProgress(1, 2));
		assertFalse(WaylandHudRenderer.showsEscProgress(2, 2));
	}

	@Test
	@DisplayName("进度文字不增大提示条：与基础 tag 同 lineH/scale 时局部高度一致（仅横向变宽）")
	void progressTagKeepsSameHeight() {
		int[] base = WaylandHudRenderer.warningTagGeom(240, 90, 9, 0.62f, 4);
		int[] prog = WaylandHudRenderer.warningTagGeom(240, 110, 9, 0.62f, 4);
		assertEquals(base[3], prog[3], "localH 只由 lineH/padY 决定，不随进度文字变高");
		assertEquals(base[1], prog[1], "同一行高度/底边距不变");
		assertTrue(prog[2] > base[2], "文字变长仅横向增宽");
		assertEquals(base[0], prog[0], "左锚点（margin）不变");
	}
}
