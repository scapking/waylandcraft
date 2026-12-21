package dev.evvie.waylandcraft.command;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.ParseResults;
import com.mojang.brigadier.context.ParsedCommandNode;

import dev.evvie.waylandcraft.capture.PipeWireCaptureManager;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;

/**
 * v1.6.5：/wl capture 命令树 + 捕获规格构造 + native 回执解析测试
 * （纯 Brigadier 建树 / 纯函数，不触发 handler 与 native）。
 */
class WaylandCraftCommandCaptureTest {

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
	@DisplayName("合法形态可执行：无参弹窗 / list / monitor / area（含负数 x,y 与边界）")
	void validCaptureForms() {
		assertTrue(executable("wl capture"));
		assertTrue(executable("wl capture stop"));
		assertTrue(executable("wl capture list"));
		assertTrue(executable("wl capture monitor eDP-1"));
		assertTrue(executable("wl capture monitor DP-2"));
		assertTrue(executable("wl capture area 0 0 640 480"));
		assertTrue(executable("wl capture area -10 -20 640 480"));
		assertTrue(executable("wl capture area 0 0 1 1"));
		assertTrue(executable("wl capture area 0 0 16384 16384"));
	}

	@Test
	@DisplayName("非法/越界/多余参数拒收：area 宽高 0/16385、缺参、非整数、未知子命令")
	void invalidCaptureFormsRejected() {
		assertFalse(executable("wl capture bogus"));
		assertFalse(executable("wl capture list extra"));
		assertFalse(executable("wl capture monitor"));
		assertFalse(executable("wl capture monitor eDP-1 extra"));
		assertFalse(executable("wl capture area 0 0 640"));
		assertFalse(executable("wl capture area 0 0 640 0"));
		assertFalse(executable("wl capture area 0 0 0 480"));
		assertFalse(executable("wl capture area 0 0 640 16385"));
		assertFalse(executable("wl capture area 0 0 16385 480"));
		assertFalse(executable("wl capture area 0 0 640 480 extra"));
		assertFalse(executable("wl capture area abc 0 640 480"));
	}

	@Test
	@DisplayName("无冲突：既有 list/launch/grab 与 capture 新子树不打架")
	void noCommandConflict() {
		assertTrue(executable("wl help"));
		assertTrue(executable("wl list windows"));
		assertTrue(executable("wl list desktop"));
		assertTrue(executable("wl launch firefox"));
		assertTrue(executable("wl grab 0x1"));
		// v1.6.7：close 无参/带 handle/force 形态
		assertTrue(executable("wl close"));
		assertTrue(executable("wl close 0x1"));
		assertTrue(executable("wl close 0x1 force"));
		assertFalse(executable("wl close 0x1 bogus"));
	}

	@Test
	@DisplayName("specForMonitor：合法 connector 规范化 + 非法字符拒收")
	void specForMonitorValidation() {
		assertEquals("monitor eDP-1", PipeWireCaptureManager.specForMonitor("eDP-1"));
		assertEquals("monitor DP-2", PipeWireCaptureManager.specForMonitor("  DP-2 "));
		assertEquals("monitor HDMI_A.1", PipeWireCaptureManager.specForMonitor("HDMI_A.1"));
		assertThrows(IllegalArgumentException.class, () -> PipeWireCaptureManager.specForMonitor(null));
		assertThrows(IllegalArgumentException.class, () -> PipeWireCaptureManager.specForMonitor(""));
		assertThrows(IllegalArgumentException.class, () -> PipeWireCaptureManager.specForMonitor("   "));
		assertThrows(IllegalArgumentException.class, () -> PipeWireCaptureManager.specForMonitor("-bad"));
		assertThrows(IllegalArgumentException.class, () -> PipeWireCaptureManager.specForMonitor("eDP 1"));
		assertThrows(IllegalArgumentException.class, () -> PipeWireCaptureManager.specForMonitor("eDP;rm"));
		assertThrows(IllegalArgumentException.class, () -> PipeWireCaptureManager.specForMonitor("a".repeat(129)));
	}

	@Test
	@DisplayName("specForArea：允许负 x/y，w/h 1..16384 边界校验")
	void specForAreaValidation() {
		assertEquals("area 0 0 640 480", PipeWireCaptureManager.specForArea(0, 0, 640, 480));
		assertEquals("area -10 -20 640 480", PipeWireCaptureManager.specForArea(-10, -20, 640, 480));
		assertEquals("area 5 6 1 16384", PipeWireCaptureManager.specForArea(5, 6, 1, 16384));
		assertThrows(IllegalArgumentException.class, () -> PipeWireCaptureManager.specForArea(0, 0, 0, 480));
		assertThrows(IllegalArgumentException.class, () -> PipeWireCaptureManager.specForArea(0, 0, 640, 0));
		assertThrows(IllegalArgumentException.class, () -> PipeWireCaptureManager.specForArea(0, 0, 16385, 480));
		assertThrows(IllegalArgumentException.class, () -> PipeWireCaptureManager.specForArea(0, 0, 640, 16385));
	}

	@Test
	@DisplayName("parseStartResult：ok:<node> / err:<msg> / 空 / 非法节点 / 未知")
	void parseStartResultBranches() {
		PipeWireCaptureManager.StartResult ok = PipeWireCaptureManager.parseStartResult(
			"ok:97".getBytes(StandardCharsets.UTF_8));
		assertTrue(ok.ok);
		assertEquals(97L, ok.nodeId);
		assertEquals("", ok.error);

		PipeWireCaptureManager.StartResult trimmed = PipeWireCaptureManager.parseStartResult(
			" ok: 123 \n".getBytes(StandardCharsets.UTF_8));
		assertTrue(trimmed.ok);
		assertEquals(123L, trimmed.nodeId);

		PipeWireCaptureManager.StartResult err = PipeWireCaptureManager.parseStartResult(
			"err:捕获失败: 用户取消了弹窗".getBytes(StandardCharsets.UTF_8));
		assertFalse(err.ok);
		assertEquals("捕获失败: 用户取消了弹窗", err.error);

		assertFalse(PipeWireCaptureManager.parseStartResult(null).ok);
		assertFalse(PipeWireCaptureManager.parseStartResult(new byte[0]).ok);

		PipeWireCaptureManager.StartResult emptyErr = PipeWireCaptureManager.parseStartResult(
			"err:".getBytes(StandardCharsets.UTF_8));
		assertFalse(emptyErr.ok);
		assertFalse(emptyErr.error.isEmpty());

		assertFalse(PipeWireCaptureManager.parseStartResult(
			"ok:abc".getBytes(StandardCharsets.UTF_8)).ok);
		assertFalse(PipeWireCaptureManager.parseStartResult(
			"ok:0".getBytes(StandardCharsets.UTF_8)).ok);
		assertFalse(PipeWireCaptureManager.parseStartResult(
			"ok:-5".getBytes(StandardCharsets.UTF_8)).ok);
		PipeWireCaptureManager.StartResult weird = PipeWireCaptureManager.parseStartResult(
			"unexpected".getBytes(StandardCharsets.UTF_8));
		assertFalse(weird.ok);
		assertTrue(weird.error.contains("未知"));
	}

	@Test
	@DisplayName("parseMonitorLines：解析 MON 行、忽略未知/畸形行、兼容 CRLF")
	void parseMonitorLines() {
		List<String> out = PipeWireCaptureManager.parseMonitorLines(
			"MON eDP-1 1366x768\r\nMON DP-2 1920x1080\njunk line\nMON broken\nMON\n");
		assertEquals(List.of("eDP-1|1366x768", "DP-2|1920x1080"), out);
		assertTrue(PipeWireCaptureManager.parseMonitorLines(null).isEmpty());
		assertTrue(PipeWireCaptureManager.parseMonitorLines("").isEmpty());
	}
}
