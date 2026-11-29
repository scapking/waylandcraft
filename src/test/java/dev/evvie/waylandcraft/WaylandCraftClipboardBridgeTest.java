package dev.evvie.waylandcraft;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * v1.5.3 A3 剪贴板桥（宿主 ↔ 应用）纯函数证明。
 *
 * 接线在 WaylandCraft.tickClipboardBridge()：客户端 tick 内每 500ms 一轮，
 * 先 poll→写宿主 GLFW 剪贴板（应用复制 → MC 聊天 Ctrl+V 可用），再回读宿主
 * →clipboardPasteToFocus 推给焦点应用（仅键盘绑定中）。native 契约：poll 已吞
 * 宿主注入回声；pasteToFocus 无焦点时内容已缓存、聚焦自动补发（Java 不重试）。
 * 本测试覆盖三条不变量：节流窗口、双向防回环基线、绑定门与解绑重置语义。
 */
class WaylandCraftClipboardBridgeTest {

	// ===== 节流 =====

	@Test
	@DisplayName("节流：间隔到期才允许下一轮 poll")
	void throttleGate() {
		long ivl = WaylandCraft.CLIPBOARD_POLL_INTERVAL_MS; // 500
		assertFalse(WaylandCraft.clipboardTickDue(0, 0, ivl - 1)); // 首帧 last=0/now=0 视为未到期由差值决定
		assertTrue(WaylandCraft.clipboardTickDue(0, 0, 0));        // 差值 0 >= 0 到期（边界自洽）
		assertTrue(WaylandCraft.clipboardTickDue(500, 0, ivl));
		assertFalse(WaylandCraft.clipboardTickDue(499, 0, ivl));
		assertFalse(WaylandCraft.clipboardTickDue(100, 500, ivl)); // 同一轮内重复调用（同 last）不再触发
	}

	@Test
	@DisplayName("节流：System.currentTimeMillis 回拨不导致每帧狂发")
	void clockRewindSuppressesPoll() {
		assertFalse(WaylandCraft.clipboardTickDue(900, 1_000, WaylandCraft.CLIPBOARD_POLL_INTERVAL_MS));
		assertFalse(WaylandCraft.clipboardTickDue(1_400, 1_000_000, WaylandCraft.CLIPBOARD_POLL_INTERVAL_MS));
	}

	// ===== 应用 → 宿主（poll 结果写 GLFW 剪贴板）=====

	@Test
	@DisplayName("应用复制新文本：注入宿主剪贴板")
	void appCopyApplied() {
		assertEquals("world", WaylandCraft.appClipboardToApply("world", "hello"));
		assertEquals("world", WaylandCraft.appClipboardToApply("world", null));
	}

	@Test
	@DisplayName("poll 无新内容（null/空）：跳过")
	void appCopyNothingToApply() {
		assertNull(WaylandCraft.appClipboardToApply(null, "hello"));
		assertNull(WaylandCraft.appClipboardToApply("", "hello"));
	}

	@Test
	@DisplayName("防回环：poll 结果等于上次宿主基线（注入回声）→ 跳过写入")
	void appCopyEchoSkipped() {
		assertNull(WaylandCraft.appClipboardToApply("hello", "hello"));
	}

	// ===== 宿主 → 应用（GLFW 读结果推 pasteToFocus）=====

	@Test
	@DisplayName("绑定中且文本变化：推给应用")
	void hostTextPushedWhenBound() {
		assertEquals("chat", WaylandCraft.hostClipboardToPush("chat", null, true));
		assertEquals("chat", WaylandCraft.hostClipboardToPush("chat", "old", true));
	}

	@Test
	@DisplayName("绑定门：未绑定（keyboardCaptureMode==NONE）不打扰应用")
	void unboundNeverPushes() {
		assertNull(WaylandCraft.hostClipboardToPush("chat", null, false));
		assertNull(WaylandCraft.hostClipboardToPush("chat", "old", false));
	}

	@Test
	@DisplayName("宿主文本为空或与基线相同：跳过（同文本即刚写入/刚推送的内容，回环已被基线切断）")
	void hostTextDedupAndEmpty() {
		assertNull(WaylandCraft.hostClipboardToPush("chat", "chat", true));
		assertNull(WaylandCraft.hostClipboardToPush(null, null, true));
		assertNull(WaylandCraft.hostClipboardToPush("", "chat", true));
	}

	// ===== 全链路：一次往返不产生乒乓 =====

	@Test
	@DisplayName("宿主复制→推应用→应用回声 poll→写宿主→回读宿主：单向流动，基线闭环")
	void roundTripDoesNotPingPong() {
		String last = null;

		// 1) 宿主（MC 外）复制 "hello"，绑定中 → 推应用，基线跟进
		String push = WaylandCraft.hostClipboardToPush("hello", last, true);
		assertEquals("hello", push);
		last = push;

		// 2) native 吞回声后 poll 返回 null；即便漏吞返回同文本，也被基线挡下
		assertNull(WaylandCraft.appClipboardToApply(null, last));
		assertNull(WaylandCraft.appClipboardToApply("hello", last));

		// 3) 下一轮宿主回读仍是 "hello" → 不重复推
		assertNull(WaylandCraft.hostClipboardToPush("hello", last, true));

		// 4) 应用复制新文本 "world" → 写宿主剪贴板，基线跟进
		String apply = WaylandCraft.appClipboardToApply("world", last);
		assertEquals("world", apply);
		last = apply;

		// 5) 同轮回读宿主得到刚写入的 "world" → 不再推回应用（环断在这里）
		assertNull(WaylandCraft.hostClipboardToPush("world", last, true));
	}

	@Test
	@DisplayName("解绑重置基线后重新绑定：宿主同文本会被视为新内容再推一次（可接受的保守重推）")
	void unbindResetsBaseline() {
		// disableKeyboardCapture() 把 lastHostClipboard 置 null（接线处行为），
		// 纯函数侧等价验证：基线为 null 时任意非空宿主文本 + 绑定 → 推送。
		assertEquals("hello", WaylandCraft.hostClipboardToPush("hello", null, true));
		// 且此时应用回声 poll 返回同文本不再被基线挡住——但 native 契约保证宿主注入
		// 回声按代际吞掉（poll 返回 null），故不会形成回环；Java 侧基线只是第二道闸。
		assertEquals("hello", WaylandCraft.appClipboardToApply("hello", null));
	}
}
