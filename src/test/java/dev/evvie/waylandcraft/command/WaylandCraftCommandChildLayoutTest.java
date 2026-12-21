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
 * v1.6.4 追加：/wl childlayout 子命令树解析测试（纯 Brigadier 建树，不触发 handler）：
 * 无参查看 + above|left|right|auto 四个合法档；非法/多余参数在语法树层面拒收；
 * 与既有 /wl 子命令无冲突。
 */
class WaylandCraftCommandChildLayoutTest {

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
	@DisplayName("合法形态可执行：无参查看 / overlay / above / left / right / auto")
	void validForms() {
		assertTrue(executable("wl childlayout"));
		assertTrue(executable("wl childlayout overlay"));
		assertTrue(executable("wl childlayout above"));
		assertTrue(executable("wl childlayout left"));
		assertTrue(executable("wl childlayout right"));
		assertTrue(executable("wl childlayout auto"));
	}

	@Test
	@DisplayName("非法/乱子命令拒收：未知值、大小写不符、数字、多余参数、缺空格")
	void invalidFormsRejected() {
		assertFalse(executable("wl childlayout top"));
		assertFalse(executable("wl childlayout Above"));
		assertFalse(executable("wl childlayout 1"));
		assertFalse(executable("wl childlayout above extra"));
		assertFalse(executable("wl childlayout auto left"));
		assertFalse(executable("wl childlayout aboveleft"));
	}

	@Test
	@DisplayName("无冲突：settings/help/brightness/resolution 等既有子树保持可解析")
	void noCommandConflict() {
		assertTrue(executable("wl help"));
		assertTrue(executable("wl settings list"));
		assertTrue(executable("wl settings set childWindowPlacement right"));
		assertTrue(executable("wl brightness"));
		assertTrue(executable("wl resolution"));
		assertTrue(executable("wl childlayout above"));
	}
}
