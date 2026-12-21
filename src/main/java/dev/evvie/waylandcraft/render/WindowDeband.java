package dev.evvie.waylandcraft.render;

import dev.evvie.waylandcraft.WaylandCraft;

/**
 * v1.6.4 追加：窗口离屏合成去色带（/wl deband）纯函数策略。
 *
 * <p>背景：应用（Chromium/Electron，XRGB8888 8-bit dmabuf）的深色渐变在源缓冲里
 * 已是 1 级色带台阶（纯 8-bit 量化，无法无损还原）。窗口显示端在离屏合成
 * {@code window.fsh} 里做去色带（deband）：对低对比台阶邻域做小半径加权平滑，
 * 把整数值变成带小数的中间值，再在写入 8-bit 目标前加稳定像素哈希白噪声抖动
 * （±0.5 LSB；v1.6.6 起改用非相干哈希，替代在曲面/缩放/透视下会产生摩尔纹的
 * IGN 结构化噪声），让 1 级台阶变成亚像素抖动过渡；文字/图标等高对比边缘的
 * 邻域超出阈值，保持原值。
 *
 * <p>v1.6.7：离屏纹理级 deband 经 LINEAR 重采样到最终帧缓冲并重新 8-bit 量化后
 * 不可见（色带又变回硬台阶），故可见的 deband/dither 移到世界着色器
 * {@code assets/waylandcraft/shaders/core/rendertype_window.fsh} 的 {@code DEBAND}
 * 路径（最终显示分辨率邻域平滑 + 屏幕像素白噪声 ±0.5 LSB 抖动），由
 * {@link RenderUtils} 按本开关选择带 {@code DEBAND} 宏的管线；离屏
 * {@code window.fsh} 保留同开关逻辑以兼容/关闭时逐 bit 旧路径。
 *
 * <p>本类只放可单测的纯函数/常量：默认开关、严格布尔解析、UBO 标志位换算，以及
 * 当前生效值（{@link #current()}，从 {@code WaylandCraft.instance.settings} 读取；
 * 非捕获/未初始化环境回退 {@link #DEFAULT}）。实际算法与常量见
 * {@code assets/waylandcraft/shaders/window.fsh} 与
 * {@code rendertype_window.fsh}；数值必须与下面的常量保持同步（静态自检单测核对）。
 *
 * <p>开关语义：默认 {@code true}（用户诉求即去除色带）；{@code false} 时 shader 走
 * 原单次采样路径，无额外采样、无抖动噪声，与本功能加入前逐 bit 等价。
 * 覆盖范围：所有经 {@link RenderUtils} 提交的世界窗口正面（本地/共享/虚拟捕获，
 * flat/曲面/裁切/ArcBox/手持/物品展示框/IME 候选）；离屏 {@code window.fsh}
 * 仅覆盖经 {@link WindowFramebuffer} 合成的本地窗口纹理。
 */
public final class WindowDeband {

	/** 默认开启（去色带是用户显式诉求；关闭为逐 bit 旧行为）。 */
	public static final boolean DEFAULT = true;

	/**
	 * 低对比门槛：13-tap 邻域（含中心）逐通道（含 alpha）max-min ≤ 该值才平滑。
	 * 2.5/255 在 8-bit 源下等价于"邻域最多跨 2 级"（2/255 留浮点余量），
	 * 3 级差（3/255）及以上被拒 → 文字/图标高对比边缘零改动。
	 */
	public static final float RANGE_THRESHOLD = 2.5f / 255.0f;

	/** 平滑强度：1.0 = 邻域加权平均完全替换中心（center×4 + 12 邻域 / 16）。 */
	public static final float STRENGTH = 1.0f;

	/**
	 * 抖动缩放：shader 中 {@code (noise - 0.5) * DITHER_SCALE}（noise∈[0,1)，非相干哈希）即
	 * ±0.5 LSB = ±0.5/255。整数值像素量化后仍回到原值。
	 */
	public static final float DITHER_SCALE = 1.0f / 255.0f;

	private WindowDeband() {}

	/**
	 * 纯函数：严格解析设置值 true|false（忽略大小写与首尾空白）；其它/空白/null
	 * 返回 {@code null}（调用方拒收）。不接受 on/off/1/yes 等别名——命令面
	 * {@code /wl deband on|off} 由 Brigadier 字面量约束，设置面统一 true|false。
	 */
	public static Boolean parse(String raw) {
		if(raw == null) return null;
		String s = raw.trim();
		if(s.equalsIgnoreCase("true")) return Boolean.TRUE;
		if(s.equalsIgnoreCase("false")) return Boolean.FALSE;
		return null;
	}

	/** 当前客户端生效开关（非 MC/未初始化环境回退 DEFAULT）。 */
	public static boolean current() {
		WaylandCraft w = WaylandCraft.instance;
		if(w == null || w.settings == null) return DEFAULT;
		return w.settings.getWindowDeband();
	}

	/** 纯函数：UBO 中的 float 开关标志（1.0=开，0.0=关）。 */
	public static float shaderFlag(boolean enabled) {
		return enabled ? 1.0f : 0.0f;
	}

	/** 回显格式：on/off。 */
	public static String format(boolean enabled) {
		return enabled ? "on" : "off";
	}
}
