package dev.evvie.waylandcraft.settings;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.google.gson.Gson;

/**
 * v1.6.8：进入世界自动创建窗口列表（settings.autoLaunchApps / autoLaunchEnabled）
 * 持久化默认值、规范化与 Gson 往返；配置只走 settings.json + /wl autolaunch，
 * 不再读 JVM -D/环境变量/启动参数。
 */
class AutoLaunchSettingsTest {

	private final Gson gson = new Gson();

	@Test
	@DisplayName("新 settings/旧 settings 缺键：默认开启 + chrome,zcode,visual_studio_code,terminal 四应用")
	void defaultsAndOldFileFallback() {
		WaylandCraftSettings fresh = new WaylandCraftSettings();
		assertTrue(fresh.getAutoLaunchEnabled());
		assertEquals("chrome,zcode,visual_studio_code,terminal", fresh.getAutoLaunchApps());

		WaylandCraftSettings oldFile = gson.fromJson(
				"{\"pixelsPerBlock\":100,\"screenCurveAngle\":4.0}", WaylandCraftSettings.class);
		assertTrue(oldFile.getAutoLaunchEnabled());
		assertEquals("chrome,zcode,visual_studio_code,terminal", oldFile.getAutoLaunchApps());
	}

	@Test
	@DisplayName("双向往返：autoLaunchApps/autoLaunchEnabled 写入/读回不丢；setStringSetting 规范化")
	void roundTripsAndNormalizes() {
		WaylandCraftSettings s = new WaylandCraftSettings();
		s.setStringSetting(WaylandCraftSettings.AUTO_LAUNCH_APPS, " Chrome, ZCODE ; terminal ");
		s.setBooleanSetting(WaylandCraftSettings.AUTO_LAUNCH_ENABLED, false);
		assertEquals("chrome,zcode,terminal", s.getAutoLaunchApps());
		assertFalse(s.getAutoLaunchEnabled());

		String json = gson.toJson(s, WaylandCraftSettings.class);
		assertTrue(json.contains("\"autoLaunchApps\":\"chrome,zcode,terminal\""), json);
		assertTrue(json.contains("\"autoLaunchEnabled\":false"), json);
		WaylandCraftSettings back = gson.fromJson(json, WaylandCraftSettings.class);
		assertEquals("chrome,zcode,terminal", back.getAutoLaunchApps());
		assertFalse(back.getAutoLaunchEnabled());

		// 脏值/空白/null 规范化（clear 后为空）
		s.setStringSetting(WaylandCraftSettings.AUTO_LAUNCH_APPS, " OFF, none ,, ");
		assertEquals("", s.getAutoLaunchApps());
		s.setStringSetting(WaylandCraftSettings.AUTO_LAUNCH_APPS, null);
		assertEquals("", s.getAutoLaunchApps());
		assertEquals("autoLaunchApps", WaylandCraftSettings.AUTO_LAUNCH_APPS);
		assertEquals("autoLaunchEnabled", WaylandCraftSettings.AUTO_LAUNCH_ENABLED);
	}
}
