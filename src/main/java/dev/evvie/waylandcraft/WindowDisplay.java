package dev.evvie.waylandcraft;

import org.jetbrains.annotations.Nullable;
import org.lwjgl.glfw.GLFW;

import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.blaze3d.vertex.PoseStack;

import dev.evvie.waylandcraft.bridge.WLCAbstractWindow;
import dev.evvie.waylandcraft.bridge.WLCSurface;
import dev.evvie.waylandcraft.bridge.WLCToplevel;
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
	
	// 上次触发垂直钳制时的窗口尺寸（用于检测 resize 后重新钳制）
	private int lastClampWidth = -1;
	private int lastClampHeight = -1;
	
	// 窗口底部距地面的最小净空（方块）
	public static final double GROUND_CLEARANCE = 0.4;
	
	// 布局交替序号（核心锚=0，右1=1，左1=2，右2=3，左2=4…，奇右偶左，序号即左右交替位置）。
	// 持久分配：窗口关闭/重开不影响其它窗口序号，新窗口继续按序号递增扩散。
	public int layoutAltIndex = -1;
	
	public WindowDisplay(WLCAbstractWindow window) {
		this.window = window;
		this.updateGeometry();
	}
	
	public boolean isValid() {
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
		return 1.0f / WaylandCraft.instance.settings.getPixelsPerBlock();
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
		width = window.geometry.width();
		height = window.geometry.height();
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

		if(window.framebuffer == null) return;
		updateGeometry();
		
		int xoff = window.framebuffer.getXOff();
		int yoff = window.framebuffer.getYOff();
		int bufWidth = window.framebuffer.getWidth();
		int bufHeight = window.framebuffer.getHeight();
		
		Vec3 localX = localX();
		Vec3 localY = localY();
		
		Vec3 cameraPos = ctx.levelState().cameraRenderState.pos;
		Vec3 originRel = origin().subtract(cameraPos);
		
		Vec3 bufOffset = localX.scale(-xoff - window.geometry.x()).add(localY.scale(-yoff - window.geometry.y()));
		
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
			RenderUtils.renderFramebufferCurved(window.framebuffer, poseStack, ctx.submitNodeCollector(), true,
					arc.center(), arc.normal(), arc.down(), arc.width(), arc.height(), arc.angleDeg());
		}
		else {
			RenderUtils.renderFramebuffer(window.framebuffer, poseStack, ctx.submitNodeCollector(), true, tl, bl, br, tr);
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
		WindowFramebuffer fb = window.framebuffer;
		if(fb == null || !fb.isValid()) return null;
		int bufWidth = fb.getWidth();
		int bufHeight = fb.getHeight();
		if(bufWidth <= 0 || bufHeight <= 0) return null;
		Vec3 localX = localX();
		Vec3 localY = localY();
		Vec3 bufOffset = localX.scale(-fb.getXOff() - window.geometry.x()).add(localY.scale(-fb.getYOff() - window.geometry.y()));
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
	 * 返回 (x, y, z)：x/y 为平面局部 px，z 为沿法线的有符号距离（平面版与
	 * WorldPlane.local 同口径）。无交点 → null。
	 */
	public @Nullable Vec3 intersectUnwrappedLocal(Vec3 pos, Vec3 dir) {
		WindowSurfaceGeometry.ArcHit arc = arcHit(pos, dir);
		if(arc != null) {
			Vec3 local = arcGeometryLocal(arc);
			return new Vec3(local.x(), local.y(), arc.world().subtract(origin()).dot(normal()));
		}
		WorldPlane.Intersection intersection = getPlane().intersect(pos, dir);
		return intersection == null ? null : intersection.local();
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
	 * 弧命中 → 展开系平面局部 (x, y)（z 占位 0，调用方补深度）。
	 * 平面等价还原：图像像素 q = u·bufWidth（u 线性于弧长）；帧 A/B 关系
	 * q = g + geomOff + fbOff（WindowAimMap）→ g = q − geomOff − fbOff——
	 * 换算收口 WindowSurfaceGeometry.imageFractionToPlaneLocal（与候选 rect→弧
	 * 参数映射互逆，杜绝渲染/命中两套算术漂移）。
	 */
	private Vec3 arcGeometryLocal(WindowSurfaceGeometry.ArcHit arc) {
		WindowFramebuffer fb = window.framebuffer;
		int xoff = fb.getXOff();
		int yoff = fb.getYOff();
		int bufWidth = fb.getWidth();
		int bufHeight = fb.getHeight();
		return new Vec3(
				WindowSurfaceGeometry.imageFractionToPlaneLocal(arc.u(), window.geometry.x(), xoff, bufWidth),
				WindowSurfaceGeometry.imageFractionToPlaneLocal(arc.v(), window.geometry.y(), yoff, bufHeight),
				0);
	}

	/**
	 * 曲面命中：射线∩竖直圆柱弧（与 render 的 quad 带同锚同尺寸），把命中
	 * 还原成平面等价 geometryLocal 后走同一条 surface 链。窗口无有效
	 * framebuffer（未渲染弧面）时返回 null 交给平面路径。
	 */
	private @Nullable DisplayHitResult intersectCurved(Vec3 pos, Vec3 dir) {
		WindowSurfaceGeometry.ArcHit arc = arcHit(pos, dir);
		if(arc == null) return null;
		Vec3 flatLocal = arcGeometryLocal(arc);
		Vec3 geometryLocal = new Vec3(flatLocal.x(), flatLocal.y(), arc.world().subtract(origin()).dot(normal()));
		return hitResult(arc.world(), geometryLocal, arc.dist());
	}

	/** 平面等价局部坐标 → surface 行走/注入换算（本地 flat 与 curved 共用）。 */
	private DisplayHitResult hitResult(Vec3 hitPos, Vec3 geometryLocal, double dist) {
		// Change from relative to geometry origin (our plane local) to surface-local coords
		Vec3 localCoords = geometryLocal.add(window.geometry.x(), window.geometry.y(), 0);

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
		if(width != lastClampWidth || height != lastClampHeight) {
			lastClampWidth = width;
			lastClampHeight = height;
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
			return surface == null;
		}
		
		@Override
		public String toString() {
			return "{target=" + target + ", surface=" + surface + ", position=" + position + ", local=" + surfaceLocalOrigin + ", relative=" + surfaceLocalRelative + ", dist=" + dist + "}";
		}
		
	}
	
}
