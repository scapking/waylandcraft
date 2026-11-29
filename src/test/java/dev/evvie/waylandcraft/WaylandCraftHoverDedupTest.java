package dev.evvie.waylandcraft;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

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

	// ===== B3（issue6）：小准星替换判定；B3v3（v1.5.5 真机取证修订）：默认全取消 =====
	// 场景演进：v1.5.3 按绑定门控（mode）判定 → B3v2 删 mode "全程固定最小" →
	// 1.5.4 真机暴露 B3v2 的实现漏洞：useSmallCrosshair 只在 null/DEFAULT 返回
	// true，而 processPointerMotion 每帧把 cursorShape 设为 controlCursor()
	// （悬停窗口 = 应用自有光标 POINTER/TEXT/WAIT/HELP…）→ false → 原版大准星
	// 回来（用户："还是那个大小，全程小未生效"）。B3v3 语义：**默认全取消+常画
	// 小十字**，仅两个例外——①HIDE（完全无准星）②独占 grab 活动期且该 shape
	// 有 sprite 映射（MoveGrab/ResizeGrab 的方向反馈走 changeCrosshairSprite 顶
	// 替通道；grab 结束立即恢复小十字）。原三组用例逐条改写，场景不减。

	@Test
	@DisplayName("B3v3 无 grab：任何 shape（含应用自有光标）都换小十字——缺陷 2 的钉桩")
	void unboundAlsoUsesSmallCrosshair() {
		assertTrue(WaylandCraft.useSmallCrosshair(null, false));
		assertTrue(WaylandCraft.useSmallCrosshair(CursorShape.DEFAULT, false));
		// 1.5.4 缺陷场景（kb.log：仅 pointer_focus 心跳、无 BUTTON_DROP——链路活着、
		// 准星判定错）：悬停窗口 cursorShape=POINTER 必须仍走小十字
		assertTrue(WaylandCraft.useSmallCrosshair(CursorShape.POINTER, false));
		assertTrue(WaylandCraft.useSmallCrosshair(CursorShape.TEXT, false));
		assertTrue(WaylandCraft.useSmallCrosshair(CursorShape.WAIT, false));
		assertTrue(WaylandCraft.useSmallCrosshair(CursorShape.ALL_RESIZE, false));
	}

	@Test
	@DisplayName("原版会画大准星（shape null/DEFAULT）：换小准星（grab 与否结果一致）")
	void replacesVanillaCrosshairRegardlessOfBinding() {
		assertTrue(WaylandCraft.useSmallCrosshair(null, false));
		assertTrue(WaylandCraft.useSmallCrosshair(CursorShape.DEFAULT, false));
		// grab 活动但 shape 没有 sprite 映射（null/DEFAULT）：小十字照常
		assertTrue(WaylandCraft.useSmallCrosshair(null, true));
		assertTrue(WaylandCraft.useSmallCrosshair(CursorShape.DEFAULT, true));
	}

	@Test
	@DisplayName("两个例外：HIDE=完全无准星（任何状态）；仅 grab-active 才走 sprite")
	void hideAndGrabSpriteChannelsKeepExistingBehavior() {
		// ① HIDE：hideCursor/指针锁语义——原版由 GuiMixin HIDE 分支取消，
		//    小十字也不画 → 完全无准星
		assertFalse(WaylandCraft.useSmallCrosshair(CursorShape.HIDE, false));
		assertFalse(WaylandCraft.useSmallCrosshair(CursorShape.HIDE, true));
		// ② 独占 grab（MoveGrab 置 ALL_RESIZE / ResizeGrab 期 client resize 光标）
		//    活动 + shape 有 sprite 映射 → 让位 changeCrosshairSprite 顶替通道
		assertFalse(WaylandCraft.useSmallCrosshair(CursorShape.ALL_RESIZE, true));
		assertFalse(WaylandCraft.useSmallCrosshair(CursorShape.EW_RESIZE, true));
		assertFalse(WaylandCraft.useSmallCrosshair(CursorShape.POINTER, true));
		// grab 一结束（isExclusiveGrabActive()==false）立即恢复小十字（首组用例）
	}

	@Test
	@DisplayName("sprite 映射表与 GuiMixin.crosshairForCursor 同步：除 HIDE/DEFAULT 全有")
	void hasCrosshairSpriteMatchesMixinMapping() {
		assertFalse(WaylandCraft.hasCrosshairSprite(null));
		assertFalse(WaylandCraft.hasCrosshairSprite(CursorShape.HIDE));
		assertFalse(WaylandCraft.hasCrosshairSprite(CursorShape.DEFAULT));
		for(CursorShape shape : CursorShape.values()) {
			if(shape == CursorShape.HIDE || shape == CursorShape.DEFAULT) continue;
			assertTrue(WaylandCraft.hasCrosshairSprite(shape), shape + " 应有 sprite 映射");
		}
	}
}
