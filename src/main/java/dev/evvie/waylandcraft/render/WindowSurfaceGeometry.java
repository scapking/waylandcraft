package dev.evvie.waylandcraft.render;

import org.jetbrains.annotations.Nullable;

import net.minecraft.world.phys.Vec3;

/**
 * 曲面/直屏共享纯几何（v1.6）——窗口表面作为「竖直轴圆柱弧」的唯一实现，
 * 渲染（quad 带）与命中（射线→弧）两侧共用，杜绝公式分叉。
 *
 * <h3>物理动机（用户需求）</h3>
 * 大屏平面内容超出视场角，必须转头才看得清两侧。曲面让屏幕边缘向观看者
 * 包绕（影院 IMAX 式内凹弧：圆柱轴竖直、观看者近似位于轴上），在内容像素
 * 宽度不变的前提下把边缘拉进周边视角。
 *
 * <h3>坐标约定（与 WindowDisplay / WorldPlane / RenderUtils 严格一致）</h3>
 * <ul>
 *   <li>{@code normal}：窗口正面法线，<b>指向观看者</b>（anchorToPosView 存
 *     {@code look.reverse()}；RenderUtils 背面 quad 沿 −normal 退 0.01 即
 *     远离观看者，反证正方向朝人）。</li>
 *   <li>{@code down}：窗口向下单位向量；{@code right = normal × down}
 *     （与 WindowDisplay.right() 同式）。</li>
 *   <li>{@code center}：弧锚。本类的弧公式以 center 为弧顶点（a=0 处深度 0）；
 *     <b>v1.6.3 起</b>生产调用方交给公式的 center 是经 {@link #equidistantAnchor}
 *     矢高后移的锚（{@code ArcFrame.anchored} 单点施加）——边缘钉回原平面位、
 *     中心后撤 s，等距补偿见下节。本类纯函数（quadStrip/hitArc/arcPoint）对
 *     给定 center 的几何恒等不变，flat 路径 center 恒为原值。</li>
 *   <li>{@code width/height}：<b>世界单位</b>尺寸（= 像素 × pixelScale ×
 *     viewScale），与 localX()/localY() 的尺度口径一致。</li>
 * </ul>
 *
 * <h3>v1.6.3 等距补偿（矢高后移，用户报障「曲面显示怪异」根治）</h3>
 * 中心锚弧（v1.6.0–1.6.2）把边缘卷向观看者：边缘比中心离相机近 s=R(1−cos θ/2)，
 * 透视放大不均——边缘字变大、向前怼，观感怪异。真实曲面屏的体验基准是弧上
 * 每点到眼睛近似等距，等效做法是把整段弧沿 −normal（远离观看者）刚性后移
 * <b>一个矢高 s</b>：边缘恰好回到原平面四边形的深度（不再比直屏更近→不再
 * 放大），弧上各点对「位于原平面前方 R−s 的轴上位」严格等距（距 ≡ R，同柱
 * 面几何），竖直方向仍不弯。后移是刚体平移：<b>u 线性于弧长的像素口径、
 * 命中还原、注入 payload 数学全部不动</b>——射线求交用世界几何，偏移施加
 * 在世界系锚点上，q = u·W 的展开系换算与矢高无关。θ≤0（flat）偏移恒为 0，
 * 平面逐值红线不受影响；θ 全域（含 90–120° 大角）公式一致，角度上限防御见
 * {@link #clampAngle}（≥180° 圆柱自叠无几何意义，120° 为硬界）。
 *
 * <h3>内凹方向（重要，含对设计稿符号的勘误）</h3>
 * 弧上局部角 a∈[−θ/2, θ/2]（θ=angleDeg 化弧度）的点：
 * <pre>
 *   x(a) = R·sin(a)          沿 right
 *   z(a) = R·(1 − cos(a))    沿 +normal（指向观看者）
 * </pre>
 * 即弧上点相对给定 center 向 +normal（观看者侧）包绕；圆柱轴在
 * center + normal·R（观看者侧）。设计稿写的「沿 −normal 深度」与「边缘向
 * 观看者包绕 / 边缘比中心更近观看者」的意图表述相矛盾——−normal 是远离
 * 观看者方向，会做出外凸（反向）弧。本实现按物理意图取 +normal，测试钉死
 * 方向（WindowSurfaceGeometryTest：同锚系下边缘比中心更近观看者）。
 * <b>v1.6.3</b>：生产锚经 {@link #equidistantAnchor} 先沿 −normal 后移一个
 * 矢高再交给上式——公式不变，锚变了：相对<b>原平面位置</b>边缘深度回到 0、
 * 中心深度 −s（见上节）。「后移方向 = 远离观看者 = 与 LIFT/向相机侧抬升
 * 相反」由 WindowDisplay 传入的 normal 朝向约定（指向观看者）保证。
 * θ→0 为平面极限：depth≡0、x 线性铺满 width、矢高 0——与现行四边形路径
 * 逐值等价（红线测试）；R = width/θ_rad（弧长恒等于内容宽度，纹理不拉伸）。
 *
 * <h3>纹理 u 与命中还原</h3>
 * u 线性于弧长（u = a/θ + 1/2），与图像像素分数 q/W 一致，quad 带按段提交
 * {u0,u1}。hitArc 把射线→弧面命中还原为 (u, v)，调用方以 u·width 还原平面
 * 局部坐标后走既有 WindowAimMap 注入链——曲面是纯视图变换，注入协议与
 * scale/inputScale 口径（v1.5.5）零改动。
 *
 * <h3>已知近似</h3>
 * 观看者位于圆柱之外（站得太近/太侧）时，射线可能先交圆柱外壁：命中仍取
 * 首个落在角度带内的解并按该处面法线（指向轴心=观看者侧）给 dist 定号，
 * 背面入射 dist&lt;0，由既有 hover 过滤剔除——与平面背面语义一致。
 */
public final class WindowSurfaceGeometry {

	private WindowSurfaceGeometry() {}

	/** 最大分段数（每段圆心角 ≤10°，θ=120° 时取满）。 */
	public static final int MAX_SEGMENTS = 12;

	/** 段最小圆心角目标（度）：segments() 公式的分母。 */
	public static final double SEGMENT_TARGET_DEG = 10.0;

	/** 每段占用 double 数：tl.xyz bl.xyz br.xyz tr.xyz u0 u1。 */
	public static final int SEG_STRIDE = 14;
	public static final int SEG_OFF_TL = 0;
	public static final int SEG_OFF_BL = 3;
	public static final int SEG_OFF_BR = 6;
	public static final int SEG_OFF_TR = 9;
	public static final int SEG_OFF_U0 = 12;
	public static final int SEG_OFF_U1 = 13;

	/**
	 * 曲面角硬上限（度）：几何物理边界而非实现偷懒——θ ≥ 180° 时圆柱自叠
	 * （边缘卷过观看者背后，弧面不再是一张"屏幕"），θ 超过 ~120° 后边缘段
	 * 法线显著转向外侧、内容背对中心视线，收益转负。0–120° 之间<b>任意角度
	 * 全可用</b>（段数随角足额加密，等距补偿全角度域成立）。
	 */
	public static final double MAX_ANGLE_DEG = 120.0;

	/** 显式 curve 时的最小角（度）；angle=0 即 flat，不受此限。 */
	public static final double MIN_CURVE_ANGLE_DEG = 10.0;

	/** 无参 /wl screen curve 使用的默认角（度）。 */
	public static final double DEFAULT_CURVE_ANGLE_DEG = 45.0;

	/**
	 * 弧半径：R = width / θ_rad（弧长 = width，内容像素宽度不变）。
	 * angleDeg ≤ 0（flat）返回 +∞——平面是弧的零曲率极限。
	 */
	public static double radius(double width, double angleDeg) {
		if(angleDeg <= 0) return Double.POSITIVE_INFINITY;
		return width / Math.toRadians(angleDeg);
	}

	/**
	 * 分段数：N = clamp(round(angleDeg/10), 4, 12)。
	 * 小角（≤44°）固定 4 段；θ=120° 取满 12 段（每段圆心角 ≤10°）。
	 * flat（≤0/NaN）按公式同样是 4——仅命中/带剖退化用；渲染路径 angle≤0
	 * 时直接走原单 quad（RenderUtils.renderWindowTextureCurved），零行为差。
	 */
	public static int segments(double angleDeg) {
		long r = Double.isNaN(angleDeg) ? 0 : Math.round(angleDeg / SEGMENT_TARGET_DEG);
		if(r < 4) return 4;
		if(r > MAX_SEGMENTS) return MAX_SEGMENTS;
		return (int) r;
	}

	/** 角度防御钳制：NaN/负 → 0（flat）；&gt;120° → 120°。 */
	public static double clampAngle(double angleDeg) {
		if(Double.isNaN(angleDeg) || angleDeg <= 0) return 0.0;
		return Math.min(angleDeg, MAX_ANGLE_DEG);
	}

	/**
	 * 矢高（v1.6.3 等距补偿）：s = R·(1 − cos(θ/2))，R = width/θ_rad，
	 * θ = {@link #clampAngle}(angleDeg) 化弧度（角度上限/NaN 防御复用既有门，
	 * 与 quadStrip/hitArc 的 R 口径逐值同式）。中心锚弧的边缘比中心近观看者
	 * 恰好 s——整弧沿 −normal 后移 s 后边缘钉回原平面位（不再放大），弧上各点
	 * 对「原平面前方 R−s 的轴上位」严格等距。
	 * angleDeg ≤ 0 / NaN、width ≤ 0 / NaN → 恒 0（flat 红线：零偏移）。
	 */
	public static double sagitta(double width, double angleDeg) {
		double theta = Math.toRadians(clampAngle(angleDeg));
		if(theta <= 0 || width <= 0 || Double.isNaN(width)) return 0.0;
		return (width / theta) * (1.0 - Math.cos(theta / 2.0));
	}

	/**
	 * 弧锚等距后移（v1.6.3）：把中心锚 center 沿 −normal̂（远离观看者，与
	 * LIFT/向相机侧抬升相反）刚性平移 {@link #sagitta}。生产代码构造 ArcFrame
	 * 的<b>唯一</b>入口是 {@link ArcFrame#anchored}（内部调用本函数），渲染/命中/
	 * 候选/子弧带全部读同一后移后的 center——一处施加、绝不二次施加；
	 * {@link #quadStrip}/{@link #hitArc}/{@link ArcFrame#arcPoint} 等纯函数对
	 * 传入 center 恒等，flat 语义（angle ≤ 0）恒零位移、逐值红线不动。
	 */
	public static Vec3 equidistantAnchor(Vec3 center, Vec3 normal, double width, double angleDeg) {
		double s = sagitta(width, angleDeg);
		if(s == 0.0) return center;
		return center.subtract(normal.normalize().scale(s));
	}

	/**
	 * 曲面归属选择（v1.6.1，用户报障#4：多窗口时只应有一个窗口呈曲面）。
	 * 同一时刻<b>仅一个</b>核心窗口取曲面角，其余一律 flat（角度按 0 走原
	 * 平面路径，逐值等价）。选择次序（本地与观众各按<b>本端</b>焦点判定，
	 * 纯客户端视图状态、同 currentScreenCurveAngle 一样不进协议）：
	 * <ol>
	 *   <li>{@code keyboardCaptureTarget}：键盘捕获目标（未绑定/无对应窗口 → null）；</li>
	 *   <li>{@code hoverTarget}：hover 焦点窗（无 hover → null）；</li>
	 *   <li>{@code layoutOrder} 首个非 null 元素：布局序号 1（主窗）。</li>
	 * </ol>
	 * 三者皆 null（无窗口）→ null：曲面无人归属，全场直屏。
	 */
	public static @Nullable <T> T selectCurvedCore(@Nullable T keyboardCaptureTarget,
			@Nullable T hoverTarget, @Nullable java.util.List<T> layoutOrder) {
		if(keyboardCaptureTarget != null) return keyboardCaptureTarget;
		if(hoverTarget != null) return hoverTarget;
		if(layoutOrder != null) {
			for(T t : layoutOrder) {
				if(t != null) return t;
			}
		}
		return null;
	}

	/**
	 * 生成弧 quad 带。写入调用方持有的 {@code out}（容量至少
	 * {@code segments(angleDeg)·SEG_STRIDE}，渲染侧线程局部复用，避免每帧
	 * new 集合），返回段数 N。段四角为世界坐标、沿窗口局部 x 升序排布，
	 * u0/u1 = i/N、(i+1)/N（线性于弧长）。
	 * angleDeg ≤ 0 → flat 退化：depth≡0、x 线性铺宽，首段 tl / 末段 br 与
	 * 现行单 quad 四角逐值一致（红线）。
	 */
	public static int quadStrip(Vec3 center, Vec3 normal, Vec3 down, double width, double height, double angleDeg, double[] out) {
		Vec3 nrm = normal.normalize();
		Vec3 dwn = down.normalize();
		Vec3 rgt = nrm.cross(dwn);
		int n = segments(angleDeg);
		double halfH = height / 2.0;

		if(angleDeg <= 0 || Double.isNaN(angleDeg)) {
			for(int i = 0; i < n; i++) {
				double xl = width * ((double) i / n - 0.5);
				double xr = width * ((double) (i + 1) / n - 0.5);
				writeSegment(out, i, center, rgt, nrm, dwn, xl, 0.0, xr, 0.0, halfH, (double) i / n, (double) (i + 1) / n);
			}
			return n;
		}

		double theta = Math.toRadians(clampAngle(angleDeg));
		double R = width / theta;
		for(int i = 0; i < n; i++) {
			double a0 = theta * ((double) i / n - 0.5);
			double a1 = theta * ((double) (i + 1) / n - 0.5);
			writeSegment(out, i, center, rgt, nrm, dwn,
					R * Math.sin(a0), R * (1.0 - Math.cos(a0)),
					R * Math.sin(a1), R * (1.0 - Math.cos(a1)),
					halfH, (double) i / n, (double) (i + 1) / n);
		}
		return n;
	}

	private static void writeSegment(double[] out, int i, Vec3 c, Vec3 rgt, Vec3 nrm, Vec3 dwn,
			double xl, double zl, double xr, double zr, double halfH, double u0, double u1) {
		int b = i * SEG_STRIDE;
		// 顶边 y 偏移 = −down·halfH（down 向下），底边 = +down·halfH
		putCorner(out, b + SEG_OFF_TL, c, rgt, nrm, dwn, xl, zl, -halfH);
		putCorner(out, b + SEG_OFF_BL, c, rgt, nrm, dwn, xl, zl, halfH);
		putCorner(out, b + SEG_OFF_BR, c, rgt, nrm, dwn, xr, zr, halfH);
		putCorner(out, b + SEG_OFF_TR, c, rgt, nrm, dwn, xr, zr, -halfH);
		out[b + SEG_OFF_U0] = u0;
		out[b + SEG_OFF_U1] = u1;
	}

	private static void putCorner(double[] out, int o, Vec3 c, Vec3 rgt, Vec3 nrm, Vec3 dwn, double x, double z, double y) {
		out[o]     = c.x + rgt.x * x + nrm.x * z + dwn.x * y;
		out[o + 1] = c.y + rgt.y * x + nrm.y * z + dwn.y * y;
		out[o + 2] = c.z + rgt.z * x + nrm.z * z + dwn.z * y;
	}

	/**
	 * hitArc 命中结果。u = 弧长分数 ∈ [0,1]（= 图像像素分数 q/W，注入链用
	 * u·width 还原平面局部坐标）；v = 顶→底分数 ∈ [0,1]；dist 带符号，与
	 * WorldPlane 同约定（背面入射为负，由 hover 的 dist≥0 过滤剔除）；
	 * world = 弧面命中点世界坐标（高亮/锚点用真实弧点）。
	 */
	public record ArcHit(double u, double v, double dist, Vec3 world) {}

	// ═════════════ v1.6.2 报障①：整窗弧参数对象 + 子弧带（候选窗贴弧） ═════════════

	/**
	 * 整窗圆柱弧的参数对象（v1.6.2）：与 {@link #quadStrip}/{@link #hitArc} 同一
	 * 公式族的锚/尺寸/角度快照——渲染候选 quad、命中还原、单测都从同一个对象出发，
	 * 杜绝"窗口内容弯了、候选窗还在平面系"的分叉（IME 候选曲面归属的单一事实源）。
	 *
	 * center/normal/down 为世界坐标（或同一 pose 平移系下的相对坐标——调用方保证
	 * 与 quadStrip 的传入系一致）；width/height 为**整窗缓冲面**的世界单位尺寸
	 * （不是候选尺寸：u/v 分数以整窗为分母，候选只是其中一个参数窗口）。
	 * 规范构造器按给定参数原样持有（不施加任何补偿）；生产代码的原点构造必须走
	 * {@link #anchored}（矢高等距后移的唯一施加处）。
	 */
	public record ArcFrame(Vec3 center, Vec3 normal, Vec3 down, double width, double height, double angleDeg) {

		/**
		 * 生产原点构造入口（v1.6.3）：center 先经 {@link #equidistantAnchor} 沿
		 * −normal 后移矢高 s，再持有参数——弧整体（含子弧带/候选/命中）从这一处
		 * 获得等距补偿，后续 {@link #translated}/{@link #arcPoint}/stripWindow
		 * 只消费已后移的 center，绝不二次施加。angle ≤ 0 时恒零位移（等价规范
		 * 构造器——flat 调用方本就不构造 ArcFrame，此为防御性恒等）。
		 */
		public static ArcFrame anchored(Vec3 center, Vec3 normal, Vec3 down, double width, double height, double angleDeg) {
			return new ArcFrame(equidistantAnchor(center, normal, width, angleDeg), normal, down, width, height, angleDeg);
		}

		/**
		 * 平移到另一参考系（origin 相对 ↔ 世界绝对换算，尺寸/角度不变）。
		 * 纯平移：center 已含的矢高后移随参照系整体搬移，补偿量不变——
		 * <b>不得</b>再走 {@link #anchored}（那会二次后移）。
		 */
		public ArcFrame translated(Vec3 delta) {
			return new ArcFrame(center.add(delta), normal, down, width, height, angleDeg);
		}

		/**
		 * 弧参数 (u,v) → 圆柱面上的世界点，沿该处内凹面法线向观看者抬升 lift。
		 * u 线性于弧长（u=0.5 ⇔ 中心、a=0），允许越出 [0,1]——候选窗浮到窗口
		 * 外侧时沿**同一圆柱的延伸面**继续铺（弧外推 ≡ 角度外推，a=θ·(u−0.5)
		 * 对任意 u 有定义），观感与窗口边缘连续。
		 * flat（angleDeg ≤ 0）退化：x 线性铺宽、深度恒 0、lift 沿 normal——
		 * 与现行平面 quad + 法线抬升逐值等价（红线由调用方分支保证不走此路径，
		 * 本退化仅作公式极限/单测锚点）。
		 */
		public Vec3 arcPoint(double u, double v, double lift) {
			Vec3 rgt = normal.cross(down);
			double y = (v - 0.5) * height;
			if(angleDeg <= 0 || Double.isNaN(angleDeg)) {
				return center.add(rgt.scale((u - 0.5) * width)).add(normal.scale(lift)).add(down.scale(y));
			}
			double theta = Math.toRadians(clampAngle(angleDeg));
			double R = width / theta;
			double a = theta * (u - 0.5);
			double sin = Math.sin(a);
			double cos = Math.cos(a);
			// 弧点 = center + rgt·R·sin a + nrm·R(1−cos a)；抬升沿内凹面法线
			// （弧点指向轴心的方向 = nrm·cos a − rgt·sin a，与 hitArc 的面朝向同式）
			return center
					.add(rgt.scale(R * sin)).add(normal.scale(R * (1.0 - cos)))
					.add(normal.scale(cos * lift)).add(rgt.scale(-sin * lift))
					.add(down.scale(y));
		}
	}

	/**
	 * 子弧带 quad 生成（v1.6.2）：在整窗弧 {@code frame} 的同一圆柱上，取参数
	 * 窗口 [u0,u1]×[v0,v1]、沿局部面法线抬升 lift 的弧面片，写入 out（容量
	 * ≥ segments((u1−u0)·θ)·SEG_STRIDE），返回段数。纹理 u 线性铺满**本片自身**
	 * （i/n→(i+1)/n）——即贴到弧上的候选窗纹理映射与其平面版同款，几何换弧。
	 *
	 * 段数按**子弧张角** Δθ=(u1−u0)·clampAngle(angle) 走 {@link #segments}：
	 * 窄候选（Δu≈0.1、θ=45° → Δθ≈4.5°）自动取小档，不借整窗段数浪费 quad。
	 * u1 ≤ u0（退化片）→ 0 段（调用方跳过提交）；angleDeg ≤ 0 → flat 退化带
	 * （几何等价平面矩形，同 arcPoint；渲染调用方在 angle≤0 时本就走原路径）。
	 * v1.6.3：整段带直接取 {@code frame} 的父弧圆柱——父弧锚在
	 * {@link ArcFrame#anchored} 已含矢高后移，本函数/arcPoint 只消费参数窗口，
	 * 不再施加任何偏移（单次施加红线；候选 lift 语义仍相对弧面不变）。
	 */
	public static int stripWindow(ArcFrame frame, double u0, double u1, double v0, double v1, double lift, double[] out) {
		double du = u1 - u0;
		if(du <= 0) return 0;
		// 段数按子弧张角：全部坐标公式内聚在 ArcFrame.arcPoint（单一实现）
		int n = segments(du * clampAngle(frame.angleDeg()));
		for(int i = 0; i < n; i++) {
			double ua = u0 + du * i / n;
			double ub = u0 + du * (i + 1) / n;
			Vec3 tl = frame.arcPoint(ua, v0, lift);
			Vec3 bl = frame.arcPoint(ua, v1, lift);
			Vec3 br = frame.arcPoint(ub, v1, lift);
			Vec3 tr = frame.arcPoint(ub, v0, lift);
			int b = i * SEG_STRIDE;
			putCornerVec(out, b + SEG_OFF_TL, tl);
			putCornerVec(out, b + SEG_OFF_BL, bl);
			putCornerVec(out, b + SEG_OFF_BR, br);
			putCornerVec(out, b + SEG_OFF_TR, tr);
			out[b + SEG_OFF_U0] = (double) i / n;
			out[b + SEG_OFF_U1] = (double) (i + 1) / n;
		}
		return n;
	}

	private static void putCornerVec(double[] out, int o, Vec3 p) {
		out[o] = p.x;
		out[o + 1] = p.y;
		out[o + 2] = p.z;
	}

	/**
	 * 平面局部 px ↔ 弧参数（u/v 分数）换算的单一实现（v1.6.2）：
	 * 图像像素 q 与平面局部 p 的关系 q = p + geomOff + fbOff（WindowAimMap 帧
	 * A→帧 B 口径），u = q/bufSize。命中还原（intersectCurved 的
	 * u·bufW − geomX − xoff）与锚定映射（候选 rect → 子弧窗口）必须共用这组
	 * 互逆函数——否则又造出"渲染一套、命中一套"的分叉（报障①根因模式）。
	 *
	 * @param planePx 平面局部 px（候选 rect 边角 / intersect local）
	 * @param geomOff geometry.x()/y()（平面原点相对 geometry 左上角的偏移）
	 * @param fbOff   framebuffer xOff/yOff（buffer 图像相对 geometry 的偏移）
	 * @param bufSize buffer 宽/高（px，调用方保证 > 0）
	 */
	public static double planeLocalToImageFraction(double planePx, int geomOff, int fbOff, double bufSize) {
		return (planePx + geomOff + fbOff) / bufSize;
	}

	/** {@link #planeLocalToImageFraction} 的逆：u·bufW − geomOff − fbOff。 */
	public static double imageFractionToPlaneLocal(double fraction, int geomOff, int fbOff, double bufSize) {
		return fraction * bufSize - geomOff - fbOff;
	}

	/**
	 * 射线 ∩ 圆柱弧（竖直轴）。角度带（|a| ≤ θ/2）或高度带（v∈[0,1]）越界
	 * 即 miss（返回 null）；两个圆柱解按 t 升序取首个带内命中。
	 * <b>v1.6.3 红线</b>：矢高补偿只移动调用方给的 center（世界系刚体平移），
	 * 本函数解算与 u=a/θ+1/2 的"帧像素展开系 u 线性于弧长"口径逐式不动——
	 * 命中还原 q = u·W 与注入 payload 数学改前改后完全一致。
	 * angleDeg ≤ 0 → flat 退化：与 WorldPlane(origin=center, localZ=normal)
	 * 的射线公式逐项同构（p2==0 拒、t&lt;0 拒、p2&gt;0 dist 取负），另按本函数
	 * 契约补 u/v 矩形界——调用方 flat 红线路径仍应直接走既有 WorldPlane。
	 */
	public static @Nullable ArcHit hitArc(Vec3 pos, Vec3 dir, Vec3 center, Vec3 normal, Vec3 down,
			double width, double height, double angleDeg) {
		if(width <= 0 || height <= 0) return null;

		Vec3 nrm = normal.normalize();
		Vec3 dwn = down.normalize();
		Vec3 rgt = nrm.cross(dwn);

		if(angleDeg <= 0 || Double.isNaN(angleDeg)) {
			double p1 = center.subtract(pos).dot(nrm);
			double p2 = dir.dot(nrm);
			if(p2 == 0) return null;
			double t = p1 / p2;
			if(t < 0) return null;
			Vec3 hit = pos.add(dir.scale(t));
			Vec3 rel = hit.subtract(center);
			double u = rel.dot(rgt) / width + 0.5;
			double v = rel.dot(dwn) / height + 0.5;
			if(u < 0 || u > 1 || v < 0 || v > 1) return null;
			return new ArcHit(u, v, p2 > 0 ? -t : t, hit);
		}

		double theta = Math.toRadians(clampAngle(angleDeg));
		double R = width / theta;
		Vec3 axis = center.add(nrm.scale(R)); // 圆柱轴（竖直）过此点，位于观看者侧
		Vec3 o = pos.subtract(axis);
		double or = o.dot(rgt), on = o.dot(nrm);
		double dr = dir.dot(rgt), dn = dir.dot(nrm);
		double qa = dr * dr + dn * dn;
		if(qa == 0) return null; // 射线平行圆柱轴（竖直）：永不相交
		double qb = 2.0 * (or * dr + on * dn);
		double qc = or * or + on * on - R * R;
		double disc = qb * qb - 4.0 * qa * qc;
		if(disc < 0) return null;
		double sq = Math.sqrt(disc);
		double tNear = (-qb - sq) / (2.0 * qa);
		double tFar = (-qb + sq) / (2.0 * qa);

		// 观看者在柱内时 tNear<0<tFar，tFar 即内表面命中；柱外按近→远尝试，
		// 首个带内命中定案（外壁入射 dist 为负，由调用方的背面过滤处理）。
		for(int k = 0; k < 2; k++) {
			double t = k == 0 ? tNear : tFar;
			if(t < 0) continue;
			Vec3 hit = pos.add(dir.scale(t));
			Vec3 rel = hit.subtract(axis);
			// 弧参数角：弧点 rel = −nrm·R·cos a + rgt·R·sin a
			double a = Math.atan2(rel.dot(rgt), -rel.dot(nrm));
			if(Math.abs(a) > theta / 2.0) continue;
			double u = a / theta + 0.5;
			double v = hit.subtract(center).dot(dwn) / height + 0.5;
			if(u < 0 || u > 1 || v < 0 || v > 1) continue;
			// 面法线 = 由弧点指向轴心（内凹面朝向观看者）；只取符号免归一
			double facing = dir.dot(axis.subtract(hit));
			return new ArcHit(u, v, facing > 0 ? -t : t, hit);
		}
		return null;
	}
}
