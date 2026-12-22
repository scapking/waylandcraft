package dev.evvie.waylandcraft.applaunch;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

import org.jetbrains.annotations.Nullable;

import dev.evvie.waylandcraft.desktop.DesktopEntry;

/**
 * v1.6.7/v1.6.8：游戏启动自动拉起应用——配置列表解析 + 桌面条目解析纯函数（可单测）。
 *
 * <p>配置由游戏内 {@code /wl autolaunch ...} 命令维护，持久化在 settings.json 的
 * {@code autoLaunchApps}（逗号分隔 token 串）与 {@code autoLaunchEnabled}（开关），
 * 不再依赖 JVM 系统属性/环境变量/启动参数。
 * 列表按逗号/空格/分号分隔，trim、去重、上限 16 项，忽略空项与 {@code none}/{@code off}。
 *
 * <p>解析规则（针对本机实际桌面条目）：
 * <ul>
 *   <li>chrome / google-chrome → Google Chrome（无 Chrome 时回退 Chromium）；chromium → Chromium；
 *       （排除 UrlHandler/Preferences）</li>
 *   <li>vscode / vs* / code / visual_studio_code → com.microsoft.VSCode（排除 UrlHandler）；</li>
 *   <li>terminal → org.gnome.Terminal / Name Terminal / Exec gnome-terminal（排除 Preferences）；</li>
 *   <li>zcode → appId/Name/slug 含 zcode；</li>
 *   <li>通用 glob（* / ?）与精确 name/appId/slug 匹配，包含匹配兜底；
 *       helper 条目（URL Handler / Preferences / --open-url / --preferences）一律排除。</li>
 * </ul>
 * 同名多候选按匹配评分降序、appId 字典序升序确定性选择。
 */
public final class AutoLaunchResolver {

	public static final int MAX_TOKENS = 16;

	/** 单 token 解析结果（entry=null 表示未找到）。 */
	public record Resolution(String token, @Nullable DesktopEntry entry) {}

	private AutoLaunchResolver() {}

	// ═══ 配置列表（settings.autoLaunchApps）与 token 解析 ═══

	/**
	 * 纯函数：解析逗号/空格/分号分隔的 token 列表；trim、转小写、去重、上限 16，
	 * 忽略空项与 none/off。
	 */
	public static List<String> parseTokens(@Nullable String raw) {
		if(raw == null || raw.trim().isEmpty()) return List.of();
		LinkedHashSet<String> tokens = new LinkedHashSet<>();
		for(String part : raw.split("[,;\\s]+")) {
			String t = part.trim().toLowerCase(Locale.ROOT);
			if(t.isEmpty() || t.equals("none") || t.equals("off")) continue;
			tokens.add(t);
			if(tokens.size() >= MAX_TOKENS) break;
		}
		return new ArrayList<>(tokens);
	}

	/** 纯函数：token 列表 → 持久化字符串（逗号分隔、小写去重、截断 16 项）。 */
	public static String encodeTokens(@Nullable List<String> tokens) {
		if(tokens == null || tokens.isEmpty()) return "";
		LinkedHashSet<String> dedup = new LinkedHashSet<>();
		for(String t : tokens) {
			if(t == null) continue;
			String norm = t.trim().toLowerCase(Locale.ROOT);
			if(norm.isEmpty() || norm.equals("none") || norm.equals("off")) continue;
			dedup.add(norm);
			if(dedup.size() >= MAX_TOKENS) break;
		}
		return String.join(",", dedup);
	}

	/** 纯函数：规范化 settings.autoLaunchApps 字符串（去空白/去重/小写/上限 16）。 */
	public static String normalizeSetting(@Nullable String raw) {
		return encodeTokens(parseTokens(raw));
	}

	/** 纯函数：生效 token 列表——关闭时恒空；开启时解析 settings 列表。 */
	public static List<String> configuredTokens(@Nullable String appsSetting, boolean enabled) {
		if(!enabled) return List.of();
		return parseTokens(appsSetting);
	}

	/** 纯函数：追加 token（保留原顺序、去重、上限 16）；返回规范化 settings 字符串。 */
	public static String addTokens(@Nullable String appsSetting, @Nullable String additions) {
		List<String> merged = new ArrayList<>(parseTokens(appsSetting));
		merged.addAll(parseTokens(additions));
		return encodeTokens(merged);
	}

	/** 纯函数：移除 token（按小写 token 精确匹配；返回规范化 settings 字符串）。 */
	public static String removeTokens(@Nullable String appsSetting, @Nullable String removals) {
		List<String> remove = parseTokens(removals);
		if(remove.isEmpty()) return normalizeSetting(appsSetting);
		List<String> remaining = new ArrayList<>();
		for(String t : parseTokens(appsSetting)) {
			if(!remove.contains(t)) remaining.add(t);
		}
		return encodeTokens(remaining);
	}

	// ═══ 桌面条目解析 ═══

	/**
	 * 排除 helper 条目：URL Handler / Preferences / Exec 带 --open-url / --preferences。
	 * 这些条目通常 NoDisplay=true，不能作为自动启动目标。
	 */
	public static boolean isHelperEntry(@Nullable DesktopEntry e) {
		if(e == null) return true;
		String appId = lower(e.appId);
		String name = lower(e.name);
		String exec = lower(e.exec);
		String slugId = slugify(e.appId);
		String slugName = slugify(e.name);
		if(name.contains("url handler") || appId.contains("urlhandler") || appId.contains("url_handler")
				|| slugId.contains("url_handler") || slugName.contains("url_handler")) {
			return true;
		}
		if(name.contains("preferences") || slugName.contains("preferences") || slugId.contains("preferences")) {
			return true;
		}
		if(exec.contains("--open-url") || exec.contains("--preferences")) return true;
		return false;
	}

	/**
	 * 解析单个 token；找不到返回 null。结果确定性（同输入同输出），不依赖条目枚举顺序。
	 */
	public static @Nullable DesktopEntry resolveToken(@Nullable String token, @Nullable List<DesktopEntry> entries) {
		if(token == null || entries == null || entries.isEmpty()) return null;
		String norm = token.trim().toLowerCase(Locale.ROOT);
		if(norm.isEmpty() || norm.equals("none") || norm.equals("off")) return null;

		DesktopEntry best = null;
		int bestScore = -1;
		String bestTie = null;
		for(DesktopEntry e : entries) {
			if(e == null || isHelperEntry(e)) continue;
			int score = scoreEntry(norm, e);
			if(score < 0) continue;
			String tie = lower(e.appId);
			if(score > bestScore || (score == bestScore && (bestTie == null || tie.compareTo(bestTie) < 0))) {
				best = e;
				bestScore = score;
				bestTie = tie;
			}
		}
		return best;
	}

	/** 解析全部 token（保持输入顺序；每个 token 对应一个结果，entry 可 null）。 */
	public static List<Resolution> resolveAll(@Nullable List<String> tokens, @Nullable List<DesktopEntry> entries) {
		List<Resolution> out = new ArrayList<>();
		if(tokens == null) return out;
		for(String token : tokens) {
			out.add(new Resolution(token, resolveToken(token, entries)));
		}
		return out;
	}

	/** 解析全部 token 并去重（按 appId 保留首次解析成功项；缺失项忽略）。 */
	public static List<DesktopEntry> resolveUniqueEntries(@Nullable List<String> tokens, @Nullable List<DesktopEntry> entries) {
		List<DesktopEntry> out = new ArrayList<>();
		LinkedHashSet<String> seen = new LinkedHashSet<>();
		for(Resolution r : resolveAll(tokens, entries)) {
			DesktopEntry e = r.entry();
			if(e == null) continue;
			String key = lower(e.appId);
			if(seen.add(key)) out.add(e);
		}
		return out;
	}

	// ═══ 匹配评分 ═══

	private static int scoreEntry(String token, DesktopEntry e) {
		int aliasScore = aliasScore(token, e);
		int genericScore = genericScore(token, e);
		return Math.max(aliasScore, genericScore);
	}

	private static boolean isChromeToken(String token) {
		return token.equals("chrome") || token.equals("google-chrome")
				|| token.equals("google_chrome") || token.equals("browser");
	}

	private static boolean isChromiumToken(String token) {
		return token.equals("chromium");
	}

	private static boolean isVsCodeAlias(String token) {
		if(token.equals("code") || token.equals("vscode") || token.equals("visual_studio_code")
				|| token.equals("visualstudiocode") || token.equals("visual-studio-code")) return true;
		// vs* / vs / vsc / vscode* 归一到 VS Code（实际条目 visual_studio_code 也被覆盖）
		return token.startsWith("vs");
	}

	private static boolean isTerminalAlias(String token) {
		return token.equals("terminal") || token.equals("term") || token.equals("gnome-terminal")
				|| token.equals("gnome_terminal");
	}

	private static boolean isZCodeAlias(String token) {
		return token.equals("zcode") || token.equals("z-code") || slugify(token).equals("zcode");
	}

	private static int aliasScore(String token, DesktopEntry e) {
		String appId = lower(e.appId);
		String name = lower(e.name);
		String exec = lower(e.exec);
		String slugId = slugify(e.appId);
		String slugName = slugify(e.name);

		if(isChromiumToken(token)) {
			// v1.6.10：显式 chromium 仍优先 Chromium；Google Chrome 仅作无 Chromium 时回退。
			int best = -1;
			if(appId.equals("chromium") || slugId.equals("chromium")) best = Math.max(best, 100);
			if(name.equals("chromium") || name.startsWith("chromium") || slugName.startsWith("chromium")) best = Math.max(best, 95);
			if(appId.contains("chromium") || slugId.contains("chromium") || name.contains("chromium")) best = Math.max(best, 90);
			if(appId.equals("google-chrome") || slugId.equals("google_chrome")
					|| appId.equals("com.google.chrome") || slugId.equals("com_google_chrome")) best = Math.max(best, 60);
			if(name.contains("google chrome") || slugName.contains("google_chrome")) best = Math.max(best, 55);
			if(best >= 0) return best;
		}
		if(isChromeToken(token)) {
			// v1.6.10 用户项1："chrome" 要启动 Google Chrome，不再被 Chromium 高优先级抢占；
			// 兼容 flatpak（com.google.Chrome）与传统 google-chrome.desktop，无 Chrome 时回退 Chromium。
			int best = -1;
			if(appId.equals("google-chrome") || slugId.equals("google_chrome")
					|| appId.equals("com.google.chrome") || slugId.equals("com_google_chrome")) best = Math.max(best, 100);
			if(name.equals("google chrome") || name.startsWith("google chrome") || slugName.startsWith("google_chrome")) best = Math.max(best, 98);
			if(name.contains("google chrome") || slugName.contains("google_chrome")) best = Math.max(best, 95);
			if(appId.endsWith(".chrome") || slugId.endsWith("_chrome")) best = Math.max(best, 85);
			if(appId.equals("chromium") || slugId.equals("chromium")) best = Math.max(best, 80);
			if(name.contains("chromium") || slugName.contains("chromium")) best = Math.max(best, 75);
			if(appId.contains("chrome") || slugId.contains("chrome") || name.contains("chrome")) best = Math.max(best, 70);
			if(best >= 0) return best;
		}
		if(isVsCodeAlias(token)) {
			int best = -1;
			if(appId.equals("com.microsoft.vscode") || slugId.equals("com_microsoft_vscode")) best = Math.max(best, 100);
			if(name.equals("visual studio code") || slugName.equals("visual_studio_code")) best = Math.max(best, 98);
			if(appId.equals("vscode") || slugId.equals("vscode") || slugId.equals("visual_studio_code")) best = Math.max(best, 95);
			if(appId.contains("vscode") || slugId.contains("vscode")) best = Math.max(best, 90);
			if(name.contains("visual studio code") || slugName.contains("visual_studio_code")) best = Math.max(best, 88);
			if(best >= 0) return best;
		}
		if(isTerminalAlias(token)) {
			int best = -1;
			if(appId.equals("org.gnome.terminal") || slugId.equals("org_gnome_terminal")) best = Math.max(best, 100);
			if(name.equals("terminal")) best = Math.max(best, 98);
			if(slugName.equals("terminal")) best = Math.max(best, 96);
			if(execCommandBasename(exec).equals("gnome-terminal")) best = Math.max(best, 94);
			if(appId.contains("terminal") || name.contains("terminal")) best = Math.max(best, 70);
			if(best >= 0) return best;
		}
		if(isZCodeAlias(token)) {
			int best = -1;
			if(appId.equals("zcode") || slugId.equals("zcode")) best = Math.max(best, 100);
			if(name.equals("zcode") || slugName.equals("zcode")) best = Math.max(best, 98);
			if(appId.contains("zcode") || slugId.contains("zcode") || name.contains("zcode") || slugName.contains("zcode")) {
				best = Math.max(best, 85);
			}
			if(best >= 0) return best;
		}
		return -1;
	}

	private static int genericScore(String token, DesktopEntry e) {
		String appId = lower(e.appId);
		String name = lower(e.name);
		String slugId = slugify(e.appId);
		String slugName = slugify(e.name);

		// 精确匹配（token 本身 / token 的 slug）
		String tokenSlug = slugify(token);
		if(token.equals(appId) || token.equals(name) || token.equals(slugId) || token.equals(slugName)
				|| (!tokenSlug.isEmpty() && (tokenSlug.equals(slugId) || tokenSlug.equals(slugName)))) {
			return 100;
		}
		// glob：* / ? 整串匹配（支持前缀/后缀/包含写作 fire* / *code / *studio*）
		if(token.indexOf('*') >= 0 || token.indexOf('?') >= 0) {
			Pattern glob = globToPattern(token);
			if(glob != null) {
				if(glob.matcher(name).matches() || glob.matcher(appId).matches()
						|| glob.matcher(slugName).matches() || glob.matcher(slugId).matches()) {
					return 80;
				}
				// 压缩分隔符后再试一次（*studio* 匹配 visual_studio_code 等）
				String compactToken = token.replace("_", "").replace("-", "");
				Pattern compactGlob = globToPattern(compactToken);
				if(compactGlob != null) {
					String compactName = slugName.replace("_", "");
					String compactId = slugId.replace("_", "");
					if(compactGlob.matcher(compactName).matches() || compactGlob.matcher(compactId).matches()) {
						return 75;
					}
				}
			}
		}
		// 包含兜底（firefox → Firefox ESR / google → Google Chrome）
		if(token.length() >= 2 && (name.contains(token) || appId.contains(token)
				|| slugName.contains(tokenSlug) || slugId.contains(tokenSlug))) {
			return 50;
		}
		return -1;
	}

	private static @Nullable Pattern globToPattern(String glob) {
		StringBuilder sb = new StringBuilder("^");
		for(int i = 0; i < glob.length(); i++) {
			char c = glob.charAt(i);
			if(c == '*') sb.append(".*");
			else if(c == '?') sb.append('.');
			else sb.append(Pattern.quote(String.valueOf(c)));
		}
		sb.append('$');
		try {
			return Pattern.compile(sb.toString());
		} catch(RuntimeException e) {
			return null;
		}
	}

	private static String execCommandBasename(String execLower) {
		if(execLower == null) return "";
		String first = execLower.trim();
		int sp = first.indexOf(' ');
		if(sp >= 0) first = first.substring(0, sp);
		int slash = first.lastIndexOf('/');
		return slash >= 0 ? first.substring(slash + 1) : first;
	}

	private static String lower(@Nullable String s) {
		return s == null ? "" : s.toLowerCase(Locale.ROOT).trim();
	}

	/** 与 WindowPlacementMemory.slugify 同口径的 slug（避免加载 MC 相关类，保持纯函数）。 */
	static String slugify(@Nullable String s) {
		if(s == null) return "";
		return s.toLowerCase(Locale.ROOT)
				.replaceAll("[^a-z0-9]+", "_")
				.replaceAll("_+", "_")
				.replaceAll("^_+|_+$", "");
	}
}
