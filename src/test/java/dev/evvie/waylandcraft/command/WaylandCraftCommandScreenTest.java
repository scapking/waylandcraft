package dev.evvie.waylandcraft.command;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.ParseResults;
import com.mojang.brigadier.context.ParsedCommandNode;

import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;

/**
 * v1.6 /wl screen 子命令树的纯解析测试（不触发 handler，零 MC 运行时依赖）：
 * 语法形状/参数范围/tab 可达性由 Brigadier 树钉死——range 10..120（curve）与
 * 0..120（angle）是 CLI 面唯一的曲面角入口，越界必须解析失败而非静默钳值。
 */
class WaylandCraftCommandScreenTest {

	private static CommandDispatcher<FabricClientCommandSource> tree() {
		CommandDispatcher<FabricClientCommandSource> d = new CommandDispatcher<>();
		// registryAccess 在建树全程未被引用，测试传 null（与运行期注册同款结构）
		WaylandCraftCommand.registerCommands(d, null);
		return d;
	}

	/**
	 * Brigadier 1.3.10：parse 不抛受检异常——参数类型/范围错误进
	 * {@code getExceptions()}，未匹配尾部留在 reader 里；「可执行」=
	 * 无解析异常 + 输入全量消费 + 末节点挂了 command。
	 */
	private static boolean executable(String input) {
		CommandDispatcher<FabricClientCommandSource> d = tree();
		ParseResults<FabricClientCommandSource> pr = d.parse(input, null);
		if(!pr.getExceptions().isEmpty()) return false;
		if(pr.getReader().canRead()) return false;
		List<ParsedCommandNode<FabricClientCommandSource>> nodes = pr.getContext().getNodes();
		return !nodes.isEmpty() && nodes.get(nodes.size() - 1).getNode().getCommand() != null;
	}

	@Test
	@DisplayName("合法形态全部可执行：flat / curve（无参默认角）/ curve 10..120 / angle 0..120 / status")
	void validForms() {
		assertTrue(executable("wl screen flat"));
		assertTrue(executable("wl screen curve"));          // 无参 = DEFAULT_CURVE_ANGLE(45)
		assertTrue(executable("wl screen curve 10"));
		assertTrue(executable("wl screen curve 45"));
		assertTrue(executable("wl screen curve 120"));
		assertTrue(executable("wl screen angle 0"));        // 0 即直屏（显式）
		assertTrue(executable("wl screen angle 72.5"));     // 自定义角度允许小数
		assertTrue(executable("wl screen angle 120"));
		assertTrue(executable("wl screen status"));
	}

	@Test
	@DisplayName("越界/未知形态拒收：curve<10、angle>120、裸 screen、乱子命令")
	void invalidFormsRejected() {
		assertFalse(executable("wl screen"), "screen 本身不可执行（必须带子命令）");
		assertFalse(executable("wl screen bogus"));
		assertFalse(executable("wl screen curve 5"), "curve 显式角下限 10°");
		assertFalse(executable("wl screen curve 121"), "上限 120°");
		assertFalse(executable("wl screen angle 150"), "angle 同样 120° 封顶");
		assertFalse(executable("wl screen angle -1"));
		assertFalse(executable("wl screen angle abc"));
	}
}
