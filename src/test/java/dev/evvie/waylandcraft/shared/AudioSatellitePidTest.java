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
 * （0 → native waiting 等出声，裁定 2026-11-30 后不再 monitor-fallback），
 * 绝不 per-app 直连 satellite 自己的流。
 *
 * B4①r 红线（用户裁定 2026-11-30）：satellite 自检仅在 comm==Xwayland 类
 * 窗口路径生效——原生 wayland 窗口的真实 pid 绝不因 XSERVER 名单/锁文件
 * 陈旧被误清零。
 *
 * satellite pid 来源 = 现有环境接口：satellite 在 try_lock_display 时把
 * 自己的 pid 写进 /tmp/.X{dpy}-lock（native satellite.rs 取证，零新增 JNI）。
 */
class AudioSatellitePidTest {

	@Test
	@DisplayName("B4①r 红线：原生 wayland 真实 pid 绝不被 satellite 自检清零")
	void nativeWaylandPidNeverZeroed() {
		// 真实应用（comm=chrome）+ pid≠satellite → 放行
		assertFalse(AudioCaptureManager.distrustWaylandPeerPid(5150, 4437, "chrome"));
		// 锁文件陈旧误撞：应用 pid 恰等于（旧）satellite pid，但 comm 是真实应用 → 放行
		assertFalse(AudioCaptureManager.distrustWaylandPeerPid(4437, 4437, "firefox"));
		assertFalse(AudioCaptureManager.distrustWaylandPeerPid(4437, 4437, "java"));
		// comm 读不到（无证据）→ 宁漏不误伤：放行 SO_PEERCRED 结果
		assertFalse(AudioCaptureManager.distrustWaylandPeerPid(4437, 4437, null));
		assertFalse(AudioCaptureManager.distrustWaylandPeerPid(4437, 4437, "   "));
		// satellitePid 未知 → 整条自检不生效
		assertFalse(AudioCaptureManager.distrustWaylandPeerPid(4437, 0, "Xwayland"));
	}

	@Test
	@DisplayName("B4①r：仅 pid==satellite 且 comm 命中 X 桥接名单才否决（旧 .so 兜底）")
	void xbridgePidDistrusted() {
		assertTrue(AudioCaptureManager.distrustWaylandPeerPid(4437, 4437, "Xwayland"));
		assertTrue(AudioCaptureManager.distrustWaylandPeerPid(4437, 4437, "xwayland-satell"));
		// 大小写/前后空白容错（内核 comm 原样大写 Xwayland，读侧可能有尾随 \n）
		assertTrue(AudioCaptureManager.distrustWaylandPeerPid(4437, 4437, "  XWAYLAND  "));
	}

	@Test
	@DisplayName("B4①r isXserverLikeComm：与 native XSERVER_COMMS 名单语义对齐")
	void xserverCommListParity() {
		assertTrue(AudioCaptureManager.isXserverLikeComm("Xwayland"));
		assertTrue(AudioCaptureManager.isXserverLikeComm("xwayland-satell")); // 15 字符截断形态
		assertTrue(AudioCaptureManager.isXserverLikeComm("xwayland-satellite"));
		assertTrue(AudioCaptureManager.isXserverLikeComm("xwayland-satellite-linux-gnu-x86_64"));
		assertFalse(AudioCaptureManager.isXserverLikeComm("chrome"));
		assertFalse(AudioCaptureManager.isXserverLikeComm("firefox"));
		assertFalse(AudioCaptureManager.isXserverLikeComm("java"));
		assertFalse(AudioCaptureManager.isXserverLikeComm(""));
		assertFalse(AudioCaptureManager.isXserverLikeComm("  "));
		assertFalse(AudioCaptureManager.isXserverLikeComm(null));
		// 真应用绝不落名单（红线：native pid 放行）
		assertFalse(AudioCaptureManager.isXserverLikeComm("wayland-app"));
	}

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
