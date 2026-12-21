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
	@DisplayName("常量与 shader 约定：阈值 2.5/255（8-bit 下容许 2 级、拒 3 级）、强度 1.0、TPDF 幅值 1/255 峰值 ±1 LSB")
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
	@DisplayName("TPDF ±1 LSB 抖动：双哈希和减 1 零均值、峰值 ±1 LSB，打破整数平台（range>0 时）")
	void tpdfDitherBreaksIntegerPlateaus() {
		// 复刻 shader 写入语义：delta = (n1 + n2 - 1) * DITHER_SCALE；量化 = round((n/255 + delta)*255)
		float scale = WindowDeband.DITHER_SCALE;
		float[] noises = {0.001f, 0.1f, 0.25f, 0.5f, 0.75f, 0.9f, 0.999f};
		boolean sawDown = false;
		boolean sawUp = false;
		double deltaSum = 0.0;
		int count = 0;
		for(float a : noises) {
			for(float b : noises) {
				float delta = (a + b - 1.0f) * scale;
				assertTrue(delta >= -scale - 1e-7f && delta <= scale + 1e-7f,
						"TPDF 峰值须为 ±1 LSB: delta=" + delta);
				deltaSum += delta;
				count++;
				int q = Math.round((5 / 255.0f + delta) * 255.0f);
				if(q == 4) sawDown = true;
				if(q == 6) sawUp = true;
				assertTrue(q >= 4 && q <= 6, "±1 LSB 抖动最多跨 1 级: q=" + q);
			}
		}
		assertTrue(sawDown && sawUp, "TPDF ±1 LSB 应把整数 5 抖动到 4/6 两侧（打破 8-bit 整数平台）");
		assertEquals(0.0, deltaSum / count, 1e-9, "TPDF 零均值无偏");
	}

	@Test
	@DisplayName("分数值像素经 TPDF 抖动会在相邻整数级间分布（台阶过渡生效）")
	void tpdfDitherSpreadsFractionalValues() {
		// 5.5 级（平滑后）：delta=-0.5 LSB / +0.5 LSB 分别量化为 5/6
		float scale = WindowDeband.DITHER_SCALE;
		float mid = 5.5f / 255.0f;
		float lo = mid + (0.25f + 0.25f - 1.0f) * scale; // -0.5 LSB → 5.0
		float hi = mid + (0.75f + 0.75f - 1.0f) * scale; // +0.5 LSB → 6.0
		assertEquals(5, Math.round(lo * 255.0f));
		assertEquals(6, Math.round(hi * 255.0f));
		// 5.25 级：低噪声 -0.5 LSB → 4.75 量化 5；高噪声 +0.9 LSB → 6.15 量化 6
		float frac = 0.25f;
		float lo2 = (5 + frac) / 255.0f + (0.25f + 0.25f - 1.0f) * scale;
		float hi2 = (5 + frac) / 255.0f + (0.95f + 0.95f - 1.0f) * scale;
		assertEquals(5, Math.round(lo2 * 255.0f));
		assertEquals(6, Math.round(hi2 * 255.0f));
	}
}
