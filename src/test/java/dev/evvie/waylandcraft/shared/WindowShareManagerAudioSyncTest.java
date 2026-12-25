package dev.evvie.waylandcraft.shared;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 多窗口音频启动语义（v1.6.20）：
 * 每个共享窗口独立启动自己的捕获轨，不再只允许"最近一个窗口"出声；
 * 过期任务（窗口已停止共享/意图撤销）和已存在的轨仍要幂等跳过。
 */
class WindowShareManagerAudioSyncTest {

	@Test
	@DisplayName("多个共享窗口各自独立通过启动判断（不再合并/抢占）")
	void everySharedWindowStartsIndependently() {
		for(long handle = 1; handle <= 5; handle++) {
			assertTrue(WindowShareManager.shouldStartAudioForHandle(handle, true, true, false),
				"窗口 0x" + Long.toHexString(handle) + " 应独立启动音频捕获");
		}
	}

	@Test
	@DisplayName("窗口停止共享或意图撤销后，过期 start 任务跳过")
	void staleStartIntentIsSkipped() {
		assertFalse(WindowShareManager.shouldStartAudioForHandle(7L, false, true, false));
		assertFalse(WindowShareManager.shouldStartAudioForHandle(7L, true, false, false));
		assertFalse(WindowShareManager.shouldStartAudioForHandle(7L, false, false, false));
	}

	@Test
	@DisplayName("同一窗口已有捕获轨时幂等跳过，不影响其它窗口")
	void alreadyStartedHandleIsIdempotent() {
		assertFalse(WindowShareManager.shouldStartAudioForHandle(9L, true, true, true));
		assertTrue(WindowShareManager.shouldStartAudioForHandle(10L, true, true, false));
	}

	@Test
	@DisplayName("handle=0 非法")
	void zeroHandleNeverStarts() {
		assertFalse(WindowShareManager.shouldStartAudioForHandle(0L, true, true, false));
	}
}
