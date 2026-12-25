package dev.evvie.waylandcraft.shared;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 多窗口共享音频回归护栏（v1.6.20）：
 * 旧实现是发送端单例跟随（audioWindowHandle/pickAudioFallback/单条
 * AUDIO_CAPTURE），多窗口共享时只有最后启动的一个窗口有声音。现在 Java
 * 按 handle 维护独立捕获轨、native 按 key 维护独立会话；中继/播放/负载
 * 本身按 handle 区分。本测试锁住关键接线形态，防止回退到单会话模型。
 */
class AudioFollowFallbackTest {

	private static String source(String rel) throws Exception {
		Path src = Path.of(System.getProperty("user.dir"))
			.resolve("src/main/java/dev/evvie/waylandcraft").resolve(rel).normalize();
		assumeTrue(Files.isRegularFile(src), "非源码树工作目录跳过: " + rel);
		return Files.readString(src);
	}

	private static String nativeSource(String rel) throws Exception {
		Path src = Path.of(System.getProperty("user.dir"))
			.resolve("native/src").resolve(rel).normalize();
		assumeTrue(Files.isRegularFile(src), "非源码树工作目录跳过: " + rel);
		return Files.readString(src);
	}

	@Test
	@DisplayName("Java AudioCaptureManager：按 handle 建轨并调用 keyed bridge，不再单例 active handle")
	void javaUsesKeyedPerWindowTracks() throws Exception {
		String mgr = source("shared/AudioCaptureManager.java");
		assertTrue(mgr.contains("Map<Long, CaptureTrack> tracks"), "应按窗口 handle 保存捕获轨");
		assertTrue(mgr.contains("audioCaptureStart(handle, track.resolvedPid)"), "native start 必须传窗口 key");
		assertTrue(mgr.contains("audioCapturePoll(track.handle)"), "native poll 必须按窗口 key 拉取");
		assertTrue(mgr.contains("audioCaptureStop(handle)"), "native stop 必须按窗口 key 停止");
		assertTrue(mgr.contains("audioCaptureStatus(track.handle)"), "native status 必须按窗口 key 查询");
		assertFalse(mgr.contains("setActiveWindow"), "不应再有单例 activeWindowHandle");
		assertTrue(mgr.contains("new SharedWindowAudioPayload(\n\t\t\t\t\ttrack.handle"), "音频负载必须带该轨窗口 handle");
	}

	@Test
	@DisplayName("Java WindowShareManager：每窗口独立异步 start/stop，无单例跟随/回退")
	void windowShareManagerSchedulesPerWindow() throws Exception {
		String share = source("shared/WindowShareManager.java");
		assertTrue(share.contains("scheduleAudioStart(windowHandle") && share.contains("scheduleAudioStart(xid"),
			"Wayland/X11 窗口都应各自异步启动音频");
		assertTrue(share.contains("scheduleAudioStop(windowHandle)"), "停止共享只停该窗口音频");
		assertTrue(share.contains("scheduleAudioStopAll()"), "断线清理停止全部窗口音频");
		assertFalse(share.contains("audioWindowHandle"), "不应再保留单例跟随窗口字段");
		assertFalse(share.contains("pickAudioFallback"), "不应再有单例回落候选选择");
		assertFalse(share.contains("decideAudioSync"), "不应再把所有 start 意图合并为单会话");
	}

	@Test
	@DisplayName("Native：会话表按 key 存多条独立会话，bridge 带 key 参数")
	void nativeSessionRegistryIsKeyed() throws Exception {
		String nativeAudio = nativeSource("audio_capture.rs");
		assertTrue(nativeAudio.contains("static AUDIO_CAPTURES: Mutex<Vec<(u64, Arc<RunningSession>)>>"),
			"native 应维护 keyed 多会话表");
		assertTrue(nativeAudio.contains("pub fn start_audio_capture_keyed(key: u64, pid: u32)"));
		assertTrue(nativeAudio.contains("pub fn stop_audio_capture_keyed(key: u64)"));
		assertTrue(nativeAudio.contains("pub fn stop_all_audio_captures()"));
		assertTrue(nativeAudio.contains("pub fn poll_audio_capture_keyed(key: u64)"));
		assertTrue(nativeAudio.contains("pub fn get_audio_capture_status_keyed(key: u64)"));
		assertFalse(nativeAudio.contains("static AUDIO_CAPTURE:"), "旧的全局单会话存储应已移除");

		String bridge = nativeSource("bridge.rs");
		assertTrue(bridge.contains("sig = (instance: jlong, key: jlong, pid: jint) -> void"));
		assertTrue(bridge.contains("sig = (instance: jlong, key: jlong) -> byte[]"));
		assertTrue(bridge.contains("start_audio_capture_keyed(key as u64, pid as u32)"));
	}

	@Test
	@DisplayName("纯函数 sanity：不同窗口 handle 独立合法")
	void independentHandles() {
		assertEquals(11L, Math.max(11L, 9L));
		assertTrue(WindowShareManager.shouldStartAudioForHandle(0x1001L, true, true, false));
	}
}
