package dev.evvie.waylandcraft.network;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import dev.evvie.waylandcraft.WindowAimMap;
import dev.evvie.waylandcraft.network.SharedWindowInteractionPayload.InteractionType;

/**
 * ⑨ v1.4.9 观看端交互 WAYLAND 注入分支纯函数测试（批 3：远端能做本地能做的一切）。
 * 语义锚点（v1.5.5 缺陷 3 收敛后）：
 * - 注入换算统一走 WindowAimMap.fromImage（payload 帧 B=图像像素，相对图像
 *   左上角）：rel = (q − fbOff − rootSub)/scale。旧 surfaceCoord 的 +geomOff
 *   是帧混用（payload 本不含 geometry 偏移，补一次=算两遍），已删除；
 * - glfwKeyToScancode：GLFW keycode → scancode（bridge 键盘链路参数），未知键兜底原值；
 * - KEY_REPEAT(6)：新交互类型 id 可解析，既有 id 不变（协议兼容红线）。
 */
class InteractionWaylandInjectTest {

	@Test
	void zeroOffsetsIsIdentity() {
		assertEquals(120.0, WindowAimMap.fromImage(120, 0, 0, 1), 1e-9,
			"无 CSD/无偏移窗口（scale=1）：viewer 像素坐标直接可用");
	}

	@Test
	void imageFrameDropsFbOffsetWithoutAddingGeometry() {
		// 帧 B：q=108、fbOff=8 → root 相对 = 100；geometry 偏移**不参与**
		//（旧 surfaceCoord(108, 8, 12, 0)=112 把 geomOff=12 多算了一遍——
		//  CSD 窗口 owner 注入偏 12~26px 的直接来源）
		assertEquals(100.0, WindowAimMap.fromImage(108, 8, 0, 1), 1e-9);
		// root surface 自身有 subpos（罕见但合法）→ 再减
		assertEquals(98.5, WindowAimMap.fromImage(108, 8, 1.5, 1), 1e-9);
	}

	@Test
	void localAndViewerFramesAgree() {
		// 同一物理点：帧 A 平面坐标 g（本地）经 geometryToImage 换成帧 B（观众）
		// → 两条换算逐值相等（共享纯函数的等价性红线）
		double g = 100, geomOff = 12, fbOff = 8, sub = 2, scale = 1.5;
		double local = WindowAimMap.fromGeometry(g, geomOff, sub, scale);
		double viewer = WindowAimMap.fromImage(WindowAimMap.geometryToImage(g, geomOff, fbOff), fbOff, sub, scale);
		assertEquals(local, viewer, 1e-9);
	}

	@Test
	void negativeSubposHandled() {
		// CSD 场景的等价形态：子面 location 可为负（surface 伸到 root 原点左/上）。
		// 换算保持纯减法语义：rel = q − fbOff − subpos，subpos=−12 → 反向加 12。
		assertEquals(112.0, WindowAimMap.fromImage(100, 0, -12, 1), 1e-9);
	}
	
	@Test
	void scancodeResolvedAndFallbackSafe() {
		// headless 环境 GLFW scancode 表可能为空（返回 0/-1）：断言不依赖真实表——
		// 只验证函数整体行为：合法键结果非负且幂等；未知键兜底原值
		int a = SharedWindowClientHandler.glfwKeyToScancode(org.lwjgl.glfw.GLFW.GLFW_KEY_A);
		assertTrue(a >= 0, "合法键不得产生负 scancode（兜底链路保证）");
		assertEquals(SharedWindowClientHandler.glfwKeyToScancode(org.lwjgl.glfw.GLFW.GLFW_KEY_SPACE),
			SharedWindowClientHandler.glfwKeyToScancode(org.lwjgl.glfw.GLFW.GLFW_KEY_SPACE),
			"同键同码（幂等）");
		// 未知/非法键兜底原值（旧桥接容错行为）
		assertEquals(-1, SharedWindowClientHandler.glfwKeyToScancode(-1));
	}
	
	@Test
	void repeatTypeParsableAndLegacyIdsStable() {
		assertEquals(InteractionType.KEY_REPEAT, InteractionType.fromId(6));
		assertEquals(InteractionType.CONTROL_START, InteractionType.fromId(7));
		assertEquals(InteractionType.CONTROL_END, InteractionType.fromId(8));
		assertEquals(InteractionType.RELATIVE_MOVE, InteractionType.fromId(9));
		// 既有 id 红线：旧包语义不得漂移
		assertEquals(InteractionType.MOUSE_MOVE, InteractionType.fromId(0));
		assertEquals(InteractionType.MOUSE_CLICK, InteractionType.fromId(1));
		assertEquals(InteractionType.MOUSE_RELEASE, InteractionType.fromId(2));
		assertEquals(InteractionType.KEY_PRESS, InteractionType.fromId(3));
		assertEquals(InteractionType.KEY_RELEASE, InteractionType.fromId(4));
		assertEquals(InteractionType.SCROLL, InteractionType.fromId(5));
		// 未知 id 回落（旧 owner 收到新类型安全忽略）
		assertEquals(InteractionType.MOUSE_MOVE, InteractionType.fromId(99));
	}
}
