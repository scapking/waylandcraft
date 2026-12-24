package dev.evvie.waylandcraft;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * v1.6.4 任务1 / v1.6.5：ESC 连续按 N 次退出捕获状态机单测（纯 JVM，零 MC/GLFW 依赖）。
 * v1.6.19 默认 3 次（G 模式；J 单次由调用方处理）；自定义次数（如 8）与边界 2/20 可用；
 * 越界 clamp；既有超时/其他键/REPEAT/模式重置/release 消费不泄漏/非捕获态不介入断言全部保留并适配默认 3。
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

	private static EscExitSequence active(int presses) {
		EscExitSequence s = new EscExitSequence(presses);
		s.setCaptureActive(true);
		return s;
	}

	private static EscExitSequence.Result escPress(EscExitSequence s, long now) {
		return s.onKey(PRESS, true, false, now);
	}

	@Test
	@DisplayName("默认次数为 3（常量/默认构造）；边界常量为 2..20")
	void defaultIsThree() {
		assertEquals(3, EscExitSequence.DEFAULT_PRESSES);
		assertEquals(3, EscExitSequence.REQUIRED_PRESSES, "旧别名与默认值同步");
		assertEquals(2, EscExitSequence.MIN_PRESSES);
		assertEquals(20, EscExitSequence.MAX_PRESSES);
		assertEquals(3, new EscExitSequence().requiredPresses());
	}

	@Test
	@DisplayName("默认 3 次：第 1..2 次 stay 不退出、计数递增、HUD 进度同步；第 3 次 EXIT")
	void defaultThreePressesExit() {
		EscExitSequence s = active();
		for(int i = 1; i <= 2; i++) {
			EscExitSequence.Result r = escPress(s, T0 + i * 200L);
			assertTrue(r.consumed(), "捕获态 ESC press 必须被消费（转发+不落菜单）");
			assertFalse(r.exitTriggered(), "第 " + i + " 次不得退出");
			assertEquals(i, r.count(), "第 " + i + " 次计数");
			assertEquals(i, s.progress(T0 + i * 200L), "HUD 进度");
		}
		EscExitSequence.Result last = escPress(s, T0 + 3 * 200L);
		assertTrue(last.consumed());
		assertTrue(last.exitTriggered(), "第 3 次必须触发退出");
		assertEquals(0, last.count(), "触发后进度归零");
		assertEquals(0, s.progress(T0 + 3 * 200L), "退出后不再显示进度");
		assertTrue(s.hasPendingExitRelease(), "等待配对 release 消费");
	}

	@Test
	@DisplayName("自定义 8 次仍工作：第 1..7 次不退出，第 8 次触发 EXIT")
	void customEightStillWorks() {
		EscExitSequence s = active(8);
		assertEquals(8, s.requiredPresses());
		for(int i = 1; i <= 7; i++) {
			EscExitSequence.Result r = escPress(s, T0 + i * 100L);
			assertTrue(r.consumed());
			assertFalse(r.exitTriggered());
			assertEquals(i, r.count());
			assertEquals(i, s.progress(T0 + i * 100L));
		}
		EscExitSequence.Result exit = escPress(s, T0 + 800L);
		assertTrue(exit.exitTriggered(), "第 8 次触发退出");
		assertTrue(exit.consumed());
		assertEquals(0, exit.count());
		assertTrue(s.hasPendingExitRelease());
	}

	@ParameterizedTest(name = "total={0}")
	@ValueSource(ints = {2, 3, 4, 8, 20})
	@DisplayName("参数化：任意合法 total 第 total 次退出，前面均不退出")
	void exitsAtConfiguredTotal(int total) {
		EscExitSequence s = active(total);
		assertEquals(total, s.requiredPresses());
		for(int i = 1; i < total; i++) {
			EscExitSequence.Result r = escPress(s, T0 + i * 50L);
			assertFalse(r.exitTriggered(), "total=" + total + " 第 " + i + " 次不得退出");
			assertEquals(i, r.count());
			assertEquals(i, s.progress(T0 + i * 50L));
		}
		EscExitSequence.Result last = escPress(s, T0 + total * 50L);
		assertTrue(last.exitTriggered(), "total=" + total + " 第 " + total + " 次必须退出");
		assertEquals(0, last.count());
	}

	@Test
	@DisplayName("越界 clamp 到 2..20：构造/三参构造/setRequiredPresses/reset 全部生效")
	void clampsOutOfRange() {
		assertEquals(2, new EscExitSequence(-5).requiredPresses());
		assertEquals(2, new EscExitSequence(0).requiredPresses());
		assertEquals(2, new EscExitSequence(1).requiredPresses());
		assertEquals(20, new EscExitSequence(21).requiredPresses());
		assertEquals(20, new EscExitSequence(999).requiredPresses());
		assertEquals(2, new EscExitSequence(1500L, () -> T0, 1).requiredPresses());
		assertEquals(20, new EscExitSequence(1500L, () -> T0, 50).requiredPresses());

		EscExitSequence s = active();
		s.setRequiredPresses(99);
		assertEquals(20, s.requiredPresses());
		s.setRequiredPresses(-1);
		assertEquals(2, s.requiredPresses());
		s.reset(8);
		assertEquals(8, s.requiredPresses());
		s.reset(100);
		assertEquals(20, s.requiredPresses());
	}

	@Test
	@DisplayName("setRequiredPresses/reset 立即切换 total 并清空捕获中已积累的进度")
	void changingTotalResetsProgress() {
		EscExitSequence s = active(4);
		escPress(s, T0);
		escPress(s, T0 + 100);
		escPress(s, T0 + 200);
		assertEquals(3, s.progress(T0 + 200));

		s.setRequiredPresses(8);
		assertEquals(8, s.requiredPresses());
		assertEquals(0, s.progress(T0 + 200), "切换 total 必须重置已积累进度");
		assertEquals(1, escPress(s, T0 + 300).count(), "下一轮按新 total 从 1 计数");
		for(int i = 2; i <= 7; i++) {
			assertEquals(i, escPress(s, T0 + 300 + i * 10L).count());
		}
		assertTrue(escPress(s, T0 + 420).exitTriggered(), "新 total=8 第 8 次退出");

		// 重新进入捕获后按新 total=2 生效
		s.setCaptureActive(false);
		s.setCaptureActive(true);
		s.reset(2);
		assertEquals(1, escPress(s, T0 + 500).count());
		assertTrue(escPress(s, T0 + 510).exitTriggered(), "新 total=2 第 2 次退出");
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

		// 第 3 次触发退出后进入新一轮捕获：pending 清掉、计数从 1 开始
		for(int i = 2; i <= 3; i++) escPress(s, T0 + 200 + i * 10L);
		assertTrue(s.hasPendingExitRelease());
		s.setCaptureActive(false);
		assertTrue(s.hasPendingExitRelease(), "解除捕获保留 pending（供退出 release 消费）");
		s.setCaptureActive(true);
		assertFalse(s.hasPendingExitRelease(), "重新进入捕获清掉遗留 pending");
		assertEquals(1, escPress(s, T0 + 1000).count());
	}

	@Test
	@DisplayName("第 3 次触发退出后：其随后的 ESC release 被消费、不泄漏、不二次退出")
	void releaseAfterExitIsConsumedNotLeaked() {
		EscExitSequence s = active();
		for(int i = 1; i <= 2; i++) escPress(s, T0 + i * 10L);
		EscExitSequence.Result exit = escPress(s, T0 + 40L);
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
	@DisplayName("第 3 次触发退出后按住 ESC 的 REPEAT 也被吞掉，不泄漏")
	void repeatAfterExitIsConsumed() {
		EscExitSequence s = active();
		for(int i = 1; i <= 3; i++) escPress(s, T0 + i * 10L);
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
		assertEquals(3, s.requiredPresses(), "两参构造仍用默认 3 次");
		assertEquals(1, s.onKey(PRESS, true, false).count());
		now.set(T0 + 1499L);
		assertEquals(1, s.progress(), "未超时");
		assertEquals(2, s.onKey(PRESS, true, false).count(), "1499ms 连续");
		now.set(T0 + 1499L + 1501L);
		assertEquals(0, s.progress(), "超时 progress 归零");
		assertEquals(1, s.onKey(PRESS, true, false).count(), "超时后重置");
	}
}
