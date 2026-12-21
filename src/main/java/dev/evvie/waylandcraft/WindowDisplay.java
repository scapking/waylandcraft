package dev.evvie.waylandcraft;

import org.jetbrains.annotations.Nullable;
import org.lwjgl.glfw.GLFW;

import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.blaze3d.vertex.PoseStack;

import dev.evvie.waylandcraft.bridge.WLCAbstractWindow;
import dev.evvie.waylandcraft.bridge.WLCSurface;
import dev.evvie.waylandcraft.bridge.WLCToplevel;
import dev.evvie.waylandcraft.capture.VirtualCaptureWindow;
import dev.evvie.waylandcraft.grabs.MoveGrab;
import dev.evvie.waylandcraft.math.WorldPlane;
import dev.evvie.waylandcraft.render.RenderUtils;
import dev.evvie.waylandcraft.render.WindowFramebuffer;
import dev.evvie.waylandcraft.render.WindowSurfaceGeometry;
import dev.evvie.waylandcraft.utils.WaylandCraftUtils;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderContext;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.core.Direction;
import net.minecraft.core.Direction.Axis;
import net.minecraft.resources.Identifier;
import net.minecraft.util.ARGB;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

public class WindowDisplay {
	
	public final WLCAbstractWindow window;
	
	/** v1.6.6：虚拟捕获窗（Portal/PipeWire 捕获）——非 null 时本显示是虚拟世界窗（无 surface 树）。 */
	private final @Nullable VirtualCaptureWindow virtual;
	
	// World position of window
	public Vec3 pivot = new Vec3(0, 0, 0);
	
	// Window facing direction normal
	private Vec3 normal = new Vec3(0, 0, 1);
	
	// Window orientation downwards vector, has to be orthogonal to `normal` and normalized
	private Vec3 down = new Vec3(0, -1, 0);

	public double anchorDistance = 2.0;
	
	// 视觉缩放倍数（不影响实际窗口分辨率）
	public double viewScale = 1.0;

	private int width;
	private int height;
	
	// v1.6.7：逻辑显示目标尺寸（0=无覆盖，按 physical geometry；虚拟捕获窗恒 0）
	private int logicalWidth;
	private int logicalHeight;

	// 上次触发垂直钳制时的窗口尺寸（用于检测 resize 后重新钳制）
	private int lastClampWidth = -1;
	private int lastClampHeight = -1;
	private int lastClampLogicalWidth = -1;
	private int lastClampLogicalHeight = -1;
	private int lastClampGeometryWidth = -1;
	private int lastClampGeometryHeight = -1;

	// 窗口底部距地面的最小净空（方块）
	public static final double GROUND_CLEARANCE = 0.4;
	
	// 布局交替序号（核心锚=0，右1=1，左1=2，右2=3，左2=4…，奇右偶左，序号即左右交替位置）。
	// 持久分配：窗口关闭/重开不影响其它窗口序号，新窗口继续按序号递增扩散。
	public int layoutAltIndex = -1;
	
	public WindowDisplay(WLCAbstractWindow window) {
		this.window = window;
		this.virtual = window instanceof VirtualCaptureWindow v ? v : null;
		this.updateGeometry();
	}
	
	/** v1.6.6：本显示是否为虚拟捕获窗。 */
	public boolean isVirtualCapture() {
		return virtual != null;
	}

	/** v1.6.6：虚拟捕获窗对象（非虚拟显示返回 null）。 */
	public @Nullable VirtualCaptureWindow virtualWindow() {
		return virtual;
	}
	
	public boolean isValid() {
		if(virtual != null) return virtual.isAlive() && virtual.hasTexture();
		return window.isAlive() && window.framebuffer != null && window.framebuffer.isValid();
	}
	
	public void rotate(Vec3 normal, Vec3 down) {
		this.normal = normal;
		this.down = down;
	}
	
	public Vec3 normal() {
		return normal;
	}
	
	public Vec3 down() {
		return down;
	}
	
	public Vec3 right() {
		return normal.cross(down);
	}
	
	public float pixelScale() {
		WaylandCraft w = WaylandCraft.instance;
		return 1.0f / (w != null && w.settings != null ? w.settings.getPixelsPerBlock() : 500);
	}
	
	public Vec3 localX() {
		return right().scale(pixelScale() * viewScale);
	}
	
	public Vec3 localY() {
		return down.scale(pixelScale() * viewScale);
	}
	
	/**
	 * 当前几何宽度/高度换算到世界方块：width/height 为像素（geometry px），
	 * 每像素世界长度 = pixelScale() × viewScale（与 localX/localY、clampVertical 同口径）。
	 */
	public double widthBlocks() {
		return ChildWindowPolicy.dimensionBlocks(width, pixelScale(), viewScale);
	}
	
	public double heightBlocks() {
		return ChildWindowPolicy.dimensionBlocks(height, pixelScale(), viewScale);
	}
	
	// World coordinates of the window geometry origin
	public Vec3 origin() {
		return pivot.add(localX().scale(-width/2)).add(localY().scale(-height/2));
	}
	
	public WorldPlane getPlane() {
		return new WorldPlane(origin(), localX(), localY(), normal);
	}
	
	public Vec3 localToWorld(double x, double y, double z) {
		return getPlane().localToWorld(x, y, z);
	}
	
	public void moveOrigin(Vec3 pos) {
		pivot = pos.add(localX().scale(width/2)).add(localY().scale(height/2));
	}
	
	public void updateGeometry() {
		if(virtual != null) {
			// v1.6.7：虚拟捕获窗永不接受逻辑覆盖
			logicalWidth = 0;
			logicalHeight = 0;
			width = virtual.width();
			height = virtual.height();
		}
		else if(logicalOverrideActive()) {
			width = logicalWidth;
			height = logicalHeight;
		}
		else {
			width = geomW();
			height = geomH();
		}
	}

	/** v1.6.7：当前显示宽/高（逻辑覆盖生效时为逻辑目标，否则 physical geometry）。 */
	public int width() {
		return width;
	}

	public int height() {
		return height;
	}

	/** v1.6.7：逻辑目标宽/高（0=无覆盖）。 */
	public int logicalWidth() {
		return logicalWidth;
	}

	public int logicalHeight() {
		return logicalHeight;
	}

	/**
	 * v1.6.7：设置逻辑显示目标尺寸（w/h 均 >0 生效，逐维 clamp 1..10000；
	 * 否则 0/0 清除覆盖）。虚拟捕获窗永不覆盖；设置后立即刷新 width/height，
	 * 下一帧 updateGeometry 仍保持该目标。
	 */
	public void setLogicalSize(int w, int h) {
		int geometryWidth = geomW();
		int geometryHeight = geomH();
		if(virtual == null && w > 0 && h > 0 && geometryWidth > 0 && geometryHeight > 0) {
			int clampedWidth = WindowSizePolicy.clampDimension(w);
			int clampedHeight = WindowSizePolicy.clampDimension(h);
			if(clampedWidth == geometryWidth && clampedHeight == geometryHeight) {
				// 与物理 geometry 同尺寸 = 身份缩放 → 视为无覆盖
				logicalWidth = 0;
				logicalHeight = 0;
			}
			else {
				logicalWidth = clampedWidth;
				logicalHeight = clampedHeight;
			}
		}
		else {
			logicalWidth = 0;
			logicalHeight = 0;
		}
		updateGeometry();
	}

	/**
	 * v1.6.7：逻辑覆盖是否实际生效（非虚拟、目标有效且与 physical geometry
	 * 不同——目标等于 geometry 视为无覆盖，避免身份缩放；虚拟窗恒 false）。
	 */
	boolean logicalOverrideActive() {
		if(virtual != null) return false;
		if(logicalWidth <= 0 || logicalHeight <= 0) return false;
		int geometryWidth = geomW();
		int geometryHeight = geomH();
		if(geometryWidth <= 0 || geometryHeight <= 0) return false;
		return logicalWidth != geometryWidth || logicalHeight != geometryHeight;
	}

	// ═══ v1.6.6 裁切/虚拟显示：buffer 访问器与纯数学辅助 ═══
	// 普通窗：framebuffer 尺寸/偏移；虚拟捕获窗：geometry==buffer（width/height/0/0）。
	private int bufWidth() {
		if(virtual != null) return width;
		WindowFramebuffer fb = window.framebuffer;
		return fb != null ? fb.getWidth() : 0;
	}

	private int bufHeight() {
		if(virtual != null) return height;
		WindowFramebuffer fb = window.framebuffer;
		return fb != null ? fb.getHeight() : 0;
	}

	private int bufXOff() {
		if(virtual != null) return 0;
		WindowFramebuffer fb = window.framebuffer;
		return fb != null ? fb.getXOff() : 0;
	}

	private int bufYOff() {
		if(virtual != null) return 0;
		WindowFramebuffer fb = window.framebuffer;
		return fb != null ? fb.getYOff() : 0;
	}

	private int geomX() {
		return window.geometry != null ? window.geometry.x() : 0;
	}

	private int geomY() {
		return window.geometry != null ? window.geometry.y() : 0;
	}

	private int geomW() {
		return window.geometry != null ? window.geometry.width() : 0;
	}

	private int geomH() {
		return window.geometry != null ? window.geometry.height() : 0;
	}

	/**
	 * v1.6.6 裁切纯函数（可单测）：xdg geometry 矩形 → 整 buffer 归一化 UV 矩形
	 * [u0,v0,u1,v1]（含 framebuffer xoff/yoff 偏移）。矩形非法（w/h≤0）、
	 * 部分越出 buffer 或 buffer 无效 → null（调用方回退整 buffer 旧路径）。
	 * 虚窗口 geometry 与 buffer 重合且偏移 0 → 0,0,1,1（裁切为 no-op）。
	 */
	static @Nullable float[] geometryCropUv(int geometryX, int geometryY, int geometryW, int geometryH,
			int fbXOff, int fbYOff, int bufferWidth, int bufferHeight) {
		if(geometryW <= 0 || geometryH <= 0 || bufferWidth <= 0 || bufferHeight <= 0) return null;
		long px = (long) geometryX + (long) fbXOff;
		long py = (long) geometryY + (long) fbYOff;
		if(px < 0L || py < 0L) return null;
		if(px + geometryW > bufferWidth || py + geometryH > bufferHeight) return null;
		return new float[] {
			(float) (px / (double) bufferWidth),
			(float) (py / (double) bufferHeight),
			(float) ((px + geometryW) / (double) bufferWidth),
			(float) ((py + geometryH) / (double) bufferHeight)
		};
	}

	/**
	 * v1.6.7 纯函数：逻辑显示像素坐标 → 实际 geometry 像素坐标（按轴缩放
	 * sx = geomW / displayW、sy = geomH / displayH）。无覆盖时 displaySize ==
	 * geometrySize → 恒等；尺寸 ≤0 防御性原样返回（不放大/不除零）。
	 */
	static double logicalToGeometry(double logical, int displaySize, int geometrySize) {
		if(displaySize <= 0 || geometrySize <= 0) return logical;
		return logical * geometrySize / (double) displaySize;
	}

	/** v1.6.7 纯函数：geometry 像素坐标 → 逻辑显示像素坐标（logicalToGeometry 逆）。 */
	static double geometryToLogical(double geometry, int displaySize, int geometrySize) {
		if(displaySize <= 0 || geometrySize <= 0) return geometry;
		return geometry * displaySize / (double) geometrySize;
	}

	/**
	 * v1.6.7 纯函数：逻辑覆盖生效时的 geometry 尺寸弧帧。center 位于逻辑显示
	 * 中心（相对 geometry 原点 = localX*width/2 + localY*height/2），弧宽/高 =
	 * localX/localY 按逻辑像素尺寸缩放后的世界长度；经 ArcFrame.anchored 做
	 * 既有矢高等距后移。渲染与命中共用同一帧（u/v ∈[0,1] 即逻辑显示 px）。
	 */
	static WindowSurfaceGeometry.ArcFrame logicalArcFrame(Vec3 localX, Vec3 localY, Vec3 normal, Vec3 down,
			int displayWidth, int displayHeight, double curveAngle) {
		Vec3 center = localX.scale(displayWidth / 2.0).add(localY.scale(displayHeight / 2.0));
		return WindowSurfaceGeometry.ArcFrame.anchored(center, normal, down,
				localX.scale(displayWidth).length(), localY.scale(displayHeight).length(), curveAngle);
	}
	
	public void render(LevelRenderContext ctx) {
		// 上游 d2047ca：单轴吸附（snapActive）时绘制红色十字轴线指引
		if(WaylandCraft.instance.pointerGrabs.activeExclusiveGrab() instanceof MoveGrab grab && grab.window == this && grab.snapActive) {
			Vec3 axisCameraPos = ctx.levelState().cameraRenderState.pos;
			PoseStack axisPose = ctx.poseStack();
			axisPose.pushPose();
			axisPose.translate(axisCameraPos.scale(-1));
			Vec3 points[];
			points = new Vec3[] {
					grab.initialPivot.add(right().scale(10)),
					grab.initialPivot.add(right().scale(-10)),
			};
			RenderUtils.renderLineStrip(axisPose, ctx.submitNodeCollector(), points, ARGB.color(255, 0, 0), 2.0f);
			points = new Vec3[] {
					grab.initialPivot.add(down().scale(10)),
					grab.initialPivot.add(down().scale(-10)),
			};
			RenderUtils.renderLineStrip(axisPose, ctx.submitNodeCollector(), points, ARGB.color(255, 0, 0), 2.0f);
			axisPose.popPose();
		}

		if(virtual != null) {
			renderVirtual(ctx);
			return;
		}
		if(window.framebuffer == null) return;
		updateGeometry();
		boolean logicalOverride = logicalOverrideActive();
		
		int xoff = window.framebuffer.getXOff();
		int yoff = window.framebuffer.getYOff();
		int bufWidth = window.framebuffer.getWidth();
		int bufHeight = window.framebuffer.getHeight();
		int geomX = geomX();
		int geomY = geomY();
		int geomW = geomW();
		int geomH = geomH();
		// v1.6.6 裁切：geometry 矩形完整落在 buffer 内时只画 geometry 区域，裁掉
		// CSD 阴影边框；否则回退旧整 buffer 路径（不变式）。
		float[] cropUv = geometryCropUv(geomX, geomY, geomW, geomH, xoff, yoff, bufWidth, bufHeight);
		
		Vec3 localX = localX();
		Vec3 localY = localY();
		
		Vec3 cameraPos = ctx.levelState().cameraRenderState.pos;
		Vec3 originRel = origin().subtract(cameraPos);
		
		Vec3 bufOffset = localX.scale(-xoff - geomX).add(localY.scale(-yoff - geomY));
		
		Vec3 tl = bufOffset;
		Vec3 bl = bufOffset.add(localY.scale(bufHeight));
		Vec3 br = bl.add(localX.scale(bufWidth));
		Vec3 tr = tl.add(localX.scale(bufWidth));
		
		PoseStack poseStack = ctx.poseStack();
		poseStack.pushPose();
		poseStack.translate(originRel.x, originRel.y, originRel.z);
		// v1.6 曲面/直屏：角度>0 时把表面弯成竖直圆柱内凹弧（IMAX 式）；
		// 0 走原四边形路径，逐值不变。
		// v1.6.1（报障#4）：曲面只作用核心窗口（键盘捕获→hover→布局序号 1），
		// 非核心窗此处角度恒为 0——逐值等价 flat 路径（红线）。
		// v1.6.2（报障①）：弧参数收敛到 arcFrameOriginRelative（与命中还原、IME
		// 候选贴弧同一定义）；flat 分支原样（红线：angle=0/无缓冲逐值走旧路径）。
		// v1.6.3（曲面显示舒适度）：弧锚在该处已做矢高等距后移（边缘钉回原
		// 平面位、不再前怼放大），render 只消费 frame——渲染/命中自动同弧。
		WindowSurfaceGeometry.ArcFrame arc = arcFrameOriginRelative();
		if(arc != null) {
			if(cropUv != null && logicalOverride) {
				// v1.6.7 逻辑分辨率缩放 + 裁切：弧帧已是逻辑显示尺寸（整弧 0..1），
				// 纹理 UV 映射到 geometry 子矩形（geometry 内容铺满整条逻辑弧）。
				RenderUtils.renderFramebufferCurvedFullArc(window.framebuffer, poseStack, ctx.submitNodeCollector(), true,
						arc.center(), arc.normal(), arc.down(), arc.width(), arc.height(), arc.angleDeg(),
						cropUv[0], cropUv[1], cropUv[2], cropUv[3]);
			}
			else if(cropUv != null) {
				// v1.6.6 曲面裁切：整窗弧同一圆柱上只渲染 geometry 参数子弧窗口，
				// 纹理 UV 重映射到 geometry 子矩形（命中/IME 整窗口径不变）。
				RenderUtils.renderFramebufferCurved(window.framebuffer, poseStack, ctx.submitNodeCollector(), true,
						arc.center(), arc.normal(), arc.down(), arc.width(), arc.height(), arc.angleDeg(),
						cropUv[0], cropUv[1], cropUv[2], cropUv[3]);
			}
			else {
				RenderUtils.renderFramebufferCurved(window.framebuffer, poseStack, ctx.submitNodeCollector(), true,
						arc.center(), arc.normal(), arc.down(), arc.width(), arc.height(), arc.angleDeg());
			}
		}
		else if(cropUv != null) {
			// v1.6.6 直屏裁切 / v1.6.7 逻辑覆盖：geometry 内容铺满显示矩形
			// （origin 即 geometry 左上角，width/height 覆盖时为逻辑目标，否则=geom）
			Vec3 gtl = Vec3.ZERO;
			Vec3 gbl = localY.scale(height);
			Vec3 gbr = gbl.add(localX.scale(width));
			Vec3 gtr = gtl.add(localX.scale(width));
			RenderUtils.renderFramebuffer(window.framebuffer, poseStack, ctx.submitNodeCollector(), true,
					gtl, gbl, gbr, gtr, cropUv[0], cropUv[1], cropUv[2], cropUv[3]);
		}
		else if(logicalOverride) {
			// v1.6.7 逻辑覆盖且无有效裁切：整 buffer 缩放到逻辑显示矩形（全 UV）
			Vec3 gtl = Vec3.ZERO;
			Vec3 gbl = localY.scale(height);
			Vec3 gbr = gbl.add(localX.scale(width));
			Vec3 gtr = gtl.add(localX.scale(width));
			RenderUtils.renderFramebuffer(window.framebuffer, poseStack, ctx.submitNodeCollector(), true,
					gtl, gbl, gbr, gtr);
		}
		else {
			RenderUtils.renderFramebuffer(window.framebuffer, poseStack, ctx.submitNodeCollector(), true, tl, bl, br, tr);
		}
		poseStack.popPose();
	}

	/**
	 * v1.6.6：虚拟捕获窗渲染——与普通本地窗同一世界平面（pose 移到 geometry 原点，
	 * localX/localY 含 pixelScale×viewScale），纹理为 RemoteWindowRenderer 帧
	 * （top-down 行序 → flipV=false，本地式方向）。直屏走 renderWindowTexture，
	 * 曲面走 renderWindowTextureCurved（几何/buffer 重合，无裁切）。
	 */
	private void renderVirtual(LevelRenderContext ctx) {
		if(virtual == null || !virtual.isAlive()) return;
		updateGeometry();
		Identifier texture = virtual.textureLocation();
		if(texture == null) return;
		int w = width;
		int h = height;
		if(w <= 0 || h <= 0) return;

		Vec3 localX = localX();
		Vec3 localY = localY();
		Vec3 cameraPos = ctx.levelState().cameraRenderState.pos;
		Vec3 originRel = origin().subtract(cameraPos);

		PoseStack poseStack = ctx.poseStack();
		poseStack.pushPose();
		poseStack.translate(originRel.x, originRel.y, originRel.z);

		double curveAngle = curveAngle();
		if(curveAngle > 0) {
			double widthWorld = localX.scale(w).length();
			Vec3 center = WindowSurfaceGeometry.equidistantAnchor(
					localX.scale(w / 2.0).add(localY.scale(h / 2.0)),
					normal(), widthWorld, curveAngle);
			RenderUtils.renderWindowTextureCurved(texture, poseStack, ctx.submitNodeCollector(), true, false,
					center, normal(), down(), widthWorld, localY.scale(h).length(), curveAngle);
		}
		else {
			Vec3 tl = Vec3.ZERO;
			Vec3 bl = localY.scale(h);
			Vec3 br = bl.add(localX.scale(w));
			Vec3 tr = tl.add(localX.scale(w));
			RenderUtils.renderWindowTexture(texture, poseStack, ctx.submitNodeCollector(), true, false, tl, bl, br, tr);
		}
		poseStack.popPose();
	}

	/**
	 * 本窗当前生效的弧参数（v1.6.2，center 为 **geometry 原点相对**坐标——与
	 * render 的 pose 平移系一致；IME 候选贴弧与窗口内容共用）。null = 曲面角 ≤0、
	 * 无有效 framebuffer、buffer 尺寸 ≤0：调用方必须回退平面路径（红线语义与
	 * v1.6.1 的 `curveAngle > 0 && bufWidth > 0 && bufHeight > 0` 门一致）。
	 *
	 * 锚与尺寸按 **buffer 面**（渲染 quad 铺 buffer 而非 geometry：xoff/yoff 偏移、
	 * 尺寸可不同），u 分数以 buffer 宽为分母——intersectCurved 的还原式与
	 * ImeCandidateLayout 的 rect→弧参数换算都以此为唯一口径。
	 * v1.6.7：逻辑覆盖生效时改为 **geometry 逻辑显示帧**（center=显示中心、
	 * 宽/高=localX/localY 按逻辑尺寸缩放），渲染整弧 0..1 + 纹理 UV geometry
	 * 裁切、命中 u/v ∈[0,1] → 逻辑显示 px；未覆盖/虚拟窗仍走上段 buffer 帧。
	 *
	 * <p>v1.6.3（报障「曲面显示怪异」根治）：这里走 {@code ArcFrame.anchored}
	 * 而非规范构造器——center 被沿 −normal（远离观看者）后移一个矢高
	 * s=R(1−cos θ/2)，弧边缘钉回原平面位（不再比中心近→不再透视放大），
	 * 弧上各点对轴上位等距。生产施加处仅此一处（本方法 + SharedWindowDisplay
	 * 观众侧同款门），{@code arcFrameWorld} 的 {@code translated} 与所有下游
	 * （render 带、hitArc 命中、候选 stripWindow）消费已后移的锚、零二次施加。
	 * 命中/注入 payload 口径（u 线性于弧长）不受影响：后移是世界系刚体平移。
	 * flat（curveAngle ≤ 0）在上方 gate 即返回 null，逐值红线不动。
	 */
	public @Nullable WindowSurfaceGeometry.ArcFrame arcFrameOriginRelative() {
		double curveAngle = curveAngle();
		if(curveAngle <= 0) return null;
		if(virtual != null) {
			// 虚拟捕获窗：geometry==buffer、无偏移；尺寸取当前虚拟几何
			int vw = virtual.width();
			int vh = virtual.height();
			if(vw <= 0 || vh <= 0) return null;
			Vec3 localX = localX();
			Vec3 localY = localY();
			Vec3 center = localX.scale(vw / 2.0).add(localY.scale(vh / 2.0));
			return WindowSurfaceGeometry.ArcFrame.anchored(center, normal(), down(),
					localX.scale(vw).length(), localY.scale(vh).length(), curveAngle);
		}
		WindowFramebuffer fb = window.framebuffer;
		if(fb == null || !fb.isValid()) return null;
		if(logicalOverrideActive()) {
			return logicalArcFrame(localX(), localY(), normal(), down(), width, height, curveAngle);
		}
		int bufWidth = fb.getWidth();
		int bufHeight = fb.getHeight();
		if(bufWidth <= 0 || bufHeight <= 0) return null;
		Vec3 localX = localX();
		Vec3 localY = localY();
		Vec3 bufOffset = localX.scale(-fb.getXOff() - geomX()).add(localY.scale(-fb.getYOff() - geomY()));
		Vec3 center = bufOffset.add(localX.scale(bufWidth / 2.0)).add(localY.scale(bufHeight / 2.0));
		return WindowSurfaceGeometry.ArcFrame.anchored(center, normal(), down(),
				localX.scale(bufWidth).length(), localY.scale(bufHeight).length(), curveAngle);
	}

	/** 世界绝对系版本（intersect 链用）：center 加 origin 平移，其余同。 */
	private @Nullable WindowSurfaceGeometry.ArcFrame arcFrameWorld() {
		WindowSurfaceGeometry.ArcFrame rel = arcFrameOriginRelative();
		return rel == null ? null : rel.translated(origin());
	}
	
	/* Transform absolute world coordinates to surface-local pixel coordinates relative to toplevel (0, 0)
	 *
	 * The resulting vector is the (x, y) pixel location and the z value is the block distance normal to the plane.
	 */
	public Vec3 worldToLocal(Vec3 in) {
		return getPlane().worldToLocal(in);
	}
	
	/**
	 * 本窗当前曲面角（v1.6.1）：曲面归属窗=settings 角，其余/instance 缺失=0。
	 * 渲染与命中必须同读这一个门（IME 候选锚定共用同一平面局部系），杜绝
	 * "画面弯了命中还走平面"的分叉。
	 */
	double curveAngle() {
		WaylandCraft w = WaylandCraft.instance;
		return w != null ? w.screenCurveAngleFor(this) : 0.0;
	}

	/* Perform ray-window plane intersection
	 * `dir` must be normalized.
	 */
	public @Nullable DisplayHitResult intersect(Vec3 pos, Vec3 dir) {
		// v1.6.6：虚拟捕获窗无 surface 树；命中前同步 geometry（size 变更后一致）
		if(virtual != null) {
			if(!virtual.isAlive()) return null;
			updateGeometry();
			if(width <= 0 || height <= 0) return null;
		}
		// v1.6 曲面：命中只替换「射线→平面局部坐标」一步（hitArc 的 u 还原
		// u·width 等价平面坐标），geometryLocal→surface 行走/subpos/注入链
		// 零改动。弧未命中（角度带/高度带外、无缓冲）回落原平面路径——保留
		// 「命中平面但未命中 surface」的 miss 结果语义，snap/resize 链不断。
		double curveAngle = curveAngle();
		if(curveAngle > 0) {
			// v1.6.2：弧锚/尺寸/角度由 arcFrameWorld 单点解析（与 render、IME 候选
			// 命中共用同一对象）；此处 gate 仅决定是否尝试弧路径（与旧逐值一致）。
			DisplayHitResult curved = intersectCurved(pos, dir);
			if(curved != null) return curved;
		}

		WorldPlane.Intersection intersection = getPlane().intersect(pos, dir);
		if(intersection == null) return null;
		return hitResult(intersection.world(), intersection.local(), intersection.dist());
	}

	/**
	 * 射线 → **展开系（unwrapped）平面局部 px**（v1.6.2 报障①，IME 候选命中用）：
	 * 候选 rect 定义在展开系（positionWorldPopup 的产物），命中必须与候选渲染
	 * 同一坐标链——曲面激活时走窗口自己的 intersectCurved 同一条弧还原（hitArc →
	 * u·buf 反解，intersect 正变换共用），弧外/角度 0/无缓冲回落平面相交。
	 * flat（curveAngle=0，`/wl screen 0` 红线）时逐值等价
	 * `getPlane().intersect(pos, dir).local()`（旧 ImeCandidateWorld 实现）。
	 * 返回 (x, y, z)：x/y 为 **实际 geometry 像素口径**（几何原点局部 px，与
	 * DisplayHitResult.geometryLocal 一致；v1.6.7 逻辑覆盖时先按逻辑显示空间
	 * 求交/反解，再按 geom/display 缩放回 geometry px），z 为沿法线的有符号
	 * 距离（平面版与 WorldPlane.local 同口径）。无交点 → null。
	 */
	public @Nullable Vec3 intersectUnwrappedLocal(Vec3 pos, Vec3 dir) {
		WindowSurfaceGeometry.ArcHit arc = arcHit(pos, dir);
		if(arc != null) {
			Vec3 displayLocal = arcDisplayLocal(arc);
			Vec3 local = logicalDisplayToGeometry(displayLocal);
			return new Vec3(local.x(), local.y(), arc.world().subtract(origin()).dot(normal()));
		}
		WorldPlane.Intersection intersection = getPlane().intersect(pos, dir);
		return intersection == null ? null : logicalDisplayToGeometry(intersection.local());
	}

	/**
	 * 射线∩本窗弧面（弧未激活/无缓冲/带外 → null）。v1.6.2：intersectCurved 与
	 * intersectUnwrappedLocal 共用，弧锚/尺寸只从 arcFrameWorld 出一处。
	 */
	private @Nullable WindowSurfaceGeometry.ArcHit arcHit(Vec3 pos, Vec3 dir) {
		WindowSurfaceGeometry.ArcFrame frame = arcFrameWorld();
		if(frame == null) return null;
		return WindowSurfaceGeometry.hitArc(pos, dir, frame.center(), frame.normal(), frame.down(),
				frame.width(), frame.height(), frame.angleDeg());
	}

	/**
	 * v1.6.7：弧命中 → **逻辑显示局部 px**（z 占位 0，调用方补深度）。
	 * 逻辑覆盖生效时弧帧是 geometry 逻辑尺寸帧，u/v ∈[0,1] 直接映射到
	 * (u·width, v·height)（width/height 为逻辑目标，随后 hitResult 统一换算回
	 * geometry px）；未覆盖时保持旧还原式：图像像素 q = u·bufWidth（u 线性于
	 * 弧长）；帧 A/B 关系 q = g + geomOff + fbOff（WindowAimMap）→
	 * g = q − geomOff − fbOff——换算收口
	 * WindowSurfaceGeometry.imageFractionToPlaneLocal（与候选 rect→弧参数映射
	 * 互逆，杜绝渲染/命中两套算术漂移）。
	 */
	private Vec3 arcDisplayLocal(WindowSurfaceGeometry.ArcHit arc) {
		if(logicalOverrideActive()) {
			return new Vec3(arc.u() * width, arc.v() * height, 0);
		}
		int xoff = bufXOff();
		int yoff = bufYOff();
		int bufWidth = bufWidth();
		int bufHeight = bufHeight();
		return new Vec3(
				WindowSurfaceGeometry.imageFractionToPlaneLocal(arc.u(), geomX(), xoff, bufWidth),
				WindowSurfaceGeometry.imageFractionToPlaneLocal(arc.v(), geomY(), yoff, bufHeight),
				0);
	}

	/** v1.6.7：逻辑显示局部坐标 → 实际 geometry 像素坐标（虚拟窗/无覆盖恒等）。 */
	private Vec3 logicalDisplayToGeometry(Vec3 displayLocal) {
		if(virtual != null) return displayLocal;
		return new Vec3(
				logicalToGeometry(displayLocal.x(), width, geomW()),
				logicalToGeometry(displayLocal.y(), height, geomH()),
				displayLocal.z());
	}

	/**
	 * 曲面命中：射线∩竖直圆柱弧（与 render 的 quad 带同锚同尺寸），把命中
	 * 还原成逻辑显示局部坐标后交 hitResult 统一校验/换算 geometryLocal，再走
	 * 同一条 surface 链。窗口无有效 framebuffer（未渲染弧面）时返回 null 交给
	 * 平面路径。
	 */
	private @Nullable DisplayHitResult intersectCurved(Vec3 pos, Vec3 dir) {
		WindowSurfaceGeometry.ArcHit arc = arcHit(pos, dir);
		if(arc == null) return null;
		Vec3 displayLocal = arcDisplayLocal(arc);
		Vec3 local = new Vec3(displayLocal.x(), displayLocal.y(), arc.world().subtract(origin()).dot(normal()));
		return hitResult(arc.world(), local, arc.dist());
	}

	/**
	 * 逻辑显示局部坐标（[0,width]×[0,height]）→ surface 行走/注入换算
	 * （本地 flat 与 curved 共用）。
	 * v1.6.7：先按逻辑显示尺寸校验，再按 sx=geomW/width、sy=geomH/height 换算
	 * 回实际 geometry 像素口径（DisplayHitResult.geometryLocal / localCoords
	 * 及下游 WindowAimMap、IME、cursor/aimmap 日志口径不变）。
	 */
	private DisplayHitResult hitResult(Vec3 hitPos, Vec3 displayLocal, double dist) {
		if(width <= 0 || height <= 0) return null;
		if(!WindowAimMap.within(displayLocal.x(), width) || !WindowAimMap.within(displayLocal.y(), height)) return null;
		// v1.6.6：虚拟捕获窗没有 surface 树——直接按 geometry 矩形 [0,width]×[0,height]
		// 判命中；surface=null / surfaceLocalRelative=null（只读交互，不注入），
		// DisplayHitResult.isMiss() 对虚拟窗按 target.isVirtualCapture() 返回 false。
		if(virtual != null) {
			return new DisplayHitResult(this, null, hitPos, displayLocal, displayLocal, null, dist);
		}
		Vec3 geometryLocal = logicalDisplayToGeometry(displayLocal);
		// Change from relative to geometry origin (our plane local) to surface-local coords
		Vec3 localCoords = geometryLocal.add(geomX(), geomY(), 0);

		WLCSurface hitSurface = null;
		Vec3 localCoordsRelative = null;

		// v1.4.6（用户反馈"点击还是 Minecraft 十字架，不是自适应模拟鼠标"）：
		// 命中测试从 updateSurfaceTree 返回的 lastChild 起沿 prevChild 回溯。
		// 该链任何一次断裂/未建立（首帧、树重建、瞬时异常后的幂等重扫）都会让
		// 循环体一次都不执行 → hitSurface 恒 null → enter/motion/button/scroll
		// 全链路死——画面却照常显示（渲染走 root 直取），症状即"看得见点不着"。
		// 兜底：链缺失时直接用 root surface 做命中（root 永远存在且合法）。
		WLCSurface walk = window.getSurfaceTreeLast();
		if(walk == null) walk = window.getSurfaceTree();

		for(WLCSurface surface = walk; surface != null; surface = surface.getPrevChild()) {
			// 缺陷 3（v1.5.5）：换算收敛到共享纯函数 WindowAimMap（本地与观众
			// 同一口径）——(geometryLocal + geomOff − subpos)/inputScale：
			// 整数 buffer_scale 应用的 width 是物理 px，客户端 motion 坐标是逻辑
			// px，不除 scale 即"命中点与画面所指有偏差"的乘性来源；viewporter
			// （fractional scale）应用 inputScale=1，与 v1.5.4 逐值一致。
			double scale = surface.inputScale();
			Vec3 rel = new Vec3(
					WindowAimMap.fromGeometry(geometryLocal.x(), window.geometry.x(), surface.xSubpos, scale),
					WindowAimMap.fromGeometry(geometryLocal.y(), window.geometry.y(), surface.ySubpos, scale),
					localCoords.z());

			// 命中边界用**逻辑**尺寸（物理 width()/k）——旧代码拿物理尺寸当逻辑
			// 边界，scale≠1 时命中域被放大 k 倍。
			double width = surface.logicalWidth();
			double height = surface.logicalHeight();

			// 同理兜底：surface 尚无 buffer（首帧前/暴毙）时用窗口几何尺寸判命中，
			// 不再静默拒绝一切点击（geometry 本就是逻辑 px）。
			if(width <= 0 || height <= 0) {
				var wg = window.geometry;
				if(wg != null && wg.width() > 0 && wg.height() > 0) {
					width = wg.width();
					height = wg.height();
				}
			}

			if(!WindowAimMap.within(rel.x, width) || !WindowAimMap.within(rel.y, height)) {
				continue;
			}

			// 输入区域检查仅在 native 句柄有效时有意义（句柄 0 恒 false 会掐死整窗）；
			// region 与 rel 同为逻辑 px 口径（缺陷 3 修复后一致）。
			boolean inRegion = !surface.isAlive()
					|| WaylandCraft.instance.bridge.inputRegionContains(surface, rel.x, rel.y);
			if(inRegion) {
				hitSurface = surface;
				localCoordsRelative = rel;
				break;
			}
		}

		return new DisplayHitResult(this, hitSurface, hitPos, geometryLocal, localCoords, localCoordsRelative, dist);
	}

	public void adjustAnchorDistance(double delta) {
		this.anchorDistance = Math.clamp(this.anchorDistance + delta * 0.1d, 0.5d, 20d);
	}
	
	/**
	 * 调整窗口朝向（绕世界 Y 轴旋转，保持竖直）
	 * 窗口始终垂直放置：法线在水平面内，down 恒为 (0,-1,0)。
	 * @param angleDelta 弧度增量
	 */
	public void rotateBy(double angleDelta) {
		double cos = Math.cos(angleDelta);
		double sin = Math.sin(angleDelta);
		double nx = normal.x * cos + normal.z * sin;
		double nz = -normal.x * sin + normal.z * cos;
		this.normal = new Vec3(nx, 0, nz).normalize();
		this.down = new Vec3(0, -1, 0);
	}
	
	/**
	 * 当前朝向角（度，绕世界 Y 轴）。
	 * 与 rotateBy 的旋转约定一致：0° = 朝 +Z，90° = 朝 +X，180° = 朝 -Z，-90° = 朝 -X。
	 */
	public double yawDegrees() {
		return Math.toDegrees(Math.atan2(normal.x, normal.z));
	}
	
	/**
	 * 设置朝向角（度，绕世界 Y 轴，保持竖直）。
	 * @param degrees 0 = 朝 +Z，90 = 朝 +X（正值对应 rotateBy 的正方向）
	 */
	public void rotateToYawDegrees(double degrees) {
		double rad = Math.toRadians(degrees);
		this.normal = new Vec3(Math.sin(rad), 0, Math.cos(rad));
		this.down = new Vec3(0, -1, 0);
	}
	
	/**
	 * 垂直约束：窗口始终竖直放置（法线水平、down=(0,-1,0)），
	 * 且窗口底部不低于该位置地面之上 GROUND_CLEARANCE 格。
	 */
	public void clampVertical() {
		// 1. 法线水平化（竖直轴固定）
		Vec3 horiz = new Vec3(normal.x, 0, normal.z);
		if(horiz.lengthSqr() < 1e-6) horiz = new Vec3(0, 0, 1);
		this.normal = horiz.normalize();
		this.down = new Vec3(0, -1, 0);

		// 2. 高度约束：窗口底部 >= 地面 + GROUND_CLEARANCE
		Minecraft mc = Minecraft.getInstance();
		if(mc.level != null) {
			int groundY = mc.level.getHeight(Heightmap.Types.MOTION_BLOCKING, (int) Math.floor(pivot.x), (int) Math.floor(pivot.z));
			double halfHeight = (height / 2.0) * pixelScale() * viewScale;
			double minY = groundY + GROUND_CLEARANCE + halfHeight;
			if(pivot.y < minY) pivot = new Vec3(pivot.x, minY, pivot.z);
		}
	}
	
	/**
	 * 窗口分辨率变化后自动重新执行垂直钳制。
	 * 需要在 updateGeometry() 之后调用；仅当尺寸发生变化时才触发，
	 * 避免每帧重复钳制、也避免干扰贴天花板等非垂直摆放。
	 */
	public void clampIfResized() {
		int geometryWidth = geomW();
		int geometryHeight = geomH();
		if(width != lastClampWidth || height != lastClampHeight
				|| logicalWidth != lastClampLogicalWidth || logicalHeight != lastClampLogicalHeight
				|| geometryWidth != lastClampGeometryWidth || geometryHeight != lastClampGeometryHeight) {
			lastClampWidth = width;
			lastClampHeight = height;
			lastClampLogicalWidth = logicalWidth;
			lastClampLogicalHeight = logicalHeight;
			lastClampGeometryWidth = geometryWidth;
			lastClampGeometryHeight = geometryHeight;
			clampVertical();
		}
	}
	
	/**
	 * 调整视觉缩放
	 */
	public void adjustScale(double delta) {
		this.viewScale = Math.clamp(this.viewScale + delta * 0.05d, 0.2d, 5.0d);
	}
	
	public void anchorToPosView(Vec3 pos, Vec3 look, Vec3 up) {
		this.pivot = pos.add(look.scale(this.anchorDistance));
		this.rotate(look.reverse(), up.reverse());
	}
	
	public void anchorToCamera(Camera camera) {
		anchorToPosView(camera.position(), new Vec3(camera.forwardVector()), new Vec3(camera.upVector()));
	}
	
	public void anchorToEntity(Entity entity) {
		anchorToPosView(WaylandCraftUtils.getPosition(entity), WaylandCraftUtils.getLookVector(entity), WaylandCraftUtils.getUpVector(entity));
	}
	
	public void doGrabMove(Vec3 pos, Vec3 view, Vec3 up, float yRot) {
		this.anchorToPosView(pos, view, up);
		this.clampVertical();
		
		boolean modDown = InputConstants.isKeyDown(Minecraft.getInstance().getWindow(), GLFW.GLFW_KEY_LEFT_ALT);
		boolean ctrlDown = InputConstants.isKeyDown(Minecraft.getInstance().getWindow(), GLFW.GLFW_KEY_LEFT_CONTROL);
		if(modDown) {
			this.tryAttachWalls(pos, view, yRot, ctrlDown);
		}
		else if(ctrlDown) {
			this.trySnapToOtherWindows(pos, view);
		}
		
		this.clampVertical();
	}
	
	public void tryAttachWalls(Vec3 pos, Vec3 view, float yRot, boolean snap) {
		BlockHitResult hitResult = Minecraft.getInstance().level.clip(new ClipContext(pos, pos.add(view.scale(32.0)), ClipContext.Block.VISUAL, ClipContext.Fluid.NONE, Minecraft.getInstance().player));
		if(hitResult.getType() != HitResult.Type.BLOCK) return;
		
		Direction blockNormal = hitResult.getDirection();
		Direction viewDirection = Direction.fromYRot(yRot);
		
		this.pivot = hitResult.getLocation().add(blockNormal.getUnitVec3().scale(0.03));
		
		Vec3 normal = blockNormal.getUnitVec3();
		Vec3 down;
		
		if(snap) {
			double centerX = (double) Math.round(pivot.x * 2) / 2;
			double centerY = (double) Math.round(pivot.y * 2) / 2;
			double centerZ = (double) Math.round(pivot.z * 2) / 2;
			
			if(blockNormal.getAxis().equals(Axis.X)) {
				this.pivot = new Vec3(pivot.x, centerY, centerZ);
			}
			else if(blockNormal.getAxis().equals(Axis.Y)) {
				this.pivot = new Vec3(centerX, pivot.y, centerZ);
			}
			else if(blockNormal.getAxis().equals(Axis.Z)) {
				this.pivot = new Vec3(centerX, centerY, pivot.z);
			}
			
			Direction downDirection = Direction.DOWN;
			if(blockNormal.equals(Direction.UP)) {
				downDirection = viewDirection.getOpposite();
			}
			else if(blockNormal.equals(Direction.DOWN)) {
				downDirection = viewDirection;
			}
			down = downDirection.getUnitVec3();
		}
		else {
			if(blockNormal.getAxis() == Axis.Y) {
				down = new Vec3(-Mth.sin(yRot * Mth.DEG_TO_RAD), 0, Mth.cos(yRot * Mth.DEG_TO_RAD));
				down = down.scale(-blockNormal.getStepY());
			}
			else {
				down = new Vec3(0, -1, 0);
			}
		}
		
		this.rotate(normal, down);
	}
	
	public void trySnapToOtherWindows(Vec3 pos, Vec3 view) {
		for(WindowDisplay display : WaylandCraft.instance.displays) {
			if(display == this) continue;
			if(!(display.window instanceof WLCToplevel)) continue;
			
			DisplayHitResult result = display.intersect(pos, view);
			if(result == null) continue;
			
			double gx = result.geometryLocal.x();
			double gy = result.geometryLocal.y();
			
			double w = display.width;
			double h = display.height;
			
			double cx = gx - w / 2;
			double cy = gy - h / 2;
			
			final double snapDistInner = Math.min(w / 2, h / 2) * 0.75;
			final double snapDistOuter = 300;
			final double snapDistInnerCorner = 100;
			final double margin = 30;
			
			double dx = Math.abs(cx) - w / 2;
			double dy = Math.abs(cy) - h / 2;
			
			boolean snapXCorner = dx > -snapDistInnerCorner && dx < snapDistOuter;
			boolean snapYCorner = dy > -snapDistInnerCorner && dy < snapDistOuter;
			
			// Corner snapping
			if(snapXCorner && snapYCorner) {
				rotate(display.normal(), display.down());
				Vec3 wx = display.localX().scale(cx < 0 ? -width - margin : w + margin);
				Vec3 wy = display.localY().scale(cy < 0 ? -height - margin : h + margin);
				moveOrigin(display.origin().add(wx).add(wy));
				return;
			}
			
			boolean snapX = dx < snapDistOuter && dx > -snapDistInner;
			boolean snapY = dy < snapDistOuter && dy > -snapDistInner;
			
			// Top / bottom edge snapping
			if(snapY && gx >= 0 && gx <= w) {
				rotate(display.normal(), display.down());
				pivot = display.pivot.add(display.localY().scale(Math.signum(cy) * (height / 2 + h / 2 + margin)));
				return;
			}
			
			// Left / right edge snapping
			if(snapX && gy >= 0 && gy <= h) {
				rotate(display.normal(), display.down());
				pivot = display.pivot.add(display.localX().scale(Math.signum(cx) * (width / 2 + w / 2 + margin)));
				return;
			}
		}
	}
	
	public static class DisplayHitResult {
		
		// WindowDisplay that was raycasted
		public final WindowDisplay target;
		
		// Surface that was hit, if any
		public final @Nullable WLCSurface surface;
		
		// World position
		public final Vec3 position;
		
		// Coordinates relative to window geometry origin
		public final Vec3 geometryLocal;
		
		// Root surface surface-local coordinates
		public final Vec3 surfaceLocalOrigin;
		
		// Surface-local coordinates relative to hit surface. Always guaranteed to not be null, if `surface` is non-null.
		public final @Nullable Vec3 surfaceLocalRelative;
		
		// Calculated distance
		public final double dist;
		
		public DisplayHitResult(WindowDisplay target, WLCSurface surface, Vec3 position, Vec3 geometryLocal, Vec3 surfaceLocalOrigin, Vec3 surfaceLocalRelative, double dist) {
			this.target = target;
			this.surface = surface;
			this.position = position;
			this.geometryLocal = geometryLocal;
			this.surfaceLocalOrigin = surfaceLocalOrigin;
			this.surfaceLocalRelative = surfaceLocalRelative;
			this.dist = dist;
		}
		
		public boolean isMiss() {
			// v1.6.6：虚拟捕获窗本身无 surface（无树可走），geometry 界内命中不是 miss
			return surface == null && !target.isVirtualCapture();
		}
		
		@Override
		public String toString() {
			return "{target=" + target + ", surface=" + surface + ", position=" + position + ", local=" + surfaceLocalOrigin + ", relative=" + surfaceLocalRelative + ", dist=" + dist + "}";
		}
		
	}
	
}
