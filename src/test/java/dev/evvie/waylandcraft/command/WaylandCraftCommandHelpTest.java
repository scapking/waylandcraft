package dev.evvie.waylandcraft.command;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.ParseResults;
import com.mojang.brigadier.context.ParsedCommandNode;

import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;

/**
 * v1.6.5 任务1/2/3：CLI 信息负担精简与新增入口测试（纯 Brigadier/纯函数）：
 * - 默认 /wl help 精简一屏（≤18 行、单行 ≤110、关键命令词齐全、默认 1024x648）；
 * - /wl help all 保留完整明细（>30 行，含 share grant/capture/escpress 等）；
 * - settings list 精简（无括号长说明、每行简短），settings list all 可解析；
 * - /wl escpress [2-20] 与 settings set escExitPresses 解析边界。
 */
class WaylandCraftCommandHelpTest {

	private static CommandDispatcher<FabricClientCommandSource> tree() {
		CommandDispatcher<FabricClientCommandSource> d = new CommandDispatcher<>();
		WaylandCraftCommand.registerCommands(d, null);
		return d;
	}

	private static boolean executable(String input) {
		CommandDispatcher<FabricClientCommandSource> d = tree();
		ParseResults<FabricClientCommandSource> pr = d.parse(input, null);
		if(!pr.getExceptions().isEmpty()) return false;
		if(pr.getReader().canRead()) return false;
		List<ParsedCommandNode<FabricClientCommandSource>> nodes = pr.getContext().getNodes();
		return !nodes.isEmpty() && nodes.get(nodes.size() - 1).getNode().getCommand() != null;
	}

	@Test
	@DisplayName("默认 help 精简：≤18 行、单行 ≤110 字符、关键命令词齐全且含 1024x648")
	void defaultHelpIsConciseOneScreen() {
		List<String> lines = WaylandCraftCommand.quickHelpLines();
		assertFalse(lines.isEmpty());
		assertTrue(lines.size() <= 18, "默认 help 必须一屏（≤18 行），实际 " + lines.size());
		String joined = String.join("\n", lines);
		for(String keyword : List.of("list", "place", "resize", "resolution", "brightness", "childlayout",
				"deband", "launch", "capture", "ime", "share", "layout", "status", "help all", "escpress", "1024x648")) {
			assertTrue(joined.contains(keyword), "默认 help 缺少关键词: " + keyword);
		}
		for(String line : lines) {
			assertTrue(line.length() <= 110, "默认 help 单行过长(" + line.length() + "): " + line);
			assertFalse(line.contains("/wl share grant <handle> <player> [level]"), "默认 help 不应塞入完整明细长句");
		}
		assertTrue(joined.contains("list"), "窗口列表入口");
		assertTrue(joined.contains("escpress"), "ESC 次数设置入口");
	}

	@Test
	@DisplayName("help all 完整明细：行数明显更多（>30），含既有详细条目与 escpress/1024x648")
	void helpAllRetainsFullDetails() {
		List<String> quick = WaylandCraftCommand.quickHelpLines();
		List<String> full = WaylandCraftCommand.fullHelpLines();
		assertTrue(full.size() > 30, "help all 必须保留完整明细，实际 " + full.size());
		assertTrue(full.size() > quick.size() * 3, "help all 明显比默认精简版更全");
		String joined = String.join("\n", full);
		for(String expected : List.of("/wl capture", "/wl share grant", "/wl share default", "/wl permission",
				"/wl localitems", "/wl template", "/wl layout init", "/wl escpress", "/wl settings list",
				"/wl resolution", "1024x648")) {
			assertTrue(joined.contains(expected), "help all 缺少既有/新增条目: " + expected);
		}
		assertTrue(joined.contains("完整命令表"), "完整标题需说明完整命令表");
		assertTrue(executable("wl"));
		assertTrue(executable("wl help"));
		assertTrue(executable("wl help all"));
		assertFalse(executable("wl help bogus"));
		assertFalse(executable("wl help all extra"));
	}

	@Test
	@DisplayName("settings list 精简：键 = 值、每行简短、无括号长说明；list all 解析可达")
	void settingsListIsConcise() {
		List<WaylandCraftCommand.SettingView> views = List.of(
				new WaylandCraftCommand.SettingView("globalResolution", "1024x648"),
				new WaylandCraftCommand.SettingView("escExitPresses", "4"),
				new WaylandCraftCommand.SettingView("windowBrightness", "1.0"));
		List<String> lines = WaylandCraftCommand.conciseSettingsLines(views);
		String joined = String.join("\n", lines);
		assertTrue(joined.contains("globalResolution"));
		assertTrue(joined.contains("1024x648"));
		assertTrue(joined.contains("escExitPresses"));
		assertTrue(joined.contains("4"));
		for(String line : lines) {
			assertTrue(line.length() <= 80, "settings list 每行应简短(" + line.length() + "): " + line);
			assertFalse(line.contains("（"), "精简列表不得含长括号说明: " + line);
			assertFalse(line.contains("("), "精简列表不得含长括号说明: " + line);
			assertFalse(line.contains("§8"), "精简列表不得含灰色长注释: " + line);
		}
		assertTrue(lines.stream().anyMatch(l -> l.contains("globalResolution") && l.contains(" = ")
				&& l.contains("1024x648")), "应为 键 = 值 形态");

		assertTrue(executable("wl settings list"));
		assertTrue(executable("wl settings list all"));
		assertTrue(executable("wl settings set escExitPresses 6"));
		assertFalse(executable("wl settings list bogus"));
		assertFalse(executable("wl settings list all extra"));
	}

	@Test
	@DisplayName("escpress 解析：无参/2..20 合法；越界/非数字/多余参数拒收；与既有子命令无冲突")
	void escpressParsing() {
		assertTrue(executable("wl escpress"));
		assertTrue(executable("wl escpress 2"));
		assertTrue(executable("wl escpress 4"));
		assertTrue(executable("wl escpress 8"));
		assertTrue(executable("wl escpress 20"));
		assertFalse(executable("wl escpress 0"));
		assertFalse(executable("wl escpress 1"));
		assertFalse(executable("wl escpress 21"));
		assertFalse(executable("wl escpress -1"));
		assertFalse(executable("wl escpress abc"));
		assertFalse(executable("wl escpress 4 extra"));
		assertFalse(executable("wl escpress 4.5"));

		// 既有子树无冲突
		assertTrue(executable("wl settings set escExitPresses 2"));
		assertTrue(executable("wl settings set escExitPresses 20"));
		assertTrue(executable("wl settings list"));
		assertTrue(executable("wl help all"));
		assertTrue(executable("wl resolution auto"));
		assertTrue(executable("wl childlayout auto"));
		assertTrue(WaylandCraftCommand.quickHelpLines().size() <= 18, "精简 help ≤18 行");
	}
}
