package dev.evvie.waylandcraft.settings;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.google.gson.Gson;

/**
 * v1.6.4 任务1：globalResolution 设置持久化/缺省 auto/规范化与 clamp 单测
 * （Gson 往返，与 WaylandCraftSettingsManager.settings.json 同格式同 API）。
 */
class GlobalResolutionSettingsTest {

	private final Gson gson = new Gson();

	@Test
	@DisplayName("默认 auto（跟随 MC 窗口的旧行为）")
	void defaultIsAuto() {
		WaylandCraftSettings s = new WaylandCraftSettings();
		assertEquals("auto", s.getGlobalResolution());
	}

	@Test
	@DisplayName("settings.json 双向往返：globalResolution 键写入/读回不丢")
	void roundTripsThroughJson() {
		WaylandCraftSettings s = new WaylandCraftSettings();
		s.setStringSetting(WaylandCraftSettings.GLOBAL_RESOLUTION, "1600x900");
		String json = gson.toJson(s, WaylandCraftSettings.class);
		assertTrue(json.contains("\"globalResolution\":\"1600x900\""), "新键按字段名写入 settings.json: " + json);

		WaylandCraftSettings back = gson.fromJson(json, WaylandCraftSettings.class);
		assertEquals("1600x900", back.getGlobalResolution());

		s.setStringSetting(WaylandCraftSettings.GLOBAL_RESOLUTION, "auto");
		WaylandCraftSettings back2 = gson.fromJson(gson.toJson(s, WaylandCraftSettings.class), WaylandCraftSettings.class);
		assertEquals("auto", back2.getGlobalResolution());
	}

	@Test
	@DisplayName("旧 settings.json 无该键：保持字段初始化默认 auto")
	void oldSettingsWithoutKeyDefaultsToAuto() {
		WaylandCraftSettings back = gson.fromJson(
				"{\"pixelsPerBlock\":500,\"screenCurveAngle\":45.0}", WaylandCraftSettings.class);
		assertEquals("auto", back.getGlobalResolution());
	}

	@Test
	@DisplayName("setStringSetting/读入均规范化：blank/大小写/空白/clamp/非法回退 auto")
	void normalizedOnSetAndRead() {
		WaylandCraftSettings s = new WaylandCraftSettings();
		s.setStringSetting(WaylandCraftSettings.GLOBAL_RESOLUTION, " 1920 X 1080 ");
		assertEquals("1920x1080", s.getGlobalResolution());
		s.setStringSetting(WaylandCraftSettings.GLOBAL_RESOLUTION, " AUTO ");
		assertEquals("auto", s.getGlobalResolution());
		s.setStringSetting(WaylandCraftSettings.GLOBAL_RESOLUTION, "99999x0");
		assertEquals("10000x1", s.getGlobalResolution(), "越界逐维 clamp");
		s.setStringSetting(WaylandCraftSettings.GLOBAL_RESOLUTION, "garbage");
		assertEquals("auto", s.getGlobalResolution(), "非法回退 auto");
		s.setStringSetting(WaylandCraftSettings.GLOBAL_RESOLUTION, null);
		assertEquals("auto", s.getGlobalResolution());

		// 读入侧（Gson 直接反序列化越界/脏值）：getter 仍规范化
		WaylandCraftSettings dirty = gson.fromJson("{\"globalResolution\":\"garbage\"}", WaylandCraftSettings.class);
		assertEquals("auto", dirty.getGlobalResolution());
		WaylandCraftSettings big = gson.fromJson("{\"globalResolution\":\"30000x20000\"}", WaylandCraftSettings.class);
		assertEquals("10000x10000", big.getGlobalResolution());
	}

	@Test
	@DisplayName("常量名与字段名对齐")
	void constantNameMatchesField() {
		assertEquals("globalResolution", WaylandCraftSettings.GLOBAL_RESOLUTION);
	}
}
