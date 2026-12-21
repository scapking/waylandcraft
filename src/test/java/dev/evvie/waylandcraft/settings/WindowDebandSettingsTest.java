package dev.evvie.waylandcraft.settings;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.google.gson.Gson;

/**
 * v1.6.4 追加：windowDeband 设置持久化/缺省/开关单测（Gson 往返，与
 * WaylandCraftSettingsManager.settings.json 同格式同 API，纯 JVM）。
 */
class WindowDebandSettingsTest {

	private final Gson gson = new Gson();

	@Test
	@DisplayName("默认 true（去色带默认开启）")
	void defaultIsTrue() {
		WaylandCraftSettings s = new WaylandCraftSettings();
		assertTrue(s.getWindowDeband());
	}

	@Test
	@DisplayName("settings.json 双向往返：windowDeband 键写入/读回不丢")
	void roundTripsThroughJson() {
		WaylandCraftSettings s = new WaylandCraftSettings();
		assertTrue(s.getWindowDeband());
		String defaultJson = gson.toJson(s, WaylandCraftSettings.class);
		assertTrue(defaultJson.contains("\"windowDeband\":true"), "默认 true 按字段名写入 settings.json: " + defaultJson);

		s.setBooleanSetting(WaylandCraftSettings.WINDOW_DEBAND, false);
		String json = gson.toJson(s, WaylandCraftSettings.class);
		assertTrue(json.contains("\"windowDeband\":false"), "新键按字段名写入 settings.json: " + json);
		WaylandCraftSettings back = gson.fromJson(json, WaylandCraftSettings.class);
		assertFalse(back.getWindowDeband());

		back.setBooleanSetting(WaylandCraftSettings.WINDOW_DEBAND, true);
		WaylandCraftSettings back2 = gson.fromJson(gson.toJson(back, WaylandCraftSettings.class), WaylandCraftSettings.class);
		assertTrue(back2.getWindowDeband());
	}

	@Test
	@DisplayName("旧 settings.json 无该键：保持字段初始化默认 true，其余既有键不受影响")
	void oldSettingsWithoutKeyDefaultsToTrue() {
		WaylandCraftSettings back = gson.fromJson(
				"{\"pixelsPerBlock\":500,\"screenCurveAngle\":45.0,\"windowBrightness\":1.5}", WaylandCraftSettings.class);
		assertTrue(back.getWindowDeband());
		assertEquals(500, (int) back.getIntSetting(WaylandCraftSettings.PIXELS_PER_BLOCK));
		assertEquals(45.0, back.getScreenCurveAngle(), 0.0);
		assertEquals(1.5, back.getWindowBrightness(), 0.0);
	}

	@Test
	@DisplayName("常量名与字段名/设置键对齐")
	void constantNameMatchesField() {
		assertEquals("windowDeband", WaylandCraftSettings.WINDOW_DEBAND);
	}
}
