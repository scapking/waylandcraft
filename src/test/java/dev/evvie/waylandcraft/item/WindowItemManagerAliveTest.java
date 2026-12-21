package dev.evvie.waylandcraft.item;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import dev.evvie.waylandcraft.capture.VirtualCaptureWindow;

/**
 * v1.6.7 纯函数测试：
 * - alive_windows 同步列表把活动虚拟捕获合成句柄并入真实 toplevel 句柄
 *   （服务端 isHandleValid 据此保留捕获物品）；
 * - 捕获物品显示名（中文后缀）。
 */
class WindowItemManagerAliveTest {

	@Test
	@DisplayName("mergeAliveHandles：真实句柄在前、虚拟句柄追加、去重保序、空数组合并")
	void mergeAliveHandles() {
		long synthetic = VirtualCaptureWindow.syntheticHandle(97);
		assertArrayEquals(new long[]{1L, 2L, synthetic},
			WindowItemManager.mergeAliveHandles(new long[]{1L, 2L}, new long[]{synthetic}));
		assertArrayEquals(new long[]{synthetic},
			WindowItemManager.mergeAliveHandles(new long[0], new long[]{synthetic}));
		assertArrayEquals(new long[]{1L, 2L},
			WindowItemManager.mergeAliveHandles(new long[]{1L, 2L}, new long[0]));
		assertArrayEquals(new long[]{7L, 9L},
			WindowItemManager.mergeAliveHandles(new long[]{7L, 9L, 7L}, new long[]{9L}),
			"重复句柄去重且保持首次出现顺序");
		assertArrayEquals(new long[0], WindowItemManager.mergeAliveHandles(null, null));
		assertArrayEquals(new long[]{3L}, WindowItemManager.mergeAliveHandles(null, new long[]{3L}));
	}

	@Test
	@DisplayName("formatCaptureItemName：标题+桌面捕获后缀；空/空白回退 Portal Capture")
	void captureItemName() {
		assertEquals("Monitor eDP-1（桌面捕获）", WindowItemManager.formatCaptureItemName("Monitor eDP-1"));
		assertEquals("Portal Capture（桌面捕获）", WindowItemManager.formatCaptureItemName("Portal Capture"));
		assertEquals("Portal Capture（桌面捕获）", WindowItemManager.formatCaptureItemName(null));
		assertEquals("Portal Capture（桌面捕获）", WindowItemManager.formatCaptureItemName("   "));
		assertEquals("Area 640x480（桌面捕获）", WindowItemManager.formatCaptureItemName("  Area 640x480  "));
	}
}
