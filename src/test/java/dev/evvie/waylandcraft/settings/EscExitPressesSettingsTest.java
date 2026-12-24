package dev.evvie.waylandcraft.settings;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.google.gson.Gson;

import dev.evvie.waylandcraft.EscExitSequence;

/**
 * v1.6.5/v1.6.19：escExitPresses 设置持久化/默认 3/旧档缺键/clamp 2..20 单测
 * （Gson 往返，与 WaylandCraftSettingsManager.settings.json 同格式同 API，纯 JVM）。
 */
class EscExitPressesSettingsTest {

	private final Gson gson = new Gson();

	@Test
	@DisplayName("默认 3（与 EscExitSequence.DEFAULT_PRESSES 对齐；J 固定单次）")
	void defaultIsThree() {
		WaylandCraftSettings s = new WaylandCraftSettings();
		assertEquals(3, s.getEscExitPresses());
		assertEquals(EscExitSequence.DEFAULT_PRESSES, s.getEscExitPresses());
	}

	@Test
	@DisplayName("settings.json 双向往返：escExitPresses 键写入/读回不丢")
	void roundTripsThroughJson() {
		WaylandCraftSettings s = new WaylandCraftSettings();
		String defaultJson = gson.toJson(s, WaylandCraftSettings.class);
		assertTrue(defaultJson.contains("\"escExitPresses\":3"), "默认 3 按字段名写入 settings.json: " + defaultJson);

		s.setEscExitPresses(8);
		String json = gson.toJson(s, WaylandCraftSettings.class);
		assertTrue(json.contains("\"escExitPresses\":8"), "新键按字段名写入 settings.json: " + json);
		WaylandCraftSettings back = gson.fromJson(json, WaylandCraftSettings.class);
		assertEquals(8, back.getEscExitPresses());

		// 反射写入口（/wl settings set / settingsManager 走此路）同样生效并 clamp
		back.setIntSetting(WaylandCraftSettings.ESC_EXIT_PRESSES, 12);
		assertEquals(12, back.getEscExitPresses());
		WaylandCraftSettings back2 = gson.fromJson(gson.toJson(back, WaylandCraftSettings.class), WaylandCraftSettings.class);
		assertEquals(12, back2.getEscExitPresses());
	}

	@Test
	@DisplayName("旧 settings.json 无该键：保持字段初始化默认 3，其余既有键不受影响")
	void oldSettingsWithoutKeyDefaultsToThree() {
		WaylandCraftSettings back = gson.fromJson(
				"{\"pixelsPerBlock\":500,\"screenCurveAngle\":45.0,\"windowBrightness\":1.5,\"globalResolution\":\"1024x648\"}",
				WaylandCraftSettings.class);
		assertEquals(3, back.getEscExitPresses());
		assertEquals(500, (int) back.getIntSetting(WaylandCraftSettings.PIXELS_PER_BLOCK));
		assertEquals(45.0, back.getScreenCurveAngle(), 0.0);
		assertEquals(1.5, back.getWindowBrightness(), 0.0);
		assertEquals("1024x648", back.getGlobalResolution());
	}

	@Test
	@DisplayName("越界 clamp 到 2..20：setter/反射 setter/getter 脏值读取均 clamp")
	void clampsOutOfRange() {
		WaylandCraftSettings s = new WaylandCraftSettings();
		s.setEscExitPresses(1);
		assertEquals(2, s.getEscExitPresses());
		s.setEscExitPresses(-99);
		assertEquals(2, s.getEscExitPresses());
		s.setEscExitPresses(21);
		assertEquals(20, s.getEscExitPresses());
		s.setEscExitPresses(999);
		assertEquals(20, s.getEscExitPresses());

		s.setIntSetting(WaylandCraftSettings.ESC_EXIT_PRESSES, 0);
		assertEquals(2, s.getEscExitPresses(), "反射入口 clamp 下限");
		s.setIntSetting(WaylandCraftSettings.ESC_EXIT_PRESSES, 50);
		assertEquals(20, s.getEscExitPresses(), "反射入口 clamp 上限");

		// 直接反序列化脏值：getter 仍规范化
		WaylandCraftSettings low = gson.fromJson("{\"escExitPresses\":1}", WaylandCraftSettings.class);
		assertEquals(2, low.getEscExitPresses());
		WaylandCraftSettings high = gson.fromJson("{\"escExitPresses\":99}", WaylandCraftSettings.class);
		assertEquals(20, high.getEscExitPresses());
	}

	@Test
	@DisplayName("边界 2 / 20 原样保留")
	void boundsPreserved() {
		WaylandCraftSettings s = new WaylandCraftSettings();
		s.setEscExitPresses(2);
		assertEquals(2, s.getEscExitPresses());
		s.setEscExitPresses(20);
		assertEquals(20, s.getEscExitPresses());
	}

	@Test
	@DisplayName("常量名与字段名/设置键对齐")
	void constantNameMatchesField() {
		assertEquals("escExitPresses", WaylandCraftSettings.ESC_EXIT_PRESSES);
	}
}
