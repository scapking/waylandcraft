package dev.evvie.waylandcraft.settings;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.google.gson.Gson;

/**
 * v1.6.4 追加：childWindowPlacement（子窗口新开摆位）设置持久化/缺省 above/
 * 规范化（大小写空白容错、非法回退 above）单测（Gson 往返，与
 * WaylandCraftSettingsManager.settings.json 同格式同 API，纯 JVM）。
 */
class ChildWindowPlacementSettingsTest {

	private final Gson gson = new Gson();

	@Test
	@DisplayName("默认 above（子窗摆父窗正上方，兼容旧行为入口）")
	void defaultIsAbove() {
		WaylandCraftSettings s = new WaylandCraftSettings();
		assertEquals("above", s.getChildWindowPlacement());
	}

	@Test
	@DisplayName("settings.json 双向往返：childWindowPlacement 键写入/读回不丢（above/left/right/auto）")
	void roundTripsThroughJson() {
		WaylandCraftSettings s = new WaylandCraftSettings();
		s.setStringSetting(WaylandCraftSettings.CHILD_WINDOW_PLACEMENT, "right");
		String json = gson.toJson(s, WaylandCraftSettings.class);
		assertTrue(json.contains("\"childWindowPlacement\":\"right\""), "新键按字段名写入 settings.json: " + json);
		WaylandCraftSettings back = gson.fromJson(json, WaylandCraftSettings.class);
		assertEquals("right", back.getChildWindowPlacement());

		for(String mode : new String[]{"above", "left", "right", "auto"}) {
			s.setStringSetting(WaylandCraftSettings.CHILD_WINDOW_PLACEMENT, mode);
			WaylandCraftSettings round = gson.fromJson(gson.toJson(s, WaylandCraftSettings.class), WaylandCraftSettings.class);
			assertEquals(mode, round.getChildWindowPlacement(), "roundtrip " + mode);
		}
	}

	@Test
	@DisplayName("旧 settings.json 无该键：保持字段初始化默认 above")
	void oldSettingsWithoutKeyDefaultsToAbove() {
		WaylandCraftSettings back = gson.fromJson(
				"{\"pixelsPerBlock\":500,\"screenCurveAngle\":45.0}", WaylandCraftSettings.class);
		assertEquals("above", back.getChildWindowPlacement());
	}

	@Test
	@DisplayName("set/get/反序列化均规范化：大小写空白容错，非法/空白/null 回退 above")
	void normalizedOnSetAndRead() {
		WaylandCraftSettings s = new WaylandCraftSettings();
		s.setStringSetting(WaylandCraftSettings.CHILD_WINDOW_PLACEMENT, " LEFT ");
		assertEquals("left", s.getChildWindowPlacement());
		s.setStringSetting(WaylandCraftSettings.CHILD_WINDOW_PLACEMENT, "Auto");
		assertEquals("auto", s.getChildWindowPlacement());
		s.setStringSetting(WaylandCraftSettings.CHILD_WINDOW_PLACEMENT, "right");
		assertEquals("right", s.getChildWindowPlacement());
		s.setStringSetting(WaylandCraftSettings.CHILD_WINDOW_PLACEMENT, "garbage");
		assertEquals("above", s.getChildWindowPlacement(), "非法回退 above");
		s.setStringSetting(WaylandCraftSettings.CHILD_WINDOW_PLACEMENT, "   ");
		assertEquals("above", s.getChildWindowPlacement());
		s.setStringSetting(WaylandCraftSettings.CHILD_WINDOW_PLACEMENT, null);
		assertEquals("above", s.getChildWindowPlacement());

		// 读入侧（Gson 直接反序列化脏值/大小写）：getter 仍规范化
		WaylandCraftSettings dirty = gson.fromJson("{\"childWindowPlacement\":\"garbage\"}", WaylandCraftSettings.class);
		assertEquals("above", dirty.getChildWindowPlacement());
		WaylandCraftSettings upper = gson.fromJson("{\"childWindowPlacement\":\" RIGHT \"}", WaylandCraftSettings.class);
		assertEquals("right", upper.getChildWindowPlacement());
		WaylandCraftSettings missing = gson.fromJson("{\"childWindowPlacement\":null}", WaylandCraftSettings.class);
		assertEquals("above", missing.getChildWindowPlacement());
	}

	@Test
	@DisplayName("常量名与字段名对齐")
	void constantNameMatchesField() {
		assertEquals("childWindowPlacement", WaylandCraftSettings.CHILD_WINDOW_PLACEMENT);
	}
}
