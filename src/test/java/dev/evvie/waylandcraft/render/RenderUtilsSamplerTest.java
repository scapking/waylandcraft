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

/**
 * v1.6.6 追加：世界窗口纹理线性采样静态自检（GL 上下文无法在纯 JVM 单测里跑，
 * 这里钉死 RenderUtils 的采样器参数与 Iris 回退 RenderType 构造，防回归到
 * 纹理默认 NEAREST 采样 → 缩放/曲面/透视下出现摩尔纹同心环）：
 * - WINDOW_SAMPLER 的 min/mag 均为 LINEAR（SamplerCache.getSampler 参数序：
 *   addrU, addrV, minFilter, magFilter, mipmap=false），且 RenderUtils 内不残留
 *   FilterMode.NEAREST；
 * - RenderUtils 中每个 RenderSetup 都显式 withTexture("Sampler0", identifier,
 *   WINDOW_SAMPLER)（RenderSetup.getTextures 在无显式 sampler 时回退纹理默认
 *   sampler：DynamicTexture/FramebufferTexture 默认均为 NEAREST 类）；
 * - Iris 回退不再直接调用 RenderTypes.entityCutout/entityTranslucent（无显式
 *   sampler），而是用同款原版管线 RenderPipelines.ENTITY_CUTOUT /
 *   ENTITY_TRANSLUCENT + WINDOW_SAMPLER 建 RenderSetup，并保持原版标志语义
 *   （useLightmap/useOverlay/affectsCrumbling/outline=AFFECTS_OUTLINE，半透明另有
 *   sortOnUpload）。
 */
class RenderUtilsSamplerTest {

	private static final Path ROOT = Path.of(System.getProperty("user.dir"));
	private static final String RENDER_UTILS =
			"src/main/java/dev/evvie/waylandcraft/render/RenderUtils.java";

	private static String readRenderUtils() throws IOException {
		return Files.readString(ROOT.resolve(RENDER_UTILS), StandardCharsets.UTF_8);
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

	/** 截取 `RenderSetup.builder(<pipeline>)` 到 `.createRenderSetup()` 的链式调用片段。 */
	private static String setupChain(String java, String pipeline) {
		String marker = "RenderSetup.builder(" + pipeline + ")";
		int start = java.indexOf(marker);
		assertTrue(start >= 0, "RenderUtils 缺少 " + pipeline + " 的 RenderSetup 构造");
		int end = java.indexOf(".createRenderSetup()", start);
		assertTrue(end > start, pipeline + " 的 RenderSetup 链未闭合");
		return java.substring(start, end);
	}

	@Test
	@DisplayName("WINDOW_SAMPLER：min/mag 均为 LINEAR，RenderUtils 无 NEAREST 采样器")
	void windowSamplerIsLinearForBothMinAndMag() throws IOException {
		String java = readRenderUtils();
		assertTrue(java.contains("RenderSystem.getSamplerCache().getSampler(AddressMode.CLAMP_TO_EDGE, AddressMode.CLAMP_TO_EDGE, FilterMode.LINEAR, FilterMode.LINEAR, false)"),
				"WINDOW_SAMPLER 须为 CLAMP_TO_EDGE + min=LINEAR + mag=LINEAR + 无 mipmap");
		assertFalse(java.contains("FilterMode.NEAREST"),
				"RenderUtils 不得使用 NEAREST 采样器（缩放/曲面/透视下会产生摩尔纹同心环）");
	}

	@Test
	@DisplayName("所有 RenderSetup 均显式绑定 WINDOW_SAMPLER（覆盖纹理默认 NEAREST）")
	void everyRenderSetupBindsExplicitLinearSampler() throws IOException {
		String java = readRenderUtils();
		int setups = count(java, "RenderSetup.builder(");
		int sampled = count(java, ".withTexture(\"Sampler0\", identifier, WINDOW_SAMPLER)");
		assertTrue(setups >= 12, "应有 10 个自定义窗口管线（含 v1.6.7 DEBAND 4 变体）+ 2 个 Iris 回退 entity 管线的 RenderSetup");
		assertEquals(setups, sampled,
				"每个 RenderSetup 都必须显式绑定 WINDOW_SAMPLER，不得漏用纹理默认 sampler");
	}

	@Test
	@DisplayName("Iris 回退：不再直接调 RenderTypes.entityCutout/Translucent，改用原版管线 + 线性采样器")
	void irisFallbackUsesVanillaPipelinesWithLinearSampler() throws IOException {
		String java = readRenderUtils();
		assertFalse(java.contains("RenderTypes.entityCutout("),
				"不得直接调用 RenderTypes.entityCutout（无显式 sampler，回退纹理默认 NEAREST）");
		assertFalse(java.contains("RenderTypes.entityTranslucent("),
				"不得直接调用 RenderTypes.entityTranslucent（无显式 sampler，回退纹理默认 NEAREST）");

		String cutout = setupChain(java, "RenderPipelines.ENTITY_CUTOUT");
		assertTrue(cutout.contains(".withTexture(\"Sampler0\", identifier, WINDOW_SAMPLER)"),
				"Iris cutout 回退须显式绑定线性 WINDOW_SAMPLER");
		assertTrue(cutout.contains(".useLightmap()"), "Iris cutout 回退须保留 useLightmap（FULL_BRIGHT 语义）");
		assertTrue(cutout.contains(".useOverlay()"), "Iris cutout 回退须保留 useOverlay");
		assertTrue(cutout.contains(".affectsCrumbling()"), "Iris cutout 回退须与原版 entityCutout 标志一致");
		assertTrue(cutout.contains(".setOutline(OutlineProperty.AFFECTS_OUTLINE)"),
				"Iris cutout 回退须与原版无参 entityCutout(identifier) 的 outline=true 语义一致");
		assertFalse(cutout.contains(".sortOnUpload()"), "cutout 不应引入半透明排序标志");

		String translucent = setupChain(java, "RenderPipelines.ENTITY_TRANSLUCENT");
		assertTrue(translucent.contains(".withTexture(\"Sampler0\", identifier, WINDOW_SAMPLER)"),
				"Iris translucent 回退须显式绑定线性 WINDOW_SAMPLER");
		assertTrue(translucent.contains(".useLightmap()"), "Iris translucent 回退须保留 useLightmap");
		assertTrue(translucent.contains(".useOverlay()"), "Iris translucent 回退须保留 useOverlay");
		assertTrue(translucent.contains(".affectsCrumbling()"), "Iris translucent 回退须与原版 entityTranslucent 标志一致");
		assertTrue(translucent.contains(".sortOnUpload()"), "Iris translucent 回退须保留 sortOnUpload");
		assertTrue(translucent.contains(".setOutline(OutlineProperty.AFFECTS_OUTLINE)"),
				"Iris translucent 回退须与原版无参 entityTranslucent(identifier) 的 outline=true 语义一致");
	}
}
