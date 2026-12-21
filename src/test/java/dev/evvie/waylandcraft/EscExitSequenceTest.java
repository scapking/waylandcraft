package dev.evvie.waylandcraft;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * v1.6.4 任务1：ESC 连续按 8 次退出捕获状态机单测（纯 JVM，零 MC/GLFW 依赖）。
 * 覆盖：1..7 次 stay+递增、第 8 次 EXIT、超时边界 1500ms、其他键重置、
 * REPEAT 不计数、模式重置、第 8 次后 release 消费不泄漏、非捕获态不介入。
 */
class EscExitSequenceTest {

	private static final int PRESS = EscExitSequence.ACTION_PRESS;
	private static final int RELEASE = EscExitSequence.ACTION_RELEASE;
	private static final int REPEAT = EscExitSequence.ACTION_REPEAT;
	private static final long T0 = 10_000L;

	private static EscExitSequence active() {
		EscExitSequence s = new EscExitSequence();
		s.setCaptureActive(true);
		return s;
	}

	private static EscExitSequence.Result escPress(EscExitSequence s, long now) {
		return s.onKey(PRESS, true, false, now);
	}

	@Test
	@DisplayName("第 1..7 次 ESC press：stay 不退出，计数逐次递增，HUD 进度同步")
	void firstSevenPressesStayAndIncrement() {
		EscExitSequence s = active();
		for(int i = 1; i <= 7; i++) {
			EscExitSequence.Result r = escPress(s, T0 + i * 200L);
			assertTrue(r.consumed(), "捕获态 ESC press 必须被消费（转发+不落菜单）");
			assertFalse(r.exitTriggered(), "第 " + i + " 次不得退出");
			assertEquals(i, r.count(), "第 " + i + " 次计数");
			assertEquals(i, s.progress(T0 + i * 200L), "HUD 进度");
		}
	}

	@Test
	@DisplayName("第 8 次 ESC press：触发 EXIT、计数归零、consumed=true")
	void eighthPressTriggersExit() {
		EscExitSequence s = active();
		EscExitSequence.Result last = null;
		for(int i = 1; i <= 8; i++) {
			last = escPress(s, T0 + i * 200L);
		}
		assertTrue(last.consumed());
		assertTrue(last.exitTriggered(), "第 8 次必须触发退出");
		assertEquals(0, last.count(), "触发后进度归零");
		assertEquals(0, s.progress(T0 + 8 * 200L), "退出后不再显示进度");
		assertTrue(s.hasPendingExitRelease(), "等待配对 release 消费");
	}

	@Test
	@DisplayName("超时边界：相邻 ESC press ≤1500ms 连续；>1500ms 重置从 1 重新计数")
	void timeoutBoundary1500ms() {
		EscExitSequence s = active();
		assertEquals(1, escPress(s, T0).count());
		// 恰好 1500ms：仍算连续
		EscExitSequence.Result atBoundary = escPress(s, T0 + 1500L);
		assertEquals(2, atBoundary.count(), "间隔 =1500ms 必须算连续（≤ 边界）");
		// 距上次 press 1501ms：超时重置为 1
		EscExitSequence.Result expired = escPress(s, T0 + 1500L + 1501L);
		assertEquals(1, expired.count(), "间隔 >1500ms 必须重置并从 1 开始");
		// 超时到期后 HUD 进度自然归零
		assertEquals(0, s.progress(T0 + 1500L + 1501L + 1501L), "超时后 progress=0");
	}

	@Test
	@DisplayName("其他键 press/repeat 重置序列；release 不误重置")
	void otherKeyPressOrRepeatResets() {
		EscExitSequence s = active();
		escPress(s, T0);
		escPress(s, T0 + 100);
		assertEquals(2, s.progress(T0 + 100));

		// 其他键 press 重置
		EscExitSequence.Result other = s.onKey(PRESS, false, true, T0 + 200);
		assertFalse(other.consumed(), "非 ESC 键不由状态机消费");
		assertEquals(0, other.count());
		assertEquals(0, s.progress(T0 + 200));

		// 重新从 1 计数，再被其他键 REPEAT 重置
		assertEquals(1, escPress(s, T0 + 300).count());
		EscExitSequence.Result otherRepeat = s.onKey(REPEAT, false, true, T0 + 350);
		assertFalse(otherRepeat.consumed());
		assertEquals(0, otherRepeat.count());
		assertEquals(1, escPress(s, T0 + 400).count(), "重置后从 1 起");

		// 其他键 release 不破坏连续 ESC 序列
		EscExitSequence s2 = active();
		escPress(s2, T0);
		s2.onKey(RELEASE, false, true, T0 + 50);
		assertEquals(2, escPress(s2, T0 + 100).count(), "其他键 release 不应重置");
	}

	@Test
	@DisplayName("REPEAT 不计数也不刷新连续窗口")
	void repeatDoesNotCount() {
		EscExitSequence s = active();
		assertEquals(1, escPress(s, T0).count());
		EscExitSequence.Result r1 = s.onKey(REPEAT, true, false, T0 + 400);
		assertTrue(r1.consumed(), "捕获态 ESC repeat 仍消费（照常转发）");
		assertEquals(1, r1.count(), "REPEAT 不递增计数");
		EscExitSequence.Result r2 = s.onKey(REPEAT, true, false, T0 + 1200);
		assertEquals(1, r2.count());
		// 距首次 press 已 1600ms：REPEAT 不刷新 lastPress → 下次 press 必须重置为 1
		EscExitSequence.Result next = escPress(s, T0 + 1600);
		assertEquals(1, next.count(), "REPEAT 不得延长连续窗口");
	}

	@Test
	@DisplayName("模式重置：解除/重新进入捕获清空进度与 pending；下一次 ESC 从 1 开始")
	void modeSwitchResetsSequence() {
		EscExitSequence s = active();
		escPress(s, T0);
		escPress(s, T0 + 100);
		assertEquals(2, s.progress(T0 + 100));

		s.setCaptureActive(false);
		assertEquals(0, s.progress(T0 + 100), "解除捕获清零");
		s.setCaptureActive(true);
		assertEquals(0, s.progress(T0 + 100), "重新进入捕获清零");
		assertEquals(1, escPress(s, T0 + 200).count(), "模式重置后从 1 重新计数");

		// 第 8 次触发退出后进入新一轮捕获：pending 清掉、计数从 1 开始
		for(int i = 2; i <= 8; i++) escPress(s, T0 + 200 + i * 10L);
		assertTrue(s.hasPendingExitRelease());
		s.setCaptureActive(false);
		assertTrue(s.hasPendingExitRelease(), "解除捕获保留 pending（供退出 release 消费）");
		s.setCaptureActive(true);
		assertFalse(s.hasPendingExitRelease(), "重新进入捕获清掉遗留 pending");
		assertEquals(1, escPress(s, T0 + 1000).count());
	}

	@Test
	@DisplayName("第 8 次触发退出后：其随后的 ESC release 被消费、不泄漏、不二次退出")
	void releaseAfterExitIsConsumedNotLeaked() {
		EscExitSequence s = active();
		for(int i = 1; i <= 7; i++) escPress(s, T0 + i * 10L);
		EscExitSequence.Result exit = escPress(s, T0 + 80L);
		assertTrue(exit.exitTriggered());

		// 模拟 WaylandCraft 在触发后 disableKeyboardCapture() 同步模式为 NONE
		s.setCaptureActive(false);
		assertTrue(s.hasPendingExitRelease(), "模式切 NONE 后 pending 仍在");

		EscExitSequence.Result rel = s.onKey(RELEASE, true, false, T0 + 120L);
		assertTrue(rel.consumed(), "退出后的 ESC release 必须被消费（不漏给菜单/共享 hover）");
		assertFalse(rel.exitTriggered());
		assertEquals(0, rel.count());
		assertFalse(s.hasPendingExitRelease(), "消费后 pending 清除");

		// 之后真正的非捕获 ESC release 不再介入（旧语义放行）
		EscExitSequence.Result laterRel = s.onKey(RELEASE, true, false, T0 + 200L);
		assertFalse(laterRel.consumed(), "无 pending 的非捕获 ESC release 应放行");
	}

	@Test
	@DisplayName("第 8 次触发退出后按住 ESC 的 REPEAT 也被吞掉，不泄漏")
	void repeatAfterExitIsConsumed() {
		EscExitSequence s = active();
		for(int i = 1; i <= 8; i++) escPress(s, T0 + i * 10L);
		s.setCaptureActive(false);
		EscExitSequence.Result rep = s.onKey(REPEAT, true, false, T0 + 100L);
		assertTrue(rep.consumed(), "退出后残留 ESC repeat 不应漏给共享 hover/菜单");
		// pending 仍等待真正的 release
		assertTrue(s.hasPendingExitRelease());
		assertTrue(s.onKey(RELEASE, true, false, T0 + 130L).consumed());
	}

	@Test
	@DisplayName("非捕获态不介入：ESC press/release/repeat 一律 consumed=false、不计数")
	void inactiveDoesNotIntervene() {
		EscExitSequence s = new EscExitSequence();
		EscExitSequence.Result p = s.onKey(PRESS, true, false, T0);
		assertFalse(p.consumed(), "NONE 态 ESC press 必须放行（游戏菜单/共享 hover）");
		assertEquals(0, p.count());
		assertFalse(p.exitTriggered());
		assertFalse(s.onKey(RELEASE, true, false, T0 + 50).consumed());
		assertFalse(s.onKey(REPEAT, true, false, T0 + 60).consumed());
		assertEquals(0, s.progress(T0 + 50));
	}

	@Test
	@DisplayName("注入时钟：无 now 参数重载走构造注入的 LongSupplier")
	void injectedClockIsUsed() {
		AtomicLong now = new AtomicLong(T0);
		EscExitSequence s = new EscExitSequence(1500L, now::get);
		s.setCaptureActive(true);
		assertEquals(1, s.onKey(PRESS, true, false).count());
		now.set(T0 + 1499L);
		assertEquals(1, s.progress(), "未超时");
		assertEquals(2, s.onKey(PRESS, true, false).count(), "1499ms 连续");
		now.set(T0 + 1499L + 1501L);
		assertEquals(0, s.progress(), "超时 progress 归零");
		assertEquals(1, s.onKey(PRESS, true, false).count(), "超时后重置");
	}
}
