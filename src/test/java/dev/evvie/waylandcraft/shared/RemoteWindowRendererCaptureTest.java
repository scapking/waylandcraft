package dev.evvie.waylandcraft.shared;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * v1.6.7 捕获直传路径纯函数测试：
 * - captureUploadNeeded：物品未放置/无帧/画面静止且纹理仍在时不重复上传 GPU；
 *   新帧、纹理缺失、亮度变化才上传；
 * - directRgbaFits：直接 ByteBuffer 的帧头偏移/容量边界与溢出防御。
 */
class RemoteWindowRendererCaptureTest {

	@Test
	@DisplayName("captureUploadNeeded：无帧/无显示不上传；脏帧/缺纹理/亮度变化才上传")
	void captureUploadNeededTruthTable() {
		assertFalse(RemoteWindowRenderer.captureUploadNeeded(false, true, true, true, true),
			"无新帧且无保留帧不上传");
		assertFalse(RemoteWindowRenderer.captureUploadNeeded(true, false, false, true, true),
			"物品未放置（无显示）不上传 GPU，仅保留缓冲最新帧");
		assertFalse(RemoteWindowRenderer.captureUploadNeeded(true, true, true, false, false),
			"画面静止、纹理仍在、亮度未变：跳过重复上传");
		assertTrue(RemoteWindowRenderer.captureUploadNeeded(true, true, true, true, false),
			"新帧（frameDirty）必须上传");
		assertTrue(RemoteWindowRenderer.captureUploadNeeded(true, true, false, false, false),
			"纹理缺失（被清理/尺寸重建）必须补传保留帧");
		assertTrue(RemoteWindowRenderer.captureUploadNeeded(true, true, true, false, true),
			"亮度变化必须用同一保留帧重传");
		assertTrue(RemoteWindowRenderer.captureUploadNeeded(true, true, false, true, true),
			"首帧/放置首 tick：全条件触发上传");
	}

	@Test
	@DisplayName("directRgbaFits：8 字节头 offset 边界、容量不足/非法尺寸/整数溢出拒绝")
	void directRgbaFitsBounds() {
		assertTrue(RemoteWindowRenderer.directRgbaFits(640, 480, 8, 8 + 640 * 480 * 4));
		assertFalse(RemoteWindowRenderer.directRgbaFits(640, 480, 8, 8 + 640 * 480 * 4 - 1));
		assertTrue(RemoteWindowRenderer.directRgbaFits(1, 1, 0, 4));
		assertFalse(RemoteWindowRenderer.directRgbaFits(1, 1, 1, 4));
		assertFalse(RemoteWindowRenderer.directRgbaFits(0, 1, 8, 8));
		assertFalse(RemoteWindowRenderer.directRgbaFits(1, 0, 8, 8));
		assertFalse(RemoteWindowRenderer.directRgbaFits(1, 1, -1, 16));
		assertFalse(RemoteWindowRenderer.directRgbaFits(1, 1, 16, 16));
		assertFalse(RemoteWindowRenderer.directRgbaFits(Integer.MAX_VALUE, Integer.MAX_VALUE, 0, Integer.MAX_VALUE),
			"超大尺寸乘法溢出必须拒绝而非误判通过");
	}
}
