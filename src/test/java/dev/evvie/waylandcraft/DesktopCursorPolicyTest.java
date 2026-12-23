package dev.evvie.waylandcraft;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import dev.evvie.waylandcraft.DesktopCursorPolicy.GlfwCursorMode;
import dev.evvie.waylandcraft.DesktopCursorPolicy.PointerKind;
import dev.evvie.waylandcraft.utils.CursorShape;

class DesktopCursorPolicyTest {

	@Test
	@DisplayName("总览打开时始终使用可见系统光标（优先于绑定/隐藏/相对锁）")
	void overviewAlwaysVisible() {
		assertEquals(GlfwCursorMode.NORMAL, DesktopCursorPolicy.desiredMode(true, true, true, true, false, true));
		assertEquals(GlfwCursorMode.NORMAL, DesktopCursorPolicy.desiredMode(true, false, false, true, true, false));
	}

	@Test
	@DisplayName("绑定窗口：相对锁 DISABLED；普通桌面光标隐藏时 HIDDEN，否则 NORMAL")
	void desktopBoundModes() {
		assertEquals(GlfwCursorMode.DISABLED, DesktopCursorPolicy.desiredMode(false, true, true, false, false, true));
		assertEquals(GlfwCursorMode.HIDDEN, DesktopCursorPolicy.desiredMode(false, true, false, true, false, true));
		assertEquals(GlfwCursorMode.NORMAL, DesktopCursorPolicy.desiredMode(false, true, false, false, false, true));
	}

	@Test
	@DisplayName("打开 MC 界面时让原版接管光标，避免绑定模式强行抢回")
	void screenOpenOwnedByVanilla() {
		assertEquals(GlfwCursorMode.NORMAL, DesktopCursorPolicy.desiredMode(false, true, false, false, true, true));
		assertEquals(GlfwCursorMode.NORMAL, DesktopCursorPolicy.desiredMode(false, false, false, false, true, true));
	}

	@Test
	@DisplayName("未绑定状态恢复游玩：grab=DISABLED，未 grab/菜单=NORMAL")
	void restoresGameplayModes() {
		assertEquals(GlfwCursorMode.DISABLED, DesktopCursorPolicy.desiredMode(false, false, false, false, false, true));
		assertEquals(GlfwCursorMode.NORMAL, DesktopCursorPolicy.desiredMode(false, false, false, false, false, false));
	}

	@Test
	@DisplayName("光标隐藏判定：hideCursor 设置或应用请求 HIDE")
	void hiddenPredicate() {
		assertTrue(DesktopCursorPolicy.cursorHidden(CursorShape.HIDE, false));
		assertTrue(DesktopCursorPolicy.cursorHidden(CursorShape.DEFAULT, true));
		assertFalse(DesktopCursorPolicy.cursorHidden(CursorShape.DEFAULT, false));
		assertFalse(DesktopCursorPolicy.cursorHidden(null, false));
		assertFalse(DesktopCursorPolicy.cursorHidden(CursorShape.TEXT, false));
	}

	@Test
	@DisplayName("Wayland 光标形状映射到系统标准光标")
	void pointerKindMapping() {
		assertEquals(PointerKind.ARROW, DesktopCursorPolicy.pointerKind(null));
		assertEquals(PointerKind.ARROW, DesktopCursorPolicy.pointerKind(CursorShape.DEFAULT));
		assertEquals(PointerKind.ARROW, DesktopCursorPolicy.pointerKind(CursorShape.HIDE));
		assertEquals(PointerKind.IBEAM, DesktopCursorPolicy.pointerKind(CursorShape.TEXT));
		assertEquals(PointerKind.IBEAM, DesktopCursorPolicy.pointerKind(CursorShape.VERTICAL_TEXT));
		assertEquals(PointerKind.HAND, DesktopCursorPolicy.pointerKind(CursorShape.POINTER));
		assertEquals(PointerKind.RESIZE_H, DesktopCursorPolicy.pointerKind(CursorShape.EW_RESIZE));
		assertEquals(PointerKind.RESIZE_V, DesktopCursorPolicy.pointerKind(CursorShape.NS_RESIZE));
		assertEquals(PointerKind.RESIZE_ALL, DesktopCursorPolicy.pointerKind(CursorShape.NWSE_RESIZE));
		assertEquals(PointerKind.RESIZE_ALL, DesktopCursorPolicy.pointerKind(CursorShape.ALL_RESIZE));
	}
}
