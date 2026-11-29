package dev.evvie.waylandcraft.mixin;

import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.pipeline.RenderPipeline;

import dev.evvie.waylandcraft.WaylandCraft;
import dev.evvie.waylandcraft.WaylandCraftCommon;
import dev.evvie.waylandcraft.utils.CursorShape;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.gui.Gui;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.resources.Identifier;

@Mixin(Gui.class)
public class GuiMixin {
	
	private static final Identifier TLBR_DIAGONAL_CROSSHAIR = Identifier.fromNamespaceAndPath(WaylandCraftCommon.MOD_ID, "crosshair/tlbr_diagonal");
	private static final Identifier TRBL_DIAGONAL_CROSSHAIR = Identifier.fromNamespaceAndPath(WaylandCraftCommon.MOD_ID, "crosshair/trbl_diagonal");
	private static final Identifier LEFT_RIGHT_CROSSHAIR = Identifier.fromNamespaceAndPath(WaylandCraftCommon.MOD_ID, "crosshair/left_right");
	private static final Identifier TOP_BOTTOM_CROSSHAIR = Identifier.fromNamespaceAndPath(WaylandCraftCommon.MOD_ID, "crosshair/top_bottom");
	
	private static final Identifier HELP_CROSSHAIR = Identifier.fromNamespaceAndPath(WaylandCraftCommon.MOD_ID, "crosshair/help");
	private static final Identifier MOVE_CROSSHAIR = Identifier.fromNamespaceAndPath(WaylandCraftCommon.MOD_ID, "crosshair/move");
	private static final Identifier POINTER_CROSSHAIR = Identifier.fromNamespaceAndPath(WaylandCraftCommon.MOD_ID, "crosshair/pointer");
	private static final Identifier TEXT_CROSSHAIR = Identifier.fromNamespaceAndPath(WaylandCraftCommon.MOD_ID, "crosshair/text");
	private static final Identifier VTEXT_CROSSHAIR = Identifier.fromNamespaceAndPath(WaylandCraftCommon.MOD_ID, "crosshair/vtext");
	private static final Identifier WAIT_CROSSHAIR = Identifier.fromNamespaceAndPath(WaylandCraftCommon.MOD_ID, "crosshair/wait");
	private static final Identifier ZOOM_IN_CROSSHAIR = Identifier.fromNamespaceAndPath(WaylandCraftCommon.MOD_ID, "crosshair/zoom_in");
	private static final Identifier ZOOM_OUT_CROSSHAIR = Identifier.fromNamespaceAndPath(WaylandCraftCommon.MOD_ID, "crosshair/zoom_out");
	
	@WrapOperation(method = "extractCrosshair", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/gui/GuiGraphicsExtractor;blitSprite(Lcom/mojang/blaze3d/pipeline/RenderPipeline;Lnet/minecraft/resources/Identifier;IIII)V", ordinal = 0))
	private void changeCrosshairSprite(GuiGraphicsExtractor context, RenderPipeline pipeline, Identifier originalSprite, int x, int y, int width, int height, Operation<Void> original) {
		Identifier sprite = crosshairForCursor(WaylandCraft.instance.cursorShape);
		
		if(sprite != null) original.call(context, pipeline, sprite, x, y, width, height);
		else original.call(context, pipeline, originalSprite, x, y, width, height);
	}
	
	@Inject(method = "extractCrosshair", at = @At("HEAD"), cancellable = true)
	public void crosshairExtractCancel(GuiGraphicsExtractor context, DeltaTracker tracker, CallbackInfo info) {
		WaylandCraft w = WaylandCraft.instance;
		if(w == null) return;
		// 原有语义：HIDE（共享指针锁/hideCursor）完全取消准星。
		// B3v2（用户裁定 2026-11-30，推翻 v1.5.3 的绑定门控版）：mod 生效即取消原版
		// 大准星——不再只在绑定会话（G/J）下取消，杜绝"一会儿大一会儿小"。替代绘制
		// 在 WaylandHudRenderer.extractSmallCrosshair（挂 CROSSHAIR 元素层，天然继承
		// 原版 F1 隐藏 HUD/加载屏门；第三人称/旁观/调试 3D 准星判定同步见该处）。
		// 自定义光标 sprite（resize/move 等）不取消，仍走 changeCrosshairSprite 顶替。
		// B3v3（v1.5.5 真机取证修订）：取消条件改"默认全取消"——1.5.4 只在
		// null/DEFAULT 取消，悬停窗口得到应用自有光标（POINTER/TEXT 等）即放行
		// 原版大准星（用户实测"还是那个大小，全程小未生效"）。现除 HIDE（完全
		// 无准星）与 grab 拖拽活动期的 sprite 通道（MoveGrab/ResizeGrab 独占
		// grab + shape 有 sprite 映射）外一律取消；grab 结束立即恢复小十字。
		boolean grabSprite = w.pointerGrabs != null && w.pointerGrabs.isExclusiveGrabActive();
		if(w.cursorShape == CursorShape.HIDE
				|| WaylandCraft.useSmallCrosshair(w.cursorShape, grabSprite)) info.cancel();
	}
	
	private @Nullable Identifier crosshairForCursor(@Nullable CursorShape cursor) {
		if(cursor == null) return null;
		
		switch(cursor) {
		case HIDE: return null;
		case DEFAULT: return null;
		case HELP: return HELP_CROSSHAIR;
		case POINTER: return POINTER_CROSSHAIR;
		case WAIT: return WAIT_CROSSHAIR;
		case TEXT: return TEXT_CROSSHAIR;
		case VERTICAL_TEXT: return VTEXT_CROSSHAIR;
		case E_RESIZE: return LEFT_RIGHT_CROSSHAIR;
		case N_RESIZE: return TOP_BOTTOM_CROSSHAIR;
		case NE_RESIZE: return TRBL_DIAGONAL_CROSSHAIR;
		case NW_RESIZE: return TLBR_DIAGONAL_CROSSHAIR;
		case S_RESIZE: return TOP_BOTTOM_CROSSHAIR;
		case SE_RESIZE: return TLBR_DIAGONAL_CROSSHAIR;
		case SW_RESIZE: return TRBL_DIAGONAL_CROSSHAIR;
		case W_RESIZE: return LEFT_RIGHT_CROSSHAIR;
		case EW_RESIZE: return LEFT_RIGHT_CROSSHAIR;
		case NS_RESIZE: return TOP_BOTTOM_CROSSHAIR;
		case NESW_RESIZE: return TRBL_DIAGONAL_CROSSHAIR;
		case NWSE_RESIZE: return TLBR_DIAGONAL_CROSSHAIR;
		case COL_RESIZE: return LEFT_RIGHT_CROSSHAIR;
		case ROW_RESIZE: return TOP_BOTTOM_CROSSHAIR;
		case ZOOM_IN: return ZOOM_IN_CROSSHAIR;
		case ZOOM_OUT: return ZOOM_OUT_CROSSHAIR;
		case ALL_RESIZE: return MOVE_CROSSHAIR;
		default: return null;
		}
	}
	
}
