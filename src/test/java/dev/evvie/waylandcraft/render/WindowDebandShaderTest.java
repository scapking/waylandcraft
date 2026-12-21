package dev.evvie.waylandcraft.render;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.mojang.blaze3d.buffers.Std140SizeCalculator;

/**
 * v1.6.4 追加：window.fsh / window.vsh 去色带实现的静态自检（GLSL 无法在纯 JVM
 * 单测里编译，这里钉死结构/常量/UBO 布局同步，真机验收步骤见交付报告）：
 * - #version 330、括号/花括号平衡（去注释后）；
 * - vsh/fsh 的 WindowInfo UBO 字段顺序一致（alphaBlend → deband → compat），
 *   deband 填进 std140 原对齐空洞，块大小仍 96 与 Java WindowInfoUniform 一致；
 * - fsh 含 13-tap 邻域采样（center + 12 邻居）、低对比门槛、平滑、compat 之后
 *   clamp 后抖动；关闭分支仍为原单次 texture(Sampler0, texCoord) 路径；
 * - Java 侧 WindowFramebuffer 以 WindowDeband.current() && IrisCompat.shaderPackActive()
 *   门控离屏 deband（正常路径世界 shader 承担），写顺序与 shader 同步。
 */
class WindowDebandShaderTest {

	private static final Path ROOT = Path.of(System.getProperty("user.dir"));
	private static final String FSH = "src/main/resources/assets/waylandcraft/shaders/window.fsh";
	private static final String VSH = "src/main/resources/assets/waylandcraft/shaders/window.vsh";
	private static final String FRAMEBUFFER_JAVA =
			"src/main/java/dev/evvie/waylandcraft/render/WindowFramebuffer.java";

	private static String read(String rel) throws IOException {
		return Files.readString(ROOT.resolve(rel), StandardCharsets.UTF_8);
	}

	/** 去掉 // 行注释与 /* * / 块注释（保留换行，避免把注释里的括号算进来）。 */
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

	@Test
	@DisplayName("两个 shader 均 #version 330 且去注释后花括号/圆括号平衡")
	void versionAndBalancedDelimiters() throws IOException {
		for(String rel : new String[] {FSH, VSH}) {
			String src = read(rel);
			assertTrue(src.startsWith("#version 330"), rel + " 必须以 #version 330 开头");
			String code = stripComments(src);
			assertEquals(count(code, "{"), count(code, "}"), rel + " 花括号不平衡");
			assertEquals(count(code, "("), count(code, ")"), rel + " 圆括号不平衡");
		}
	}

	@Test
	@DisplayName("WindowInfo UBO 布局 vsh/fsh/Java 三处同步，deband 填对齐空洞、大小仍 96")
	void uboLayoutSynchronized() throws IOException {
		for(String rel : new String[] {FSH, VSH}) {
			String code = stripComments(read(rel));
			int blockStart = code.indexOf("uniform WindowInfo {");
			assertTrue(blockStart >= 0, rel + " 缺 WindowInfo 块");
			int blockEnd = code.indexOf("};", blockStart);
			assertTrue(blockEnd > blockStart, rel + " WindowInfo 块未闭合");
			String block = code.substring(blockStart, blockEnd);
			int mat = block.indexOf("mat4 transform;");
			int alpha = block.indexOf("float alphaBlend;");
			int deband = block.indexOf("float deband;");
			int compat = block.indexOf("vec4 compat;");
			assertTrue(mat >= 0 && alpha > mat && deband > alpha && compat > deband,
					rel + " UBO 字段顺序须为 mat4 -> alphaBlend -> deband -> compat: " + block);
		}

		// std140: mat4@0(64) + alphaBlend@64(4) + deband@68(4) + compat@80(16) = 96。
		int newSize = new Std140SizeCalculator().putMat4f().putFloat().putFloat().putVec4().get();
		int oldSize = new Std140SizeCalculator().putMat4f().putFloat().putVec4().get();
		assertEquals(96, newSize, "加入 deband 后块大小必须仍为 96（填原 alphaBlend 后空洞）");
		assertEquals(oldSize, newSize, "deband 不得改变 UBO 块大小");

		String java = read(FRAMEBUFFER_JAVA);
		String eq = "new Std140SizeCalculator().putMat4f().putFloat().putFloat().putVec4().get()";
		assertTrue(java.contains(eq), "WindowInfoUniform.SIZE 须包含 deband float 槽");
		String writer = "putMat4f(mat).putFloat(alpha ? 0.0f : 1.0f)";
		String debandWrite = "putFloat(WindowDeband.shaderFlag(deband))";
		int alphaIdx = java.indexOf(writer);
		int debandIdx = java.indexOf(debandWrite);
		int vec4Idx = java.indexOf(".putVec4(new Vector4f(compat[0]", Math.max(0, alphaIdx));
		assertTrue(alphaIdx >= 0 && debandIdx > alphaIdx && vec4Idx > debandIdx,
				"Java WindowInfoUniform.write 顺序须与 shader 一致：mat4 -> alphaBlend -> deband -> compat");
	}

	@Test
	@DisplayName("window.fsh：13-tap 邻域 + 低对比门槛 + 权重平均 + (compat 后) clamp 后非相干哈希抖动")
	void fshDebandStructure() throws IOException {
		String raw = read(FSH);
		String code = stripComments(raw);

		// 13-tap：中心 + n0..n11 共 12 邻居；另有 disabled 分支 1 次原采样 = 14 次
		for(int i = 0; i < 12; i++) {
			assertTrue(code.contains("vec4 n" + i + " = texture(Sampler0,"), "缺少邻域采样 n" + i);
		}
		assertEquals(14, count(code, "texture(Sampler0,"),
				"应为 center + 12 邻居 + 关闭分支原采样 = 14 次 Sampler0 取得");
		assertTrue(code.contains("textureSize(Sampler0, 0)"), "texel 尺寸须用 textureSize 动态取得");
		assertTrue(code.contains("DEBAND_RANGE_THRESHOLD = 2.5 / 255.0"), "阈值须为 2.5/255");
		assertTrue(code.contains("DEBAND_STRENGTH = 1.0"), "平滑强度须为 1.0");
		assertTrue(code.contains("DEBAND_DITHER_SCALE = 1.0 / 255.0"), "抖动缩放须为 1/255（离屏旧 ±0.5 LSB 路径与世界 TPDF 峰值 ±1 LSB 共用幅值常量）");
		assertTrue(code.contains("max(max(mx.r - mn.r, mx.g - mn.g), max(mx.b - mn.b, mx.a - mn.a))"),
				"低对比门槛须为含 alpha 逐通道 max-min");
		assertTrue(code.contains("center * 4.0") && code.contains("/ 16.0"), "加权平均须为 center*4 + 12 邻居 / 16");
		assertTrue(code.contains("mixed.a = center.a;"), "alpha 必须保持中心原值");
		assertEquals(2, count(code, "if(deband > 0.5)"), "采样与抖动两处都仅由 deband 开关控制");

		// v1.6.6：抖动噪声必须是非相干白噪声哈希（不得回退到 IGN 等结构化低频图案，
		// 其在曲面/透视/缩放重采样下会与像素网格干涉成摩尔纹同心环/动态色斑）。
		assertFalse(code.contains("52.9829189"), "不得使用 IGN 噪声（结构化低频图案会随视角产生摩尔纹）");
		assertFalse(code.contains("0.06711056"), "不得使用 IGN 点积系数");
		assertEquals(1, count(code, "float ditherNoise(vec2 pixel)"), "ditherNoise 函数须唯一");
		assertTrue(code.contains("vec3 p3 = fract(vec3(pixel.xyx) * 0.1031);"),
				"抖动须为非相干哈希：初始 fract 混淆");
		assertTrue(code.contains("p3 += dot(p3, p3.yzx + 33.33);"),
				"抖动须为非相干哈希：点积混合");
		assertTrue(code.contains("return fract((p3.x + p3.y) * p3.z);"),
				"抖动须为非相干哈希：最终输出 0..1");
		assertTrue(code.contains("ditherNoise(gl_FragCoord.xy)"),
				"噪声须取稳定屏幕像素坐标 gl_FragCoord.xy（静态内容不闪、无时间 uniform）");

		// 关闭分支必须是原单次采样路径
		int elseIdx = code.indexOf("} else {");
		assertTrue(elseIdx >= 0, "缺少 deband 关闭分支");
		String afterElse = code.substring(elseIdx + "} else {".length()).trim();
		assertTrue(afterElse.startsWith("color = texture(Sampler0, texCoord);"),
				"关闭 deband 时必须走原单次 texture(Sampler0, texCoord) 路径");

		// 抖动时机：compat 之后、clamp 之后、alpha 混合/discard 之前
		int clampIdx = code.indexOf("color.rgb = clamp(c, 0.0, 1.0);");
		int ditherIdx = code.indexOf("ditherNoise(gl_FragCoord.xy)");
		int alphaIdx = code.indexOf("color.a = color.a + alphaBlend * (1 - color.a);");
		int discardIdx = code.indexOf("discard;");
		assertTrue(clampIdx >= 0 && ditherIdx > clampIdx && alphaIdx > ditherIdx && discardIdx > alphaIdx,
				"抖动须在最终 clamp 之后、alpha 混合与 discard 之前");
		assertTrue(code.contains("fragColor = color;"), "fragColor 输出保持不变");
	}

	@Test
	@DisplayName("Java 侧接线：WindowFramebuffer 仅在 Iris 光影包启用时离屏 deband（避免正常路径双重处理）")
	void javaWiring() throws IOException {
		String java = read(FRAMEBUFFER_JAVA);
		assertTrue(java.contains("boolean deband = WindowDeband.current() && IrisCompat.shaderPackActive();"),
				"正常路径（无 Iris 光影包）世界着色器负责 DEBAND，离屏必须关闭 deband 避免双重处理");
		assertFalse(java.contains("boolean deband = WindowDeband.current();"),
				"不得无条件在离屏开启 deband");
		assertTrue(java.contains("new WindowInfoUniform(poseStack.last().pose(), true, compat, deband)"));
		assertTrue(java.contains("new WindowInfoUniform(poseStack.last().pose(), false, compat, deband)"));
	}
}
