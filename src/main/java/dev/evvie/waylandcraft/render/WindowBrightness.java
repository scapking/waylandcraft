package dev.evvie.waylandcraft.render;

import dev.evvie.waylandcraft.WaylandCraft;

/**
 * v1.6.4 任务2：窗口全局默认亮度（/wl brightness）纯函数策略 + 像素缩放辅助。
 *
 * <p>用户需求：窗口亮度不能受 Minecraft 昼夜 / 亮度设置 / 光影影响，且提供
 * {@code /wl brightness <0.2-3.0>} 调整全部窗口默认亮度。
 *
 * <p>本类只放可单测的纯函数：范围钳制/解析、离屏合成 compat 与用户亮度组合、
 * 观众侧共享纹理上传时的 RGB 缩放；当前生效值从 {@code WaylandCraft.instance.settings}
 * 读取（{@link #current()}），非捕获/未初始化环境回退 1.0。范围 0.2–3.0：
 * 0.2 变暗、1.0 原样（逐值恒等红线）、3.0 提亮（最终 0..255 clamp，过曝为预期）。
 */
public final class WindowBrightness {

	/** 默认/恒等亮度。 */
	public static final double DEFAULT = 1.0;
	/** 允许范围下限（变暗）。 */
	public static final double MIN = 0.2;
	/** 允许范围上限（提亮，最终 shader/像素 clamp 过曝）。 */
	public static final double MAX = 3.0;

	private WindowBrightness() {}

	/** 纯函数：NaN → DEFAULT；越界钳制到 [MIN, MAX]；±Inf 按边界钳制。 */
	public static double clamp(double value) {
		if(Double.isNaN(value)) return DEFAULT;
		if(value < MIN) return MIN;
		if(value > MAX) return MAX;
		return value;
	}

	/**
	 * 纯函数：解析命令/设置字符串。空白/非法/非有限值 → {@code Double.NaN}（调用方拒收）；
	 * 合法数字按 {@link #clamp(double)} 钳制（“读入越界 clamp”语义）。
	 */
	public static double parse(String raw) {
		if(raw == null) return Double.NaN;
		String s = raw.trim();
		if(s.isEmpty()) return Double.NaN;
		try {
			double v = Double.parseDouble(s);
			if(!Double.isFinite(v)) return Double.NaN;
			return clamp(v);
		} catch(NumberFormatException e) {
			return Double.NaN;
		}
	}

	/** 当前客户端生效亮度（非 MC/未初始化环境回退 DEFAULT；结果始终钳制）。 */
	public static double current() {
		WaylandCraft w = WaylandCraft.instance;
		if(w == null || w.settings == null) return DEFAULT;
		return clamp(w.settings.getWindowBrightness());
	}

	/**
	 * 纯函数：离屏合成 compat = (brightness, saturation, contrast, gamma) 与
	 * 用户全局亮度合成 → 新数组（不修改入参）。
	 * 恒等红线：brightness==1.0 时逐值返回 compat 原值（不引入任何浮点改写）；
	 * compat==null 视作恒等。有效亮度 = clamp(windowBrightness) 仅乘到 compat.x。
	 */
	public static float[] effectiveCompat(float[] compat, double windowBrightness) {
		float[] src = compat != null ? compat : ShaderCompatPolicy.IDENTITY;
		float[] out = new float[] { src[0], src[1], src[2], src[3] };
		double b = clamp(windowBrightness);
		if(b != DEFAULT) {
			out[0] = (float) (out[0] * b);
		}
		return out;
	}

	/** 纯函数：单通道 0..255 按亮度缩放并 clamp（1.0 原样返回，零量化）。 */
	public static int scaleChannel(int channel, double brightness) {
		int c = channel < 0 ? 0 : (channel > 255 ? 255 : channel);
		double b = clamp(brightness);
		if(b == DEFAULT) return c;
		return (int) Math.min(255L, Math.round(c * b));
	}

	/** 纯函数：ARGB 像素按亮度缩放 RGB（alpha 不变；1.0 逐 bit 恒等）。 */
	public static int applyToArgb(int argb, double brightness) {
		double b = clamp(brightness);
		if(b == DEFAULT) return argb;
		int a = (argb >>> 24) & 0xFF;
		int r = scaleChannel((argb >>> 16) & 0xFF, b);
		int g = scaleChannel((argb >>> 8) & 0xFF, b);
		int bl = scaleChannel(argb & 0xFF, b);
		return (a << 24) | (r << 16) | (g << 8) | bl;
	}

	/**
	 * 纯函数：0..255 通道缩放查找表（共享窗口逐帧上传热路径用：每帧只建一次表，
	 * 之后每通道 O(1) 查表）。1.0 时表值逐值恒等，不引入额外舍入。
	 */
	public static int[] brightnessLut(double brightness) {
		int[] lut = new int[256];
		double b = clamp(brightness);
		if(b == DEFAULT) {
			for(int i = 0; i < 256; i++) lut[i] = i;
			return lut;
		}
		for(int i = 0; i < 256; i++) {
			lut[i] = (int) Math.min(255L, Math.round(i * b));
		}
		return lut;
	}

	/** 回显格式：整数去尾 .0，其余原样（1.0→"1"，1.5→"1.5"）。 */
	public static String format(double brightness) {
		double v = clamp(brightness);
		return v == Math.rint(v) ? String.valueOf((long) v) : String.valueOf(v);
	}
}
