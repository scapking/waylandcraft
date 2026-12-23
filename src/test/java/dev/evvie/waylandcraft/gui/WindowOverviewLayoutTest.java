package dev.evvie.waylandcraft.gui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import dev.evvie.waylandcraft.gui.WindowOverviewLayout.Rect;

class WindowOverviewLayoutTest {

	@Test
	@DisplayName("循环步进 +1 向右")
	void wrap() {
		assertEquals(1, WindowOverviewLayout.wrapIndex(0, 4, 1));
		assertEquals(3, WindowOverviewLayout.wrapIndex(2, 4, 1));
	}

	@Test
	@DisplayName("超出边界循环到另一端")
	void wrapEdges() {
		assertEquals(3, WindowOverviewLayout.wrapIndex(0, 4, -1));
		assertEquals(0, WindowOverviewLayout.wrapIndex(3, 4, 1));
		assertEquals(2, WindowOverviewLayout.wrapIndex(0, 5, 12));
		assertEquals(0, WindowOverviewLayout.wrapIndex(2, 0, 3));
	}

	@Test
	@DisplayName("滚轮方向：下滑向后（+1），上滑向前（-1），横向同理")
	void scrollStep() {
		assertEquals(1, WindowOverviewLayout.stepForScroll(0, -1));
		assertEquals(-1, WindowOverviewLayout.stepForScroll(0, 1));
		assertEquals(1, WindowOverviewLayout.stepForScroll(1, 0));
		assertEquals(-1, WindowOverviewLayout.stepForScroll(-1, 0));
		assertEquals(0, WindowOverviewLayout.stepForScroll(0, 0));
	}

	@Test
	@DisplayName("等比适配矩形居中且保持比例/不越界")
	void fitRect() {
		Rect box = new Rect(10, 20, 100, 100);
		Rect fit = WindowOverviewLayout.fit(box, 16.0 / 9.0);
		assertEquals(100, fit.w());
		assertEquals(56, fit.h());
		assertEquals(10, fit.x());
		assertEquals(42, fit.y());
		assertTrue(fit.x() >= box.x() && fit.y() >= box.y());
		assertTrue(fit.right() <= box.right() && fit.bottom() <= box.bottom());
		assertEquals(16.0 / 9.0, fit.w() / (double) fit.h(), 0.04);
		Rect tall = WindowOverviewLayout.fit(box, 0.5);
		assertTrue(tall.h() == 100);
		assertEquals(50, tall.w());
		Rect invalid = WindowOverviewLayout.fit(new Rect(0, 0, 0, 0), 16.0 / 9.0);
		assertNotNull(invalid);
		assertEquals(0, invalid.w());
	}

	@Test
	@DisplayName("主卡片在内容区内并保持窗口宽高比")
	void mainCardInsideArea() {
		for(int[] size : new int[][] { {480, 270}, {960, 540}, {320, 240}, {640, 360}, {400, 200} }) {
			int guiW = size[0], guiH = size[1];
			Rect area = WindowOverviewLayout.mainArea(guiW, guiH);
			Rect card = WindowOverviewLayout.mainCardRect(guiW, guiH, 16.0 / 9.0);
			assertTrue(area.w() > 0 && area.h() > 0, "主内容区应可见: " + guiW + "x" + guiH);
			assertTrue(card.w() > 0 && card.h() > 0, "主卡片应可见: " + guiW + "x" + guiH);
			assertTrue(card.x() >= area.x() && card.y() >= area.y(), "卡片左上应在区域内");
			assertTrue(card.right() <= area.right() && card.bottom() <= area.bottom(), "卡片右下应在区域内");
			assertEquals(16.0 / 9.0, card.w() / (double) card.h(), 0.08);
			Rect strip = WindowOverviewLayout.stripRect(guiW, guiH);
			assertTrue(strip.y() >= card.bottom(), "底部缩略条不得盖住主卡片");
		}
	}

	@Test
	@DisplayName("缩略条：选中项居中，相邻项左右排开且可点击命中")
	void thumbnailCarouselAndHit() {
		int guiW = 480, guiH = 270;
		int selected = 1;
		Rect sel = WindowOverviewLayout.thumbnailSlot(guiW, guiH, selected, selected);
		assertEquals(guiW / 2.0, sel.x() + sel.w() / 2.0, 1.0);
		Rect next = WindowOverviewLayout.thumbnailSlot(guiW, guiH, selected + 1, selected);
		Rect prev = WindowOverviewLayout.thumbnailSlot(guiW, guiH, selected - 1, selected);
		int stride = WindowOverviewLayout.thumbStride(guiH);
		assertEquals(sel.x() + stride, next.x());
		assertEquals(sel.x() - stride, prev.x());
		assertTrue(sel.y() >= WindowOverviewLayout.stripRect(guiW, guiH).y());

		double cx = sel.x() + sel.w() / 2.0;
		double cy = sel.y() + sel.h() / 2.0;
		assertEquals(1, WindowOverviewLayout.hitThumbnail(guiW, guiH, cx, cy, selected, 5));
		double nx = next.x() + next.w() / 2.0;
		assertEquals(2, WindowOverviewLayout.hitThumbnail(guiW, guiH, nx, cy, selected, 5));
		assertEquals(0, WindowOverviewLayout.hitThumbnail(guiW, guiH, prev.x() + 2, cy, selected, 5));
		assertEquals(-1, WindowOverviewLayout.hitThumbnail(guiW, guiH, cx, 2, selected, 5));
	}

	@Test
	@DisplayName("缩略图画面内边距适配")
	void thumbImageRect() {
		Rect slot = new Rect(100, 200, 60, 34);
		Rect img = WindowOverviewLayout.thumbImageRect(slot, 16.0 / 9.0);
		assertTrue(img.x() >= slot.x() + 2);
		assertTrue(img.right() <= slot.right() - 2);
		assertTrue(img.w() > 0 && img.h() > 0);
		assertTrue(slot.contains(img.x(), img.y()), "缩略图画面应位于槽位内");
	}
}
