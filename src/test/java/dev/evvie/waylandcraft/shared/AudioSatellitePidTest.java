package dev.evvie.waylandcraft.shared;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * B4① 修复证明（issue9 配套，native A1 契约的 Java 侧兜底）：
 * 窗口 PID 解析结果若指向 xwayland-satellite 本体，必须按"未知"处理
 * （0 → native monitor-fallback），绝不 per-app 直连 satellite 自己的流。
 *
 * satellite pid 来源 = 现有环境接口：satellite 在 try_lock_display 时把
 * 自己的 pid 写进 /tmp/.X{dpy}-lock（native satellite.rs 取证，零新增 JNI）。
 */
class AudioSatellitePidTest {

	@Test
	@DisplayName("isSatelliteSelfPid：仅在双方 pid 均为正且相等时为真")
	void selfPidTruthTable() {
		assertTrue(AudioCaptureManager.isSatelliteSelfPid(1234, 1234));
		assertFalse(AudioCaptureManager.isSatelliteSelfPid(1234, 5678));
		// satellitePid 未知（未启动/锁文件不可读）→ 绝不误伤真实应用 pid
		assertFalse(AudioCaptureManager.isSatelliteSelfPid(1234, 0));
		assertFalse(AudioCaptureManager.isSatelliteSelfPid(1234, -1));
		// 无效 pid 本身不参与比较
		assertFalse(AudioCaptureManager.isSatelliteSelfPid(0, 0));
		assertFalse(AudioCaptureManager.isSatelliteSelfPid(-5, -5));
	}

	@Test
	@DisplayName("satelliteLockFilePath：\":2\"/\"2\"/\"host:1\"/带 screen 号 → /tmp/.XN-lock")
	void lockPathParsing() {
		assertEquals("/tmp/.X2-lock", AudioCaptureManager.satelliteLockFilePath(":2"));
		assertEquals("/tmp/.X2-lock", AudioCaptureManager.satelliteLockFilePath("2"));
		assertEquals("/tmp/.X1-lock", AudioCaptureManager.satelliteLockFilePath("localhost:1"));
		assertEquals("/tmp/.X0-lock", AudioCaptureManager.satelliteLockFilePath(":0.0"));
		assertEquals("/tmp/.X3-lock", AudioCaptureManager.satelliteLockFilePath(" :3 "));
		assertNull(AudioCaptureManager.satelliteLockFilePath(null));
		assertNull(AudioCaptureManager.satelliteLockFilePath(""));
		assertNull(AudioCaptureManager.satelliteLockFilePath(":"));
		assertNull(AudioCaptureManager.satelliteLockFilePath(":x"));
		assertNull(AudioCaptureManager.satelliteLockFilePath(":-1"));
	}

	@Test
	@DisplayName("readSatellitePid：锁文件（%10d 右对齐+换行）→ pid；缺失/坏内容 → 0 不抛")
	void lockFileRoundTrip() throws Exception {
		// 选一个几乎不可能被占用的 display 号，测后清理，不污染真实 X 锁
		int dpy = 98271;
		Path lock = Path.of("/tmp/.X" + dpy + "-lock");
		Files.deleteIfExists(lock);
		try {
			assertEquals(0, AudioCaptureManager.readSatellitePid(":" + dpy), "锁文件不存在 → 0");

			Files.writeString(lock, String.format("%10d%n", 4242));
			assertEquals(4242, AudioCaptureManager.readSatellitePid(":" + dpy));

			Files.writeString(lock, "not-a-pid\n");
			assertEquals(0, AudioCaptureManager.readSatellitePid(":" + dpy), "坏内容 → 0（debug 日志留痕）");

			Files.writeString(lock, "-7");
			assertEquals(0, AudioCaptureManager.readSatellitePid(":" + dpy), "非正 pid → 0");
		} finally {
			Files.deleteIfExists(lock);
		}
	}

	@Test
	@DisplayName("display 未知（null）→ pid 0，自检整体跳过（不误伤）")
	void unknownDisplayIsBenign() {
		assertEquals(0, AudioCaptureManager.readSatellitePid(null));
		assertFalse(AudioCaptureManager.isSatelliteSelfPid(4242, AudioCaptureManager.readSatellitePid((String) null)));
	}
}
