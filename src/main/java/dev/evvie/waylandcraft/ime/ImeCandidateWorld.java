package dev.evvie.waylandcraft.ime;

import org.jetbrains.annotations.Nullable;

import com.mojang.blaze3d.vertex.PoseStack;

import dev.evvie.waylandcraft.WindowAimMap;
import dev.evvie.waylandcraft.WindowDisplay;
import dev.evvie.waylandcraft.WaylandCraft;
import dev.evvie.waylandcraft.WaylandCraft.KeyboardCaptureMode;
import dev.evvie.waylandcraft.WaylandCraftCommon;
import dev.evvie.waylandcraft.bridge.WLCAbstractWindow;
import dev.evvie.waylandcraft.bridge.WLCAbstractWindow.SurfaceGeometry;
import dev.evvie.waylandcraft.bridge.WLCSurface;
import dev.evvie.waylandcraft.bridge.WLCToplevel;
import dev.evvie.waylandcraft.ime.ImeCandidateLayout.Frame;
import dev.evvie.waylandcraft.ime.ImeCandidateLayout.Rect;
import dev.evvie.waylandcraft.render.RenderUtils;
import dev.evvie.waylandcraft.render.WindowFramebuffer;
import dev.evvie.waylandcraft.render.WindowSurfaceGeometry;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderContext;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.resources.Identifier;
import net.minecraft.world.phys.Vec3;

/**
 * 候选窗世界形态渲染/交互（sync14 最后一块拼图）。
 *
 * 场景：键盘捕获（G=CAPTURE / J=HARD_CAPTURE）下往**游戏内应用窗口**打字——
 * mc.screen==null，GUI 形态（ImeCandidateOverlay 锚 focusedEditBox）无处显示，
 * 但 native 采集/交付链路正常（生产实锤：gate visible=true、Java
 * incomingVisible>0）。本类把同一帧纹理（共用 ImeCandidateOverlay 的
 * DynamicTexture）画到目标窗口 quad 旁边的**世界空间**，并接管点选/滚轮回传。
 *
 * 数据流（世界形态）：
 * <pre>
 * 嵌套 fcitx5 popup ──(shm 帧)──→ native input_popup 采集 ──ime_popup_frame──→ ImeCandidateOverlay.tick
 *                                                                                   │ worldFrame 保留
 * 嵌套应用 ti3 set_cursor_rectangle ──→ im2.last_cursor_rect ──imePopupAnchor──→ tick 轮询
 *                                                                                   │
 *                        ImeCandidateLayout.positionWorldPopup（纯函数，单测直打）
 *                                                                                   │
 *            窗口平面局部像素 rect ──→ render（localX/localY 换算世界单位 quad）
 *                                    └→ handleClick/handleScroll 命中 → ime_popup_click/axis
 * </pre>
 *
 * 坐标链（锚定）：cursor rect 是聚焦应用 **surface 注入坐标**（逻辑 px）；平面上
 * geometryLocal = rel·inputScale + subpos − (geometry.x, geometry.y)
 * （v1.6.1 修复：WindowAimMap.toGeometry，与 v1.5.5 起含 /inputScale 的
 * intersect 正变换严格互逆；旧版漏乘 scale 即候选锚定与命中/注入的分叉点）。
 * 曲面（v1.6）激活时 u 线性于弧长，平面局部系即弧展开系——候选窗继续锚在该
 * 展开系；v1.6.3 起弧锚额外做矢高等距后移（ArcFrame.anchored 单点施加，见
 * WindowSurfaceGeometry），展开系/rect 语义与候选 quad 的 LIFT 相对弧面口径
 * 均不变（候选贴的是后移后的同一条父弧）。
 * 无 rect（null 或 0x0）回退窗口 quad 底部中央。候选窗尺寸按
 * 帧像素 1:1 映射窗口像素，世界尺寸随窗口 pixelScale/viewScale 联动。
 *
 * 命中：候选 quad 与窗口 quad 共面（沿窗口法线向相机抬 LIFT_BLOCKS 防 z-fight），
 * 判定输入点（HARD_CAPTURE=窗口虚拟光标 surface 局部，CAPTURE=准星射线∩窗口平面）
 * 换算成平面局部像素后先测候选 rect——命中即消费，**优先于窗口本体**。
 *
 * 线程：tick()/render() 均在渲染线程（runTick HEAD / COLLECT_SUBMITS）；
 * handleClick/handleScroll 在 GLFW 回调（同线程）。与 GUI 形态显示门互斥
 * （GUI 要求 screen!=null 且 focusedEditBox，世界要求 screen==null），纹理
 * 复用不冲突。
 */
public final class ImeCandidateWorld {

	/** 光标矩形与候选窗的间距（窗口像素；500 ppb 下约 8mm，观感同 GUI GAP）。 */
	static final int GAP_PX = 4;
	/** 候选 quad 沿窗口法线向相机方向的抬升（方块）——保证与窗口内容共面时深度必胜。 */
	static final double LIFT_BLOCKS = 0.02;

	private static boolean worldShowing;
	private static @Nullable WindowDisplay target;   // 锚定的窗口（仅 worldShowing 时有值）
	private static @Nullable Rect rect;              // 候选窗矩形（target 平面局部像素）
	private static boolean anchoredByCursorRect;     // 锚定模式观测：true=ti3 光标矩形，false=窗口底部回退
	private static int[] lastAnchorRaw;              // 最近一次 imePopupAnchor 原始值（/wl ime info）

	private ImeCandidateWorld() {}

	// ══════════════════════════ tick：显隐 + 锚定解算 ══════════════════════════

	/** 每客户端 tick 调用（MinecraftMixin.runTick HEAD，紧随 ImeCandidateOverlay.tick）。 */
	public static void tick() {
		WaylandCraft wlc = WaylandCraft.instance;
		Minecraft mc = Minecraft.getInstance();
		// 场景门（与 GUI 形态互斥的判据全部在此）：
		// - screen==null：聊天框/搜索框在场时 GUI overlay 接管（回归零风险）；
		// - 捕获模式非 NONE：候选窗只在往窗口打字的语境有意义；
		// - 非共享窗口捕获：共享窗口（网络转发）不在本形态范围。
		boolean eligible = wlc != null && wlc.bridge != null && mc != null && mc.level != null
				&& mc.screen == null
				&& wlc.keyboardCaptureMode != KeyboardCaptureMode.NONE
				&& wlc.sharedKeyboardCapture == null;

		WindowDisplay t = eligible ? wlc.imeWorldTargetDisplay() : null;
		if(t != null && !t.isValid()) t = null;

		Frame f = ImeCandidateOverlay.peekWorldFrame();
		// 显隐状态机（ImeCandidateLayout 纯函数）：窗口在场且聚焦 && 帧 visible → 显示。
		// worldFrame 只在 invisible 交付时清空，无 GUI 那套"补显"空窗，f==null
		// 维持即可，无需 shouldReshowCurrentWorld（保留帧与 f 同源恒等）。
		boolean next = ImeCandidateLayout.decideShowingWorld(worldShowing, f, t != null);

		if(!next) {
			boolean was = worldShowing;
			worldShowing = false;
			target = null;
			rect = null;
			anchoredByCursorRect = false;
			if(was && dev.evvie.waylandcraft.utils.WcLogging.verbose()) {
				// 分级=细节（[ime][world] 显示轨迹行）→ verbose 档。
				WaylandCraftCommon.LOGGER.info("[ime][world] worldVisible=false（窗口销毁/失焦/会话结束/候选帧消失）");
			}
			return;
		}

		// 不变式防御：worldShowing=true 蕴含 worldFrame 是可见帧（worldFrame 只在
		// invisible 交付时清空）；若未来状态机演化破坏该不变式，宁可隐藏也不 NPE。
		// t 同理非 null（decideShowingWorld 的 windowInPlace=false 分支已 return）。
		if(f == null || !f.visible() || t == null) {
			worldShowing = false;
			target = null;
			rect = null;
			return;
		}

		// 锚定：ti3 光标矩形（surface 像素）→ 平面局部；无/退化 → 窗口底部中央回退。
		int[] a = null;
		if(wlc.bridge != null) {
			try {
				a = wlc.bridge.imePopupAnchor();
			} catch(UnsatisfiedLinkError | RuntimeException e) {
				a = null; // 旧 .so 缺符号：永远走回退锚（窗口底部），功能仍可用
			}
		}
		lastAnchorRaw = a;
		SurfaceGeometry g = t.window.geometry;
		Rect cursor = null;
		if(a != null && a.length == 4 && (a[2] > 0 || a[3] > 0)) {
			// v1.6.1 修复：ti3 光标矩形是聚焦 surface 的**注入坐标**（客户端逻辑 px，
			// zwp_text_input_v3 以 surface 坐标空间约定）。平面局部必须走命中/注入
			// 同一管线的严格逆变换 WindowAimMap.toGeometry（×inputScale、加 subpos、
			// 减 geometry 偏移）——v1.5.5 把正变换除以了 scale（缺陷 3），这里漏改的
			// "只减 geometry"旧式在 scale≠1 时让候选锚定与画面/注入按 k 倍分叉。
			// surface 归属按既有约定取根面（root subpos=0）；scale=1 与 v1.5.3 逐值一致。
			double k = planeScaleOf(t);
			cursor = new Rect(
					(int) Math.floor(WindowAimMap.toGeometry(a[0], g.x(), 0, k)),
					(int) Math.floor(WindowAimMap.toGeometry(a[1], g.y(), 0, k)),
					(int) Math.round(a[2] * k),
					(int) Math.round(a[3] * k));
		}
		Rect r = ImeCandidateLayout.positionWorldPopup(cursor, g.width(), g.height(),
				f.width(), f.height(), GAP_PX);
		if(r == null) {
			// positionWorldPopup 对参数已有防御；理论上不可达。
			worldShowing = false;
			target = null;
			rect = null;
			return;
		}

		boolean was = worldShowing;
		worldShowing = true;
		target = t;
		rect = r;
		anchoredByCursorRect = cursor != null;
		if(!was && dev.evvie.waylandcraft.utils.WcLogging.verbose()) {
			// 分级=细节（[ime][world] 显示轨迹行）→ verbose 档。
			WaylandCraftCommon.LOGGER.info(
					"[ime][world] worldVisible=true 窗口={} anchor={} rect=({},{} {}x{}) seq={}",
					windowTitle(t.window),
					anchoredByCursorRect ? "cursorRect" : "windowBottom",
					r.x(), r.y(), r.w(), r.h(), f.seq());
		}
		// 纹理就绪推进（渲染线程）：uploadFrame 失败计数/WARN 在 overlay 通道。
		ImeCandidateOverlay.ensureWorldTexture(f);
	}

	// ══════════════════════════════ 渲染（世界通道）══════════════════════════════

	/** WaylandCraft.renderWorld 末尾调用（COLLECT_SUBMITS）：窗口之后画 → 候选在上层。 */
	public static void render(LevelRenderContext ctx) {
		WindowDisplay d = target;
		Rect r = rect;
		Frame f = ImeCandidateOverlay.peekWorldFrame();
		if(!worldShowing || d == null || r == null || f == null || !f.visible()) return;
		if(!d.isValid()) return;
		if(!ImeCandidateOverlay.ensureWorldTexture(f)) return; // 纹理未就绪，本帧跳过
		Identifier texture = ImeCandidateOverlay.worldTextureId();

		Vec3 cameraPos = ctx.levelState().cameraRenderState.pos;
		Vec3 originRel = d.origin().subtract(cameraPos);
		PoseStack poseStack = ctx.poseStack();
		poseStack.pushPose();
		poseStack.translate(originRel.x, originRel.y, originRel.z);
		// cutout=false（translucent 混合，保留 cairo 圆角/半透背景）；
		// flipV=false：shm 行序（左上原点）与 NativeImage/Instance 的 tl→v=0
		// 约定一致（同 ImeCandidateOverlay.extract 的 GUI blit 语义）。

		// v1.6.2（报障①方案 B）：锚定窗曲面激活时，候选 quad 经与窗口内容**同一
		// 圆柱映射**铺到弧面（子弧带 + 沿局部面法线向观看者抬升）——旧实现把候选
		// 钉在窗口平面上，而内容在弧上：弧矢高（Chrome 级宽度 45° 弧 ~0.4-0.8 方块）
		// 远超 LIFT 0.02，候选悬浮错位/被弧面边缘深度遮挡，且看不见的候选吞点击。
		// rect 语义不变（展开系平面局部 px），只是渲染参数化：候选越出 buffer 范围
		// （下方回退锚 v1>1 等）沿圆柱延伸面外推，与窗口边缘连续。
		// 弧未激活/无缓冲 → flat 分支逐值走旧路径（红线：/wl screen 0 下与 HEAD 一致）。
		WindowSurfaceGeometry.ArcFrame arc = d.arcFrameOriginRelative();
		WindowFramebuffer fb = arc != null ? d.window.framebuffer : null;
		ImeCandidateLayout.ArcBox box = null;
		if(arc != null && fb != null) {
			box = ImeCandidateLayout.rectToArcBox(r,
					d.window.geometry.x(), d.window.geometry.y(),
					fb.getXOff(), fb.getYOff(), fb.getWidth(), fb.getHeight());
		}
		if(arc != null && box != null) {
			RenderUtils.renderWindowTextureArcBox(texture, poseStack, ctx.submitNodeCollector(), false, false,
					arc, box.u0(), box.u1(), box.v0(), box.v1(), LIFT_BLOCKS);
			poseStack.popPose();
			return;
		}

		// 与 WindowDisplay.render 同一套几何：顶点相对 origin，pose 平移到
		// origin-camera。localX/localY 已含 pixelScale*viewScale → 帧像素 1:1
		// 窗口像素，窗口缩放/距离观感自动联动。
		Vec3 localX = d.localX();
		Vec3 localY = d.localY();
		Vec3 lift = d.normal().scale(LIFT_BLOCKS); // 法线朝相机侧（锚定语义），防与窗口内容 z-fight

		Vec3 tl = localX.scale(r.x()).add(localY.scale(r.y())).add(lift);
		Vec3 bl = tl.add(localY.scale(r.h()));
		Vec3 br = bl.add(localX.scale(r.w()));
		Vec3 tr = tl.add(localX.scale(r.w()));
		RenderUtils.renderWindowTexture(texture, poseStack, ctx.submitNodeCollector(), false, false, tl, bl, br, tr);
		poseStack.popPose();
	}

	// ═══════════════════════════ 点选/滚轮回传（优先命中）═══════════════════════════

	/** 按压配对跟踪：press 在候选 quad 上被消费后，无论 release 落在哪都补
	 *  回传到最后命中坐标——保证 fcitx5 button(pressed)/button(released) 成对，
	 *  且不因用户松手瞬间抖出矩形而把 release 漏进窗口/游戏。 */
	private static final java.util.HashSet<Integer> pressedButtons = new java.util.HashSet<>();
	private static @Nullable int[] lastLocal;

	/**
	 * 捕获态鼠标点击命中候选 quad → ime_popup_click（popup 表面局部像素）。
	 * 调用方（WaylandCraft.onButtonPress）已保证在非拖拽独占态；本函数内部
	 * 再做完整门判定。返回 true = 已消费（候选 quad 优先于窗口本体）。
	 */
	public static boolean handleClick(int button, boolean pressed) {
		boolean tracked = pressedButtons.contains(button);
		if(!pressed && !tracked) return false; // 未跟踪的 release 不干预（窗口/GUI 原语义）
		int[] local = hitPopup();
		if(pressed) {
			if(local == null) return false;   // press 未命中候选 quad → 交还窗口
			pressedButtons.add(button);
			lastLocal = local;
		} else {
			// 走到这里必为 tracked release：无条件消费（松手抖出矩形也在最后
			// 命中坐标补 release，配对合同不破）。
			if(local == null) local = lastLocal != null ? lastLocal : new int[] {0, 0};
			pressedButtons.remove(button);
		}
		WaylandCraft wlc = WaylandCraft.instance;
		if(wlc == null || wlc.bridge == null) return true; // 消费但不回传（同 GUI 旧库语义）
		try {
			wlc.bridge.imePopupClick(local[0], local[1], 0x110 + button, pressed);
		} catch(UnsatisfiedLinkError | RuntimeException e) {
			// 旧 .so：消费避免误点穿透到窗口。
		}
		return true;
	}

	/** 捕获态滚轮命中候选 quad → ime_popup_axis（fcitx5 翻页）。dy = GLFW 语义。 */
	public static boolean handleScroll(double dy) {
		int[] local = hitPopup();
		if(local == null) return false;
		WaylandCraft wlc = WaylandCraft.instance;
		if(wlc == null || wlc.bridge == null) return true;
		try {
			// 取负对齐既有语义（GUI handleScroll / WaylandCraft.onScroll 同样 -scrollY）。
			wlc.bridge.imePopupAxis(local[0], local[1], -dy);
		} catch(UnsatisfiedLinkError | RuntimeException e) {
			// 消费即可。
		}
		return true;
	}

	/** 当前输入点 → 候选 rect 内 popup 局部像素；不在候选 quad 上 → null。 */
	private static @Nullable int[] hitPopup() {
		WindowDisplay d = target;
		Rect r = rect;
		if(!worldShowing || d == null || r == null) return null;
		WaylandCraft wlc = WaylandCraft.instance;
		if(wlc == null || !d.isValid()) return null;
		double[] plane = inputPlaneCoords(wlc, d);
		if(plane == null) return null;
		return ImeCandidateLayout.worldHitToPopupLocal(r, plane[0], plane[1]);
	}

	/**
	 * 当前"指向"换算到窗口平面局部像素：
	 * - HARD_CAPTURE（J，鼠标锁定在窗口虚拟光标）→ pointerCapture 的 surface
	 *   局部坐标（surface 属于目标窗口才有效，否则不命中候选——视角射线不适用）；
	 * - CAPTURE/自由视角（G）→ 相机准星射线 ∩ 窗口平面。
	 */
	private static @Nullable double[] inputPlaneCoords(WaylandCraft wlc, WindowDisplay d) {
		if(wlc.pointerCapture != null) {
			WLCSurface s = wlc.pointerCapture.surface;
			if(s == null || wlc.windowOfSurface(s) != d.window) return null;
			SurfaceGeometry g = d.window.geometry;
			// v1.6.1：pointerCapture.x/y 是注入（逻辑）px（v1.5.5 起钳制/注入同口径），
			// 回平面必须经同一逆变换 ×inputScale——与 surfaceLocalToPlaneLocal 合同一致。
			// 展开系核对（v1.6.2）：pointerCapture 坐标与候选 rect 同为展开系平面 px，
			// 弧只是视图参数化（u 线性于弧长），J 模式换算与弧一致、无需改动。
			return ImeCandidateLayout.surfaceLocalToPlaneLocal(
					wlc.pointerCapture.x, wlc.pointerCapture.y, s.xSubpos, s.ySubpos, g.x(), g.y(),
					s.inputScale());
		}
		Minecraft mc = Minecraft.getInstance();
		if(mc.gameRenderer == null) return null;
		Camera camera = mc.gameRenderer.getMainCamera();
		if(camera == null) return null;
		// v1.6.2（报障①）：G 模式改走窗口自己的 intersect 弧链（intersectUnwrappedLocal
		// = intersectCurved 同款 hitArc→展开系还原，弧外/角度 0/无缓冲回落平面）——
		// 候选 quad 现按同一圆柱参数化渲染，命中必须同系换算；旧的纯平面 ray 在曲面
		// 下与渲染分叉（点击落点与所见候选错位）。flat 时逐值等价旧实现（红线）。
		Vec3 local = d.intersectUnwrappedLocal(camera.position(), new Vec3(camera.forwardVector()));
		if(local == null) return null;
		return new double[] { local.x, local.y };
	}

	// ══════════════════════════════ 观测 / 诊断 ══════════════════════════════

	/**
	 * 目标窗口根 surface 的注入换算因子（WLCSurface.inputScale：整数 buffer_scale
	 * 应用=k，viewporter/常态=1）。ti3 光标矩形按根面归属换算（既有约定：候选
	 * rect 相对于窗口根面原点）；树未建立时按 1（= v1.5.3 行为）。
	 */
	private static double planeScaleOf(WindowDisplay d) {
		WLCSurface root = d.window.getSurfaceTree();
		return root != null ? root.inputScale() : 1.0;
	}

	/** 诊断窗口名（WLCToplevel 走既有 getWindowName，其余回退类标识）。 */
	private static String windowTitle(WLCAbstractWindow w) {
		return w instanceof WLCToplevel t ? WaylandCraft.getWindowName(t) : w.getClass().getSimpleName();
	}

	/** 世界形态显示中（五元组日志 worldVisible= 字段、/wl ime info）。 */
	public static boolean isWorldVisible() {
		return worldShowing;
	}

	/** 锚定模式：gui（GUI overlay 显示中）/ world（世界形态）/ none。 */
	public static String anchorMode() {
		if(ImeCandidateOverlay.isShowing()) return "gui";
		if(worldShowing) return "world";
		return "none";
	}

	/** /wl ime info 世界形态行：锚定模式 + rect + 原始 cursor rect（纯读，无副作用）。 */
	public static String describe() {
		String raw = lastAnchorRaw == null ? "null"
				: "(" + lastAnchorRaw[0] + "," + lastAnchorRaw[1] + ") " + lastAnchorRaw[2] + "x" + lastAnchorRaw[3];
		WindowDisplay d = target;
		Rect r = rect;
		return "anchor=" + anchorMode()
				+ (worldShowing
						? " window=" + (d != null ? windowTitle(d.window) : "?")
								+ " mode=" + (anchoredByCursorRect ? "cursorRect" : "windowBottom")
								+ " rect=" + (r != null ? "(" + r.x() + "," + r.y() + ") " + r.w() + "x" + r.h() : "null")
						: "")
				+ " ti3Rect=" + raw;
	}
}
