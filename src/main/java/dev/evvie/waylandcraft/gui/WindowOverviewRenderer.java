package dev.evvie.waylandcraft.gui;

import java.util.List;

import dev.evvie.waylandcraft.WaylandCraft;
import dev.evvie.waylandcraft.WindowDisplay;
import dev.evvie.waylandcraft.gui.WindowOverviewLayout.Rect;
import dev.evvie.waylandcraft.gui.theme.WcColors;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;

/**
 * GNOME 风格窗口总览（Super/Win + 滚轮）：暗色背景 + 选中窗口大卡片实时画面 +
 * 底部水平缩略条（全部实时 framebuffer，裁掉 CSD 阴影）。相机在 WaylandCraft
 * 侧被冻结；布局/点击几何全部来自 {@link WindowOverviewLayout}。
 */
public final class WindowOverviewRenderer {

	private WindowOverviewRenderer() {}

	private static final int BACKDROP_TOP = WcColors.argb(0xF2, 6, 9, 16);
	private static final int BACKDROP_BOTTOM = WcColors.argb(0xF7, 3, 5, 10);
	private static final int HEADER_BG = WcColors.argb(0xE6, 8, 12, 22);
	private static final int STRIP_BG = WcColors.argb(0xD8, 7, 10, 18);

	public static void render(WaylandCraft w, GuiGraphicsExtractor context) {
		if(w == null || context == null) return;
		List<WindowDisplay> items = w.overviewDisplays();
		if(items.isEmpty()) return;

		int guiW = context.guiWidth();
		int guiH = context.guiHeight();
		int index = w.overviewSelectedIndex(items);
		WindowDisplay selected = items.get(index);
		Font font = Minecraft.getInstance().font;

		context.fillGradient(0, 0, guiW, guiH, BACKDROP_TOP, BACKDROP_BOTTOM);

		// 页眉：标题 / 计数 / 操作提示
		int headerH = WindowOverviewLayout.headerHeight(guiH);
		context.fill(0, 0, guiW, headerH, HEADER_BG);
		context.fill(0, headerH - 1, guiW, 1, WcColors.BORDER);
		context.text(font, "窗口总览", WindowOverviewLayout.MARGIN_X, 5, WcColors.CYAN, true);
		String count = (index + 1) + " / " + items.size();
		context.text(font, count, guiW - WindowOverviewLayout.MARGIN_X - font.width(count), 5, WcColors.TEXT_DIM, true);
		String hint = "滚轮 / ← → 切换    Enter 或点击打开    Esc 关闭";
		int hintX = Math.max(4, (guiW - font.width(hint)) / 2);
		context.text(font, hint, hintX, 17, WcColors.TEXT_DIM, true);

		// 选中窗口：大预览卡片
		Rect card = WindowOverviewLayout.mainCardRect(guiW, guiH, selected.overviewAspect());
		context.fill(card.x() + 5, card.y() + 5, card.w(), card.h(), WcColors.DIM_MASK);
		context.fill(card.x() - 4, card.y() - 4, card.w() + 8, card.h() + 8, WcColors.WIN_GLOW);
		context.fill(card.x() - 2, card.y() - 2, card.w() + 4, card.h() + 4, WcColors.BORDER_FOCUS);
		context.fill(card.x(), card.y(), card.w(), card.h(), WcColors.WIN_PLACEHOLDER);
		selected.renderOverview2D(context, card.x(), card.y(), card.w(), card.h());

		String title = fitText(font, displayTitle(selected), Math.min(guiW - 2 * WindowOverviewLayout.MARGIN_X, Math.max(card.w(), 160)));
		int titleY = Math.min(card.bottom() + 4, guiH - 12);
		context.text(font, title, (guiW - font.width(title)) / 2, titleY, WcColors.TEXT, true);

		// 底部缩略条：选中项居中，左右相邻窗口水平排开
		Rect strip = WindowOverviewLayout.stripRect(guiW, guiH);
		context.fill(strip.x(), strip.y(), strip.w(), strip.h(), STRIP_BG);
		context.fill(strip.x(), strip.y(), strip.w(), 1, WcColors.BORDER);
		context.enableScissor(0, strip.y(), guiW, guiH);
		int stride = WindowOverviewLayout.thumbStride(guiH);
		int halfVisible = Math.max(1, (guiW / 2) / Math.max(1, stride) + 2);
		int from = Math.max(0, index - halfVisible);
		int to = Math.min(items.size() - 1, index + halfVisible);
		for(int i = from; i <= to; i++) {
			WindowDisplay item = items.get(i);
			Rect slot = WindowOverviewLayout.thumbnailSlot(guiW, guiH, i, index);
			if(i == index) {
				context.fill(slot.x() - 3, slot.y() - 3, slot.w() + 6, slot.h() + 6, WcColors.CYAN_GLOW);
				context.fill(slot.x() - 1, slot.y() - 1, slot.w() + 2, slot.h() + 2, WcColors.BORDER_FOCUS);
			} else {
				context.fill(slot.x() - 1, slot.y() - 1, slot.w() + 2, slot.h() + 2, WcColors.WIN_BORDER);
			}
			context.fill(slot.x(), slot.y(), slot.w(), slot.h(), WcColors.WIN_PLACEHOLDER);
			Rect image = WindowOverviewLayout.thumbImageRect(slot, item.overviewAspect());
			item.renderOverview2D(context, image.x(), image.y(), image.w(), image.h());
		}
		context.disableScissor();
	}

	private static String displayTitle(WindowDisplay display) {
		String title = null;
		if(display != null && display.window instanceof dev.evvie.waylandcraft.bridge.WLCToplevel toplevel) {
			title = WaylandCraft.getWindowName(toplevel);
		}
		if(title == null || title.isBlank()) title = "Window";
		return title;
	}

	private static String fitText(Font font, String text, int maxWidth) {
		if(text == null || font.width(text) <= maxWidth) return text;
		String ellipsis = "…";
		int ellW = font.width(ellipsis);
		if(maxWidth <= ellW) return ellipsis;
		int lo = 0, hi = text.length();
		while(lo < hi) {
			int mid = (lo + hi + 1) >>> 1;
			if(font.width(text.substring(0, mid)) + ellW <= maxWidth) lo = mid;
			else hi = mid - 1;
		}
		return text.substring(0, Math.max(0, lo)) + ellipsis;
	}
}
