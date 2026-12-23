package dev.evvie.waylandcraft.render;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.VertexFormat;

import net.minecraft.resources.Identifier;

/**
 * v1.6.7：世界窗口 DEBAND 管线/RenderType 选择与 Iris 回退门控静态自检：
 * - 4 个 DEBAND 管线变体（cutout/translucent × 无/有 RGSS）均有唯一 location、
 *   正确 shader define（DEBAND 必选，RGSS 仅抗锯齿变体，cutout/translucent 匹配）；
 * - RenderType 经 Util.memoize 缓存并显式绑定 WINDOW_SAMPLER；
 * - 所有世界窗口正面路径（flat / 曲面 / 曲面裁切 / ArcBox）统一走
 *   selectWindowRenderType(cutout, antialias, WindowDeband.current())；
 *   背面 background 路径不带 DEBAND；
 * - Iris 回退改为 shaderPackActive()（Iris 加载且光影包启用），避免"装了 Iris
 *   但关闭光影"时错误回退到原版管线导致 DEBAND 不生效；
 * - RenderPipeline.builder().withShaderDefine("DEBAND") 产生独立 ShaderDefines
 *   与独立 RenderPipeline 实例（GlDevice pipelineCache 以实例为 key，shaderCache
 *   key 含 ShaderDefines；与既有 RGSS 变体一致）。
 */
class WindowDebandPipelineTest {

	private static final Path ROOT = Path.of(System.getProperty("user.dir"));
	private static final String RENDER_UTILS =
			"src/main/java/dev/evvie/waylandcraft/render/RenderUtils.java";
	private static final String IRIS_COMPAT =
			"src/main/java/dev/evvie/waylandcraft/render/IrisCompat.java";

	private static String read(String rel) throws IOException {
		return Files.readString(ROOT.resolve(rel), StandardCharsets.UTF_8);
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

	private static String block(String java, String startMarker, String endMarker) {
		int start = java.indexOf(startMarker);
		assertTrue(start >= 0, "缺少标记: " + startMarker);
		int end = java.indexOf(endMarker, start + startMarker.length());
		assertTrue(end > start, "标记未闭合: " + startMarker);
		return java.substring(start, end);
	}

	@Test
	@DisplayName("4 个 DEBAND 管线：唯一 location、DEBAND 宏、RGSS 仅抗锯齿、blend/cutout 匹配")
	void debandPipelinesHaveUniqueLocationsAndDefines() throws IOException {
		String java = read(RENDER_UTILS);

		Map<String, String[]> expect = new LinkedHashMap<>();
		// field -> {location, alphaCutout, deband, rgss, translucent}
		expect.put("WINDOW_CUTOUT_DEBAND_PIPELINE",
				new String[]{"pipeline/window_cutout_deband", "true", "true", "false", "false"});
		expect.put("WINDOW_TRANSLUCENT_DEBAND_PIPELINE",
				new String[]{"pipeline/window_translucent_deband", "false", "true", "false", "true"});
		expect.put("WINDOW_CUTOUT_DEBAND_ANTIALIASING_PIPELINE",
				new String[]{"pipeline/window_cutout_deband_antialias", "true", "true", "true", "false"});
		expect.put("WINDOW_TRANSLUCENT_DEBAND_ANTIALIASING_PIPELINE",
				new String[]{"pipeline/window_translucent_deband_antialias", "false", "true", "true", "true"});

		Set<String> locations = new LinkedHashSet<>();
		for(Map.Entry<String, String[]> e : expect.entrySet()) {
			String field = e.getKey();
			String[] v = e.getValue();
			String b = block(java, field + " =", ".build();");
			assertTrue(b.contains("RenderPipeline.builder(WINDOW_PIPELINE_SNIPPET)"),
					field + " 须复用 WINDOW_PIPELINE_SNIPPET（同 vertex/fragment shader、Sampler0、POSITION_TEX）");
			assertTrue(b.contains(".withLocation(Identifier.fromNamespaceAndPath(WaylandCraftCommon.MOD_ID, \""
							+ v[0] + "\"))"),
					field + " location 须为 " + v[0]);
			assertTrue(b.contains(".withShaderDefine(\"DEBAND\")"), field + " 缺少 DEBAND 宏");
			assertEquals(Boolean.parseBoolean(v[1]), b.contains(".withShaderDefine(\"ALPHA_CUTOUT\")"),
					field + " ALPHA_CUTOUT 宏不匹配");
			assertEquals(Boolean.parseBoolean(v[3]), b.contains(".withShaderDefine(\"RGSS\")"),
					field + " RGSS 宏不匹配（仅抗锯齿变体应有）");
			assertEquals(Boolean.parseBoolean(v[4]), b.contains("new ColorTargetState(BlendFunction.TRANSLUCENT)"),
					field + " 半透明混合状态不匹配");
			assertTrue(locations.add(v[0]), "DEBAND 管线 location 重复: " + v[0]);
			// location 在源码中唯一（带引号精确匹配；deband 是 deband_antialias 前缀，必须带右引号）
			assertEquals(1, count(java, "\"" + v[0] + "\""), "管线 location 须唯一: " + v[0]);
		}
		assertEquals(4, locations.size());
		assertEquals(4, count(java, ".withShaderDefine(\"DEBAND\")"), "DEBAND 宏应只用于 4 个世界窗口管线");

		// 背面 NO_COLOR 管线不得带 DEBAND（背面不参与去色带/抖动）
		String cutoutBg = block(java, "WINDOW_CUTOUT_BACKGROUND_PIPELINE =", ".build();");
		String translucentBg = block(java, "WINDOW_TRANSLUCENT_BACKGROUND_PIPELINE =", ".build();");
		assertFalse(cutoutBg.contains("DEBAND"), "cutout 背面管线不得带 DEBAND");
		assertFalse(translucentBg.contains("DEBAND"), "translucent 背面管线不得带 DEBAND");
		assertTrue(cutoutBg.contains(".withShaderDefine(\"NO_COLOR\")"));
		assertTrue(translucentBg.contains(".withShaderDefine(\"NO_COLOR\")"));
	}

	@Test
	@DisplayName("4 个 DEBAND RenderType：Util.memoize 缓存、对应管线、显式 WINDOW_SAMPLER")
	void debandRenderTypesMemoizedAndLinearSampled() throws IOException {
		String java = read(RENDER_UTILS);
		String[][] fields = {
				{"WINDOW_CUTOUT_DEBAND", "WINDOW_CUTOUT_DEBAND_PIPELINE", "window_cutout_deband"},
				{"WINDOW_TRANSLUCENT_DEBAND", "WINDOW_TRANSLUCENT_DEBAND_PIPELINE", "window_translucent_deband"},
				{"WINDOW_CUTOUT_DEBAND_ANTIALIAS", "WINDOW_CUTOUT_DEBAND_ANTIALIASING_PIPELINE", "window_cutout_deband_antialias"},
				{"WINDOW_TRANSLUCENT_DEBAND_ANTIALIAS", "WINDOW_TRANSLUCENT_DEBAND_ANTIALIASING_PIPELINE", "window_translucent_deband_antialias"}
		};
		for(String[] f : fields) {
			String b = block(java, f[0] + " = Util.memoize(", "\n\t);");
			assertTrue(b.contains("RenderSetup setup = RenderSetup.builder(" + f[1] + ")"),
					f[0] + " 须绑定对应管线 " + f[1]);
			assertTrue(b.contains(".withTexture(\"Sampler0\", identifier, WINDOW_SAMPLER)"),
					f[0] + " 须显式绑定 LINEAR WINDOW_SAMPLER");
			assertTrue(b.contains(".createRenderSetup();"));
			assertTrue(b.contains("return RenderType.create(\"" + f[2] + "\", setup);"),
					f[0] + " RenderType 名称须唯一且稳定: " + f[2]);
		}
	}

	@Test
	@DisplayName("选择器：8 种组合映射正确；flat/曲面/裁切/ArcBox 均按 WindowDeband.current() 选 DEBAND")
	void selectionCoversAllWorldPathsAndCombinations() throws IOException {
		String java = read(RENDER_UTILS);

		String helper = block(java,
				"private static Function<Identifier, RenderType> selectWindowRenderType(",
				"\n\t}\n");
		assertTrue(helper.contains("if(deband) {"), "选择器须优先判断 deband 开关");
		assertTrue(helper.contains("if(antialias) return cutout ? WINDOW_CUTOUT_DEBAND_ANTIALIAS : WINDOW_TRANSLUCENT_DEBAND_ANTIALIAS;"),
				"缺 deband+antialias+cutout/translucent 映射");
		assertTrue(helper.contains("return cutout ? WINDOW_CUTOUT_DEBAND : WINDOW_TRANSLUCENT_DEBAND;"),
				"缺 deband 无抗锯齿 cutout/translucent 映射");
		assertTrue(helper.contains("if(antialias) return cutout ? WINDOW_CUTOUT_ANTIALIAS : WINDOW_TRANSLUCENT_ANTIALIAS;"),
				"缺关闭 deband 的抗锯齿旧映射");
		assertTrue(helper.contains("return cutout ? WINDOW_CUTOUT : WINDOW_TRANSLUCENT;"),
				"缺关闭 deband 的旧映射（/wl deband off 须逐值回旧管线）");

		// 4 个世界窗口正面入口：flat / 完整曲面 / 曲面裁切 / ArcBox
		assertEquals(4, count(java, "WindowDeband.current()"),
				"所有世界窗口正面路径都须读取 WindowDeband.current()");
		assertEquals(4, count(java, "selectWindowRenderType(cutout, antialias, WindowDeband.current())"),
				"4 个世界窗口正面路径都须经 selectWindowRenderType 选择 DEBAND 变体");
		// 旧的前台直接三元选择不得残留（否则某些路径永远拿不到 DEBAND）
		assertFalse(java.contains("if(antialias) renderType = cutout ? WINDOW_CUTOUT_ANTIALIAS"),
				"flat 路径残留旧前台选择");
		assertFalse(java.contains(": (cutout ? WINDOW_CUTOUT_ANTIALIAS : WINDOW_TRANSLUCENT_ANTIALIAS)"),
				"曲面/ArcBox 路径残留旧前台选择");
		assertEquals(1, count(java, "if(antialias) return cutout ? WINDOW_CUTOUT_ANTIALIAS"),
				"旧前台映射只允许存在于选择器内");
		assertEquals(1, count(java, "if(antialias) return cutout ? WINDOW_CUTOUT_DEBAND_ANTIALIAS"),
				"DEBAND 前台映射只允许存在于选择器内");

		// 背面保持 background NO_COLOR 类型，不引入 deband
		assertEquals(4, count(java, "WINDOW_BACKGROUND_CUTOUT : WINDOW_BACKGROUND_TRANSLUCENT"),
				"4 处背面选择须保持 background 类型");
		assertFalse(java.contains("WINDOW_BACKGROUND_CUTOUT_DEBAND"), "背面不得有 DEBAND 变体");
		assertFalse(java.contains("WINDOW_BACKGROUND_TRANSLUCENT_DEBAND"), "背面不得有 DEBAND 变体");
	}

	@Test
	@DisplayName("Iris 门控：RenderUtils 全部改用 shaderPackActive()，保留 LINEAR_ENTITY 回退")
	void irisFallbackGatedByActiveShaderPack() throws IOException {
		String java = read(RENDER_UTILS);
		assertFalse(java.contains("IrisCompat.isIrisLoaded()"),
				"RenderUtils 不得再以 isIrisLoaded() 作为回退门（装 Iris 关光影会误回退、DEBAND 失效）");
		assertEquals(6, count(java, "IrisCompat.shaderPackActive()"),
				"4 个世界窗口路径 + 2D GUI 路径（含总览 UV 裁切重载）都须用 shaderPackActive()");
		assertEquals(4, count(java, "if(IrisCompat.shaderPackActive())"),
				"4 个世界窗口方法的回退门须为 if(IrisCompat.shaderPackActive())");
		assertTrue(java.contains("IrisCompat.shaderPackActive() ? RenderPipelines.GUI_TEXTURED : WINDOW_BLIT"),
				"2D GUI 回退门须同步改为 shaderPackActive()");
		assertEquals(4, count(java, "cutout ? LINEAR_ENTITY_CUTOUT : LINEAR_ENTITY_TRANSLUCENT"),
				"光影包启用时仍须保留 4 处 LINEAR_ENTITY 世界窗口回退");
		assertTrue(java.contains("RenderPipelines.ENTITY_CUTOUT"), "Iris 回退须保留原版 ENTITY_CUTOUT 管线");
		assertTrue(java.contains("RenderPipelines.ENTITY_TRANSLUCENT"), "Iris 回退须保留原版 ENTITY_TRANSLUCENT 管线");

		String iris = read(IRIS_COMPAT);
		String method = block(iris, "public static boolean shaderPackActive()", "\n\t}");
		assertTrue(method.contains("return IRIS_LOADED && isShaderPackInUse();"),
				"shaderPackActive 须为 IRIS_LOADED && isShaderPackInUse()");
		assertTrue(iris.contains("public static boolean isIrisLoaded()"), "isIrisLoaded 仍保留供其他调用");
	}

	@Test
	@DisplayName("DEBAND 宏产生独立 ShaderDefines/RenderPipeline 缓存键（与 RGSS 变体同机制）")
	void debandDefineProducesDistinctPipelineCacheKeys() {
		Identifier shader = Identifier.fromNamespaceAndPath("waylandcraft", "core/rendertype_window");
		Identifier loc = Identifier.fromNamespaceAndPath("waylandcraft", "pipeline/window_cutout_deband_test");

		RenderPipeline cutout = RenderPipeline.builder()
				.withLocation(loc)
				.withVertexShader(shader)
				.withFragmentShader(shader)
				.withVertexFormat(DefaultVertexFormat.POSITION_TEX, VertexFormat.Mode.QUADS)
				.withShaderDefine("ALPHA_CUTOUT")
				.build();
		RenderPipeline cutoutDeband = RenderPipeline.builder()
				.withLocation(loc)
				.withVertexShader(shader)
				.withFragmentShader(shader)
				.withVertexFormat(DefaultVertexFormat.POSITION_TEX, VertexFormat.Mode.QUADS)
				.withShaderDefine("ALPHA_CUTOUT")
				.withShaderDefine("DEBAND")
				.build();
		RenderPipeline cutoutDebandRgss = RenderPipeline.builder()
				.withLocation(loc)
				.withVertexShader(shader)
				.withFragmentShader(shader)
				.withVertexFormat(DefaultVertexFormat.POSITION_TEX, VertexFormat.Mode.QUADS)
				.withShaderDefine("ALPHA_CUTOUT")
				.withShaderDefine("DEBAND")
				.withShaderDefine("RGSS")
				.build();
		RenderPipeline cutoutDebandSecond = RenderPipeline.builder()
				.withLocation(loc)
				.withVertexShader(shader)
				.withFragmentShader(shader)
				.withVertexFormat(DefaultVertexFormat.POSITION_TEX, VertexFormat.Mode.QUADS)
				.withShaderDefine("ALPHA_CUTOUT")
				.withShaderDefine("DEBAND")
				.build();

		// ShaderDefines 是 GlDevice.ShaderCompilationKey 的组成部分
		assertFalse(cutout.getShaderDefines().flags().contains("DEBAND"));
		assertTrue(cutoutDeband.getShaderDefines().flags().contains("DEBAND"));
		assertTrue(cutoutDebandRgss.getShaderDefines().flags().contains("DEBAND"));
		assertTrue(cutoutDebandRgss.getShaderDefines().flags().contains("RGSS"));
		assertNotEquals(cutout.getShaderDefines(), cutoutDeband.getShaderDefines(),
				"DEBAND 宏必须改变 ShaderDefines（shader 缓存键）");
		assertNotEquals(cutoutDeband.getShaderDefines(), cutoutDebandRgss.getShaderDefines(),
				"RGSS 宏必须继续区分抗锯齿变体");
		assertEquals(cutoutDeband.getShaderDefines(), cutoutDebandSecond.getShaderDefines());

		// RenderPipeline 未覆写 equals/hashCode → 每个 build() 实例都是独立 pipelineCache key
		assertEquals(loc, cutout.getLocation());
		assertEquals(loc, cutoutDeband.getLocation());
		assertNotEquals(cutout, cutoutDeband, "DEBAND 管线须与旧管线为不同 RenderPipeline 实例（pipelineCache key）");
		assertNotEquals(cutoutDeband, cutoutDebandRgss, "RGSS 变体须为不同 RenderPipeline 实例");
		assertNotEquals(cutoutDeband, cutoutDebandSecond, "即使 location/defines 相同，不同 build() 实例也不可共享 pipelineCache key");
	}
}
