package dev.evvie.waylandcraft;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import dev.evvie.waylandcraft.WaylandCraft.KeyboardCaptureMode;
import dev.evvie.waylandcraft.utils.CursorShape;

/**
 * B5 修复证明（issue5 窗口 enter/leave 风暴）：hover 每帧重发的幂等去重判定。
 *
 * processPointerMotion 每渲染帧对命中窗口 sendMotionRefocus/focusSurface，
 * kb.log 取证 enter/leave 成对每 ~100ms 刷。去重规则（hoverRepeatSendNeeded）：
 * 目标未变且帧连续 → 稳态，只按心跳重发；目标变化/帧断号 → 立刻重发（enter
 * 必须重建）。心跳保留是刻意设计：enter 被外部打断后 ≤heartbeatMs 自愈，
 * 维持 v1.4.5/1.4.6 的"点击/滚动自足"语义不被去重破坏。
 */
class WaylandCraftHoverDedupTest {

	private static final long HB = 2_000;

	@Test
	@DisplayName("目标变化：必发（不管帧连续与否）")
	void targetChangedAlwaysSends() {
		assertTrue(WaylandCraft.hoverRepeatSendNeeded(10, 9, false, 1_000, 1_000, HB));
		assertTrue(WaylandCraft.hoverRepeatSendNeeded(10, 10, false, 1_000, 1_000, HB));
		assertTrue(WaylandCraft.hoverRepeatSendNeeded(10, Long.MIN_VALUE, false, 1_000, 0, HB));
	}

	@Test
	@DisplayName("同目标同帧（hover 路径与 tick 焦点路径重复调用）：不发第二次")
	void sameFrameRepeatSuppressed() {
		assertFalse(WaylandCraft.hoverRepeatSendNeeded(10, 10, true, 5_000, 5_000, HB));
	}

	@Test
	@DisplayName("同目标连续帧且心跳未到：不发（风暴根源被裁掉）")
	void consecutiveFramesWithinHeartbeatSuppressed() {
		assertFalse(WaylandCraft.hoverRepeatSendNeeded(11, 10, true, 5_500, 5_000, HB));
		assertFalse(WaylandCraft.hoverRepeatSendNeeded(200, 199, true, 6_999, 5_000, HB));
	}

	@Test
	@DisplayName("同目标连续帧但心跳到期：发一次（enter 被外部打断的自愈通道）")
	void heartbeatElapsedResends() {
		assertTrue(WaylandCraft.hoverRepeatSendNeeded(12, 11, true, 7_000, 5_000, HB));
	}

	@Test
	@DisplayName("帧断号（被 screen/捕获/leave/grab 打断）：首帧必发重建 enter")
	void frameGapAlwaysSends() {
		// 时间上还没到心跳（100 < 2000），仅因断号就必须发——心跳窗不能被当成"仍连续"
		assertTrue(WaylandCraft.hoverRepeatSendNeeded(15, 12, true, 5_100, 5_000, HB));
	}

	@Test
	@DisplayName("初始值 Long.MIN_VALUE 与 curFrame=1 不误撞（seq 无减法回绕）")
	void initialValueNeverMatchesConsecutive() {
		assertTrue(WaylandCraft.hoverRepeatSendNeeded(1, Long.MIN_VALUE, true, 1_000, 0, HB));
	}

	// ===== B3（issue6）：小准星替换判定 =====

	@Test
	@DisplayName("未绑定（NONE）：不顶替原版准星（零行为变化）")
	void noCaptureNoSmallCrosshair() {
		assertFalse(WaylandCraft.useSmallCrosshair(KeyboardCaptureMode.NONE, null));
		assertFalse(WaylandCraft.useSmallCrosshair(KeyboardCaptureMode.NONE, CursorShape.DEFAULT));
		assertFalse(WaylandCraft.useSmallCrosshair(null, null));
	}

	@Test
	@DisplayName("绑定中 + 原版会画大准星（shape null/DEFAULT）：换小准星")
	void captureReplacesVanillaCrosshair() {
		assertTrue(WaylandCraft.useSmallCrosshair(KeyboardCaptureMode.CAPTURE, null));
		assertTrue(WaylandCraft.useSmallCrosshair(KeyboardCaptureMode.CAPTURE, CursorShape.DEFAULT));
		assertTrue(WaylandCraft.useSmallCrosshair(KeyboardCaptureMode.HARD_CAPTURE, null));
	}

	@Test
	@DisplayName("HIDE 语义保持（完全无准星）；自定义光标 sprite（resize/move 等）不被顶替")
	void hideAndCustomShapesKeepExistingBehavior() {
		assertFalse(WaylandCraft.useSmallCrosshair(KeyboardCaptureMode.CAPTURE, CursorShape.HIDE));
		assertFalse(WaylandCraft.useSmallCrosshair(KeyboardCaptureMode.HARD_CAPTURE, CursorShape.ALL_RESIZE));
		assertFalse(WaylandCraft.useSmallCrosshair(KeyboardCaptureMode.CAPTURE, CursorShape.EW_RESIZE));
		assertFalse(WaylandCraft.useSmallCrosshair(KeyboardCaptureMode.CAPTURE, CursorShape.POINTER));
	}
}
