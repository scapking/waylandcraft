package dev.evvie.waylandcraft.render;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * v1.6.4 任务2：/wl brightness 纯函数测试（范围钳制/解析、effective compat 组合、
 * 像素缩放/LUT、恒等红线）。
 */
class WindowBrightnessTest {

	@Test
	@DisplayName("clamp：范围 0.2–3.0，越界/NaN/Inf 归一")
	void clampRange() {
		assertEquals(1.0, WindowBrightness.DEFAULT);
		assertEquals(1.0, WindowBrightness.clamp(1.0));
		assertEquals(0.2, WindowBrightness.clamp(0.0));
		assertEquals(0.2, WindowBrightness.clamp(-10.0));
		assertEquals(0.2, WindowBrightness.clamp(Double.NEGATIVE_INFINITY));
		assertEquals(3.0, WindowBrightness.clamp(3.0));
		assertEquals(3.0, WindowBrightness.clamp(10.0));
		assertEquals(3.0, WindowBrightness.clamp(Double.POSITIVE_INFINITY));
		assertEquals(1.0, WindowBrightness.clamp(Double.NaN), "NaN 回退默认 1.0");
		assertEquals(1.75, WindowBrightness.clamp(1.75));
	}

	@Test
	@DisplayName("parse：合法数字解析并钳制；非法/空白/非有限值返回 NaN")
	void parseInput() {
		assertEquals(1.5, WindowBrightness.parse("1.5"));
		assertEquals(0.2, WindowBrightness.parse(" 0.1 "), "下界越界 clamp");
		assertEquals(3.0, WindowBrightness.parse("9"), "上界越界 clamp");
		assertEquals(0.2, WindowBrightness.parse("0.2"));
		assertEquals(3.0, WindowBrightness.parse("3.0"));
		assertTrue(Double.isNaN(WindowBrightness.parse(null)));
		assertTrue(Double.isNaN(WindowBrightness.parse("")));
		assertTrue(Double.isNaN(WindowBrightness.parse("   ")));
		assertTrue(Double.isNaN(WindowBrightness.parse("abc")));
		assertTrue(Double.isNaN(WindowBrightness.parse("NaN")));
		assertTrue(Double.isNaN(WindowBrightness.parse("Infinity")));
	}

	@Test
	@DisplayName("effectiveCompat 恒等红线：亮度 1.0 逐值返回 compat 原值（含恒等=1,1,1,1）")
	void effectiveCompatIdentityRedline() {
		float[] identity = WindowBrightness.effectiveCompat(ShaderCompatPolicy.IDENTITY, 1.0);
		assertArrayEquals(new float[] {1f, 1f, 1f, 1f}, identity, 0f);
		// 逐值完全相同（无额外浮点运算）
		assertEquals(1.0f, identity[0]);
		assertEquals(1.0f, identity[1]);
		assertEquals(1.0f, identity[2]);
		assertEquals(1.0f, identity[3]);

		float[] compat = new float[] {1.07f, 1.09f, 1.04f, 1.09f};
		float[] out = WindowBrightness.effectiveCompat(compat, 1.0);
		assertArrayEquals(compat, out, 0f);
		// 防御拷贝：修改返回数组不影响入参
		out[0] = 999f;
		assertEquals(1.07f, compat[0], "不得修改 ShaderCompatPolicy.current() 的共享数组");
	}

	@Test
	@DisplayName("effectiveCompat 倍数：仅 compat.x 乘亮度，其余分量不变；越界钳制")
	void effectiveCompatMultipliesBrightness() {
		float[] compat = new float[] {1.2f, 1.1f, 1.05f, 1.08f};
		float[] bright = WindowBrightness.effectiveCompat(compat, 1.5);
		assertEquals(1.8f, bright[0], 1e-6f);
		assertEquals(1.1f, bright[1], 0f);
		assertEquals(1.05f, bright[2], 0f);
		assertEquals(1.08f, bright[3], 0f);

		float[] dim = WindowBrightness.effectiveCompat(new float[] {1f, 1f, 1f, 1f}, 0.2);
		assertEquals(0.2f, dim[0], 1e-6f);

		float[] over = WindowBrightness.effectiveCompat(new float[] {1f, 1f, 1f, 1f}, 99.0);
		assertEquals(3.0f, over[0], 1e-6f, "亮度越界按 MAX=3 合成");

		float[] nan = WindowBrightness.effectiveCompat(new float[] {1f, 1f, 1f, 1f}, Double.NaN);
		assertEquals(1.0f, nan[0], 0f, "NaN 回退默认 1.0");
	}

	@Test
	@DisplayName("像素缩放：1.0 逐 bit 恒等；0.2 变暗/3.0 提亮 clamp；alpha 不变")
	void applyToArgbScaling() {
		int px = 0xFF64C880; // a=255 r=100 g=200 b=128
		assertEquals(px, WindowBrightness.applyToArgb(px, 1.0), "1.0 恒等红线");

		int dim = WindowBrightness.applyToArgb(px, 0.2);
		assertEquals(255, (dim >>> 24) & 0xFF, "alpha 不变");
		assertEquals(20, (dim >>> 16) & 0xFF, "100*0.2=20");
		assertEquals(40, (dim >>> 8) & 0xFF, "200*0.2=40");
		assertEquals(26, dim & 0xFF, "128*0.2=25.6→26");

		int bright = WindowBrightness.applyToArgb(px, 3.0);
		assertEquals(255, (bright >>> 24) & 0xFF, "alpha 不变");
		assertEquals(255, (bright >>> 16) & 0xFF, "100*3 clamp 255");
		assertEquals(255, (bright >>> 8) & 0xFF, "200*3 clamp 255");
		assertEquals(255, bright & 0xFF, "128*3 clamp 255");

		// 透明像素同样不改 alpha
		int transparent = WindowBrightness.applyToArgb(0x00102030, 1.5);
		assertEquals(0, (transparent >>> 24) & 0xFF);
	}

	@Test
	@DisplayName("scaleChannel 与 LUT：边界/恒等/舍入一致")
	void lutMatchesScaleChannel() {
		int[] lut = WindowBrightness.brightnessLut(1.5);
		for(int i = 0; i < 256; i++) {
			assertEquals(WindowBrightness.scaleChannel(i, 1.5), lut[i], "LUT[" + i + "]");
		}
		int[] identity = WindowBrightness.brightnessLut(1.0);
		for(int i = 0; i < 256; i++) {
			assertEquals(i, identity[i], "1.0 LUT 逐值恒等");
		}
		assertEquals(0, WindowBrightness.scaleChannel(-5, 1.5), "负通道 clamp 0");
		assertEquals(255, WindowBrightness.scaleChannel(300, 1.5), ">255 通道 clamp 255");
		assertEquals(255, WindowBrightness.scaleChannel(200, 3.0));
		assertEquals(0, WindowBrightness.scaleChannel(0, 3.0));
		// 0.2 下界恰好能量化：255*0.2=51
		assertEquals(51, WindowBrightness.scaleChannel(255, 0.2));
	}

	@Test
	@DisplayName("format 回显：整数去尾 .0，小数保留")
	void formatEcho() {
		assertEquals("1", WindowBrightness.format(1.0));
		assertEquals("1.5", WindowBrightness.format(1.5));
		assertEquals("0.2", WindowBrightness.format(0.1), "越界先钳制");
		assertEquals("3", WindowBrightness.format(99));
	}
}
