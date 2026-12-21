package dev.evvie.waylandcraft;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.ToLongFunction;

import org.jetbrains.annotations.Nullable;

import net.minecraft.world.phys.Vec3;

/**
 * v1.6.4 任务2：xdg_toplevel 子窗口（设置了 parent/transient-for 的弹窗/另存为/
 * DevTools/扩展弹窗等）自动展示策略纯函数（无 bridge/GL 依赖，可单测）。
 *
 * <p>用户期望：Chrome 等应用打开子窗口时，若父窗口已在世界中显示（有
 * WindowDisplay），子窗口自动出现在父窗口旁（可见/可悬停/可键盘绑定/可拖拽），
 * 不再每 tick 被 ITEM 模式幂等发成背包 WindowItem；父窗口未显示/已关闭时回退
 * 既有发物品行为。
 */
public final class ChildWindowPolicy {

	/**
	 * 自动子窗口判定原料。
	 * @param handle            子 toplevel 句柄（0=无效）
	 * @param parentHandle      父 toplevel 句柄（native xdg_toplevel.parent 解析结果，0=无）
	 * @param parentExists      父 toplevel 仍在 bridge 句柄表内
	 * @param parentHasDisplay  父窗口当前有 WindowDisplay（已显示且未被隐藏/最小化清除）
	 * @param mapped            子窗口已映射（有 buffer，尚未进入可视阶段不得触发）
	 * @param alreadyAutoChild  曾经判为 auto-child（含已被用户 /wl hide，不得重建/重判）
	 * @param hiddenByUser      用户通过 /wl hide 主动隐藏该子窗口
	 */
	public record Candidate(long handle, long parentHandle, boolean parentExists,
			boolean parentHasDisplay, boolean mapped, boolean alreadyAutoChild, boolean hiddenByUser) {}

	/** 识别 auto-child：有父、父存在且有显示、子已 mapped、未处理过、未被用户隐藏。 */
	public static boolean shouldAutoCreateChild(@Nullable Candidate c) {
		if(c == null) return false;
		if(c.handle() == 0) return false;
		if(c.parentHandle() == 0 || c.parentHandle() == c.handle()) return false;
		return c.parentExists()
				&& c.parentHasDisplay()
				&& c.mapped()
				&& !c.alreadyAutoChild()
				&& !c.hiddenByUser();
	}

	// ===== 初始摆放（子窗口位置策略，单位：格）=====

	/** 摆位模式默认值（持久化字符串，非法值回退此档）。 */
	public static final String PLACEMENT_OVERLAY = "overlay";
	public static final String PLACEMENT_ABOVE = "above";
	public static final String PLACEMENT_LEFT = "left";
	public static final String PLACEMENT_RIGHT = "right";
	public static final String PLACEMENT_AUTO = "auto";
	/** v1.6.9：默认恢复 above——子窗在父窗正上方垂直堆叠（0.40 格净间距），
	 * 不再与父窗中心重合。旧设置 overlay 保留为兼容别名，摆放效果同 above。 */
	public static final String DEFAULT_PLACEMENT = PLACEMENT_ABOVE;

	/** 子窗与父窗/相邻子窗之间的世界空间净间距（格）。v1.6.9：取 0.40 格
	 * （用户反馈"距离下面窗口 0.4 个方块"）；above/left/right 与 overlay 兼容
	 * 路径统一使用。above 沿世界 +Y 物理分离，不存在共面 z-fighting，
	 * 无需再沿 normal 前移。 */
	public static final double PLACE_GAP = 0.40;

	/**
	 * auto 模式启发式阈值：子窗宽度 ≥ 父窗宽度 × 0.6（接近父窗的配套大窗，如
	 * DevTools/并排编辑器）→ 摆到右侧；否则 → 上方。仅为首次摆放的启发式，
	 * 可用 /wl childlayout 或拖拽子窗覆写。
	 */
	public static final double AUTO_SIDE_WIDTH_RATIO = 0.6;

	/** 摆位模式（overlay|above|left|right|auto；overlay 为兼容别名=above；
	 * auto 在首次摆放时解析为具体方向）。 */
	public enum Placement {
		OVERLAY(PLACEMENT_OVERLAY), ABOVE(PLACEMENT_ABOVE), LEFT(PLACEMENT_LEFT), RIGHT(PLACEMENT_RIGHT), AUTO(PLACEMENT_AUTO);

		private final String id;

		Placement(String id) {
			this.id = id;
		}

		public String id() {
			return id;
		}

		/** 解析持久化/命令字符串（忽略首尾空白与大小写）；非法/空白/null → null。 */
		public static @Nullable Placement fromId(@Nullable String raw) {
			if(raw == null) return null;
			String norm = raw.trim().toLowerCase(java.util.Locale.ROOT);
			for(Placement p : values()) {
				if(p.id.equals(norm)) return p;
			}
			return null;
		}
	}

	/** 规范化持久化字符串：overlay|above|left|right|auto；空白/大小写容错，
	 * 非法/空白/null 回退默认 above（overlay 仍作为合法兼容别名保留）。 */
	public static String normalizePlacement(@Nullable String raw) {
		Placement p = Placement.fromId(raw);
		return (p != null ? p : Placement.ABOVE).id();
	}

	/**
	 * 纯函数：把请求模式解析为具体摆位方向（never null，never AUTO）。
	 * null（含设置非法回退后丢失）→ ABOVE；OVERLAY 兼容别名 → ABOVE；
	 * AUTO → 见带曲面角重载（本重载按平面/非核心处理）。
	 */
	public static Placement resolvePlacement(@Nullable Placement requested, double parentWBlocks, double childWBlocks) {
		return resolvePlacement(requested, parentWBlocks, childWBlocks, 0.0);
	}

	/**
	 * 纯函数（曲面兼容）：把请求模式解析为具体摆位方向（never null，never AUTO）。
	 * <ul>
	 *   <li>null → ABOVE（v1.6.9 默认：父窗正上方垂直堆叠 0.40 格净间距）；</li>
	 *   <li>OVERLAY（v1.6.7 旧默认）→ ABOVE（兼容别名，摆放与 above 完全一致，
	 *       不再与父窗中心重合/沿法线偏移）；</li>
	 *   <li>AUTO：父窗当前处于曲面核心（parentCurveAngleDeg &gt; 0）→ 优先 ABOVE，
	 *       避免弧形父窗左右贴靠的视觉压叠；否则子窗宽 ≥ 父窗宽 × 0.6 → RIGHT，否则 ABOVE。
	 *       启发式，可用 /wl childlayout 或拖拽覆写。</li>
	 *   <li>ABOVE/LEFT/RIGHT 原样返回。</li>
	 * </ul>
	 */
	public static Placement resolvePlacement(@Nullable Placement requested, double parentWBlocks, double childWBlocks,
			double parentCurveAngleDeg) {
		if(requested == null || requested == Placement.OVERLAY) return Placement.ABOVE;
		if(requested == Placement.AUTO) {
			if(parentCurveAngleDeg > 0.0) return Placement.ABOVE;
			return childWBlocks >= parentWBlocks * AUTO_SIDE_WIDTH_RATIO ? Placement.RIGHT : Placement.ABOVE;
		}
		return requested;
	}

	/**
	 * 纯函数：left/right 模式的曲面侧向安全余量（格）。
	 *
	 * <p>父窗可能处于曲面模式（v1.6.3 等距补偿后弧中心沿 −normal 后移矢高 s、
	 * 弧边缘钉回原平面位）。侧向在基础 {@link #PLACE_GAP} 之外再留
	 * {@code sagitta(parentWBlocks, parentCurveAngleDeg)} 的净空，避免父窗弧边
	 * 与子窗（无论子窗自身 flat 还是成为新曲面核心时的弧边）在视线上互相压叠。
	 * 曲面角经 {@link WindowSurfaceGeometry#sagitta} 既有口径 clamp/NaN 防御；
	 * flat(≤0)/非法宽 → 0，平面摆位逐值不变。
	 *
	 * <p>上方(ABOVE)不受曲面影响：圆柱轴竖直，竖直方向不弯、弧面高度仍为
	 * parentHBlocks；Y 抬升固定世界 +Y，不使用弧面中心后移量/边缘深度。
	 */
	public static double curvedSideMargin(double parentWBlocks, double parentCurveAngleDeg) {
		return dev.evvie.waylandcraft.render.WindowSurfaceGeometry.sagitta(parentWBlocks, parentCurveAngleDeg);
	}

	/**
	 * 纯函数：像素几何尺寸 → 世界方块尺寸（与 WindowDisplay.localX/localY、
	 * clampVertical 的 halfHeight 同口径：px × pixelScale × viewScale）。
	 */
	public static double dimensionBlocks(double pixels, double pixelScale, double viewScale) {
		return pixels * pixelScale * viewScale;
	}

	/**
	 * 纯函数：子窗初始中心（世界方块坐标；朝向由调用方复制父窗 yaw）。
	 *
	 * <ul>
	 *   <li>OVERLAY（v1.6.7 旧默认，v1.6.9 起为兼容别名）：行为与 ABOVE 完全一致——
	 *       子窗摆到父窗正上方垂直堆叠（同 x/z，0.40 格净间距），不再与父窗中心重合
	 *       或沿法线偏移。</li>
	 *   <li>ABOVE（v1.6.9 默认）：父窗中心正上方，同 x/z；Y = 父窗半高 + {@link #PLACE_GAP}
	 *       （0.40 格）+ 子窗半高 + siblingIndex × (子窗高 + 间距)。固定沿世界 +Y 抬升，
	 *       不受曲面/透视/父窗法线影响；与父窗物理分离，无共面问题，无需前向偏移。</li>
	 *   <li>RIGHT：父窗中心 + right × (父窗半宽 + 间距 + 曲面安全余量 + 子窗半宽
	 *       + siblingIndex × (子窗宽 + 间距))；Y 与父窗中心同高（调用方随后仍做
	 *       clampVertical 地面钳制）。曲面安全余量见 {@link #curvedSideMargin}。</li>
	 *   <li>LEFT：同 RIGHT 取反方向。</li>
	 *   <li>AUTO：先经 {@link #resolvePlacement} 解析（启发式见 {@link #AUTO_SIDE_WIDTH_RATIO}；
	 *       父窗处于曲面核心时优先上方）。</li>
	 * </ul>
	 *
	 * <p>曲面兼容论证：摆位只读取父窗 anchor 语义量（pivot/normal/right/down 与
	 * 世界方块尺寸），不读取曲面渲染后的弧顶点/矢高后移后的中心——above 的 Y 抬升
	 * 与曲面角无关（弧面竖直方向不弯），left/right 额外加父窗矢高安全余量。
	 * 子窗之后无论自身成为曲面核心（既有 ArcFrame 共享渲染/命中/IME 候选管线）
	 * 还是父窗为平面，摆位/跟随都成立；本类不改曲面归属门、不关闭曲面。
	 *
	 * @param mode                请求模式（null/OVERLAY 按 ABOVE；AUTO 按启发式解析）
	 * @param parentPivot         父窗 pivot 中心（世界格；与 WindowDisplay.pivot 同口径，不是弧面锚后移后的点）
	 * @param parentNormal        父窗法线（保留参数兼容旧调用；v1.6.9 起摆位不再沿法线偏移）
	 * @param parentRight         父窗右向单位向量（left/right 水平偏移方向）
	 * @param parentDown          父窗下向单位向量（保留参数；above 固定世界 +Y 不使用）
	 * @param parentWBlocks       父窗世界宽度（格，= px × pixelScale × viewScale）
	 * @param parentHBlocks       父窗世界高度（格，= px × pixelScale × viewScale）
	 * @param childWBlocks        子窗世界宽度（格）
	 * @param childHBlocks        子窗世界高度（格）
	 * @param siblingIndex        同父已存在 auto-child 数量（0 起，按创建顺序；负数按 0 处理）
	 * @param parentCurveAngleDeg 父窗当前生效曲面角（度；仅当父窗是当前曲面核心时 &gt;0，否则 0）
	 */
	public static Vec3 placeChild(@Nullable Placement mode,
			Vec3 parentPivot, Vec3 parentNormal, Vec3 parentRight, Vec3 parentDown,
			double parentWBlocks, double parentHBlocks,
			double childWBlocks, double childHBlocks,
			int siblingIndex, double parentCurveAngleDeg) {
		Placement resolved = resolvePlacement(mode, parentWBlocks, childWBlocks, parentCurveAngleDeg);
		int idx = Math.max(0, siblingIndex);
		if(resolved == Placement.LEFT || resolved == Placement.RIGHT) {
			double offset = parentWBlocks / 2.0 + PLACE_GAP + curvedSideMargin(parentWBlocks, parentCurveAngleDeg)
					+ childWBlocks / 2.0 + idx * (childWBlocks + PLACE_GAP);
			double signed = resolved == Placement.LEFT ? -offset : offset;
			return parentPivot.add(parentRight.scale(signed));
		}
		// ABOVE（含 legacy OVERLAY 别名）：垂直沿世界 +Y，不看曲面/法线/透视；同 x/z，
		// 与父窗净间距 PLACE_GAP=0.40 格，物理分离无共面 z-fighting。
		// 曲面只弯水平方向（圆柱轴竖直），父/子高度仍按世界方块尺寸，抬升量不随曲面角变化。
		double lift = parentHBlocks / 2.0 + PLACE_GAP + childHBlocks / 2.0
				+ idx * (childHBlocks + PLACE_GAP);
		return parentPivot.add(0.0, lift, 0.0);
	}

	/** 平面兼容重载：父窗当前曲面角按 0 处理（与带曲面角版本同式，仅无 sagitta 余量）。 */
	public static Vec3 placeChild(@Nullable Placement mode,
			Vec3 parentPivot, Vec3 parentNormal, Vec3 parentRight, Vec3 parentDown,
			double parentWBlocks, double parentHBlocks,
			double childWBlocks, double childHBlocks,
			int siblingIndex) {
		return placeChild(mode, parentPivot, parentNormal, parentRight, parentDown,
				parentWBlocks, parentHBlocks, childWBlocks, childHBlocks, siblingIndex, 0.0);
	}

	/**
	 * 纯函数：新子窗 siblingIndex = 同父已存在 auto-child 的数量（按创建顺序传入）。
	 * existingChildParents 为按创建顺序排列的 child→parent handle 映射值集合。
	 */
	public static int nextSiblingIndex(@Nullable Iterable<Long> existingChildParents, long parentHandle) {
		if(existingChildParents == null || parentHandle == 0) return 0;
		int count = 0;
		for(Long p : existingChildParents) {
			if(p != null && p.longValue() == parentHandle) count++;
		}
		return count;
	}

	// ===== 父窗刚性跟随 =====

	/** 上次记录到的父窗姿态（随 auto-child handle 存活跟踪，窗口死亡时清理）。 */
	public record ParentTrack(long parentHandle, Vec3 parentPivot, double parentYawDeg) {}

	/** 施加父窗 delta 后的子窗新姿态（只动 pivot/yaw）。 */
	public record FollowResult(Vec3 pivot, double yawDeg) {}

	/** 纯函数：角度归一化到 [-180, 180]（绕 Y 一周等价；非有限值按 0 处理）。 */
	public static double wrapYawDeg(double deg) {
		if(!Double.isFinite(deg)) return 0.0;
		return deg - 360.0 * Math.rint(deg / 360.0);
	}

	/**
	 * 纯函数：把父窗自上帧以来的刚性 delta 施加到子窗。
	 * <ul>
	 *   <li>父 pivot/yaw 未变（精确相等）→ 原样返回子窗状态，避免每帧浮点漂移；</li>
	 *   <li>否则：子窗相对父窗偏移 (child - prevParent) 绕 Y 旋转 deltaYaw 后
	 *       平移到 curParent，子窗 yaw += deltaYaw——父窗平移/旋转时子窗刚性跟随；</li>
	 *   <li>用户单独拖拽子窗改变相对偏移后，本函数只在父窗后续 delta 上作用，
	 *       因此新相对偏移被保留。</li>
	 * </ul>
	 * 旋转约定与 {@link WindowDisplay#rotateBy(double)} 一致：
	 * x' = x·cos + z·sin，z' = -x·sin + z·cos（yaw 增大绕 Y 正向）。
	 */
	public static FollowResult followParent(Vec3 childPivot, double childYawDeg,
			Vec3 prevParentPivot, double prevParentYawDeg,
			Vec3 curParentPivot, double curParentYawDeg) {
		if(childPivot == null || prevParentPivot == null || curParentPivot == null) {
			return new FollowResult(childPivot, childYawDeg);
		}
		double deltaYaw = wrapYawDeg(curParentYawDeg - prevParentYawDeg);
		if(prevParentPivot.equals(curParentPivot) && deltaYaw == 0.0) {
			return new FollowResult(childPivot, childYawDeg);
		}
		double rad = Math.toRadians(deltaYaw);
		double cos = Math.cos(rad);
		double sin = Math.sin(rad);
		Vec3 offset = childPivot.subtract(prevParentPivot);
		double rx = offset.x * cos + offset.z * sin;
		double rz = -offset.x * sin + offset.z * cos;
		Vec3 newPivot = curParentPivot.add(rx, offset.y, rz);
		return new FollowResult(newPivot, wrapYawDeg(childYawDeg + deltaYaw));
	}

	// ===== 物品过滤 =====

	/**
	 * 纯函数：从 mapped toplevel 列表过滤掉 auto-child（含当帧新判定的 handle），
	 * 只把普通/父窗口交给 ITEM 模式的 giveItemsIfMissing/giveItemsLocallyIfMissing。
	 * 泛型 + handle 提取器避免依赖 MC/bridge 类型，生产与单测同路径。
	 */
	public static <T> List<T> filterItemGiveTargets(@Nullable List<T> mapped,
			ToLongFunction<T> handleOf, @Nullable Set<Long> autoChildHandles) {
		List<T> out = new ArrayList<T>();
		if(mapped == null) return out;
		if(autoChildHandles == null || autoChildHandles.isEmpty()) {
			out.addAll(mapped);
			return out;
		}
		for(T t : mapped) {
			if(t == null) continue;
			long handle = handleOf.applyAsLong(t);
			if(autoChildHandles.contains(handle)) continue;
			out.add(t);
		}
		return out;
	}
}
