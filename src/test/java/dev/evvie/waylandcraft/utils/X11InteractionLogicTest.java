package dev.evvie.waylandcraft.utils;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class X11InteractionLogicTest {

	@Test
	@DisplayName("X11 滚轮格数：非零至少 1 格（一格=1 事件，不再 *2 放大）且单包最多 20")
	void scrollTicks() {
		assertEquals(0, X11Interaction.scrollTicks(0.0));
		assertEquals(0, X11Interaction.scrollTicks(Double.NaN));
		assertEquals(1, X11Interaction.scrollTicks(0.1));
		assertEquals(1, X11Interaction.scrollTicks(-1.0));
		assertEquals(2, X11Interaction.scrollTicks(1.6));
		assertEquals(20, X11Interaction.scrollTicks(100.0));
	}
}
