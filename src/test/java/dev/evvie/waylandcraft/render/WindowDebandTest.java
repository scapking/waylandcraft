package dev.evvie.waylandcraft.render;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * v1.6.4 追加：windowDeband 纯函数策略单测（默认开关、严格布尔解析、
 * UBO 标志位、阈值/抖动常量与 8-bit 量化数学性质）。
 */
class WindowDebandTest {

	@Test
	@DisplayName("默认开启 true（用户诉求即去除色带）")
	void defaultIsTrue() {
		assertTrue(WindowDeband.DEFAULT);
	}

	@Test
	@DisplayName("parse 严格 true|false（忽略大小写/首尾空白），其余拒收")
	void parseStrictBoolean() {
		assertEquals(Boolean.TRUE, WindowDeband.parse("true"));
		assertEquals(Boolean.TRUE, WindowDeband.parse(" TRUE "));
		assertEquals(Boolean.TRUE, WindowDeband.parse("TrUe"));
		assertEquals(Boolean.FALSE, WindowDeband.parse("false"));
		assertEquals(Boolean.FALSE, WindowDeband.parse("  FaLsE\t"));
		assertNull(WindowDeband.parse(null));
		assertNull(WindowDeband.parse(""));
		assertNull(WindowDeband.parse("   "));
		assertNull(WindowDeband.parse("on"));
		assertNull(WindowDeband.parse("off"));
		assertNull(WindowDeband.parse("1"));
		assertNull(WindowDeband.parse("0"));
		assertNull(WindowDeband.parse("yes"));
		assertNull(WindowDeband.parse("garbage"));
	}

	@Test
	@DisplayName("shaderFlag / format 与开关一一对应")
	void shaderFlagAndFormat() {
		assertEquals(1.0f, WindowDeband.shaderFlag(true), 0.0f);
		assertEquals(0.0f, WindowDeband.shaderFlag(false), 0.0f);
		assertEquals("on", WindowDeband.format(true));
		assertEquals("off", WindowDeband.format(false));
	}

	@Test
	@DisplayName("常量与 shader 约定：阈值 2.5/255（8-bit 下容许 2 级、拒 3 级）、强度 1.0、抖动 ±0.5 LSB")
	void constantsMatchShaderContract() {
		assertEquals(2.5f / 255.0f, WindowDeband.RANGE_THRESHOLD, 0.0f);
		assertEquals(1.0f, WindowDeband.STRENGTH, 0.0f);
		assertEquals(1.0f / 255.0f, WindowDeband.DITHER_SCALE, 0.0f);

		float twoLevels = 2.0f / 255.0f;
		float threeLevels = 3.0f / 255.0f;
		assertTrue(twoLevels <= WindowDeband.RANGE_THRESHOLD, "邻域跨 2 级仍判低对比");
		assertFalse(threeLevels <= WindowDeband.RANGE_THRESHOLD, "邻域跨 3 级判高对比、不改动");
	}

	@Test
	@DisplayName("±0.5 LSB 抖动作用于整数值像素：8-bit 最近舍入后仍回到原值（零副作用）")
	void ditherKeepsIntegerValuesStable() {
		// 复刻 shader 的写入语义：unorm = round((n/255 + (noise-0.5)/255) * 255)
		float scale = WindowDeband.DITHER_SCALE;
		float[] noises = {0.001f, 0.1f, 0.25f, 0.5f, 0.75f, 0.9f, 0.999f};
		for(int n = 0; n <= 255; n++) {
			for(float noise : noises) {
				float written = n / 255.0f + (noise - 0.5f) * scale;
				long quantized = Math.round(written * 255.0f);
				if(quantized < 0) quantized = 0;
				if(quantized > 255) quantized = 255;
				assertEquals(n, (int) quantized, "n=" + n + " noise=" + noise + " 应为恒等");
			}
		}
	}

	@Test
	@DisplayName("分数值像素经抖动会在相邻整数级间分布（台阶过渡生效）")
	void ditherSpreadsFractionalValues() {
		// 例如 n=5 平滑后得到 5.5 级：noise 低/高应分别量化为 5/6
		float scale = WindowDeband.DITHER_SCALE;
		float fracMid = 0.5f;
		float lo2 = 5 / 255.0f + fracMid * scale - 0.5f * scale;
		float hi2 = 5 / 255.0f + fracMid * scale + 0.4f * scale;
		assertEquals(5, Math.round(lo2 * 255.0f));
		assertEquals(6, Math.round(hi2 * 255.0f), "0.5 级 ± 约 0.5 LSB 跨越 5/6 舍入中点");
		// 5.25 级：低噪声量化到 5，高噪声（+0.5 LSB）到 5.75 量化到 6
		float frac = 0.25f;
		float lo = 5 / 255.0f + frac * scale - 0.4f * scale;
		float hi = 5 / 255.0f + frac * scale + 0.5f * scale;
		assertEquals(5, Math.round(lo * 255.0f));
		assertEquals(6, Math.round(hi * 255.0f));
	}
}
