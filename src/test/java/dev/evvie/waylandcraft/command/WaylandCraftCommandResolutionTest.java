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
 * v1.6.4 任务1：/wl resolution 子命令树解析测试（纯 Brigadier，不触发 handler）：
 * 无参查看 / auto 恢复 / 1..10000 显式设定；越界/非法拒收；与既有 /wl share
 * resolution 及 /wl resize 无冲突。
 */
class WaylandCraftCommandResolutionTest {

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
	@DisplayName("合法形态可执行：无参 / auto / 1..10000 宽高")
	void validForms() {
		assertTrue(executable("wl resolution"));
		assertTrue(executable("wl resolution auto"));
		assertTrue(executable("wl resolution 1 1"));
		assertTrue(executable("wl resolution 1600 900"));
		assertTrue(executable("wl resolution 1080 1920"));
		assertTrue(executable("wl resolution 10000 10000"));
	}

	@Test
	@DisplayName("越界/乱形态拒收：0、10001、缺维、多余参数、非整数、WxH 合并写法")
	void invalidFormsRejected() {
		assertFalse(executable("wl resolution 0 100"));
		assertFalse(executable("wl resolution 10001 100"));
		assertFalse(executable("wl resolution 100 0"));
		assertFalse(executable("wl resolution 100 10001"));
		assertFalse(executable("wl resolution 100"));
		assertFalse(executable("wl resolution 100 200 300"));
		assertFalse(executable("wl resolution abc def"));
		assertFalse(executable("wl resolution 1080x1920"));
		assertFalse(executable("wl resolution reset"));
		assertFalse(executable("wl resolution auto 100 200"));
	}

	@Test
	@DisplayName("无冲突：/wl share resolution 与 /wl resize 既有子树保持可解析")
	void noCommandConflict() {
		assertTrue(executable("wl share resolution 0x1 640 480"));
		assertTrue(executable("wl resize 0x1 1080 1920"));
		assertTrue(executable("wl settings list"));
	}
}
