package dev.evvie.waylandcraft.applaunch;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;

import org.jetbrains.annotations.Nullable;

import dev.evvie.waylandcraft.desktop.DesktopEntry;

/**
 * v1.6.7 任务3：游戏启动自动拉起应用——配置解析 + 桌面条目解析纯函数（可单测）。
 *
 * <p>配置源优先级：JVM 系统属性 {@code waylandcraft.autolaunch} > 环境变量
 * {@code WAYLANDCRAFT_AUTOLAUNCH} > 客户端参数 {@code --waylandcraft-autolaunch=<list>}。
 * 列表按逗号/空格/分号分隔，trim、去重、上限 16 项，忽略空项与 {@code none}/{@code off}。
 *
 * <p>解析规则（针对本机实际桌面条目）：
 * <ul>
 *   <li>chrome / chromium → Chromium/Google Chrome（排除 UrlHandler/Preferences）；</li>
 *   <li>vscode / vs* / code / visual_studio_code → com.microsoft.VSCode（排除 UrlHandler）；</li>
 *   <li>terminal → org.gnome.Terminal / Name Terminal / Exec gnome-terminal（排除 Preferences）；</li>
 *   <li>zcode → appId/Name/slug 含 zcode；</li>
 *   <li>通用 glob（* / ?）与精确 name/appId/slug 匹配，包含匹配兜底；
 *       helper 条目（URL Handler / Preferences / --open-url / --preferences）一律排除。</li>
 * </ul>
 * 同名多候选按匹配评分降序、appId 字典序升序确定性选择。
 */
public final class AutoLaunchResolver {

	public static final String PROPERTY = "waylandcraft.autolaunch";
	public static final String ENV = "WAYLANDCRAFT_AUTOLAUNCH";
	public static final String ARG_PREFIX = "--waylandcraft-autolaunch=";
	public static final int MAX_TOKENS = 16;

	/** 单 token 解析结果（entry=null 表示未找到）。 */
	public record Resolution(String token, @Nullable DesktopEntry entry) {}

	private AutoLaunchResolver() {}

	// ═══ 配置来源 / token 解析 ═══

	/**
	 * 纯函数：按优先级选原始配置串（非空系统属性 > 非空环境变量 > 非空客户端参数）。
	 * 空白/null 视为未设置；{@code none}/{@code off} 是非空串，会按优先级覆盖低层配置
	 * 并在 parseTokens 中被忽略（从而禁用自动启动）。
	 */
	public static @Nullable String selectRawSource(@Nullable String systemProperty,
			@Nullable String envValue, @Nullable String clientArg) {
		if(systemProperty != null && !systemProperty.trim().isEmpty()) return systemProperty.trim();
		if(envValue != null && !envValue.trim().isEmpty()) return envValue.trim();
		if(clientArg != null && !clientArg.trim().isEmpty()) return clientArg.trim();
		return null;
	}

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

	/** 纯函数：从参数序列中取 --waylandcraft-autolaunch=<list> 的值（无则 null）。 */
	public static @Nullable String extractClientArg(@Nullable String[] args) {
		if(args == null) return null;
		for(String arg : args) {
			if(arg == null) continue;
			String t = arg.trim();
			if(t.startsWith(ARG_PREFIX)) {
				String value = t.substring(ARG_PREFIX.length()).trim();
				if(!value.isEmpty()) return value;
			}
		}
		return null;
	}

	/** 纯函数：从 sun.java.command 这类整行命令中取客户端参数（无则 null）。 */
	public static @Nullable String extractClientArgFromCommandLine(@Nullable String commandLine) {
		if(commandLine == null || commandLine.isBlank()) return null;
		return extractClientArg(commandLine.trim().split("\\s+"));
	}

	/** 运行时：读取优先级最高的配置原始串（不可判定/异常安全，返回 null）。 */
	public static @Nullable String readRawConfig() {
		String prop = null;
		try {
			prop = System.getProperty(PROPERTY);
		} catch(Throwable ignored) {}
		String env = null;
		try {
			env = System.getenv(ENV);
		} catch(Throwable ignored) {}
		String arg = discoverClientArg();
		return selectRawSource(prop, env, arg);
	}

	private static @Nullable String discoverClientArg() {
		try {
			Optional<String[]> procArgs = ProcessHandle.current().info().arguments();
			if(procArgs.isPresent()) {
				String found = extractClientArg(procArgs.get());
				if(found != null) return found;
			}
		} catch(Throwable ignored) {
			// JDK/平台不支持 arguments()：退回 sun.java.command
		}
		try {
			String found = extractClientArgFromCommandLine(System.getProperty("sun.java.command"));
			if(found != null) return found;
		} catch(Throwable ignored) {}
		return null;
	}

	/** 运行时：当前生效 token 列表。 */
	public static List<String> configuredTokens() {
		return parseTokens(readRawConfig());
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

	private static boolean isChromeAlias(String token) {
		return token.equals("chrome") || token.equals("chromium") || token.equals("google-chrome")
				|| token.equals("google_chrome") || token.equals("browser");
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

		if(isChromeAlias(token)) {
			int best = -1;
			if(appId.equals("chromium") || slugId.equals("chromium")) best = Math.max(best, 100);
			if(appId.equals("google-chrome") || slugId.equals("google_chrome")) best = Math.max(best, 98);
			if(name.equals("chromium") || name.startsWith("chromium") || slugName.startsWith("chromium")) best = Math.max(best, 95);
			if(name.contains("google chrome") || slugName.contains("google_chrome")) best = Math.max(best, 92);
			if(appId.contains("chromium") || slugId.contains("chromium") || name.contains("chromium")) best = Math.max(best, 90);
			if(appId.contains("chrome") || slugId.contains("chrome") || name.contains("chrome")) best = Math.max(best, 80);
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
