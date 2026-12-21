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
 * v1.6.4 任务1：左下角 ESC 进度提示的纯函数单测（文本判定 + 显示区间 + 不增大）。
 */
class WaylandHudEscProgressTest {

	@Test
	@DisplayName("非捕获态不显示任何 tag")
	void noneModeHasNoTag() {
		assertNull(WaylandHudRenderer.captureTagText(KeyboardCaptureMode.NONE, 0));
		assertNull(WaylandHudRenderer.captureTagText(KeyboardCaptureMode.NONE, 3));
		assertNull(WaylandHudRenderer.captureTagText(null, 3));
	}

	@Test
	@DisplayName("未计数时恢复原文字：CAPTURE=ESC / HARD_CAPTURE=ALT+Q")
	void idleRestoresOriginalTags() {
		assertEquals("[键鼠捕获] ESC", WaylandHudRenderer.captureTagText(KeyboardCaptureMode.CAPTURE, 0));
		assertEquals("[键鼠捕获] ALT+Q", WaylandHudRenderer.captureTagText(KeyboardCaptureMode.HARD_CAPTURE, 0));
		assertEquals("[键鼠捕获] ESC", WaylandHudRenderer.captureTagText(KeyboardCaptureMode.CAPTURE, 8),
				"8 已触发退出/越界值不显示进度，回退原文字");
		assertEquals("[键鼠捕获] ESC", WaylandHudRenderer.captureTagText(KeyboardCaptureMode.CAPTURE, -1));
	}

	@Test
	@DisplayName("计数 1..7：两种捕获模式统一显示 [键鼠捕获] ESC n/8")
	void progressShowsForBothCaptureModes() {
		for(int n = 1; n <= 7; n++) {
			String expected = "[键鼠捕获] ESC " + n + "/8";
			assertEquals(expected, WaylandHudRenderer.captureTagText(KeyboardCaptureMode.CAPTURE, n));
			assertEquals(expected, WaylandHudRenderer.captureTagText(KeyboardCaptureMode.HARD_CAPTURE, n));
			assertTrue(WaylandHudRenderer.showsEscProgress(n));
		}
		assertEquals(EscExitSequence.REQUIRED_PRESSES, 8);
	}

	@Test
	@DisplayName("显示判定：仅 1..7 为真，0/8/负数/越界为假")
	void showsProgressRange() {
		assertFalse(WaylandHudRenderer.showsEscProgress(-1));
		assertFalse(WaylandHudRenderer.showsEscProgress(0));
		assertTrue(WaylandHudRenderer.showsEscProgress(1));
		assertTrue(WaylandHudRenderer.showsEscProgress(7));
		assertFalse(WaylandHudRenderer.showsEscProgress(8));
		assertFalse(WaylandHudRenderer.showsEscProgress(99));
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
