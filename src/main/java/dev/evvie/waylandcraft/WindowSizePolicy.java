package dev.evvie.waylandcraft;

import org.jetbrains.annotations.Nullable;

/**
 * v1.6.4 任务1：窗口/输出尺寸纯函数策略（无 MC/bridge 依赖，可单测）。
 *
 * <p>覆盖三件事：
 * <ol>
 *   <li><b>全局分辨率设置</b>（settings 键 {@code globalResolution}）：字符串
 *       {@code "WxH"}（v1.6.5 出厂默认 {@code "1024x648"}）或显式回退档
 *       {@code "auto"}（跟随 MC 窗口，逐值保持旧行为红线）；1..10000 逐维 clamp，
 *       非法/空值回退 {@code auto}。</li>
 *   <li><b>全屏首选尺寸</b>：用户显式 {@code /wl resize} 或拖拽设定的每窗尺寸
 *       （{@code WLCToplevel.preferredWidth/Height}，0=未设）。全屏优先用首选，
 *       否则跟随 output 尺寸。</li>
 *   <li><b>显式 resize 与全局分辨率解耦</b>：{@link #userResizeTarget(int, int)}
 *       只受自身 1..10000 边界约束，绝不受全局分辨率裁剪（用户红线：全局设得
 *       再小，{@code /wl resize} 仍可设更大）。</li>
 * </ol>
 */
public final class WindowSizePolicy {

	/** 全局分辨率自动档：跟随 Minecraft 窗口 framebuffer 尺寸（显式回退档；出厂默认改为 1024x648）。 */
	public static final String AUTO = "auto";
	/** 单维下限（与 /wl resize / resolution 参数下界一致）。 */
	public static final int MIN_DIMENSION = 1;
	/** 单维上限（与 /wl resize / resolution 参数上界一致）。 */
	public static final int MAX_DIMENSION = 10000;

	/** 一个宽高对（逻辑像素）。 */
	public record Resolution(int width, int height) {}

	private WindowSizePolicy() {}

	/** 纯函数：单维钳制到 [MIN_DIMENSION, MAX_DIMENSION]。 */
	public static int clampDimension(int value) {
		if(value < MIN_DIMENSION) return MIN_DIMENSION;
		if(value > MAX_DIMENSION) return MAX_DIMENSION;
		return value;
	}

	/**
	 * 纯函数：规范化全局分辨率字符串。
	 * <ul>
	 *   <li>null/空白/{@code auto}（忽略大小写）→ {@code "auto"}；</li>
	 *   <li>{@code WxH}（x/X 分隔，允许两端空白）→ 数值逐维钳制后
	 *       {@code "WxH"}；</li>
	 *   <li>格式非法/非整数 → 回退 {@code "auto"}（不让脏设置卡住启动链路）。</li>
	 * </ul>
	 */
	public static String normalize(String raw) {
		if(raw == null) return AUTO;
		String s = raw.trim();
		if(s.isEmpty() || s.equalsIgnoreCase(AUTO)) return AUTO;
		String[] parts = s.split("[xX]", -1);
		if(parts.length != 2) return AUTO;
		try {
			int width = Integer.parseInt(parts[0].trim());
			int height = Integer.parseInt(parts[1].trim());
			return format(width, height);
		} catch(NumberFormatException e) {
			return AUTO;
		}
	}

	/**
	 * 纯函数：解析全局分辨率字符串。{@code "auto"}/非法/空 → null（表示自动档）；
	 * 显式值返回已 clamp 的 {@link Resolution}。与 {@link #normalize(String)} 同口径。
	 */
	public static @Nullable Resolution parse(String raw) {
		String normalized = normalize(raw);
		if(AUTO.equals(normalized)) return null;
		String[] parts = normalized.split("x", -1);
		if(parts.length != 2) return null;
		try {
			return new Resolution(Integer.parseInt(parts[0]), Integer.parseInt(parts[1]));
		} catch(NumberFormatException e) {
			return null;
		}
	}

	/** 纯函数：格式化显式分辨率（逐维 clamp 后 {@code "WxH"}）。 */
	public static String format(int width, int height) {
		return clampDimension(width) + "x" + clampDimension(height);
	}

	/** 纯函数：字符串是否显式全局分辨率档（非 auto 且可解析）。 */
	public static boolean isExplicit(String raw) {
		return parse(raw) != null;
	}

	/**
	 * 纯函数：解析本帧 output 目标尺寸。
	 * 显式全局档 → 全局 (gw,gh)（MC 窗口尺寸变化不影响）；auto 档 → MC 窗口
	 * framebuffer 尺寸（逐值保持旧行为：原样透传，不做额外 clamp）。
	 */
	public static Resolution resolveOutputTarget(String globalResolutionSetting, int windowWidth, int windowHeight) {
		Resolution explicit = parse(globalResolutionSetting);
		if(explicit != null) return explicit;
		return new Resolution(windowWidth, windowHeight);
	}

	/**
	 * 纯函数：用户显式单窗 resize（/wl resize 与 ResizeGrab）目标尺寸。
	 * 只按窗口自身 1..10000 边界 clamp，<b>完全忽略全局分辨率设置</b>——全局
	 * 分辨率再小也不会裁剪用户显式指定的窗口尺寸（用户红线）。
	 */
	public static Resolution userResizeTarget(int requestedWidth, int requestedHeight) {
		return new Resolution(clampDimension(requestedWidth), clampDimension(requestedHeight));
	}

	/**
	 * 纯函数：每窗首选全屏尺寸的下发参数。两维都 >0 才有效；否则 null
	 * （JNI 侧对应传 (0,0) = 清除首选、走 output.size()）。
	 */
	public static @Nullable Resolution fullscreenPreference(int preferredWidth, int preferredHeight) {
		if(preferredWidth > 0 && preferredHeight > 0) {
			return new Resolution(preferredWidth, preferredHeight);
		}
		return null;
	}

	/**
	 * v1.6.6 纯函数：该窗口是否没有显式 per-window 尺寸（/wl resize 首选
	 * preferredWidth/Height 任一 ≤0）→ 新窗口默认尺寸/全局分辨率改动应立即套用。
	 * 有任意一维显式首选（两维 >0）的窗口不受全局分辨率覆盖/裁剪。
	 */
	public static boolean usesGlobalDefaultSize(int preferredWidth, int preferredHeight) {
		return preferredWidth <= 0 || preferredHeight <= 0;
	}

	/**
	 * v1.6.6 纯函数：显式全局分辨率档 → 新窗口默认尺寸（clamp 后的 WxH）；
	 * auto/非法 → null（native 侧对应 (0,0) 清除、跟随 output）。
	 */
	public static @Nullable Resolution resolveDefaultWindowSize(String globalResolutionSetting) {
		return parse(globalResolutionSetting);
	}

	/**
	 * v1.6.7 纯函数：逻辑显示目标尺寸（100% 遵守用户分辨率）。合成器无法靠
	 * xdg configure 强制终端等客户端不按字符网格 snap（如目标 1024x648 →
	 * geometry 1024x647），因此在显示层把 geometry 内容缩放到逻辑目标尺寸。
	 *
	 * <p>优先级：
	 * <ol>
	 *   <li>每窗显式首选尺寸（{@code /wl resize} 写入 preferredWidth/Height，两维
	 *       均 &gt;0）→ 首选；</li>
	 *   <li>窗口无显式 per-window 尺寸（{@link #usesGlobalDefaultSize}）且有显式
	 *       全局分辨率档 → 全局 {@code WxH}；global=auto/非法 → null；</li>
	 *   <li>其余 → null（无覆盖，按 physical geometry）。</li>
	 * </ol>
	 * 目标逐维 clamp 到 [1,10000]；geometry 宽/高 ≤0（无效）或目标与 physical
	 * geometry 完全相同 → null（避免身份缩放；虚拟捕获窗由调用方排除）。
	 */
	public static @Nullable Resolution resolveLogicalDisplaySize(int preferredWidth, int preferredHeight,
			String globalResolutionSetting, int geometryWidth, int geometryHeight) {
		if(geometryWidth <= 0 || geometryHeight <= 0) return null;
		Resolution target;
		if(preferredWidth > 0 && preferredHeight > 0) {
			target = new Resolution(clampDimension(preferredWidth), clampDimension(preferredHeight));
		}
		else if(usesGlobalDefaultSize(preferredWidth, preferredHeight)) {
			target = parse(globalResolutionSetting);
		}
		else {
			return null;
		}
		if(target == null) return null;
		if(target.width() == geometryWidth && target.height() == geometryHeight) return null;
		return target;
	}

	/**
	 * 纯函数：全屏尺寸选择优先级——首选有效用首选（用户设定），否则用输出
	 * 尺寸（旧行为/未显式 resize 窗口 + 全局分辨率档）。
	 */
	public static Resolution resolveFullscreenSize(int preferredWidth, int preferredHeight,
			int outputWidth, int outputHeight) {
		Resolution pref = fullscreenPreference(preferredWidth, preferredHeight);
		if(pref != null) return pref;
		return new Resolution(outputWidth, outputHeight);
	}
}
