package dev.evvie.waylandcraft.network;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * B1 修复证明（issue8 断线卡死）：客户端→服务端发送的统一收口语义。
 *
 * 断线竞态窗（DISCONNECT 已把 connection 置 null，shareStates/音频 started
 * 还没被 executor 清掉）内，裸 ClientPlayNetworking.send 对空连接抛
 * IllegalStateException，从渲染 tick / execute 回调 / 命令线程上抛刷崩。
 *
 * 分两层：
 * 1. 纯函数层 canSendToServer 的真值表；
 * 2. 源码层红线扫描（同 MixinPackageHygieneTest 手法）：共享链路的每个发送口
 *    都必须经 sendIfConnected，禁止再出现对 ClientPlayNetworking.send 的裸调用
 *    ——防止后续改动绕过守卫把崩溃带回来。
 * sendIfConnected 本身触碰 Minecraft.getInstance()，无游戏运行时不可执行，
 * 由第 2 层结构断言 + 守卫逻辑在纯函数上覆盖。
 */
class ClientSendGateTest {

	@Test
	@DisplayName("canSendToServer：仅当存在 play 连接时为 true")
	void gateMirrorsConnection() {
		assertTrue(SharedWindowClientHandler.canSendToServer(true));
		assertFalse(SharedWindowClientHandler.canSendToServer(false));
	}

	@Test
	@DisplayName("源码红线：SharedWindowClientHandler 的裸 send 只允许出现在 sendIfConnected 内部")
	void clientHandlerHasNoRawSendOutsideHelper() throws IOException {
		Path src = sourceOf("network/SharedWindowClientHandler.java");
		String text = Files.readString(src);

		// 找到唯一的 ClientPlayNetworking.send( 出现处，必须在 sendIfConnected 方法体内
		int sendCount = occurrences(text, "ClientPlayNetworking.send(");
		assertEquals(1, sendCount,
			"SharedWindowClientHandler 应只剩 sendIfConnected 一处裸 ClientPlayNetworking.send，实际 " + sendCount + " 处");
		int helperIdx = text.indexOf("public static boolean sendIfConnected(");
		assertTrue(helperIdx >= 0, "sendIfConnected helper 必须存在");
		int sendIdx = text.indexOf("ClientPlayNetworking.send(");
		assertTrue(sendIdx > helperIdx, "唯一裸 send 必须位于 sendIfConnected 之后（helper 内部）");
	}

	@Test
	@DisplayName("源码红线：共享链路发送口（register/unregister/perm/frame/audio）全部走守卫，无裸 send")
	void sharedSendSitesAreGated() throws IOException {
		String handler = Files.readString(sourceOf("network/SharedWindowClientHandler.java"));
		for(String method : new String[] {
				"requestWindowRegister(long windowHandle, String windowTitle, String targetPlayer)",
				"requestWindowUnregister(long windowHandle)",
				"sendWindowPermCommand(long windowHandle, byte action, String targetName,",
				"sendInviteResponse(long windowHandle, String requesterName,",
				"sendInteraction(long windowHandle, SharedWindowInteractionPayload.InteractionType type," }) {
			int idx = handler.indexOf(method);
			assertTrue(idx >= 0, "发送口签名变化，请同步本测试: " + method);
			// 方法体起点到下一个顶层方法（粗略：取签名后 500 字符窗口）必须含 sendIfConnected
			String body = handler.substring(idx, Math.min(handler.length(), idx + 700));
			assertTrue(body.contains("sendIfConnected"), "发送口未走统一守卫: " + method);
		}

		// WindowShareManager 帧发送 / AudioCaptureManager 分包发送：禁止裸 send，必须走收口
		String share = Files.readString(sourceOf("shared/WindowShareManager.java"));
		assertFalse(share.contains("ClientPlayNetworking.send("),
			"WindowShareManager 不应再有裸 ClientPlayNetworking.send（finishEncodedFrame 必须走 sendIfConnected）");
		assertTrue(share.contains("SharedWindowClientHandler.sendIfConnected(imagePayload"),
			"finishEncodedFrame 必须经 sendIfConnected 发送帧");

		String audio = Files.readString(sourceOf("shared/AudioCaptureManager.java"));
		assertFalse(audio.contains("ClientPlayNetworking.send("),
			"AudioCaptureManager 不应再有裸 ClientPlayNetworking.send（tick 发送必须走 sendIfConnected）");
		assertTrue(audio.contains("SharedWindowClientHandler.canSendToServer(Minecraft.getInstance().getConnection() != null)"),
			"AudioCaptureManager.tick 必须有连接守卫（canSendToServer）");
	}

	private static Path sourceOf(String rel) {
		Path src = Path.of(System.getProperty("user.dir"))
			.resolve("src/main/java/dev/evvie/waylandcraft").resolve(rel).normalize();
		assumeTrue(Files.isRegularFile(src), "非源码树工作目录（CI jar 测试等）跳过");
		return src;
	}

	private static int occurrences(String hay, String needle) {
		int count = 0, idx = 0;
		while((idx = hay.indexOf(needle, idx)) >= 0) { count++; idx += needle.length(); }
		return count;
	}
}
