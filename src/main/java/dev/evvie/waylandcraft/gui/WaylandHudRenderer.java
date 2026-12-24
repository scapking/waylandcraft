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
import net.minecraft.client.gui.components.debug.DebugScreenEntries;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.world.MenuProvider;
import net.minecraft.world.level.GameType;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.HitResult;

/**
 * 极简 HUD：纯命令行模式下只保留必要信息——
 * 1. 键盘捕获状态警告（否则玩家不知道键盘已被窗口接管）
 * 2. 拖放图标（drag & drop 的必要反馈）
 * 3. B3（v1.5.3，B3v2 起全程）：自绘 1px 小准星（原版大准星已被 GuiMixin 取消；
 *    用户裁定 2026-11-30：任何时候都是那个最小固定准星，不再随绑定状态大小切换）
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
	private static final Identifier WINDOW_OVERVIEW = Identifier.fromNamespaceAndPath(WaylandCraftCommon.MOD_ID, "window-overview");

	public void register() {
		HudElementRegistry.attachElementAfter(VanillaHudElements.BOSS_BAR, APP_LIST, this::extractAppListRenderState);
		HudElementRegistry.attachElementAfter(VanillaHudElements.BOSS_BAR, DND_ICON, this::extractDNDIconRenderState);
		// 内置候选面板 HUD 形态：键盘捕获（screen==null）往应用窗口打字时，
		// 原版字体文本面板显示在屏幕底部中央（ImeBuiltinPanel 内部再判形态）。
		HudElementRegistry.attachElementAfter(VanillaHudElements.BOSS_BAR, IME_BUILTIN,
				(ctx, tracker) -> dev.evvie.waylandcraft.ime.ImeBuiltinPanel.extractHud(ctx));
		// B3：小准星挂在原版 CROSSHAIR 元素之后——GuiMixin 已取消原版绘制，这里补画。
		// 挂在同层意味着继承原版的调用门（F1 隐藏 HUD / 加载屏下整个层不会被调起）。
		HudElementRegistry.attachElementAfter(VanillaHudElements.CROSSHAIR, SMALL_CROSSHAIR,
				this::extractSmallCrosshair);
		// v1.6.15：GNOME 风格窗口总览（Super/Win+滚轮）——追加到最后，盖住全部 HUD
		HudElementRegistry.addLast(WINDOW_OVERVIEW, this::extractWindowOverview);
	}

	private void extractAppListRenderState(GuiGraphicsExtractor context, DeltaTracker deltaTracker) {
		Font font = Minecraft.getInstance().font;

		// ⑨ v1.4.9：捕获提示移到左下角、常规小字号（用户裁定：不要超大横条，能看清即可）
		// B2（v1.5.3, issue7）：用户仍嫌大——整条（底色+文字）再缩到 ~62%，文本精简。
		// v1.6.4 任务1 / v1.6.5：ESC 连续退出计数进行中（1..N-1）显示 [键鼠捕获] ESC n/N；
		// N 取当前 EscExitSequence 的 requiredPresses（默认 3，可由 /wl escpress 改）。
		// 未在计数时恢复原文字。渲染线程读取（onKeyPress 同线程），无跨线程状态。
		WaylandCraft w = WaylandCraft.instance;
		if(w == null) return;
		int escProgress = w.escExit != null ? w.escExit.progress() : 0;
		int escTotal = w.escExit != null ? w.escExit.requiredPresses() : dev.evvie.waylandcraft.EscExitSequence.DEFAULT_PRESSES;
		String tag = captureTagText(w.keyboardCaptureMode, escProgress, escTotal);
		if(tag != null) {
			drawWarningTag(context, font, tag);
		}
	}

	/** 兼容重载：默认次数（{@link dev.evvie.waylandcraft.EscExitSequence#DEFAULT_PRESSES}）。 */
	static String captureTagText(KeyboardCaptureMode mode, int escProgress) {
		return captureTagText(mode, escProgress, dev.evvie.waylandcraft.EscExitSequence.DEFAULT_PRESSES);
	}

	/**
	 * v1.6.4 任务1 / v1.6.5 纯函数（可单测）：左下角捕获提示文本判定。
	 * - 非捕获态（NONE/null）不显示 → null；
	 * - 计数进行中（1..N-1）：无论 CAPTURE/HARD_CAPTURE 均显示
	 *   {@code [键鼠捕获] ESC n/N}（N 为当前配置的连续次数，默认 3；J 单次无进度）；
	 * - 未在计数：恢复模式文案（CAPTURE/HARD_CAPTURE 均为 ESC；HARD 不显示进度）。
	 */
	static String captureTagText(KeyboardCaptureMode mode, int escProgress, int totalPresses) {
		if(mode == null || mode == KeyboardCaptureMode.NONE) return null;
		// J（HARD_CAPTURE）单次 ESC 立即退出，不显示连续计数进度
		if(mode == KeyboardCaptureMode.HARD_CAPTURE) return "[键鼠捕获] ESC";
		int total = dev.evvie.waylandcraft.EscExitSequence.clampRequiredPresses(totalPresses);
		if(showsEscProgress(escProgress, total)) {
			return "[键鼠捕获] ESC " + escProgress + "/" + total;
		}
		return "[键鼠捕获] ESC";
	}

	/** 兼容重载：默认次数 3 的进度区间判定（1..DEFAULT_PRESSES-1）。 */
	static boolean showsEscProgress(int escProgress) {
		return showsEscProgress(escProgress, dev.evvie.waylandcraft.EscExitSequence.DEFAULT_PRESSES);
	}

	/** v1.6.5 纯函数：是否处于有效进度区间（1..N-1；第 N 次已触发退出，不显示 N/N）。 */
	static boolean showsEscProgress(int escProgress, int totalPresses) {
		int total = dev.evvie.waylandcraft.EscExitSequence.clampRequiredPresses(totalPresses);
		return escProgress >= 1 && escProgress < total;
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

	// ===== B3（v1.5.3, issue6）：自绘小准星；B3v2（用户裁定 2026-11-30）：全程常画 =====

	/** 原版准星 9×9（中心点 sprite 绘制）；这里两条 1px×8px 线，约 45% 视觉占比。固定不随状态变 */
	private static final int SMALL_CROSSHAIR_ARM = 4;
	private static final int SMALL_CROSSHAIR_COLOR = 0xB0FFFFFF;

	private void extractSmallCrosshair(GuiGraphicsExtractor context, DeltaTracker tracker) {
		WaylandCraft w = WaylandCraft.instance;
		if(w == null) return;
		// 绑定窗口真实桌面鼠标 / 窗口总览期间不画模拟准星（真实 OS 光标可见）
		if(w.isOverviewOpen() || w.isLocalDesktopCursorActive()) return;
		// B3v2：常画——判定与 GuiMixin.crosshairExtractCancel 的取消条件共用同一个
		// useSmallCrosshair（取消大准星 ⇔ 画小准星，HIDE/grab 期 sprite 两边同时
		// 放行原版语义）。B3v3（v1.5.5）：默认全取消——悬停窗口的应用自有光标
		// （POINTER/TEXT 等）不再放行大准星；仅独占 grab 活动且有 sprite 映射时
		// 让位 changeCrosshairSprite 顶替通道。
		boolean grabSprite = w.pointerGrabs != null && w.pointerGrabs.isExclusiveGrabActive();
		if(!WaylandCraft.useSmallCrosshair(w.cursorShape, grabSprite)) return;
		// 与原版 extractCrosshair 的绘制时机同步（该方法被整体取消后这些门由这里复刻）：
		// F1/加载屏门在调用点（Gui.extractRenderState 的 hideGui 分支 / CROSSHAIR 元素层
		// wrap）之外，元素根本不会被调起，无需复刻；其余三处在方法体内，须复刻。
		Minecraft mc = Minecraft.getInstance();
		boolean spectator = mc.gameMode != null && mc.gameMode.getPlayerMode() == GameType.SPECTATOR;
		if(!smallCrosshairVisible(
				mc.options.getCameraType().isFirstPerson(),
				spectator,
				spectator && canRenderCrosshairForSpectator(mc),
				mc.debugEntries.isCurrentlyEnabled(DebugScreenEntries.THREE_DIMENSIONAL_CROSSHAIR))) return;
		int[] rect = smallCrosshairRects(context.guiWidth(), context.guiHeight(), SMALL_CROSSHAIR_ARM);
		context.fill(rect[0], rect[1], rect[2], rect[3], SMALL_CROSSHAIR_COLOR);
		context.fill(rect[4], rect[5], rect[6], rect[7], SMALL_CROSSHAIR_COLOR);
	}

	/**
	 * B3v2 纯函数（可单测）：复刻原版 extractCrosshair 方法体内的三道可见性门
	 * （javap 取证 26.1.2：!firstPerson→return；SPECTATOR 且 !canRenderCrosshairForSpectator
	 * →return；debug THREE_DIMENSIONAL_CROSSHAIR 开启→return 2D 准星）。
	 * spectatorAllowed 仅在 spectator=true 时有意义（调用方保证非旁观时不触碰 level/hitResult）。
	 */
	static boolean smallCrosshairVisible(boolean firstPerson, boolean spectator,
			boolean spectatorAllowed, boolean debug3dCrosshair) {
		if(!firstPerson) return false;
		if(spectator && !spectatorAllowed) return false;
		return !debug3dCrosshair;
	}

	/**
	 * B3v2：原版 Gui.canRenderCrosshairForSpectator（private，javap 逐条复刻）——
	 * 旁观模式下只有准星指着"可打开的菜单"（实体是 MenuProvider / 方块有 MenuProvider）才显示准星。
	 */
	private static boolean canRenderCrosshairForSpectator(Minecraft mc) {
		HitResult hit = mc.hitResult;
		if(hit == null) return false;
		if(hit.getType() == HitResult.Type.ENTITY) {
			return ((EntityHitResult) hit).getEntity() instanceof MenuProvider;
		}
		if(hit.getType() == HitResult.Type.BLOCK && mc.level != null) {
			BlockPos pos = ((BlockHitResult) hit).getBlockPos();
			return mc.level.getBlockState(pos).getMenuProvider(mc.level, pos) != null;
		}
		return false;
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
	
	private void extractWindowOverview(GuiGraphicsExtractor context, DeltaTracker tracker) {
		WaylandCraft w = WaylandCraft.instance;
		if(w == null || !w.isOverviewOpen()) return;
		WindowOverviewRenderer.render(w, context);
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
