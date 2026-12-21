package dev.evvie.waylandcraft;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import dev.evvie.waylandcraft.WindowSizePolicy.Resolution;

/**
 * v1.6.4 任务1 纯函数测试：
 * - 全局分辨率字符串 normalize/parse/format/clamp（auto/非法回退、越界 clamp）；
 * - resolveOutputTarget：auto 逐值=MC 窗口旧行为，显式=全局优先；
 * - resolveFullscreenSize：每窗首选尺寸优先于 output；
 * - userResizeTarget 不受全局分辨率限制（用户红线：全局设小也不裁剪显式 resize）。
 */
class WindowSizePolicyTest {

	@Test
	@DisplayName("normalize：null/空白/auto（忽略大小写）→ auto")
	void normalizeAuto() {
		assertEquals("auto", WindowSizePolicy.normalize(null));
		assertEquals("auto", WindowSizePolicy.normalize(""));
		assertEquals("auto", WindowSizePolicy.normalize("   "));
		assertEquals("auto", WindowSizePolicy.normalize("auto"));
		assertEquals("auto", WindowSizePolicy.normalize(" AUTO "));
	}

	@Test
	@DisplayName("normalize：WxH（x/X 分隔、允许空白）规范为大写小写统一的 WxH")
	void normalizeExplicit() {
		assertEquals("1920x1080", WindowSizePolicy.normalize("1920x1080"));
		assertEquals("1600x900", WindowSizePolicy.normalize(" 1600 X 900 "));
		assertEquals("1080x1920", WindowSizePolicy.normalize("1080x1920"));
	}

	@Test
	@DisplayName("normalize：数值越界逐维 clamp 到 1..10000；非法格式/非整数回退 auto")
	void normalizeClampAndFallback() {
		assertEquals("1x900", WindowSizePolicy.normalize("0x900"));
		assertEquals("1x1", WindowSizePolicy.normalize("-50x-1"));
		assertEquals("10000x1080", WindowSizePolicy.normalize("99999x1080"));
		assertEquals("1600x10000", WindowSizePolicy.normalize("1600x999999"));
		assertEquals("auto", WindowSizePolicy.normalize("abc"));
		assertEquals("auto", WindowSizePolicy.normalize("1920"));
		assertEquals("auto", WindowSizePolicy.normalize("1920x"));
		assertEquals("auto", WindowSizePolicy.normalize("1920x1080x1"));
		assertEquals("auto", WindowSizePolicy.normalize("1.5x2"));
		assertEquals("auto", WindowSizePolicy.normalize("999999999999x10"));
	}

	@Test
	@DisplayName("parse/format/isExplicit：显式解析与格式化一致；auto/非法 → null")
	void parseFormat() {
		assertNull(WindowSizePolicy.parse("auto"));
		assertNull(WindowSizePolicy.parse(null));
		assertNull(WindowSizePolicy.parse("garbage"));
		assertFalse(WindowSizePolicy.isExplicit("auto"));
		assertTrue(WindowSizePolicy.isExplicit("1600x900"));

		Resolution r = WindowSizePolicy.parse(" 1600 X 900 ");
		assertNotNull(r);
		assertEquals(1600, r.width());
		assertEquals(900, r.height());
		assertEquals("1600x900", WindowSizePolicy.format(r.width(), r.height()));
		assertEquals("1x10000", WindowSizePolicy.format(-5, 99999));
	}

	@Test
	@DisplayName("resolveOutputTarget：auto=MC 窗口逐值透传；显式=全局尺寸不被 MC 窗口覆盖")
	void resolveOutputTarget() {
		Resolution auto = WindowSizePolicy.resolveOutputTarget("auto", 1920, 1080);
		assertEquals(1920, auto.width());
		assertEquals(1080, auto.height());

		// 显式档：MC 窗口尺寸变化不影响目标（每 tick 以全局为准）
		Resolution explicit = WindowSizePolicy.resolveOutputTarget("1600x900", 1920, 1080);
		assertEquals(1600, explicit.width());
		assertEquals(900, explicit.height());
		Resolution explicit2 = WindowSizePolicy.resolveOutputTarget("1600x900", 3840, 2160);
		assertEquals(1600, explicit2.width());
		assertEquals(900, explicit2.height());

		// 非法回退 auto（逐值旧行为）
		Resolution fallback = WindowSizePolicy.resolveOutputTarget("bogus", 1280, 720);
		assertEquals(1280, fallback.width());
		assertEquals(720, fallback.height());
	}

	@Test
	@DisplayName("resolveFullscreenSize：首选有效优先，否则 output（0/负数/单维缺失回退 output）")
	void resolveFullscreenSize() {
		Resolution pref = WindowSizePolicy.resolveFullscreenSize(1080, 1920, 1920, 1080);
		assertEquals(1080, pref.width());
		assertEquals(1920, pref.height());

		Resolution noPref = WindowSizePolicy.resolveFullscreenSize(0, 0, 1600, 900);
		assertEquals(1600, noPref.width());
		assertEquals(900, noPref.height());

		Resolution partial = WindowSizePolicy.resolveFullscreenSize(1080, 0, 1920, 1080);
		assertEquals(1920, partial.width());
		assertEquals(1080, partial.height());

		Resolution negative = WindowSizePolicy.resolveFullscreenSize(-1, 500, 1920, 1080);
		assertEquals(1920, negative.width());
		assertEquals(1080, negative.height());

		assertNull(WindowSizePolicy.fullscreenPreference(0, 0));
		assertNull(WindowSizePolicy.fullscreenPreference(1080, 0));
		assertNotNull(WindowSizePolicy.fullscreenPreference(1080, 1920));
	}

	@Test
	@DisplayName("用户红线：/wl resize 显式目标不受全局分辨率限制（全局 160x90 也不裁剪 1080x1920）")
	void explicitResizeNotClippedByGlobalResolution() {
		Resolution global = WindowSizePolicy.resolveOutputTarget("160x90", 1920, 1080);
		assertEquals(160, global.width());
		assertEquals(90, global.height());

		Resolution resize = WindowSizePolicy.userResizeTarget(1080, 1920);
		assertEquals(1080, resize.width());
		assertEquals(1920, resize.height(), "不得被全局更小的 160x90 裁剪");
		assertTrue(resize.width() > global.width());
		assertTrue(resize.height() > global.height());

		// 只受自身 1..10000 边界约束
		Resolution clamped = WindowSizePolicy.userResizeTarget(0, 20000);
		assertEquals(1, clamped.width());
		assertEquals(10000, clamped.height());
	}
}
