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
 * v1.6.4 任务2：/wl brightness 子命令树解析测试（纯 Brigadier 建树，不触发 handler）：
 * 语法形状/参数边界 0.2–3.0/reset 恢复入口由树钉死；越界必须解析失败而非静默钳值。
 */
class WaylandCraftCommandBrightnessTest {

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
	@DisplayName("合法形态可执行：无参查看 / reset / 0.2..3.0 区间值")
	void validForms() {
		assertTrue(executable("wl brightness"));
		assertTrue(executable("wl brightness reset"));
		assertTrue(executable("wl brightness 0.2"));
		assertTrue(executable("wl brightness 1"));
		assertTrue(executable("wl brightness 1.5"));
		assertTrue(executable("wl brightness 3"));
		assertTrue(executable("wl brightness 2.25"));
	}

	@Test
	@DisplayName("越界/乱子命令拒收：<0.2、>3.0、非数字、多余参数")
	void invalidFormsRejected() {
		assertFalse(executable("wl brightness 0.19"));
		assertFalse(executable("wl brightness 3.01"));
		assertFalse(executable("wl brightness -1"));
		assertFalse(executable("wl brightness abc"));
		assertFalse(executable("wl brightness bogus"));
		assertFalse(executable("wl brightness 1.5 extra"));
	}

	@Test
	@DisplayName("brightness 不与既有 /wl 子命令冲突（settings/screen/share 仍可解析）")
	void noCommandConflict() {
		assertTrue(executable("wl settings list"));
		assertTrue(executable("wl screen status"));
		assertTrue(executable("wl brightness reset"));
	}
}
