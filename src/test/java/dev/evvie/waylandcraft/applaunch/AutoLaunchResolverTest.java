package dev.evvie.waylandcraft.applaunch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import dev.evvie.waylandcraft.applaunch.AutoLaunchResolver.Resolution;
import dev.evvie.waylandcraft.desktop.DesktopEntry;

/**
 * v1.6.7 任务3 纯函数测试：配置源优先级/token 解析、本机实际桌面条目别名解析
 * （chrome→Google Chrome / chromium→Chromium / vscode / terminal / zcode）、
 * 通配符与精确匹配、helper 排除、缺失与去重。
 */
class AutoLaunchResolverTest {

	private static DesktopEntry entry(String appId, String name, String exec) {
		return new DesktopEntry(appId, name, null, exec, false, "", new String[0], new String[0], true, null);
	}

	private static List<DesktopEntry> sampleEntries() {
		List<DesktopEntry> entries = new ArrayList<>();
		entries.add(entry("chromium", "Chromium Web Browser", "/usr/bin/chromium %U"));
		entries.add(entry("google-chrome", "Google Chrome", "/usr/bin/google-chrome-stable %U"));
		entries.add(entry("com.microsoft.VSCode", "Visual Studio Code", "/usr/share/code/code %F"));
		entries.add(entry("com.microsoft.VSCode.UrlHandler", "Visual Studio Code - URL Handler",
				"/usr/share/code/code --open-url %U"));
		entries.add(entry("org.gnome.Terminal", "Terminal", "gnome-terminal"));
		entries.add(entry("org.gnome.Terminal.Preferences", "Terminal Preferences", "gnome-terminal --preferences"));
		entries.add(entry("zcode", "ZCode", "/opt/zcode/zcode %U"));
		entries.add(entry("firefox", "Firefox", "/usr/lib/firefox/firefox %u"));
		return entries;
	}

	@Test
	@DisplayName("parseTokens：逗号/空格/分号分隔、trim、小写去重、忽略空/none/off、上限 16")
	void parseTokensRules() {
		assertEquals(List.of("chrome", "zcode", "terminal"),
				AutoLaunchResolver.parseTokens(" chrome, zcode ; terminal\nCHROME ,, none off "));
		assertTrue(AutoLaunchResolver.parseTokens(null).isEmpty());
		assertTrue(AutoLaunchResolver.parseTokens("   ").isEmpty());
		assertTrue(AutoLaunchResolver.parseTokens("none").isEmpty());
		assertTrue(AutoLaunchResolver.parseTokens("OFF; none , ").isEmpty());
		// 指定分隔符空格/分号
		assertEquals(List.of("a", "b", "c"), AutoLaunchResolver.parseTokens("a b;c"));
		// 上限 16（去重后前 16 个）
		StringBuilder sb = new StringBuilder();
		for(int i = 0; i < 25; i++) {
			if(i > 0) sb.append(',');
			sb.append("app").append(i);
		}
		List<String> capped = AutoLaunchResolver.parseTokens(sb.toString());
		assertEquals(16, capped.size());
		assertEquals("app0", capped.get(0));
		assertEquals("app15", capped.get(15));
	}

	@Test
	@DisplayName("settings.autoLaunchApps 列表：规范化/开关语义/add/remove 纯函数")
	void settingsListHelpers() {
		// 默认列表就是用户要的四个（chrome/zcode/visual_studio_code/terminal）
		String defaults = "chrome,zcode,visual_studio_code,terminal";
		assertEquals(defaults, AutoLaunchResolver.normalizeSetting(" Chrome, ZCODE ; visual_studio_code  terminal "));
		// 开关关闭 → 生效 token 为空；开启 → 按列表解析
		assertTrue(AutoLaunchResolver.configuredTokens(defaults, false).isEmpty());
		assertEquals(List.of("chrome", "zcode", "visual_studio_code", "terminal"),
				AutoLaunchResolver.configuredTokens(defaults, true));
		// add：保留原顺序、去重、忽略 none/off、上限 16
		assertEquals("chrome,zcode,terminal",
				AutoLaunchResolver.addTokens("chrome,zcode", "ZCODE terminal none"));
		StringBuilder sb = new StringBuilder();
		for(int i = 0; i < 20; i++) {
			if(i > 0) sb.append(',');
			sb.append("app").append(i);
		}
		assertEquals(16, AutoLaunchResolver.parseTokens(AutoLaunchResolver.addTokens("", sb.toString())).size());
		// remove：精确 token 匹配（大小写不敏感）、保留顺序
		assertEquals("chrome,terminal",
				AutoLaunchResolver.removeTokens("chrome,zcode,visual_studio_code,terminal", "ZCODE visual_studio_code"));
		assertEquals("chrome,zcode", AutoLaunchResolver.removeTokens("chrome,zcode", "not_there"));
		assertEquals("", AutoLaunchResolver.removeTokens("chrome", "chrome"));
		// encode：小写/去重/忽略 none/off/空
		assertEquals("chrome,zcode", AutoLaunchResolver.encodeTokens(List.of("Chrome", " ZCODE ", "chrome", "off", "")));
		assertEquals("", AutoLaunchResolver.encodeTokens(null));
		// 规范化/清空
		assertEquals("", AutoLaunchResolver.normalizeSetting("none, off"));
		assertEquals("", AutoLaunchResolver.normalizeSetting(null));
		assertEquals("terminal", AutoLaunchResolver.normalizeSetting("  TERMINAL  "));
	}

	@Test
	@DisplayName("chrome 别名优先 Google Chrome（含 flatpak com.google.Chrome）；chromium 仍优先 Chromium")
	void chromeAliases() {
		List<DesktopEntry> entries = sampleEntries();
		// v1.6.10 用户项1：chrome → Google Chrome（不再优先 Chromium）
		assertEquals("google-chrome", AutoLaunchResolver.resolveToken("chrome", entries).appId);
		assertEquals("google-chrome", AutoLaunchResolver.resolveToken("CHROME", entries).appId);
		assertEquals("google-chrome", AutoLaunchResolver.resolveToken("google-chrome", entries).appId);
		// 显式 chromium 仍解析 Chromium
		assertEquals("chromium", AutoLaunchResolver.resolveToken("CHROMIUM", entries).appId);
		assertEquals("chromium", AutoLaunchResolver.resolveToken("chromium", entries).appId);
		// 本机实际 flatpak 条目：com.google.Chrome / Google Chrome
		List<DesktopEntry> flatpak = List.of(
				entry("chromium", "Chromium Web Browser", "/usr/bin/chromium %U"),
				entry("com.google.Chrome", "Google Chrome", "/usr/bin/flatpak run --branch=stable com.google.Chrome"));
		assertEquals("com.google.Chrome", AutoLaunchResolver.resolveToken("chrome", flatpak).appId);
		assertEquals("chromium", AutoLaunchResolver.resolveToken("chromium", flatpak).appId);
		// 仅 Chromium 时 chrome 回退 Chromium（兼容未安装 Chrome 的机器）
		List<DesktopEntry> chromiumOnly = List.of(
				entry("chromium", "Chromium Web Browser", "/usr/bin/chromium %U"));
		assertEquals("chromium", AutoLaunchResolver.resolveToken("chrome", chromiumOnly).appId);
		// 仅 Google Chrome 时 chromium 也回退 Google Chrome
		List<DesktopEntry> chromeOnly = List.of(
				entry("google-chrome", "Google Chrome", "/usr/bin/google-chrome-stable %U"));
		assertEquals("google-chrome", AutoLaunchResolver.resolveToken("chrome", chromeOnly).appId);
		assertEquals("google-chrome", AutoLaunchResolver.resolveToken("chromium", chromeOnly).appId);
		// 以 slug 匹配
		List<DesktopEntry> slugOnly = List.of(
				entry("com.google.Chromium", "Chromium Web Browser", "/usr/bin/chromium %U"));
		assertEquals("com.google.Chromium", AutoLaunchResolver.resolveToken("chrome", slugOnly).appId);
	}

	@Test
	@DisplayName("vscode/vs*/code/visual_studio_code：解析 com.microsoft.VSCode 且永不选 UrlHandler")
	void vscodeAliases() {
		List<DesktopEntry> entries = sampleEntries();
		for(String token : List.of("vscode", "vs*", "vs", "code", "visual_studio_code", "Visual Studio Code")) {
			DesktopEntry e = AutoLaunchResolver.resolveToken(token, entries);
			assertNotNull(e, "token=" + token);
			assertEquals("com.microsoft.VSCode", e.appId, "token=" + token);
		}
		DesktopEntry urlHandler = entries.stream()
				.filter(e -> e.appId.contains("UrlHandler")).findFirst().orElseThrow();
		assertTrue(AutoLaunchResolver.isHelperEntry(urlHandler));
		assertFalse(AutoLaunchResolver.isHelperEntry(entries.get(2)));
	}

	@Test
	@DisplayName("terminal：解析 org.gnome.Terminal，排除 Preferences helper")
	void terminalAlias() {
		List<DesktopEntry> entries = sampleEntries();
		for(String token : List.of("terminal", "TERMINAL", "term", "gnome-terminal")) {
			DesktopEntry e = AutoLaunchResolver.resolveToken(token, entries);
			assertNotNull(e, "token=" + token);
			assertEquals("org.gnome.Terminal", e.appId, "token=" + token);
		}
		DesktopEntry prefs = entries.stream()
				.filter(e -> e.appId.endsWith("Preferences")).findFirst().orElseThrow();
		assertTrue(AutoLaunchResolver.isHelperEntry(prefs));
		assertNull(AutoLaunchResolver.resolveToken("terminal_preferences", entries));
		assertNull(AutoLaunchResolver.resolveToken("preferences", entries));
	}

	@Test
	@DisplayName("zcode：按 appId/name/slug 匹配 ZCode")
	void zcodeAlias() {
		List<DesktopEntry> entries = sampleEntries();
		assertEquals("zcode", AutoLaunchResolver.resolveToken("zcode", entries).appId);
		assertEquals("zcode", AutoLaunchResolver.resolveToken("ZCode", entries).appId);
		List<DesktopEntry> other = List.of(entry("dev.zcode.app", "ZCode Editor", "/opt/zcode/zcode"));
		assertEquals("dev.zcode.app", AutoLaunchResolver.resolveToken("zcode", other).appId);
	}

	@Test
	@DisplayName("通用匹配：精确 name/appId/slug、glob * 前后缀/包含、包含兜底、缺失 null")
	void genericMatching() {
		List<DesktopEntry> entries = sampleEntries();
		// 精确 name / appId / slug
		assertEquals("firefox", AutoLaunchResolver.resolveToken("Firefox", entries).appId);
		assertEquals("org.gnome.Terminal", AutoLaunchResolver.resolveToken("org.gnome.Terminal", entries).appId);
		assertEquals("chromium", AutoLaunchResolver.resolveToken("chromium_web_browser", entries).appId);
		assertEquals("firefox", AutoLaunchResolver.resolveToken("firefox", entries).appId);
		// glob：前缀/后缀/包含/?
		assertEquals("firefox", AutoLaunchResolver.resolveToken("fire*", entries).appId);
		assertEquals("firefox", AutoLaunchResolver.resolveToken("*fox", entries).appId);
		assertEquals("firefox", AutoLaunchResolver.resolveToken("*ref*", entries).appId);
		assertEquals("firefox", AutoLaunchResolver.resolveToken("firefo?", entries).appId);
		assertEquals("com.microsoft.VSCode", AutoLaunchResolver.resolveToken("*studio*", entries).appId);
		// 包含兜底
		assertEquals("firefox", AutoLaunchResolver.resolveToken("fire", entries).appId);
		// 缺失/空
		assertNull(AutoLaunchResolver.resolveToken("definitely_not_installed", entries));
		assertNull(AutoLaunchResolver.resolveToken("", entries));
		assertNull(AutoLaunchResolver.resolveToken(null, entries));
		assertNull(AutoLaunchResolver.resolveToken("firefox", null));
	}

	@Test
	@DisplayName("确定性：条目枚举顺序反转结果一致；resolveUniqueEntries 按 appId 去重保序")
	void deterministicAndDedupe() {
		List<DesktopEntry> entries = sampleEntries();
		List<DesktopEntry> reversed = new ArrayList<>(entries);
		Collections.reverse(reversed);
		for(String token : List.of("chrome", "vs*", "terminal", "fire*", "*studio*")) {
			assertEquals(AutoLaunchResolver.resolveToken(token, entries).appId,
					AutoLaunchResolver.resolveToken(token, reversed).appId, "token=" + token);
		}
		List<String> tokens = List.of("chrome", "chromium", "vscode", "missing", "terminal", "chrome");
		List<Resolution> all = AutoLaunchResolver.resolveAll(tokens, entries);
		assertEquals(tokens.size(), all.size());
		assertNull(all.get(3).entry());
		List<DesktopEntry> unique = AutoLaunchResolver.resolveUniqueEntries(tokens, entries);
		assertEquals(List.of("google-chrome", "chromium", "com.microsoft.VSCode", "org.gnome.Terminal"),
				unique.stream().map(e -> e.appId).toList());
	}
}
