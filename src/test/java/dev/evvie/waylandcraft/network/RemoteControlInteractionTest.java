package dev.evvie.waylandcraft.network;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import dev.evvie.waylandcraft.network.SharedWindowInteractionPayload.InteractionType;

class RemoteControlInteractionTest {

	@Test
	@DisplayName("wire X11 按钮→evdev：左/中/右/侧键/前进，非法返回 -1")
	void x11ButtonToEvdev() {
		assertEquals(0x110, SharedWindowClientHandler.x11ButtonToEvdev(1));
		assertEquals(0x112, SharedWindowClientHandler.x11ButtonToEvdev(2));
		assertEquals(0x111, SharedWindowClientHandler.x11ButtonToEvdev(3));
		assertEquals(0x113, SharedWindowClientHandler.x11ButtonToEvdev(8));
		assertEquals(0x114, SharedWindowClientHandler.x11ButtonToEvdev(9));
		assertEquals(-1, SharedWindowClientHandler.x11ButtonToEvdev(0));
		assertEquals(-1, SharedWindowClientHandler.x11ButtonToEvdev(4));
		assertEquals(-1, SharedWindowClientHandler.x11ButtonToEvdev(-5));
	}

	@Test
	@DisplayName("X11 按钮号合法性 1..31")
	void x11ButtonValidity() {
		assertFalse(SharedWindowClientHandler.isValidX11Button(0));
		assertTrue(SharedWindowClientHandler.isValidX11Button(1));
		assertTrue(SharedWindowClientHandler.isValidX11Button(31));
		assertFalse(SharedWindowClientHandler.isValidX11Button(32));
	}

	@Test
	@DisplayName("相对位移钳制：NaN/Inf→0，超大截断 ±10000")
	void relativeDeltaClamp() {
		assertEquals(0.0, SharedWindowClientHandler.clampRelativeDelta(Double.NaN));
		assertEquals(0.0, SharedWindowClientHandler.clampRelativeDelta(Double.POSITIVE_INFINITY));
		assertEquals(10000.0, SharedWindowClientHandler.clampRelativeDelta(1e9));
		assertEquals(-10000.0, SharedWindowClientHandler.clampRelativeDelta(-1e9));
		assertEquals(-3.25, SharedWindowClientHandler.clampRelativeDelta(-3.25), 1e-9);
	}

	@Test
	@DisplayName("权限撤销/断线后只放行 release/control-end 清理包，严格拒绝新操作")
	void releaseCleanupTypesOnly() {
		assertTrue(InteractionForwarder.isReleaseCleanupType(InteractionType.MOUSE_RELEASE));
		assertTrue(InteractionForwarder.isReleaseCleanupType(InteractionType.KEY_RELEASE));
		assertTrue(InteractionForwarder.isReleaseCleanupType(InteractionType.CONTROL_END));
		assertFalse(InteractionForwarder.isReleaseCleanupType(null));
		assertFalse(InteractionForwarder.isReleaseCleanupType(InteractionType.MOUSE_MOVE));
		assertFalse(InteractionForwarder.isReleaseCleanupType(InteractionType.MOUSE_CLICK));
		assertFalse(InteractionForwarder.isReleaseCleanupType(InteractionType.KEY_PRESS));
		assertFalse(InteractionForwarder.isReleaseCleanupType(InteractionType.KEY_REPEAT));
		assertFalse(InteractionForwarder.isReleaseCleanupType(InteractionType.SCROLL));
		assertFalse(InteractionForwarder.isReleaseCleanupType(InteractionType.CONTROL_START));
		assertFalse(InteractionForwarder.isReleaseCleanupType(InteractionType.RELATIVE_MOVE));
	}

	@Test
	@DisplayName("新远程控制交互类型 id 7/8/9 可解析且不影响旧 id/未知兜底")
	void interactionTypeIds() {
		assertEquals(InteractionType.CONTROL_START, InteractionType.fromId(7));
		assertEquals(InteractionType.CONTROL_END, InteractionType.fromId(8));
		assertEquals(InteractionType.RELATIVE_MOVE, InteractionType.fromId(9));
		assertEquals(InteractionType.KEY_REPEAT, InteractionType.fromId(6));
		assertEquals(InteractionType.MOUSE_MOVE, InteractionType.fromId(99));
	}
}
