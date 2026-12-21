package dev.evvie.waylandcraft.render;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * v1.6.7/v1.6.9：世界窗口着色器 {@code core/rendertype_window.fsh} 的最终显示
 * 分辨率 deband/dither 静态自检（纯 JVM 单测，不编译 GLSL）：
 * - DEBAND 未定义时：预处理后不含任何 deband/抖动/额外采样，单采或 RGSS 4-tap
 *   与 v1.6.6 前逐值一致；
 * - DEBAND 定义时：13-tap 邻域（中心+12）按屏幕空间导数 dFdx/dFdy 取 ±1/±2
 *   屏幕像素（不再用 textureSize 源 texel）、低对比 2.5/255 门槛（含 alpha）、
 *   加权平均、alpha 保持中心；仅低对比且 range&gt;0（存在台阶）时在 clamp 后
 *   RGB 上加两路独立 gl_FragCoord 白噪声哈希组成的 TPDF ±1 LSB 抖动；
 * - 高对比回退 RGSS 4-tap（仅在 RGSS 定义时），低对比跳过 RGSS；dFdx/dFdy 在
 *   一致控制流（分支前）求值，采样使用显式 LOD 0 避免非一致流隐式导数；
 * - NO_COLOR 背面完全排除 deband/dither/dFdx（预处理器剥离）；
 * - 不得使用 IGN 低频常数；哈希在屏幕像素网格上分布均匀、TPDF 零均值（CPU 复算）。
 */
class WindowDebandWorldShaderTest {

	private static final Path ROOT = Path.of(System.getProperty("user.dir"));
	private static final String WORLD_FSH =
			"src/main/resources/assets/waylandcraft/shaders/core/rendertype_window.fsh";
	private static final String OFFSCREEN_FSH =
			"src/main/resources/assets/waylandcraft/shaders/window.fsh";

	private static String read(String rel) throws IOException {
		return Files.readString(ROOT.resolve(rel), StandardCharsets.UTF_8);
	}

	/** 去掉 // 行注释与 /* * / 块注释（保留换行，避免把注释里的括号/宏算进来）。 */
	private static String stripComments(String src) {
		StringBuilder out = new StringBuilder(src.length());
		int i = 0;
		while(i < src.length()) {
			char c = src.charAt(i);
			if(c == '/' && i + 1 < src.length() && src.charAt(i + 1) == '/') {
				while(i < src.length() && src.charAt(i) != '\n') i++;
			} else if(c == '/' && i + 1 < src.length() && src.charAt(i + 1) == '*') {
				i += 2;
				while(i + 1 < src.length() && !(src.charAt(i) == '*' && src.charAt(i + 1) == '/')) i++;
				i += 2;
			} else {
				out.append(c);
				i++;
			}
		}
		return out.toString();
	}

	private static int count(String s, String needle) {
		int n = 0;
		int from = 0;
		while(true) {
			int idx = s.indexOf(needle, from);
			if(idx < 0) return n;
			n++;
			from = idx + needle.length();
		}
	}

	private static final class IfFrame {
		final boolean parentActive;
		final boolean condition;

		IfFrame(boolean parentActive, boolean condition) {
			this.parentActive = parentActive;
			this.condition = condition;
		}
	}

	/**
	 * 极简 GLSL 预处理器：支持 #ifdef / #ifndef / #else / #endif（本 shader 只用这些）。
	 * 注释须先剥离；保留 #version 等普通行。
	 */
	private static String preprocess(String src, String... defines) {
		Set<String> defs = Set.of(defines);
		StringBuilder out = new StringBuilder();
		Deque<IfFrame> stack = new ArrayDeque<>();
		boolean active = true;
		for(String line : src.split("\n", -1)) {
			String t = line.trim();
			if(t.startsWith("#ifdef ")) {
				String name = t.substring("#ifdef ".length()).trim();
				boolean cond = defs.contains(name);
				stack.push(new IfFrame(active, cond));
				active = active && cond;
				continue;
			}
			if(t.startsWith("#ifndef ")) {
				String name = t.substring("#ifndef ".length()).trim();
				boolean cond = !defs.contains(name);
				stack.push(new IfFrame(active, cond));
				active = active && cond;
				continue;
			}
			if(t.equals("#else")) {
				IfFrame f = stack.peek();
				assertNotNull(f, "#else 无配对 #ifdef/#ifndef");
				active = f.parentActive && !f.condition;
				continue;
			}
			if(t.equals("#endif")) {
				IfFrame f = stack.pop();
				active = f.parentActive;
				continue;
			}
			if(active) {
				out.append(line).append('\n');
			}
		}
		assertTrue(stack.isEmpty(), "存在未闭合的 #ifdef/#ifndef");
		return out.toString();
	}

	private static String mainOf(String preprocessed) {
		int idx = preprocessed.indexOf("void main()");
		assertTrue(idx >= 0, "缺少 main");
		return preprocessed.substring(idx);
	}

	@Test
	@DisplayName("世界窗口 shader：GLSL 330、各宏组合预处理后分隔符平衡、预处理器嵌套闭合")
	void versionAndBalancedDelimiters() throws IOException {
		String raw = read(WORLD_FSH);
		assertTrue(raw.startsWith("#version 330"), "rendertype_window.fsh 必须以 #version 330 开头");
		String code = stripComments(raw);
		// 原始源码的 ALPHA_CUTOUT 分支 #ifdef/#else 各写一个 `{` 而共享 `}`，
		// 因此括号平衡只能在预处理器选出单一分支后检查（下面循环覆盖各组合）。
		assertEquals(count(code, "("), count(code, ")"), "圆括号不平衡");
		// 每个定义组合预处理后都不应残留预处理器指令
		for(String[] defs : new String[][]{{}, {"RGSS"}, {"DEBAND"}, {"DEBAND", "RGSS"},
				{"DEBAND", "ALPHA_CUTOUT"}, {"DEBAND", "NO_COLOR"}, {"NO_COLOR"}}) {
			String out = preprocess(code, defs);
			assertFalse(out.contains("#ifdef"), "预处理后残留 #ifdef: " + String.join("+", defs));
			assertFalse(out.contains("#ifndef"), "预处理后残留 #ifndef: " + String.join("+", defs));
			assertFalse(out.contains("#else"), "预处理后残留 #else: " + String.join("+", defs));
			assertFalse(out.contains("#endif"), "预处理后残留 #endif: " + String.join("+", defs));
			assertEquals(count(out, "{"), count(out, "}"), "预处理后花括号不平衡: " + String.join("+", defs));
			assertEquals(count(out, "("), count(out, ")"), "预处理后圆括号不平衡: " + String.join("+", defs));
		}
	}

	@Test
	@DisplayName("DEBAND 关闭路径：无 deband/抖动/额外采样，单采与 RGSS 4-tap 逐值保持旧路径")
	void offPathIsLegacyPath() throws IOException {
		String raw = stripComments(read(WORLD_FSH));

		String off = preprocess(raw);
		assertFalse(off.contains("DEBAND"), "关闭路径不得引用 DEBAND 宏/常量");
		assertFalse(off.contains("deband"), "关闭路径不得引用 deband 函数/变量");
		assertFalse(off.contains("dither"), "关闭路径不得引用抖动噪声");
		assertFalse(off.contains("gl_FragCoord"), "关闭路径不得读取屏幕坐标噪声");
		assertFalse(off.contains("textureSize"), "关闭路径不得做邻域 texel 换算");
		assertFalse(off.contains("textureLod"), "关闭路径必须保持原 texture() 路径");
		assertFalse(off.contains("dFdx"), "无 RGSS 关闭路径不得计算导数");
		assertEquals(1, count(off, "texture(Sampler0, texCoord0)"),
				"关闭 deband 且无 RGSS 时只允许原单次 texture(Sampler0, texCoord0)");
		assertTrue(off.contains("color = texture(Sampler0, texCoord0);"), "关闭路径须为原单次采样赋值");
		assertEquals(1, count(mainOf(off), "texture(Sampler0,"), "关闭分支不得有额外纹理取样");

		String rgss = preprocess(raw, "RGSS");
		assertFalse(rgss.contains("DEBAND"), "RGSS 关闭 deband 路径不得引用 DEBAND");
		assertFalse(rgss.contains("dither"), "RGSS 关闭 deband 路径不得含抖动");
		assertFalse(rgss.contains("textureLod"), "关闭 deband 的 RGSS 必须保持原 texture() 4-tap");
		assertFalse(rgss.contains("gl_FragCoord"), "RGSS 关闭 deband 路径不得有屏幕噪声");
		assertEquals(4, count(rgss, "texture(Sampler0, texCoord0"), "RGSS 关闭路径必须恰为原 4 次采样");
		assertTrue(rgss.contains("color = (c1 + c2 + c3 + c4) * 0.25;"), "RGSS 平均权重须不变");
		for(String offset : new String[]{
				"dx * -0.125 + dy * -0.375",
				"dx *  0.375 + dy * -0.125",
				"dx * -0.375 + dy *  0.125",
				"dx *  0.125 + dy *  0.375"}) {
			assertTrue(rgss.contains(offset), "RGSS 关闭路径缺少原采样偏移: " + offset);
		}
		assertFalse(off.contains("52.9829189"), "不得使用 IGN 低频常数");
		assertFalse(off.contains("0.06711056"), "不得使用 IGN 点积系数");
	}

	@Test
	@DisplayName("DEBAND 路径：屏幕空间 13-tap + 2.5/255 门槛（含 alpha）+ center*4/16 + range>0 才 TPDF ±1 LSB 抖动")
	void debandPathStructure() throws IOException {
		String raw = stripComments(read(WORLD_FSH));
		String deband = preprocess(raw, "DEBAND");

		assertTrue(deband.contains("const float DEBAND_RANGE_THRESHOLD = 2.5 / 255.0;"), "阈值须为 2.5/255");
		assertTrue(deband.contains("const float DEBAND_DITHER_SCALE = 1.0 / 255.0;"), "抖动幅值常量须为 1/255");
		assertTrue(deband.contains("vec4 debandSample(vec2 uv, vec2 dx, vec2 dy, out bool smoothed, out float rangeOut)"),
				"debandSample 须接收屏幕导数并用 out 返回 smoothed/range");
		for(int i = 0; i < 12; i++) {
			assertTrue(deband.contains("vec4 n" + i + " = textureLod(Sampler0,"), "缺少邻域采样 n" + i);
		}
		assertEquals(13, count(deband, "textureLod(Sampler0,"),
				"DEBAND 无 RGSS 时必须恰为 13 次显式 LOD 邻域采样（center + n0..n11）");
		// v1.6.9：13-tap 全部按屏幕空间导数 ±1/±2 屏幕像素步进（不依赖源纹理 texel）
		assertFalse(deband.contains("textureSize"), "不得再用 textureSize 换算源 texel 邻域");
		for(String tap : new String[]{
				"vec4 center = textureLod(Sampler0, uv, 0.0);",
				"vec4 n0 = textureLod(Sampler0, uv - dx - dy, 0.0);",
				"vec4 n1 = textureLod(Sampler0, uv - dy, 0.0);",
				"vec4 n2 = textureLod(Sampler0, uv + dx - dy, 0.0);",
				"vec4 n3 = textureLod(Sampler0, uv - dx, 0.0);",
				"vec4 n4 = textureLod(Sampler0, uv + dx, 0.0);",
				"vec4 n5 = textureLod(Sampler0, uv - dx + dy, 0.0);",
				"vec4 n6 = textureLod(Sampler0, uv + dy, 0.0);",
				"vec4 n7 = textureLod(Sampler0, uv + dx + dy, 0.0);",
				"vec4 n8 = textureLod(Sampler0, uv - 2.0 * dx, 0.0);",
				"vec4 n9 = textureLod(Sampler0, uv + 2.0 * dx, 0.0);",
				"vec4 n10 = textureLod(Sampler0, uv - 2.0 * dy, 0.0);",
				"vec4 n11 = textureLod(Sampler0, uv + 2.0 * dy, 0.0);"}) {
			assertTrue(deband.contains(tap), "缺少屏幕空间邻域采样: " + tap);
		}
		// 导数在一致控制流（分支前）求值一次
		assertTrue(deband.contains("vec2 dx = dFdx(texCoord0);"), "缺少屏幕导数 dx");
		assertTrue(deband.contains("vec2 dy = dFdy(texCoord0);"), "缺少屏幕导数 dy");
		int dfdx = deband.indexOf("vec2 dx = dFdx(texCoord0);");
		int dfdy = deband.indexOf("vec2 dy = dFdy(texCoord0);");
		int sampleCall = deband.indexOf("color = debandSample(texCoord0, dx, dy, smoothed, range);");
		assertTrue(dfdx >= 0 && dfdy > dfdx && sampleCall > dfdy,
				"dFdx/dFdy 须在 debandSample 调用前求值（一致控制流）");
		assertEquals(1, count(deband, "dFdx(texCoord0)"), "dFdx 只应计算一次");
		assertEquals(1, count(deband, "dFdy(texCoord0)"), "dFdy 只应计算一次");
		assertTrue(deband.contains("max(max(mx.r - mn.r, mx.g - mn.g), max(mx.b - mn.b, mx.a - mn.a))"),
				"低对比门槛须为逐通道含 alpha 的 max-min");
		assertTrue(deband.contains("rangeOut = range;"), "须把邻域 max-min 传出供抖动门控");
		assertTrue(deband.contains("if(range > DEBAND_RANGE_THRESHOLD) {"), "须以低对比阈值分支");
		assertTrue(deband.contains("smoothed = false;") && deband.contains("return center;"),
				"高对比须保持中心原值并标记 smoothed=false");
		assertTrue(deband.contains("vec4 avg = (center * 4.0 + n0 + n1 + n2 + n3 + n4 + n5 + n6 + n7 + n8 + n9 + n10 + n11) / 16.0;"),
				"低对比加权平均须为 center*4 + 12 邻居 / 16");
		assertTrue(deband.contains("avg.a = center.a;"), "alpha 必须保持中心原值（平滑不改变透明语义）");
		assertTrue(deband.contains("smoothed = true;"), "低对比路径须标记 smoothed=true");
		assertFalse(deband.contains("52.9829189"), "不得使用 IGN 低频常数");
		assertFalse(deband.contains("0.06711056"), "不得使用 IGN 点积系数");
		assertFalse(deband.contains("iTime"), "不得引入时间 uniform（静态内容不能闪）");

		// v1.6.9 抖动：仅低对比且有台阶（smoothed && range > 0；纯平背景不加噪）、仅 RGB、
		// clamp 后加两路独立屏幕像素白噪声哈希组成的 TPDF ±1 LSB
		assertTrue(deband.contains("if(smoothed && range > 0.0) {"), "抖动只能作用于低对比且有台阶的平滑路径");
		assertTrue(deband.contains("color.rgb = clamp(color.rgb, 0.0, 1.0);"), "TPDF 抖动前须 clamp RGB");
		assertTrue(deband.contains("float n1 = ditherNoise(gl_FragCoord.xy);"), "须取第一路屏幕像素哈希 n1");
		assertTrue(deband.contains("float n2 = ditherNoise(gl_FragCoord.xy + vec2(17.0, 31.0));"),
				"须取第二路独立偏移屏幕像素哈希 n2");
		assertTrue(deband.contains("color.rgb += vec3(((n1 + n2) - 1.0) * DEBAND_DITHER_SCALE);"),
				"TPDF 抖动须为 ((n1+n2)-1)*1/255 峰值 ±1 LSB 且只加在 RGB");
		assertEquals(1, count(deband, "if(smoothed && range > 0.0)"), "抖动门控只出现一处");
		assertEquals(1, count(deband, "ditherNoise(gl_FragCoord.xy)"), "第一路 gl_FragCoord.xy 哈希唯一");
		assertEquals(1, count(deband, "ditherNoise(gl_FragCoord.xy + vec2(17.0, 31.0))"), "第二路偏移哈希唯一");
		assertFalse(deband.contains("ditherNoise(gl_FragCoord.xy) - 0.5"), "不得残留旧 ±0.5 LSB 单哈希抖动");
		assertFalse(deband.contains("color.a +="), "alpha 不得被抖动污染");
		assertEquals(1, count(deband, "color.rgb +="), "RGB 抖动只允许出现一处");
		int gateIdx = deband.indexOf("if(smoothed && range > 0.0) {");
		int clampIdx = deband.indexOf("color.rgb = clamp(color.rgb, 0.0, 1.0);");
		int n1Idx = deband.indexOf("float n1 = ditherNoise(gl_FragCoord.xy);");
		int n2Idx = deband.indexOf("float n2 = ditherNoise(gl_FragCoord.xy + vec2(17.0, 31.0));");
		int ditherAdd = deband.indexOf("color.rgb += vec3(((n1 + n2) - 1.0) * DEBAND_DITHER_SCALE);");
		assertTrue(gateIdx >= 0 && clampIdx > gateIdx && n1Idx > clampIdx && n2Idx > n1Idx && ditherAdd > n2Idx,
				"抖动顺序须为 range>0 门控 → clamp → n1 → n2 → RGB 加法");

		// 非相干白噪声哈希（Dave Hoskins hash13 截取，与 window.fsh 同款）
		assertEquals(1, count(deband, "float ditherNoise(vec2 pixel)"), "ditherNoise 函数须唯一");
		assertTrue(deband.contains("vec3 p3 = fract(vec3(pixel.xyx) * 0.1031);"),
				"抖动须为非相干哈希：初始 fract 混淆");
		assertTrue(deband.contains("p3 += dot(p3, p3.yzx + 33.33);"), "抖动须为非相干哈希：点积混合");
		assertTrue(deband.contains("return fract((p3.x + p3.y) * p3.z);"), "抖动须为非相干哈希：输出 0..1");

		// 抖动时机：discard/alpha 语义处理之后、fragColor 写出之前；高对比/NO_COLOR 不经过
		int discardIdx = deband.indexOf("discard;");
		int fragIdx = deband.indexOf("fragColor = color;");
		assertTrue(discardIdx >= 0 && gateIdx > discardIdx && fragIdx > gateIdx,
				"抖动须在 discard/alpha 处理之后、fragColor 前");
		assertFalse(deband.contains("texture(Sampler0,"), "DEBAND 路径应全部使用显式 LOD 0 采样");
	}

	@Test
	@DisplayName("DEBAND + RGSS：高对比回退 4-tap RGSS；低对比跳过 RGSS 只做屏幕空间 13-tap")
	void debandWithRgssSkipsRgssOnSmoothRegions() throws IOException {
		String raw = stripComments(read(WORLD_FSH));
		String both = preprocess(raw, "DEBAND", "RGSS");

		assertEquals(17, count(both, "textureLod(Sampler0,"),
				"DEBAND+RGSS 编译路径 = 13-tap 邻域 + 4-tap RGSS 高对比回退（显式 LOD 0）");
		assertTrue(both.contains("color = (c1 + c2 + c3 + c4) * 0.25;"), "高对比回退须保持 RGSS 平均公式");
		for(String offset : new String[]{
				"dx * -0.125 + dy * -0.375",
				"dx *  0.375 + dy * -0.125",
				"dx * -0.375 + dy *  0.125",
				"dx *  0.125 + dy *  0.375"}) {
			assertTrue(both.contains(offset), "DEBAND+RGSS 缺少 RGSS 偏移: " + offset);
		}

		// 低对比平滑路径不执行 RGSS：4-tap 代码必须位于 if(!smoothed) 分支内
		int notSmoothed = both.indexOf("if(!smoothed) {");
		int rgssSample = both.indexOf("vec4 c1 = textureLod(Sampler0,");
		int dither = both.indexOf("if(smoothed && range > 0.0) {");
		assertTrue(notSmoothed >= 0 && rgssSample > notSmoothed,
				"RGSS 4-tap 必须仅在 !smoothed（高对比）时执行");
		assertTrue(dither > notSmoothed, "抖动应在高对比分支之后、仅对低对比有台阶平滑生效");

		// 导数必须在一致控制流（进入 if(!smoothed) 之前）求值，避免非一致控制流未定义
		int dfdx = both.indexOf("vec2 dx = dFdx(texCoord0);");
		int dfdy = both.indexOf("vec2 dy = dFdy(texCoord0);");
		assertTrue(dfdx >= 0 && dfdy > dfdx && dfdx < notSmoothed,
				"dFdx/dFdy 须在分支前（一致控制流）计算");
		assertEquals(1, count(both, "dFdx(texCoord0)"), "dFdx 只应计算一次");
		assertEquals(1, count(both, "dFdy(texCoord0)"), "dFdy 只应计算一次");
		assertFalse(both.contains("texture(Sampler0,"), "DEBAND 路径应全部使用显式 LOD 0 采样");
	}

	@Test
	@DisplayName("alpha 语义：cutout 0.6 discard/强制 1、translucent 0.001、平滑保持中心 alpha")
	void alphaSemanticsPreserved() throws IOException {
		String raw = stripComments(read(WORLD_FSH));

		String cutout = preprocess(raw, "DEBAND", "ALPHA_CUTOUT");
		assertTrue(cutout.contains("if(color.a < 0.6) {"), "ALPHA_CUTOUT 须保留 0.6 discard 门槛");
		assertTrue(cutout.contains("color.a = 1.0;"), "ALPHA_CUTOUT 须强制 alpha=1");
		assertFalse(cutout.contains("if(color.a < 0.001)"), "ALPHA_CUTOUT 不应走普通 0.001 门槛");
		assertFalse(cutout.contains("color = vec4(vec3(0.0), color.a);"), "ALPHA_CUTOUT 不应注入 NO_COLOR");

		String translucent = preprocess(raw, "DEBAND");
		assertTrue(translucent.contains("if(color.a < 0.001) {"), "非 cutout 须保留 0.001 discard 门槛");
		assertFalse(translucent.contains("color.a = 1.0;"), "非 cutout 不得强制 alpha=1");
		assertTrue(translucent.contains("avg.a = center.a;"), "平滑路径须保持中心 alpha");
	}

	@Test
	@DisplayName("NO_COLOR 背面：即使误配 DEBAND 宏也完全剥离 deband/dither")
	void noColorBackFaceHasNoDebandOrDither() throws IOException {
		String raw = stripComments(read(WORLD_FSH));
		String noColor = preprocess(raw, "DEBAND", "NO_COLOR");
		String main = mainOf(noColor);

		assertFalse(noColor.contains("debandSample"), "NO_COLOR 不应编译 deband 邻域函数");
		assertFalse(noColor.contains("ditherNoise"), "NO_COLOR 不应编译抖动函数");
		assertFalse(noColor.contains("gl_FragCoord"), "NO_COLOR 不得读取屏幕坐标噪声");
		assertFalse(noColor.contains("textureSize"), "NO_COLOR 不得做邻域 texel 换算");
		assertFalse(noColor.contains("dFdx("), "NO_COLOR 不应计算屏幕导数");
		assertFalse(noColor.contains("dFdy("), "NO_COLOR 不应计算屏幕导数");
		assertFalse(noColor.contains("rangeOut"), "NO_COLOR 不应编译低对比 range 门控");
		assertFalse(main.contains("textureLod"), "NO_COLOR 背面不得使用邻域/显式 LOD 采样");
		assertTrue(main.contains("color = texture(Sampler0, texCoord0);"), "NO_COLOR 须保留原单次采样");
		assertTrue(main.contains("color = vec4(vec3(0.0), color.a);"), "NO_COLOR 背面仍输出纯黑");

		String noColorOnly = preprocess(raw, "NO_COLOR");
		assertFalse(noColorOnly.contains("DEBAND"), "NO_COLOR 无 DEBAND 时不得有 deband 代码");
		assertTrue(mainOf(noColorOnly).contains("color = vec4(vec3(0.0), color.a);"));
	}

	@Test
	@DisplayName("抖动哈希分布均匀（Dave Hoskins hash13 复算：均值/方差/十分位/相邻相关性；世界着色器两路偏移组成 TPDF）")
	void hashDistributionIsUniform() throws IOException {
		String world = stripComments(read(WORLD_FSH));
		String offscreen = stripComments(read(OFFSCREEN_FSH));
		for(String code : new String[]{world, offscreen}) {
			assertTrue(code.contains("vec3 p3 = fract(vec3(pixel.xyx) * 0.1031);"));
			assertTrue(code.contains("p3 += dot(p3, p3.yzx + 33.33);"));
			assertTrue(code.contains("return fract((p3.x + p3.y) * p3.z);"));
		}
		assertTrue(world.contains("float n1 = ditherNoise(gl_FragCoord.xy);"));
		assertTrue(world.contains("float n2 = ditherNoise(gl_FragCoord.xy + vec2(17.0, 31.0));"));

		final int size = 256;
		float[] values = new float[size * size];
		double sum = 0.0;
		int[] deciles = new int[10];
		int idx = 0;
		for(int y = 0; y < size; y++) {
			for(int x = 0; x < size; x++) {
				float v = hash13(x + 0.5f, y + 0.5f);
				values[idx++] = v;
				sum += v;
				int d = Math.min(9, (int) (v * 10.0f));
				deciles[d]++;
			}
		}
		double mean = sum / values.length;
		double var = 0.0;
		for(float v : values) var += (v - mean) * (v - mean);
		var /= values.length;
		assertTrue(mean > 0.485 && mean < 0.515, "哈希均值应接近 0.5，实际 " + mean);
		assertTrue(var > 0.078 && var < 0.089, "哈希方差应接近均匀分布 1/12≈0.0833，实际 " + var);
		double expectedDecile = values.length / 10.0;
		for(int d = 0; d < 10; d++) {
			assertTrue(deciles[d] > expectedDecile * 0.8 && deciles[d] < expectedDecile * 1.2,
					"十分位 " + d + " 计数偏离均匀: " + deciles[d]);
		}
		// 相邻屏幕像素相关性应接近 0（白噪声，无相干条纹/环）
		double corrX = correlation(values, size, true);
		double corrY = correlation(values, size, false);
		assertTrue(Math.abs(corrX) < 0.03, "X 相邻像素相关性过高: " + corrX);
		assertTrue(Math.abs(corrY) < 0.03, "Y 相邻像素相关性过高: " + corrY);

		// 同像素确定性：再次调用必须同值，且仅依赖 x/y（无时间维度）
		assertEquals(hash13(123.5f, 77.5f), hash13(123.5f, 77.5f), 0.0f);
	}

	@Test
	@DisplayName("TPDF 双哈希抖动统计：零均值、方差≈1/6、峰值 ±1 LSB，整数平台被向两侧打破")
	void tpdfDitherStatistics() {
		final int size = 128;
		double sum = 0.0;
		double sumSq = 0.0;
		int count = 0;
		int[] qCounts = new int[3]; // 4/5/6（整数 5 抖动后）
		for(int y = 0; y < size; y++) {
			for(int x = 0; x < size; x++) {
				float n1 = hash13(x + 0.5f, y + 0.5f);
				float n2 = hash13(x + 17.5f, y + 31.5f);
				double v = n1 + n2 - 1.0; // 单位：LSB（shader 再乘 1/255）
				assertTrue(v >= -1.0 && v <= 1.0, "TPDF 峰值须为 ±1 LSB: " + v);
				sum += v;
				sumSq += v * v;
				count++;
				int q = (int) Math.round(5.0 + v);
				assertTrue(q >= 4 && q <= 6, "±1 LSB 抖动最多跨 1 级: " + q);
				qCounts[q - 4]++;
			}
		}
		double mean = sum / count;
		double variance = sumSq / count - mean * mean;
		assertTrue(Math.abs(mean) < 0.02, "TPDF 零均值无偏，实际 " + mean);
		// 两路独立均匀 [0,1) 之和减 1：Var = 2*(1/12) = 1/6 ≈ 0.1667
		assertTrue(variance > 0.145 && variance < 0.19, "TPDF 方差应接近 1/6，实际 " + variance);
		assertTrue(qCounts[0] > 0 && qCounts[2] > 0,
				"整数 5 应被抖动到 4/6 两侧（打破 8-bit 整数平台）: 4=" + qCounts[0] + " 6=" + qCounts[2]);
		assertTrue(qCounts[1] > count * 0.4, "大部分仍落在 5 附近（小能量 ±1 LSB）");
	}

	private static double correlation(float[] values, int size, boolean horizontal) {
		double sx = 0, sy = 0, sxx = 0, syy = 0, sxy = 0;
		int n = 0;
		for(int y = 0; y < size; y++) {
			for(int x = 0; x < size; x++) {
				int x2 = horizontal ? x + 1 : x;
				int y2 = horizontal ? y : y + 1;
				if(x2 >= size || y2 >= size) continue;
				float a = values[y * size + x];
				float b = values[y2 * size + x2];
				sx += a; sy += b; sxx += a * a; syy += b * b; sxy += a * b;
				n++;
			}
		}
		double num = n * sxy - sx * sy;
		double den = Math.sqrt((n * sxx - sx * sx) * (n * syy - sy * sy));
		return den == 0.0 ? 0.0 : num / den;
	}

	/** CPU 逐运算复刻 shader 中 Dave Hoskins hash13（float 精度，pixel.xyx = (x,y,x)）。 */
	private static float hash13(float px, float py) {
		float p0 = fract(px * 0.1031f);
		float p1 = fract(py * 0.1031f);
		float p2 = fract(px * 0.1031f); // vec3(pixel.xyx) = (x, y, x)
		float d = p0 * (p1 + 33.33f) + p1 * (p2 + 33.33f) + p2 * (p0 + 33.33f);
		p0 += d;
		p1 += d;
		p2 += d;
		return fract((p0 + p1) * p2);
	}

	private static float fract(float v) {
		return v - (float) Math.floor(v);
	}
}
