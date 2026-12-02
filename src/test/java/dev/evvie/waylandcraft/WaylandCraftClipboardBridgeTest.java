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

	// ═════ v1.6.2 报障③-1：轮询风暴治理（退避状态机 + 焦点门）═════
	// 实测 v1.6.1：X11 "Failed to convert selection to string" 235 次 ≈2/s，每条
	// 伴随 GL ERROR 三行块——owner-mediated 同步往返 + 全局 error callback。
	// 治理组合：GLFW 调用线程局部静默包裹（glfwClipboardCall，接线层）+
	// 连续失败间隔退避（本组用例）+ 宿主读方向聚焦门/焦点沿触发（本组用例）。

	@Test
	@DisplayName("退避间隔：streak 0/1/2 → 500/2000/8000，越界钳到 8s，负值回基准")
	void backoffIntervalLadder() {
		assertEquals(500, WaylandCraft.clipboardIntervalMs(0));
		assertEquals(2000, WaylandCraft.clipboardIntervalMs(1));
		assertEquals(8000, WaylandCraft.clipboardIntervalMs(2));
		// 封顶后不再增长（长时故障 = 恒定 8s 轮询，不再放大）
		assertEquals(8000, WaylandCraft.clipboardIntervalMs(3));
		assertEquals(8000, WaylandCraft.clipboardIntervalMs(1_000_000));
		// 防御：负 streak（不应出现）回基准档，不越界取数组
		assertEquals(500, WaylandCraft.clipboardIntervalMs(-1));
	}

	@Test
	@DisplayName("退避状态机：连败 +1 封顶，成功即复位 0")
	void backoffStreakTransitions() {
		assertEquals(1, WaylandCraft.clipboardStreakAfter(false, 0));
		assertEquals(2, WaylandCraft.clipboardStreakAfter(false, 1));
		assertEquals(2, WaylandCraft.clipboardStreakAfter(false, 2));  // 封顶钳制
		assertEquals(2, WaylandCraft.clipboardStreakAfter(false, 99)); // 已越界不回弹
		assertEquals(0, WaylandCraft.clipboardStreakAfter(true, 2));   // 成功复位
		assertEquals(0, WaylandCraft.clipboardStreakAfter(true, 0));   // 恒稳态
	}

	@Test
	@DisplayName("退避闭环模拟：无故障恒 500ms；连续故障升档到 8s；恢复成功/聚焦沿回 500ms")
	void backoffStateMachineRoundTrip() {
		// tickClipboardBridge 接线语义：streak 驱动间隔，edge/成功复位。
		long streak = 0;
		// 故障风暴轮（owner 不响应）：500 → 2000 → 8000 封顶
		assertEquals(500, WaylandCraft.clipboardIntervalMs(streak));
		streak = WaylandCraft.clipboardStreakAfter(false, streak);
		assertEquals(2000, WaylandCraft.clipboardIntervalMs(streak));
		streak = WaylandCraft.clipboardStreakAfter(false, streak);
		assertEquals(8000, WaylandCraft.clipboardIntervalMs(streak));
		streak = WaylandCraft.clipboardStreakAfter(false, streak);
		assertEquals(8000, WaylandCraft.clipboardIntervalMs(streak)); // 不再恶化
		// 一次成功（owner 恢复）→ 回到基准节奏（宿主复制延迟不残留）
		streak = WaylandCraft.clipboardStreakAfter(true, streak);
		assertEquals(500, WaylandCraft.clipboardIntervalMs(streak));
		// 聚焦沿（tickClipboardBridge 内 edge → streak=0 复位）等价验证：
		streak = 2;
		streak = 0; // 接线：if(focusEdge || bindEdge) clipboardFailStreak = 0
		assertEquals(500, WaylandCraft.clipboardIntervalMs(streak));
	}

	@Test
	@DisplayName("宿主读焦点门：未聚焦永不读（哪怕到期/焦点沿）；聚焦时到期或边沿放行")
	void hostReadFocusGate() {
		// 未聚焦：X11 selection 往返与渲染无关的场景直接归零（轮询风暴的主闸门）
		assertFalse(WaylandCraft.clipboardHostReadAllowed(false, true, false));
		assertFalse(WaylandCraft.clipboardHostReadAllowed(false, true, true));
		// 聚焦 + 到期：兜底轮询（持续聚焦期间外部复制不漏）
		assertTrue(WaylandCraft.clipboardHostReadAllowed(true, true, false));
		// 聚焦 + 到期未到 + 边沿：立即读（"复制→切回 MC"零等待）
		assertTrue(WaylandCraft.clipboardHostReadAllowed(true, false, true));
		// 聚焦 + 无到期无边沿：跳过（退避生效路径）
		assertFalse(WaylandCraft.clipboardHostReadAllowed(true, false, false));
	}

	@Test
	@DisplayName("退避只拉长**宿主读**间隔；应用→宿主 poll 恒基准 500ms（无慢速往返方向不受罚）")
	void backoffOnlyStretchesHostReads() {
		// 接线语义：writeDue 用 CLIPBOARD_POLL_INTERVAL_MS（恒定），
		// readDue 用 clipboardIntervalMs(streak)。纯函数侧证明两判定解耦：
		long streak = 2; // 已退到 8s
		long now = 10_000;
		long last = 5_000; // 5s 前
		// 写方向：5s ≥ 500ms → 到期，照常 poll/set
		assertTrue(WaylandCraft.clipboardTickDue(now, last, WaylandCraft.CLIPBOARD_POLL_INTERVAL_MS));
		// 读方向：5s < 8s 间隔 → 未到期，跳过 glfwGetClipboardString
		assertFalse(WaylandCraft.clipboardTickDue(now, last, WaylandCraft.clipboardIntervalMs(streak)));
		// 9s 后两向都到期
		assertTrue(WaylandCraft.clipboardTickDue(14_000, last, WaylandCraft.clipboardIntervalMs(streak)));
	}
}
