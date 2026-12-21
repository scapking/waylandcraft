package dev.evvie.waylandcraft.command;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.ParseResults;
import com.mojang.brigadier.context.ParsedCommandNode;

import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;

/**
 * v1.6.7 任务2/3：/wl target <window> bind|core（含 /wl bind /wl core 别名）与
 * /wl autolaunch [run] 命令树解析测试（纯 Brigadier 建树，不触发 handler）。
 */
class WaylandCraftCommandTargetAutoLaunchTest {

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
	@DisplayName("target/bind/core 合法形态：句柄/别名/hovered/bound/core + 两种动作与别名")
	void validTargetForms() {
		assertTrue(executable("wl target 0x1 bind"));
		assertTrue(executable("wl target 0x1 core"));
		assertTrue(executable("wl target chrome_ab12 bind"));
		assertTrue(executable("wl target hovered core"));
		assertTrue(executable("wl target core bind"));
		assertTrue(executable("wl target bound core"));
		assertTrue(executable("wl bind 0x1"));
		assertTrue(executable("wl bind hovered"));
		assertTrue(executable("wl core 0x1"));
		assertTrue(executable("wl core core"));
		assertTrue(executable("wl core bound"));
	}

	@Test
	@DisplayName("target/bind/core 非法形态拒收：缺参/未知动作/多余参数")
	void invalidTargetFormsRejected() {
		assertFalse(executable("wl target"));
		assertFalse(executable("wl target 0x1"));
		assertFalse(executable("wl target 0x1 bogus"));
		assertFalse(executable("wl target 0x1 bind extra"));
		assertFalse(executable("wl target 0x1 core extra"));
		assertFalse(executable("wl target bind"));
		assertFalse(executable("wl bind"));
		assertFalse(executable("wl bind 0x1 extra"));
		assertFalse(executable("wl core"));
		assertFalse(executable("wl core 0x1 extra"));
	}

	@Test
	@DisplayName("目标关键词纯函数：大小写/空白容错，仅 hovered/core/bound 命中")
	void targetKeywordNormalization() {
		assertEquals("hovered", WaylandCraftCommand.targetKeyword("hovered"));
		assertEquals("hovered", WaylandCraftCommand.targetKeyword("  HOVERED "));
		assertEquals("core", WaylandCraftCommand.targetKeyword("Core"));
		assertEquals("bound", WaylandCraftCommand.targetKeyword("bound\n"));
		assertNull(WaylandCraftCommand.targetKeyword("0x1a2b"));
		assertNull(WaylandCraftCommand.targetKeyword("chrome"));
		assertNull(WaylandCraftCommand.targetKeyword(""));
		assertNull(WaylandCraftCommand.targetKeyword(null));
	}

	@Test
	@DisplayName("autolaunch 合法/非法形态 + 既有命令无冲突")
	void autolaunchTree() {
		assertTrue(executable("wl autolaunch"));
		assertTrue(executable("wl autolaunch run"));
		assertFalse(executable("wl autolaunch bogus"));
		assertFalse(executable("wl autolaunch run extra"));
		assertFalse(executable("wl autolaunch run run"));
		assertTrue(executable("wl help"));
		assertTrue(executable("wl help all"));
		assertTrue(executable("wl launch chromium"));
		assertTrue(executable("wl target hovered bind"));
		assertTrue(executable("wl childlayout overlay"));
		assertTrue(executable("wl layout core 0x1"));
		assertTrue(executable("wl close"));
	}

	@Test
	@DisplayName("help 更新：精简/完整帮助均包含 target/bind/core/autolaunch")
	void helpMentionsNewCommands() {
		String quick = String.join("\n", WaylandCraftCommand.quickHelpLines());
		assertTrue(quick.contains("target <窗> bind|core"));
		assertTrue(quick.contains("autolaunch"));
		String full = String.join("\n", WaylandCraftCommand.fullHelpLines());
		assertTrue(full.contains("/wl target <窗> bind|core"));
		assertTrue(full.contains("/wl bind <窗>"));
		assertTrue(full.contains("/wl core <窗>"));
		assertTrue(full.contains("/wl autolaunch [run]"));
		assertTrue(full.contains("右上角 X"));
	}
}
