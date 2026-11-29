package dev.evvie.waylandcraft.gui;

import org.joml.Matrix3x2fStack;

import dev.evvie.waylandcraft.WaylandCraft;
import dev.evvie.waylandcraft.WaylandCraft.KeyboardCaptureMode;
import dev.evvie.waylandcraft.WaylandCraftCommon;
import dev.evvie.waylandcraft.bridge.IconSurface;
import dev.evvie.waylandcraft.gui.theme.WcColors;
import dev.evvie.waylandcraft.render.RenderUtils;
import dev.evvie.waylandcraft.render.WindowFramebuffer;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.fabric.api.client.rendering.v1.hud.VanillaHudElements;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;

/**
 * 极简 HUD：纯命令行模式下只保留必要信息——
 * 1. 键盘捕获状态警告（否则玩家不知道键盘已被窗口接管）
 * 2. 拖放图标（drag & drop 的必要反馈）
 * 3. B3（v1.5.3）：绑定会话下的自绘小准星（原版大准星已被 GuiMixin 取消）
 */
public class WaylandHudRenderer {

	private WaylandCraft wlc;
	private static final Identifier APP_LIST = Identifier.fromNamespaceAndPath(WaylandCraftCommon.MOD_ID, "app-list");
	private static final Identifier DND_ICON = Identifier.fromNamespaceAndPath(WaylandCraftCommon.MOD_ID, "dnd-icon");

	public WaylandHudRenderer(WaylandCraft wlc) {
		this.wlc = wlc;
	}

	private static final Identifier IME_BUILTIN = Identifier.fromNamespaceAndPath(WaylandCraftCommon.MOD_ID, "ime-builtin-panel");
	private static final Identifier SMALL_CROSSHAIR = Identifier.fromNamespaceAndPath(WaylandCraftCommon.MOD_ID, "small-crosshair");

	public void register() {
		HudElementRegistry.attachElementAfter(VanillaHudElements.BOSS_BAR, APP_LIST, this::extractAppListRenderState);
		HudElementRegistry.attachElementAfter(VanillaHudElements.BOSS_BAR, DND_ICON, this::extractDNDIconRenderState);
		// 内置候选面板 HUD 形态：键盘捕获（screen==null）往应用窗口打字时，
		// 原版字体文本面板显示在屏幕底部中央（ImeBuiltinPanel 内部再判形态）。
		HudElementRegistry.attachElementAfter(VanillaHudElements.BOSS_BAR, IME_BUILTIN,
				(ctx, tracker) -> dev.evvie.waylandcraft.ime.ImeBuiltinPanel.extractHud(ctx));
		// B3：小准星挂在原版 CROSSHAIR 元素之后——GuiMixin 已取消原版绘制，这里补画。
		HudElementRegistry.attachElementAfter(VanillaHudElements.CROSSHAIR, SMALL_CROSSHAIR,
				this::extractSmallCrosshair);
	}

	private void extractAppListRenderState(GuiGraphicsExtractor context, DeltaTracker deltaTracker) {
		Font font = Minecraft.getInstance().font;

		// ⑨ v1.4.9：捕获提示移到左下角、常规小字号（用户裁定：不要超大横条，能看清即可）
		// B2（v1.5.3, issue7）：用户仍嫌大——整条（底色+文字）再缩到 ~62%，文本精简。
		if(WaylandCraft.instance.keyboardCaptureMode == KeyboardCaptureMode.CAPTURE) {
			drawWarningTag(context, font, "[键鼠捕获] ESC");
		}
		else if(WaylandCraft.instance.keyboardCaptureMode == KeyboardCaptureMode.HARD_CAPTURE) {
			drawWarningTag(context, font, "[键鼠捕获] ALT+Q");
		}
	}

	/**
	 * B2（issue7）：整条提示缩放到 WARNING_TAG_SCALE（默认字号仍嫌大）。
	 * 走 pose().pushMatrix + translate + scale——与 extractDNDIconRenderState 的
	 * pose 缩放先例同款。fill/text 都在缩小坐标系里画：font.width/lineHeight 仍是
	 * 未缩放单位，锚点取**屏幕像素**的左下角内缩 margin，缩放只发生在这之后，
	 * 所以贴边距不随字号漂移（缩放不会把边距一起缩掉）。
	 */
	private void drawWarningTag(GuiGraphicsExtractor context, Font font, String text) {
		int textW = font.width(text);
		int lineH = font.lineHeight;
		int[] geom = warningTagGeom(context.guiHeight(), textW, lineH, WARNING_TAG_SCALE, WARNING_TAG_MARGIN);
		// geom = { anchorX(屏幕px), anchorYBottom(屏幕px), localW, localH, padX, padY }
		Matrix3x2fStack pose = context.pose();
		pose.pushMatrix();
		pose.translate(geom[0], geom[1]);
		pose.scale(WARNING_TAG_SCALE, WARNING_TAG_SCALE);
		// 局部坐标系：原点=提示条底边（不含 pad），框向右上展开
		context.fill(0, -(geom[3]), geom[2], 0, WcColors.DANGER_DIM);
		context.text(font, text, geom[4], -(geom[3] - geom[5]), WcColors.DANGER, true);
		pose.popMatrix();
	}

	/** B2 缩放比例（0.62 ≈ 用户目测的"再小一点"，比 v1.4.9 常规字号缩近四成） */
	private static final float WARNING_TAG_SCALE = 0.62f;
	/** B2 屏幕像素边距（缩放后仍生效，不贴边） */
	private static final int WARNING_TAG_MARGIN = 4;

	/**
	 * B2 纯函数（可单测）：计算提示条绘制几何。返回
	 * { anchorX, anchorYBottom, localW, localH, padX, padY }——
	 * anchorX/anchorYBottom 为屏幕像素锚点（局部原点），localW/localH 为未缩放
	 * 单位下的框尺寸，缩放由调用方经 pose.scale 应用。
	 * anchorYBottom 钳制：缩后整条不超出屏幕顶（极端小 GUI 高度时贴顶而非被裁）。
	 */
	static int[] warningTagGeom(int guiHeight, int textW, int lineH, float scale, int margin) {
		int padX = 4;
		int padY = 2;
		int localW = textW + 2 * padX;
		int localH = lineH + 2 * padY;
		int scaledH = Math.round(localH * scale);
		int anchorY = Math.max(margin + scaledH, guiHeight - margin);
		return new int[] { margin, anchorY, localW, localH, padX, padY };
	}

	// ===== B3（v1.5.3, issue6）：绑定会话自绘小准星 =====

	/** 原版准星 9×9（中心点 sprite 绘制）；这里两条 1px×8px 线，约 45% 视觉占比 */
	private static final int SMALL_CROSSHAIR_ARM = 4;
	private static final int SMALL_CROSSHAIR_COLOR = 0xB0FFFFFF;

	private void extractSmallCrosshair(GuiGraphicsExtractor context, DeltaTracker tracker) {
		WaylandCraft w = WaylandCraft.instance;
		if(w == null) return;
		if(!WaylandCraft.useSmallCrosshair(w.keyboardCaptureMode, w.cursorShape)) return;
		int[] rect = smallCrosshairRects(context.guiWidth(), context.guiHeight(), SMALL_CROSSHAIR_ARM);
		context.fill(rect[0], rect[1], rect[2], rect[3], SMALL_CROSSHAIR_COLOR);
		context.fill(rect[4], rect[5], rect[6], rect[7], SMALL_CROSSHAIR_COLOR);
	}

	/**
	 * B3 纯函数（可单测）：小准星两条 1px 臂的矩形（屏幕 GUI 逻辑坐标）。
	 * 返回 {hx0, hy0, hx1, hy1, vx0, vy0, vx1, vy1}（水平臂、垂直臂），中心对齐
	 * (guiWidth/2, guiHeight/2)——与原版 blitSprite 的准星中心同一锚点。
	 */
	static int[] smallCrosshairRects(int guiWidth, int guiHeight, int arm) {
		int cx = guiWidth / 2;
		int cy = guiHeight / 2;
		return new int[] { cx - arm, cy, cx + arm, cy + 1, cx, cy - arm, cx + 1, cy + arm };
	}
	
	private void extractDNDIconRenderState(GuiGraphicsExtractor context, DeltaTracker tracker) {
		if(wlc == null || wlc.bridge == null) return; // native disabled: no DND icon
		int guiScale = (int) Minecraft.getInstance().getWindow().getGuiScale();
		
		IconSurface dndIcon = wlc.bridge.dndIcon;
		if(dndIcon != null && dndIcon.framebuffer != null) {
			WindowFramebuffer buf = dndIcon.framebuffer;
			
			int x = -buf.getXOff();
			int y = -buf.getYOff();
			int w = buf.getWidth();
			int h = buf.getHeight();
			
			Matrix3x2fStack stack = context.pose();
			stack.pushMatrix();
			stack.translate(context.guiWidth() / 2, context.guiHeight() / 2);
			stack.scale(1.0f / guiScale, 1.0f / guiScale);
			RenderUtils.renderFramebuffer2D(context, buf, x, y, w, h);
			stack.popMatrix();
		}
	}
	
}
