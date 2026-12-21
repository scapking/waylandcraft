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
 * v1.6.4 追加：/wl deband 子命令与 settings set windowDeband 解析测试
 * （纯 Brigadier 建树，不触发 handler）：无参查看 + on|off 合法；
 * 非法值/多余参数在语法树层面拒收；与既有 /wl 子命令无冲突。
 */
class WaylandCraftCommandDebandTest {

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
	@DisplayName("合法形态可执行：无参查看 / on / off / settings set windowDeband true|false")
	void validForms() {
		assertTrue(executable("wl deband"));
		assertTrue(executable("wl deband on"));
		assertTrue(executable("wl deband off"));
		assertTrue(executable("wl settings set windowDeband true"));
		assertTrue(executable("wl settings set windowDeband false"));
	}

	@Test
	@DisplayName("非法/乱子命令拒收：true/false/大写/数字/多余参数")
	void invalidFormsRejected() {
		assertFalse(executable("wl deband true"));
		assertFalse(executable("wl deband false"));
		assertFalse(executable("wl deband ON"));
		assertFalse(executable("wl deband Off"));
		assertFalse(executable("wl deband 1"));
		assertFalse(executable("wl deband yes"));
		assertFalse(executable("wl deband bogus"));
		assertFalse(executable("wl deband on extra"));
		assertFalse(executable("wl deband off extra"));
		assertFalse(executable("wl deband on off"));
		// settings set 缺 value 也不可执行
		assertFalse(executable("wl settings set windowDeband"));
	}

	@Test
	@DisplayName("无冲突：help/settings/brightness/childlayout/screen 等既有子树保持可解析")
	void noCommandConflict() {
		assertTrue(executable("wl help"));
		assertTrue(executable("wl settings list"));
		assertTrue(executable("wl settings set childWindowPlacement right"));
		assertTrue(executable("wl brightness"));
		assertTrue(executable("wl childlayout"));
		assertTrue(executable("wl screen status"));
		assertTrue(executable("wl resolution"));
	}
}
