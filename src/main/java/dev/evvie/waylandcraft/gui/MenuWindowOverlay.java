package dev.evvie.waylandcraft.gui;

import java.util.ArrayList;
import java.util.List;

import dev.evvie.waylandcraft.WaylandCraft;
import dev.evvie.waylandcraft.WindowDisplay;
import dev.evvie.waylandcraft.bridge.WLCToplevel;
import dev.evvie.waylandcraft.render.RenderUtils;
import dev.evvie.waylandcraft.render.WindowFramebuffer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.Screen;

/**
 * v1.6.12：Minecraft 主界面/多人游戏等无世界界面下保持已创建的 Wayland 窗口。
 *
 * <p>退出世界回主菜单时不再销毁 displays/应用进程；窗口帧缓冲仍由 bridge.update
 * 每帧更新。本类在 Screen 背景之后、原版界面控件之前绘制“窗口保持”面板：右侧
 * 半透明停靠区按网格显示所有存活窗口的实时画面，不遮挡左上/中央的原版菜单按钮。
 * 进入世界后世界渲染自动恢复（原位置/布局完全保留，无需重建应用）。
 */
public final class MenuWindowOverlay {

	private static final int PANEL_BG = 0xB80A1220;
	private static final int PANEL_EDGE = 0x6622D3EE;
	private static final int CARD_BG = 0xD80E1828;
	private static final int CARD_TITLE_BG = 0xE60D1B2E;
	private static final int CARD_EDGE = 0x99334155;
	private static final int CARD_ACCENT = 0xFF22D3EE;
	private static final int TEXT_MAIN = 0xFFE6EEF8;
	private static final int TEXT_DIM = 0xFF8EA2BD;

	private MenuWindowOverlay() {}

	/** 由 ScreenRenderMixin 在 extractBackground 之后（界面控件之前）调用。 */
	public static void extract(GuiGraphicsExtractor ctx) {
		Minecraft mc = Minecraft.getInstance();
		if(mc == null || mc.level != null) return;
		if(mc.screen instanceof WindowManagerScreen) return;
		WaylandCraft w = WaylandCraft.instance;
		if(w == null || w.bridge == null || w.displays.isEmpty()) return;

		List<WindowDisplay> visible = new ArrayList<WindowDisplay>();
		for(WindowDisplay d : w.displays) {
			if(d == null || !(d.window instanceof WLCToplevel)) continue;
			if(!d.window.isAlive() || d.window.framebuffer == null || !d.window.framebuffer.isValid()) continue;
			if(w.localHiddenHandles.contains(d.window.getHandle())) continue;
			visible.add(d);
		}
		if(visible.isEmpty()) return;

		int sw = ctx.guiWidth();
		int sh = ctx.guiHeight();
		if(sw < 180 || sh < 120) return;

		int panelW = Math.min(420, Math.max(210, (int) (sw * 0.40)));
		int x0 = sw - panelW - 10;
		int y0 = 12;
		int y1 = sh - 12;
		int panelH = y1 - y0;
		if(panelH < 84) return;

		Font font = mc.font;
		// 停靠面板背景 + 细边框
		ctx.fill(x0, y0, x0 + panelW, y1, PANEL_BG);
		ctx.fill(x0, y0, x0 + panelW, y0 + 1, PANEL_EDGE);
		ctx.fill(x0, y1 - 1, x0 + panelW, y1, PANEL_EDGE);
		ctx.fill(x0, y0, x0 + 1, y1, PANEL_EDGE);
		ctx.fill(x0 + panelW - 1, y0, x0 + panelW, y1, PANEL_EDGE);

		String header = "WaylandCraft · 窗口保持 " + visible.size();
		ctx.text(font, header, x0 + 8, y0 + 6, CARD_ACCENT, false);
		String hint = "进入世界自动恢复";
		ctx.text(font, hint, x0 + panelW - 8 - font.width(hint), y0 + 6, TEXT_DIM, false);

		int innerX = x0 + 8;
		int innerY = y0 + 22;
		int innerW = panelW - 16;
		int innerH = y1 - innerY - 22;
		if(innerW < 60 || innerH < 36) return;

		int maxCards = Math.min(visible.size(), 12);
		int cols = innerW >= 340 && maxCards > 1 ? 2 : 1;
		int rows = (maxCards + cols - 1) / cols;
		int gap = 6;
		int titleH = 13;
		int cellW = (innerW - gap * (cols - 1)) / cols;
		// 目标卡片高按 16:10 比例，再按可用高度收缩（保持可读的窗口画面）
		int cellH = Math.max(48, Math.min((int) (cellW * 0.64) + titleH, (innerH - gap * (rows - 1)) / Math.max(1, rows)));
		// 若行放不下则减少显示数量
		int fitRows = Math.max(1, (innerH + gap) / (cellH + gap));
		int fitCards = Math.min(maxCards, fitRows * cols);
		int shown = Math.min(maxCards, fitCards);
		if(shown < 1) return;

		for(int idx = 0; idx < shown; idx++) {
			WindowDisplay d = visible.get(idx);
			int col = idx % cols;
			int row = idx / cols;
			int cx = innerX + col * (cellW + gap);
			int cy = innerY + row * (cellH + gap);
			drawCard(ctx, font, d, cx, cy, cellW, cellH, titleH);
		}

		String foot = visible.size() > shown
				? "另有 " + (visible.size() - shown) + " 个窗口 · 进入世界后全部恢复"
				: "窗口与应用进程在退出世界后保持运行";
		ctx.text(font, foot, x0 + 8, y1 - 14, TEXT_DIM, false);
	}

	private static void drawCard(GuiGraphicsExtractor ctx, Font font, WindowDisplay d,
			int x, int y, int w, int h, int titleH) {
		WindowFramebuffer fb = d.window.framebuffer;
		// title bar
		ctx.fill(x, y, x + w, y + titleH, CARD_TITLE_BG);
		ctx.fill(x, y, x + 2, y + titleH, CARD_ACCENT);
		String name = d.window instanceof WLCToplevel t ? WaylandCraft.getWindowName(t) : "Window";
		int maxW = w - 10;
		if(font.width(name) > maxW && maxW > 0) {
			name = font.plainSubstrByWidth(name, maxW);
		}
		ctx.text(font, name, x + 6, y + 2, TEXT_MAIN, false);
		int cx = x + 1;
		int cy = y + titleH;
		int cw = w - 2;
		int ch = h - titleH - 1;
		ctx.fill(cx, cy, cx + cw, cy + ch, CARD_BG);
		if(fb != null && fb.isValid() && cw > 4 && ch > 4) {
			float[] crop = d.cropUvFor2D();
			if(crop != null) {
				RenderUtils.renderFramebuffer2D(ctx, fb, cx, cy, cw, ch,
						crop[0], crop[1], crop[2], crop[3]);
			} else {
				RenderUtils.renderFramebuffer2D(ctx, fb, cx, cy, cw, ch);
			}
		}
		// 细边框
		ctx.fill(x, y, x + w, y + 1, CARD_EDGE);
		ctx.fill(x, y + h - 1, x + w, y + h, CARD_EDGE);
		ctx.fill(x, y, x + 1, y + h, CARD_EDGE);
		ctx.fill(x + w - 1, y, x + w, y + h, CARD_EDGE);
	}
}
