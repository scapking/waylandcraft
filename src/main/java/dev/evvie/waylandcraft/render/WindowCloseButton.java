package dev.evvie.waylandcraft.render;

import org.jetbrains.annotations.Nullable;

import com.mojang.blaze3d.vertex.PoseStack;

import dev.evvie.waylandcraft.WaylandCraft;
import dev.evvie.waylandcraft.WaylandCraftCommon;
import dev.evvie.waylandcraft.WindowDisplay;
import dev.evvie.waylandcraft.WindowDisplay.DisplayHitResult;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderContext;
import net.minecraft.resources.Identifier;
import net.minecraft.world.phys.Vec3;

/**
 * v1.6.7 任务4：每个世界窗口右上角的统一关闭按钮（含虚拟捕获窗）。
 *
 * <p>关闭按钮贴在窗口几何右上角内侧，按窗口高度换算成约 0.28–0.40 格的可读方块尺寸
 * （高度×0.24，钳制到 [0.28,0.40]），沿窗口法线向观看者抬升 {@link #LIFT_BLOCKS} 格，
 * 用窗口自身的 localX/localY 切平面放置，因此平面与曲面窗口走同一套坐标/命中口径。
 * 纹理为 16×16 透明底红底白 X（普通/悬停两张，悬停更亮）。
 *
 * <p>纯几何/命中函数（{@link #sizeBlocks}、{@link #geometryRectPx}、{@link #hit}）
 * 不依赖 GL/MC 运行时，可直接单测。
 */
public final class WindowCloseButton {

	/** 按钮世界尺寸下限/上限（格）。 */
	public static final double MIN_SIZE_BLOCKS = 0.28;
	public static final double MAX_SIZE_BLOCKS = 0.40;
	/** 按钮边长 = 窗口世界高度 × 该比例（再钳制到上下限）。 */
	public static final double SIZE_HEIGHT_RATIO = 0.24;
	/** 按钮距窗口右边/上边的内缩，相对按钮边长比例。 */
	public static final double MARGIN_RATIO = 0.18;
	/** 沿窗口法线朝观看者抬升，保证盖在窗口内容之上。 */
	public static final double LIFT_BLOCKS = 0.06;
	/** 命中判定在视觉矩形四周额外放宽的比例（更好点中）。 */
	public static final double HIT_SLOP_FRACTION = 0.10;

	private static final Identifier TEXTURE_NORMAL = Identifier.fromNamespaceAndPath(
			WaylandCraftCommon.MOD_ID, "textures/gui/window_close.png");
	private static final Identifier TEXTURE_HOVER = Identifier.fromNamespaceAndPath(
			WaylandCraftCommon.MOD_ID, "textures/gui/window_close_hover.png");

	/** 按钮在窗口几何局部像素坐标（左上原点，x 向右、y 向下）中的矩形。 */
	public record BoxPx(double x0, double y0, double x1, double y1) {
		public double width() { return x1 - x0; }
		public double height() { return y1 - y0; }

		public boolean contains(double x, double y, double slop) {
			return x >= x0 - slop && x <= x1 + slop && y >= y0 - slop && y <= y1 + slop;
		}
	}

	private WindowCloseButton() {}

	/** 纯函数：窗口高度（格）→ 关闭按钮边长（格），钳制到 [0.28,0.40]；非法高度回落下限。 */
	public static double sizeBlocks(double heightBlocks) {
		if(!Double.isFinite(heightBlocks) || heightBlocks <= 0) return MIN_SIZE_BLOCKS;
		return Math.clamp(heightBlocks * SIZE_HEIGHT_RATIO, MIN_SIZE_BLOCKS, MAX_SIZE_BLOCKS);
	}

	/**
	 * 纯函数：窗口几何尺寸（px）+ 每像素世界长度（pxPerBlock）→ 关闭按钮像素矩形。
	 * 位于几何右上角内侧：右边距/上边距 = 按钮边长 × {@link #MARGIN_RATIO}。
	 * 尺寸非法（≤0/NaN）返回 null。按钮不会超过窗口半宽/半高。
	 */
	public static @Nullable BoxPx geometryRectPx(double geometryWidthPx, double geometryHeightPx, double pxPerBlock) {
		if(!(geometryWidthPx > 0) || !(geometryHeightPx > 0) || !(pxPerBlock > 0)
				|| !Double.isFinite(geometryWidthPx) || !Double.isFinite(geometryHeightPx) || !Double.isFinite(pxPerBlock)) {
			return null;
		}
		double heightBlocks = geometryHeightPx * pxPerBlock;
		double sizePx = sizeBlocks(heightBlocks) / pxPerBlock;
		sizePx = Math.min(sizePx, Math.min(geometryWidthPx, geometryHeightPx) * 0.5);
		if(!(sizePx > 0)) return null;
		double marginPx = sizePx * MARGIN_RATIO;
		double x1 = geometryWidthPx - marginPx;
		double x0 = x1 - sizePx;
		double y0 = marginPx;
		double y1 = y0 + sizePx;
		return new BoxPx(x0, y0, x1, y1);
	}

	private static int geometryWidth(WindowDisplay d) {
		if(d.isVirtualCapture() && d.virtualWindow() != null) return d.virtualWindow().width();
		return d.window != null && d.window.geometry != null ? d.window.geometry.width() : 0;
	}

	private static int geometryHeight(WindowDisplay d) {
		if(d.isVirtualCapture() && d.virtualWindow() != null) return d.virtualWindow().height();
		return d.window != null && d.window.geometry != null ? d.window.geometry.height() : 0;
	}

	/** 某窗口当前关闭按钮的几何局部像素矩形（无效窗口/尺寸返回 null）。 */
	public static @Nullable BoxPx geometryRectPx(@Nullable WindowDisplay d) {
		if(d == null || d.window == null) return null;
		int gw = geometryWidth(d);
		int gh = geometryHeight(d);
		double pxPerBlock = d.localX().length();
		return geometryRectPx(gw, gh, pxPerBlock);
	}

	/** 纯函数：几何局部像素点是否命中按钮（含 HIT_SLOP_FRACTION 放宽）。 */
	public static boolean hit(@Nullable BoxPx box, double geometryLocalX, double geometryLocalY) {
		if(box == null) return false;
		double slop = box.width() * HIT_SLOP_FRACTION;
		return box.contains(geometryLocalX, geometryLocalY, slop);
	}

	/** 世界射线命中（DisplayHitResult）是否落在该显示的关闭按钮上。 */
	public static boolean hit(@Nullable WindowDisplay d, @Nullable DisplayHitResult hit) {
		if(d == null || d.window == null || hit == null) return false;
		if(hit.target != d || hit.dist < 0) return false;
		BoxPx box = geometryRectPx(d);
		if(box == null) return false;
		return hit(box, hit.geometryLocal.x, hit.geometryLocal.y);
	}

	/** 当前是否悬停在关闭按钮上（HARD_CAPTURE/shared 捕获期间不高亮）。 */
	public static boolean isHovered(@Nullable WaylandCraft wlc, @Nullable WindowDisplay d) {
		if(wlc == null || d == null) return false;
		if(wlc.pointerCapture != null || wlc.sharedPointerCapture != null) return false;
		DisplayHitResult hit = wlc.hoveredDisplay;
		return hit != null && hit.dist >= 0 && hit.target == d && hit(d, hit);
	}

	/** 渲染所有世界窗口的关闭按钮（WaylandCraft.renderWorld 在窗口之后调用）。 */
	public static void renderAll(LevelRenderContext ctx) {
		WaylandCraft wlc = WaylandCraft.instance;
		if(wlc == null || wlc.displays.isEmpty()) return;
		for(WindowDisplay d : wlc.displays) {
			render(ctx, wlc, d);
		}
	}

	private static void render(LevelRenderContext ctx, WaylandCraft wlc, WindowDisplay d) {
		if(d == null || d.window == null || !d.isValid()) return;
		BoxPx box = geometryRectPx(d);
		if(box == null) return;
		Vec3 localX = d.localX();
		Vec3 localY = d.localY();
		if(localX.lengthSqr() < 1e-18 || localY.lengthSqr() < 1e-18) return;

		boolean hovered = isHovered(wlc, d);
		Identifier texture = hovered ? TEXTURE_HOVER : TEXTURE_NORMAL;

		Vec3 originRel = d.origin().subtract(ctx.levelState().cameraRenderState.pos);
		Vec3 lift = d.normal().scale(LIFT_BLOCKS);
		Vec3 tl = localX.scale(box.x0()).add(localY.scale(box.y0())).add(lift);
		Vec3 bl = localX.scale(box.x0()).add(localY.scale(box.y1())).add(lift);
		Vec3 br = localX.scale(box.x1()).add(localY.scale(box.y1())).add(lift);
		Vec3 tr = localX.scale(box.x1()).add(localY.scale(box.y0())).add(lift);

		PoseStack poseStack = ctx.poseStack();
		poseStack.pushPose();
		poseStack.translate(originRel.x, originRel.y, originRel.z);
		// cutout=false（translucent 保留 PNG 抗锯齿/透明底）；flipV=false：资源 PNG 顶行 = v0
		RenderUtils.renderWindowTexture(texture, poseStack, ctx.submitNodeCollector(), false, false, tl, bl, br, tr);
		poseStack.popPose();
	}
}
