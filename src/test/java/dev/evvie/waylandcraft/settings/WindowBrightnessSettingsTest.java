package dev.evvie.waylandcraft.settings;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.google.gson.Gson;

/**
 * v1.6.4 任务2：windowBrightness 设置持久化/缺省/越界 clamp 单测（Gson 往返，
 * 与 WaylandCraftSettingsManager.settings.json 同格式同 API，纯 JVM）。
 */
class WindowBrightnessSettingsTest {

	private final Gson gson = new Gson();

	@Test
	@DisplayName("默认值 1.0（恒等红线的默认）")
	void defaultIsOne() {
		WaylandCraftSettings s = new WaylandCraftSettings();
		assertEquals(1.0, s.getWindowBrightness(), 0.0);
	}

	@Test
	@DisplayName("settings.json 双向往返：windowBrightness 键写入/读回不丢")
	void roundTripsThroughJson() {
		WaylandCraftSettings s = new WaylandCraftSettings();
		s.setDoubleSetting(WaylandCraftSettings.WINDOW_BRIGHTNESS, 1.5);
		String json = gson.toJson(s, WaylandCraftSettings.class);
		assertTrue(json.contains("\"windowBrightness\":1.5"), "新键按字段名写入 settings.json: " + json);

		WaylandCraftSettings back = gson.fromJson(json, WaylandCraftSettings.class);
		assertEquals(1.5, back.getWindowBrightness(), 0.0);

		s.setDoubleSetting(WaylandCraftSettings.WINDOW_BRIGHTNESS, 0.2);
		WaylandCraftSettings back2 = gson.fromJson(gson.toJson(s, WaylandCraftSettings.class), WaylandCraftSettings.class);
		assertEquals(0.2, back2.getWindowBrightness(), 0.0);
	}

	@Test
	@DisplayName("旧 settings.json 无该键：保持字段初始化默认 1.0")
	void oldSettingsWithoutKeyDefaultsToOne() {
		WaylandCraftSettings back = gson.fromJson(
				"{\"pixelsPerBlock\":500,\"screenCurveAngle\":45.0}", WaylandCraftSettings.class);
		assertEquals(1.0, back.getWindowBrightness(), 0.0);
	}

	@Test
	@DisplayName("读入越界 clamp：Gson 越界值/直接 setDoubleSetting 越界值都被钳到 0.2–3.0")
	void outOfRangeClampedOnReadAndSet() {
		WaylandCraftSettings high = gson.fromJson("{\"windowBrightness\":99.0}", WaylandCraftSettings.class);
		assertEquals(3.0, high.getWindowBrightness(), 0.0, "读入 99 → clamp 3.0");

		WaylandCraftSettings low = gson.fromJson("{\"windowBrightness\":0.01}", WaylandCraftSettings.class);
		assertEquals(0.2, low.getWindowBrightness(), 0.0, "读入 0.01 → clamp 0.2");

		WaylandCraftSettings s = new WaylandCraftSettings();
		s.setDoubleSetting(WaylandCraftSettings.WINDOW_BRIGHTNESS, 100.0);
		assertEquals(3.0, s.getWindowBrightness(), 0.0, "setDoubleSetting 同样 clamp");
		s.setDoubleSetting(WaylandCraftSettings.WINDOW_BRIGHTNESS, -1.0);
		assertEquals(0.2, s.getWindowBrightness(), 0.0);
	}

	@Test
	@DisplayName("常量名与 getter 对齐")
	void constantNameMatchesField() {
		assertEquals("windowBrightness", WaylandCraftSettings.WINDOW_BRIGHTNESS);
	}
}
