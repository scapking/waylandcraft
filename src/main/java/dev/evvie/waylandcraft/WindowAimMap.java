package dev.evvie.waylandcraft;

/**
 * 瞄准→点击的唯一换算（缺陷 3，v1.5.5）：本地 WindowDisplay 命中链与观众侧
 * （viewer 像素 → owner 注入）此前各写各的公式，口径分叉导致"命中点与画面
 * 所指有偏差"（1.5.4 真机：Chrome CSD≈26px 级偏移 + scale≠1 未乘除比例）。
 * 本类收敛为两个纯函数 + 一个帧换算，**本地与观众共用**（WindowAimMapTest
 * 参数化钉死等价性与 scale 1/1.5/2、CSD offset、多 surface subpos 场景）。
 *
 * <h3>帧定义（与渲染像素基准严格对齐——渲染是"画面所指"的裁判）</h3>
 * <ul>
 *   <li><b>帧 A（本地平面）</b>：WindowDisplay 世界平面，1 单位 = 1 渲染像素，
 *     原点在<b>窗口 geometry 左上角</b>。渲染 quad：图像左上角画在平面坐标
 *     {@code −(fbOff + geomOff)}（WindowDisplay.render 的
 *     {@code bufOffset = localX.scale(-xoff - geometry.x())}）。因此图像像素 q
 *     （相对图像左上角，= framebuffer 物理像素）与平面坐标 g 满足
 *     {@code q = g + geomOff + fbOff}。</li>
 *   <li><b>帧 B（图像像素）</b>：SharedWindowDisplay 的渲染原点在 root surface
 *     左上角（{@code bufOffset = −xoff}），intersect 直接返回 q = local + xoff
 *     ——payload 在帧 B。owner 端换算只需要 fbOff，<b>绝不能再加 geomOff</b>
 *     （旧 surfaceCoord 的 +geomOff 即 CSD 26px 级偏差的来源：把 geometry
 *     偏移算了两遍）。</li>
 * </ul>
 *
 * <h3>scale（surface-local 注入坐标 = 客户端坐标空间的换算因子）</h3>
 * wl_pointer.motion/enter 的坐标是 surface 逻辑坐标：
 * <ul>
 *   <li>整数 buffer_scale=k 的应用：attach 推给 Java 的 width 是 <b>物理</b> px
 *     （bridge.rs 传 buffer metadata 原样），渲染 quad/命中单位=物理 px，客户端
 *     期望逻辑 px——注入前必须除以 k（WLCSurface.inputScale()）。</li>
 *   <li>wp_viewporter 应用（fractional scale）：setViewportDst 已把 width 覆盖成
 *     <b>逻辑</b> dst——inputScale()=1，命中值直接可注入。</li>
 *   <li>scale=1：两个公式与 v1.5.4 行为逐值一致（回归安全线）。</li>
 * </ul>
 * 已知局限（aimmap 日志用于下轮量化）：
 * - scale≠1 且存在子 surface（subpos 逻辑、尺寸物理混帧的 atlas 布局）时，
 *   子面命中仍有低阶偏差；root-only 窗口无此问题；
 * - scale≠1 且带 CSD 的窗口：渲染把 geometry 原点放在图像 px
 *   {@code xoff + geomOff}（logical 当 physical 用），图像真实几何原点在
 *   {@code xoff + geomOff·scale}——瞄准基准存在常数残差 (scale−1)·geomOff
 *   （Chrome CSD 26、scale 2 → 26px 级）。本版本先收敛公式与除 scale 的
 *   主项；常数量级由 aimmap 日志实测后再定是否同步改渲染基准（改动面大）。
 */
public final class WindowAimMap {

	private WindowAimMap() {}

	/**
	 * 帧 A → 注入坐标。g = 平面命中坐标（相对 geometry 原点，渲染单位）；
	 * geomOff = window.geometry.x/y（CSD 时 = 阴影/标题栏 inset，逻辑 px）；
	 * subpos = 命中 surface 相对 root surface 的 xSubpos/ySubpos；
	 * scale = 命中 surface 的 inputScale（见类注释）。
	 * 与旧 WindowDisplay.intersect 的 {@code localCoords.subtract(subpos)} 同构，
	 * 增补 /scale。
	 */
	public static double fromGeometry(double g, double geomOff, double subpos, double scale) {
		return (g + geomOff - subpos) / safeScale(scale);
	}

	/**
	 * 帧 B（图像像素，相对渲染图像左上角）→ 注入坐标。q = payload.x/y
	 * （SharedWindowDisplay.SharedHit 口径）；fbOff = framebuffer.xoff/yoff。
	 * <b>不含 geomOff</b>：帧 B 的图像原点就是 root surface 左上角（atlas 布局
	 * {@code bakeSurface(x = xoff + subpos)}），q − fbOff 已是 root 相对坐标。
	 */
	public static double fromImage(double q, double fbOff, double subpos, double scale) {
		return (q - fbOff - subpos) / safeScale(scale);
	}

	/** 帧 A → 帧 B 换算（等价性证明锚点，测试逐值对拍）。 */
	public static double geometryToImage(double g, double geomOff, double fbOff) {
		return g + geomOff + fbOff;
	}

	/**
	 * 注入坐标 → 帧 A（平面）逆换算（v1.6.1 IME 候选回归修复）：fromGeometry 的
	 * 精确逆——{@code g = rel·scale + subpos − geomOff}。凡手里拿着 surface 注入
	 * 口径坐标（ti3 set_cursor_rectangle、HARD_CAPTURE 虚拟光标——都是客户端
	 * 逻辑 px）要回到渲染平面像素的，必须走本函数而不是"减 geomOff"旧版：
	 * v1.5.5 把正变换除以了 inputScale（缺陷 3），逆链漏改即 scale≠1 时锚定与
	 * 命中/注入按 k 倍分叉。
	 */
	public static double toGeometry(double rel, double geomOff, double subpos, double scale) {
		return rel * safeScale(scale) + subpos - geomOff;
	}

	/**
	 * 注入坐标是否落在该 surface 内（帧 A 命中判据，逻辑 px 口径）：
	 * 命中边界必须用 surface 的<b>逻辑</b>尺寸（buffer 物理 px / inputScale），
	 * 直接拿 width()（物理）在 scale≠1 时会把命中域放大 k 倍——缺陷 3 的另一半。
	 */
	public static boolean within(double px, double logicalSize) {
		return px >= 0 && px <= logicalSize;
	}

	private static double safeScale(double scale) {
		// 防御：0/负/NaN（未初始化 surface）→ 按 1 处理，绝不放大坐标
		if(Double.isNaN(scale) || scale <= 0) return 1.0;
		return scale;
	}
}
