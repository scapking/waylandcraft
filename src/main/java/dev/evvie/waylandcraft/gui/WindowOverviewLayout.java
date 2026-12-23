package dev.evvie.waylandcraft.gui;

/**
 * GNOME 风格窗口总览的纯布局/交互数学（HUD 渲染与鼠标命中共用同一套矩形，
 * 保证"画在哪就点在哪"）。全部使用 GUI 逻辑坐标（GuiGraphicsExtractor.guiWidth/Height）。
 */
public final class WindowOverviewLayout {

	private WindowOverviewLayout() {}

	public record Rect(int x, int y, int w, int h) {
		public boolean contains(double px, double py) {
			return px >= x && px < x + (double) w && py >= y && py < y + (double) h;
		}

		public int right() { return x + w; }
		public int bottom() { return y + h; }
	}

	public static final int MARGIN_X = 12;
	public static final int TITLE_GAP = 13;
	public static final int THUMB_GAP = 8;

	public static int headerHeight(int guiH) {
		return clamp(guiH / 8, 28, 36);
	}

	public static int stripHeight(int guiH) {
		return clamp(guiH / 5, 40, 76);
	}

	private static int clamp(int value, int lo, int hi) {
		return Math.max(lo, Math.min(hi, value));
	}

	/** 主预览区域（已扣除页眉、缩略条和标题行）。 */
	public static Rect mainArea(int guiW, int guiH) {
		int top = headerHeight(guiH) + 2;
		int bottom = guiH - stripHeight(guiH) - 4;
		int h = Math.max(0, bottom - top - TITLE_GAP);
		return new Rect(MARGIN_X, top, Math.max(0, guiW - MARGIN_X * 2), h);
	}

	/** 按窗口宽高比在 box 内等比居中适配。 */
	public static Rect fit(Rect box, double aspect) {
		if(box.w() <= 0 || box.h() <= 0) return new Rect(box.x(), box.y(), Math.max(0, box.w()), Math.max(0, box.h()));
		double a = aspect > 0 && Double.isFinite(aspect) ? aspect : 16.0 / 9.0;
		double boxAspect = box.w() / (double) box.h();
		int w;
		int h;
		if(boxAspect > a) {
			h = box.h();
			w = (int) Math.round(h * a);
		} else {
			w = box.w();
			h = (int) Math.round(w / a);
		}
		w = Math.max(1, Math.min(box.w(), w));
		h = Math.max(1, Math.min(box.h(), h));
		int x = box.x() + (box.w() - w) / 2;
		int y = box.y() + (box.h() - h) / 2;
		return new Rect(x, y, w, h);
	}

	/** 选中窗口的大预览卡片矩形。 */
	public static Rect mainCardRect(int guiW, int guiH, double aspect) {
		Rect area = mainArea(guiW, guiH);
		Rect inner = new Rect(area.x() + 4, area.y() + 2, Math.max(0, area.w() - 8), Math.max(0, area.h() - 2));
		return fit(inner, aspect);
	}

	/** 底部缩略图横条区域。 */
	public static Rect stripRect(int guiW, int guiH) {
		int sh = stripHeight(guiH);
		return new Rect(0, guiH - sh, guiW, sh);
	}

	public static int thumbSlotHeight(int guiH) {
		return clamp(stripHeight(guiH) - 22, 24, 58);
	}

	public static int thumbSlotWidth(int guiH) {
		int sh = thumbSlotHeight(guiH);
		return Math.max(36, (int) Math.round(sh * 16.0 / 9.0));
	}

	public static int thumbStride(int guiH) {
		return thumbSlotWidth(guiH) + THUMB_GAP;
	}

	/**
	 * 第 index 个缩略图槽位（选中项居中，其余按 index-selected 水平排开；
	 * 可位于屏幕外，绘制端用 scissor 裁掉）。
	 */
	public static Rect thumbnailSlot(int guiW, int guiH, int index, int selected) {
		int sh = thumbSlotHeight(guiH);
		int sw = thumbSlotWidth(guiH);
		int stride = sw + THUMB_GAP;
		int x = guiW / 2 - sw / 2 + (index - selected) * stride;
		int y = stripRect(guiW, guiH).y() + (stripHeight(guiH) - sh) / 2;
		return new Rect(x, y, sw, sh);
	}

	/** 缩略图槽位内实际窗口画面的适配矩形（2px 内边距）。 */
	public static Rect thumbImageRect(Rect slot, double aspect) {
		return fit(new Rect(slot.x() + 2, slot.y() + 2, Math.max(0, slot.w() - 4), Math.max(0, slot.h() - 4)), aspect);
	}

	/** 鼠标命中的缩略图索引；无命中返回 -1。 */
	public static int hitThumbnail(int guiW, int guiH, double mouseX, double mouseY, int selected, int count) {
		if(count <= 0) return -1;
		int sel = Math.max(0, Math.min(count - 1, selected));
		int stride = thumbStride(guiH);
		int halfVisible = Math.max(1, (guiW / 2) / Math.max(1, stride) + 2);
		int from = Math.max(0, sel - halfVisible);
		int to = Math.min(count - 1, sel + halfVisible);
		for(int i = from; i <= to; i++) {
			if(thumbnailSlot(guiW, guiH, i, sel).contains(mouseX, mouseY)) return i;
		}
		return -1;
	}

	/** 滚轮方向 → 选择步进：滚轮下滑（scrollY<0）向右下一个，上滑向左上一个。 */
	public static int stepForScroll(double scrollX, double scrollY) {
		if(scrollY < -1e-6) return 1;
		if(scrollY > 1e-6) return -1;
		if(scrollX > 1e-6) return 1;
		if(scrollX < -1e-6) return -1;
		return 0;
	}

	/** 循环步进（左右环绕）。 */
	public static int wrapIndex(int index, int count, int step) {
		if(count <= 0) return 0;
		return Math.floorMod(index + step, count);
	}
}
