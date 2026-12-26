package dev.evvie.waylandcraft.shared;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * v1.6.21 性能/画质架构护栏（源码接线自检）：
 * - 本地窗口：脏签名跳过无变化整窗重合成；
 * - 共享发送：事件驱动捕获 + WCL1 无损 + 大帧分片（不再走 JPEG/全帧 diff 拷贝）；
 * - 观众：逐渲染帧推进 + WCL1 解码 + 直写 NativeImage RGBA + 纹理硬上限；
 * - 服务端：接收即 signal 立即 drain（不再等 2 tick / 20fps 批）；
 * - 远程控制：开关 false，保留实现代码。
 */
class PerformanceArchitectureTest {

	private static String source(String rel) throws Exception {
		Path p = Path.of(System.getProperty("user.dir"))
			.resolve("src/main/java/dev/evvie/waylandcraft").resolve(rel).normalize();
		assumeTrue(Files.isRegularFile(p), "非源码树工作目录跳过: " + rel);
		return Files.readString(p);
	}

	@Test
	@DisplayName("本地：WindowFramebuffer 签名快路径 + WLCSurface 内容版本")
	void localDirtySkipWiring() throws Exception {
		String fb = source("render/WindowFramebuffer.java");
		assertTrue(fb.contains("private long computeRenderSignature()"));
		assertTrue(fb.contains("signature == lastRenderedSignature"));
		assertTrue(fb.contains("public long getRenderVersion()"));
		String surface = source("bridge/WLCSurface.java");
		assertTrue(surface.contains("private long contentRevision"));
		assertTrue(surface.contains("next != this.bufferScale"), "同值 scale 不递增版本");
	}

	@Test
	@DisplayName("共享发送：事件驱动门 + WCL1 无损 + 大帧分片；不再在热路径 hasSignificantChange/JPEG")
	void senderLosslessEventWiring() throws Exception {
		String share = source("shared/WindowShareManager.java");
		assertTrue(share.contains("LosslessCodec.encode("));
		assertTrue(share.contains("sendChunkedFrame("));
		assertTrue(share.contains("getRenderVersion()"));
		assertTrue(share.contains("settlePending"));
		assertFalse(share.contains("captureRawFrame(state.windowHandle, fb, effectiveScale)"),
			"Wayland 捕获应锁定 1.0 不缩放");
		assertFalse(share.contains("hasSignificantChange("), "事件驱动后不得再做全帧 diff 拷贝");
		String capture = source("shared/ImageCapture.java");
		assertTrue(capture.contains("果 = 1.0") || capture.contains("boolean direct = Math.abs(scale - 1.0f)"),
			"scale=1 直读源 FBO 不缩放");
		assertFalse(capture.contains("ByteBuffer[] bufs = new ByteBuffer[2]"), "raw slot 应单槽省内存");
	}

	@Test
	@DisplayName("观众：逐帧 tick + WCL1/RGBA 直写 + 纹理硬上限")
	void viewerWiring() throws Exception {
		String rr = source("shared/RemoteWindowRenderer.java");
		assertTrue(rr.contains("LosslessCodec.decode("));
		assertTrue(rr.contains("writeRgbaPixelsToNative("));
		assertTrue(rr.contains("evictOldestTexture()"));
		assertFalse(rr.contains("ClientTickEvents.END_CLIENT_TICK.register"), "不得再把共享上传钉在 20Hz client tick");
		String wlc = source("WaylandCraft.java");
		assertTrue(wlc.contains("remoteWindowRenderer.tick()"), "渲染帧须推进共享渲染器");
	}

	@Test
	@DisplayName("服务端：事件驱动 signalDrain/drainNow + 分片重组")
	void serverEventDrivenWiring() throws Exception {
		String relay = source("network/SharedWindowFrameRelay.java");
		assertTrue(relay.contains("signalDrain()"));
		assertTrue(relay.contains("drainNow(MinecraftServer server)"));
		assertTrue(relay.contains("acceptChunk(SharedWindowImageChunkPayload"));
		String client = source("network/SharedWindowClientHandler.java");
		assertTrue(client.contains("handleWindowImageChunk("));
		assertTrue(client.contains("SharedWindowImageChunkPayload.TYPE"));
	}
}
