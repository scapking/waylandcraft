package dev.evvie.waylandcraft;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.lwjgl.glfw.GLFW;

import dev.evvie.waylandcraft.shared.WindowPermission;

/**
 * v1.6.20 远端控制 1:1 体验的纯逻辑与接线护栏：
 * - 共享窗口控制权限门（仅 VIEW 不允许，INTERACT+ 才可控制）；
 * - 共享 J 归一化虚拟光标钳制（不能离开窗口）；
 * - 鼠标按钮映射（GLFW→X11→evdev）与扩展 keysym；
 * - 共享捕获 ESC（J 单次，不再仅限本地）与 owner 侧绕过 IME/焦点锁的注入接线。
 */
class RemoteControlParityTest {

	@Test
	@DisplayName("共享远程控制权限门：NONE/VIEW 拒绝，INTERACT/CONTROL 允许")
	void sharedPermissionGate() {
		assertFalse(WaylandCraft.allowsSharedInteraction(null));
		assertFalse(WaylandCraft.allowsSharedInteraction(WindowPermission.NONE));
		assertFalse(WaylandCraft.allowsSharedInteraction(WindowPermission.VIEW));
		assertTrue(WaylandCraft.allowsSharedInteraction(WindowPermission.INTERACT));
		assertTrue(WaylandCraft.allowsSharedInteraction(WindowPermission.CONTROL));
	}

	@Test
	@DisplayName("共享 J 归一化虚拟光标钳制在 [0.002, 0.998]，NaN 安全")
	void sharedCursorClamp() {
		assertEquals(0.002, WaylandCraft.clampSharedCursorNormalized(-5.0), 1e-9);
		assertEquals(0.998, WaylandCraft.clampSharedCursorNormalized(5.0), 1e-9);
		assertEquals(0.4, WaylandCraft.clampSharedCursorNormalized(0.4), 1e-9);
		assertEquals(0.5, WaylandCraft.clampSharedCursorNormalized(Double.NaN), 1e-9);
		assertEquals(0.5, WaylandCraft.clampSharedCursorNormalized(Double.POSITIVE_INFINITY), 1e-9);
		assertEquals(0.002, WaylandCraft.clampSharedCursorNormalized(0.0), 1e-9);
		assertEquals(0.998, WaylandCraft.clampSharedCursorNormalized(1.0), 1e-9);
	}

	@Test
	@DisplayName("GLFW 鼠标按钮 → X11 按钮号：左中右与侧键 8/9")
	void glfwButtonToX11Mapping() {
		assertEquals(1, WaylandCraft.glfwButtonToX11(GLFW.GLFW_MOUSE_BUTTON_LEFT));
		assertEquals(2, WaylandCraft.glfwButtonToX11(GLFW.GLFW_MOUSE_BUTTON_MIDDLE));
		assertEquals(3, WaylandCraft.glfwButtonToX11(GLFW.GLFW_MOUSE_BUTTON_RIGHT));
		assertEquals(8, WaylandCraft.glfwButtonToX11(GLFW.GLFW_MOUSE_BUTTON_4));
		assertEquals(9, WaylandCraft.glfwButtonToX11(GLFW.GLFW_MOUSE_BUTTON_5));
		assertEquals(10, WaylandCraft.glfwButtonToX11(GLFW.GLFW_MOUSE_BUTTON_6));
	}

	@Test
	@DisplayName("X11 keysym：AltGr/Print/Pause/ScrollLock/F13+ 有正确映射")
	void extendedKeysyms() {
		assertEquals(0xFE03, WaylandCraft.glfwKeyToKeysym(GLFW.GLFW_KEY_RIGHT_ALT));
		assertEquals(0xFF61, WaylandCraft.glfwKeyToKeysym(GLFW.GLFW_KEY_PRINT_SCREEN));
		assertEquals(0xFF13, WaylandCraft.glfwKeyToKeysym(GLFW.GLFW_KEY_PAUSE));
		assertEquals(0xFF14, WaylandCraft.glfwKeyToKeysym(GLFW.GLFW_KEY_SCROLL_LOCK));
		assertEquals(0xFFBE + (GLFW.GLFW_KEY_F25 - GLFW.GLFW_KEY_F1),
			WaylandCraft.glfwKeyToKeysym(GLFW.GLFW_KEY_F25));
		assertEquals(0xFFAE, WaylandCraft.glfwKeyToKeysym(GLFW.GLFW_KEY_KP_DECIMAL));
	}

	@Test
	@DisplayName("接线护栏：共享 J ESC 单次、owner 绕过 IME/kb_active 与焦点锁")
	void remoteControlWiring() throws Exception {
		String wlc = source("WaylandCraft.java");
		assertTrue(wlc.contains("allowSharedInteraction") || wlc.contains("allowsSharedInteraction"));
		assertFalse(wlc.contains("KeyboardCaptureMode.HARD_CAPTURE && sharedKeyboardCapture == null) {\n\t\t\tdisableKeyboardCapture();"),
			"共享 J 也必须单次 ESC 退出（不再仅限本地共享捕获为空时）");
		assertTrue(wlc.contains("InteractionType.RELATIVE_MOVE"), "共享 J 需附加相对位移供 owner 指针锁应用消费");
		assertTrue(wlc.contains("InteractionType.CONTROL_START") && wlc.contains("InteractionType.CONTROL_END"),
			"共享捕获进入/退出需通知 owner 控制会话边界");

		String handler = source("network/SharedWindowClientHandler.java");
		assertTrue(handler.contains("x11ButtonToEvdev(payload.button())"), "Wayland owner 点击/释放需转 evdev");
		assertTrue(handler.contains("bridge.pressRemoteKey(") && handler.contains("bridge.focusSurfaceTransient("),
			"owner 远程键盘需走 remoteKey 且不污染 Java focusOrder");
		assertTrue(handler.contains("onSharedWindowPermissionChanged") && handler.contains("onSharedWindowRemoved"),
			"共享权限撤销/窗口拆除需退出远端控制并清理");

		String x11 = source("utils/X11Interaction.java");
		assertTrue(x11.contains("injectKeyToWindow("), "X11 远程按键需注入后恢复 owner 原焦点");

		Path seat = Path.of(System.getProperty("user.dir"), "native/src/seat.rs");
		assumeTrue(Files.isRegularFile(seat), "非源码树工作目录跳过");
		String seatSrc = Files.readString(seat);
		assertTrue(seatSrc.contains("pub fn keyboard_remote_key"), "native 需提供绕过 kb_active/IME 的远程按键入口");
		assertTrue(seatSrc.contains("send_modifiers_active"), "远程按键需输出真实 xkb 修饰位");
		Path bridge = Path.of(System.getProperty("user.dir"), "native/src/bridge.rs");
		assumeTrue(Files.isRegularFile(bridge), "非源码树工作目录跳过");
		assertTrue(Files.readString(bridge).contains("keyboard_remote_input"),
			"JNI 绑定需注册 keyboardRemoteInput");
	}

	private static String source(String rel) throws Exception {
		Path src = Path.of(System.getProperty("user.dir"))
			.resolve("src/main/java/dev/evvie/waylandcraft").resolve(rel).normalize();
		assumeTrue(Files.isRegularFile(src), "非源码树工作目录跳过: " + rel);
		return Files.readString(src);
	}
}
