package dev.evvie.waylandcraft.render;

import java.util.function.Function;
import java.util.function.Supplier;

import com.mojang.blaze3d.pipeline.BlendFunction;
import com.mojang.blaze3d.pipeline.ColorTargetState;
import com.mojang.blaze3d.pipeline.DepthStencilState;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.textures.AddressMode;
import com.mojang.blaze3d.textures.FilterMode;
import com.mojang.blaze3d.textures.GpuSampler;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.PoseStack.Pose;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.VertexFormat;

import dev.evvie.waylandcraft.WaylandCraft;
import dev.evvie.waylandcraft.WaylandCraftCommon;
import dev.evvie.waylandcraft.mixin.IGuiGraphicsExtractor;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.SubmitNodeCollector.CustomGeometryRenderer;
import net.minecraft.client.renderer.rendertype.RenderSetup;
import net.minecraft.client.renderer.rendertype.RenderSetup.OutlineProperty;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.resources.Identifier;
import net.minecraft.util.LightCoordsUtil;
import net.minecraft.util.Util;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3f;

public class RenderUtils {
	
	private static final RenderPipeline.Snippet WINDOW_PIPELINE_SNIPPET = RenderPipeline.builder(RenderPipelines.MATRICES_PROJECTION_SNIPPET)
			.withVertexShader(Identifier.fromNamespaceAndPath(WaylandCraftCommon.MOD_ID, "core/rendertype_window"))
			.withFragmentShader(Identifier.fromNamespaceAndPath(WaylandCraftCommon.MOD_ID, "core/rendertype_window"))
			.withSampler("Sampler0")
			.withDepthStencilState(DepthStencilState.DEFAULT)
			.withVertexFormat(DefaultVertexFormat.POSITION_TEX, VertexFormat.Mode.QUADS)
			.buildSnippet();
	
	private static final RenderPipeline WINDOW_CUTOUT_PIPELINE = RenderPipeline.builder(WINDOW_PIPELINE_SNIPPET)
			.withLocation(Identifier.fromNamespaceAndPath(WaylandCraftCommon.MOD_ID, "pipeline/window_cutout"))
			.withShaderDefine("ALPHA_CUTOUT")
			.build();
	
	private static final RenderPipeline WINDOW_TRANSLUCENT_PIPELINE = RenderPipeline.builder(WINDOW_PIPELINE_SNIPPET)
			.withLocation(Identifier.fromNamespaceAndPath(WaylandCraftCommon.MOD_ID, "pipeline/window_translucent"))
			.withColorTargetState(new ColorTargetState(BlendFunction.TRANSLUCENT))
			.build();
	
	private static final RenderPipeline WINDOW_CUTOUT_ANTIALIASING_PIPELINE = RenderPipeline.builder(WINDOW_PIPELINE_SNIPPET)
			.withLocation(Identifier.fromNamespaceAndPath(WaylandCraftCommon.MOD_ID, "pipeline/window_cutout"))
			.withShaderDefine("ALPHA_CUTOUT")
			.withShaderDefine("RGSS")
			.build();
	
	private static final RenderPipeline WINDOW_TRANSLUCENT_ANTIALIASING_PIPELINE = RenderPipeline.builder(WINDOW_PIPELINE_SNIPPET)
			.withLocation(Identifier.fromNamespaceAndPath(WaylandCraftCommon.MOD_ID, "pipeline/window_translucent"))
			.withColorTargetState(new ColorTargetState(BlendFunction.TRANSLUCENT))
			.withShaderDefine("RGSS")
			.build();
	
	// v1.6.7：最终显示（世界）分辨率去色带/抖动管线（/wl deband）。
	// 离屏 window.fsh 的 deband 在窗口纹理分辨率上完成，经 LINEAR 重采样+最终
	// 8-bit 量化后被抹平；这里给世界窗口管线加 DEBAND 宏，由 rendertype_window.fsh
	// 在最终屏幕像素上做低对比邻域平滑 + 屏幕像素 TPDF ±1 LSB 抖动（仅 range>0）。
	// 4 个新变体使用唯一 pipeline location（避免与关闭 deband 的旧管线缓存键混淆），
	// 宏组合与既有 RGSS 变体同款（RenderPipeline 对象身份不同 + ShaderDefines 不同 →
	// pipeline/shader 缓存键独立，已验证 GlDevice 以 RenderPipeline 实例为 key）。
	private static final RenderPipeline WINDOW_CUTOUT_DEBAND_PIPELINE = RenderPipeline.builder(WINDOW_PIPELINE_SNIPPET)
			.withLocation(Identifier.fromNamespaceAndPath(WaylandCraftCommon.MOD_ID, "pipeline/window_cutout_deband"))
			.withShaderDefine("ALPHA_CUTOUT")
			.withShaderDefine("DEBAND")
			.build();
	
	private static final RenderPipeline WINDOW_TRANSLUCENT_DEBAND_PIPELINE = RenderPipeline.builder(WINDOW_PIPELINE_SNIPPET)
			.withLocation(Identifier.fromNamespaceAndPath(WaylandCraftCommon.MOD_ID, "pipeline/window_translucent_deband"))
			.withShaderDefine("DEBAND")
			.withColorTargetState(new ColorTargetState(BlendFunction.TRANSLUCENT))
			.build();
	
	private static final RenderPipeline WINDOW_CUTOUT_DEBAND_ANTIALIASING_PIPELINE = RenderPipeline.builder(WINDOW_PIPELINE_SNIPPET)
			.withLocation(Identifier.fromNamespaceAndPath(WaylandCraftCommon.MOD_ID, "pipeline/window_cutout_deband_antialias"))
			.withShaderDefine("ALPHA_CUTOUT")
			.withShaderDefine("DEBAND")
			.withShaderDefine("RGSS")
			.build();
	
	private static final RenderPipeline WINDOW_TRANSLUCENT_DEBAND_ANTIALIASING_PIPELINE = RenderPipeline.builder(WINDOW_PIPELINE_SNIPPET)
			.withLocation(Identifier.fromNamespaceAndPath(WaylandCraftCommon.MOD_ID, "pipeline/window_translucent_deband_antialias"))
			.withShaderDefine("DEBAND")
			.withShaderDefine("RGSS")
			.withColorTargetState(new ColorTargetState(BlendFunction.TRANSLUCENT))
			.build();
	
	private static final RenderPipeline WINDOW_CUTOUT_BACKGROUND_PIPELINE = RenderPipeline.builder(WINDOW_PIPELINE_SNIPPET)
			.withLocation(Identifier.fromNamespaceAndPath(WaylandCraftCommon.MOD_ID, "pipeline/window_cutout_background"))
			.withShaderDefine("ALPHA_CUTOUT")
			.withShaderDefine("NO_COLOR")
			.build();
	
	private static final RenderPipeline WINDOW_TRANSLUCENT_BACKGROUND_PIPELINE = RenderPipeline.builder(WINDOW_PIPELINE_SNIPPET)
			.withLocation(Identifier.fromNamespaceAndPath(WaylandCraftCommon.MOD_ID, "pipeline/window_translucent_background"))
			.withShaderDefine("NO_COLOR")
			.withColorTargetState(new ColorTargetState(BlendFunction.TRANSLUCENT))
			.build();
	
	// v1.6.6 采样修复：SamplerCache.getSampler 参数序为 (addrU, addrV, minFilter, magFilter, mipmap)。
	// 原先 mag=NEAREST：默认输出 1024x648 映射到全屏帧缓冲及曲面/透视放大时，窗口纹理
	// 最近邻采样产生随视角漂移的摩尔纹同心环（用户实报 "many rings following my viewpoint"）。
	// min/mag 均为 LINEAR（CLAMP_TO_EDGE，无 mipmap）后，缩小/放大/斜视都平滑过渡。
	public static final Supplier<GpuSampler> WINDOW_SAMPLER = () -> RenderSystem.getSamplerCache().getSampler(AddressMode.CLAMP_TO_EDGE, AddressMode.CLAMP_TO_EDGE, FilterMode.LINEAR, FilterMode.LINEAR, false);
	
	public static final Function<Identifier, RenderType> WINDOW_CUTOUT = Util.memoize(
		(identifier) -> {
			RenderSetup setup = RenderSetup.builder(WINDOW_CUTOUT_PIPELINE)
					.withTexture("Sampler0", identifier, WINDOW_SAMPLER)
					.createRenderSetup();
			return RenderType.create("window_cutout", setup);
		}
	);
	
	public static final Function<Identifier, RenderType> WINDOW_TRANSLUCENT = Util.memoize(
		(identifier) -> {
			RenderSetup setup = RenderSetup.builder(WINDOW_TRANSLUCENT_PIPELINE)
					.withTexture("Sampler0", identifier, WINDOW_SAMPLER)
					.createRenderSetup();
			return RenderType.create("window_translucent", setup);
		}
	);
	
	public static final Function<Identifier, RenderType> WINDOW_CUTOUT_ANTIALIAS = Util.memoize(
		(identifier) -> {
			RenderSetup setup = RenderSetup.builder(WINDOW_CUTOUT_ANTIALIASING_PIPELINE)
					.withTexture("Sampler0", identifier, WINDOW_SAMPLER)
					.createRenderSetup();
			return RenderType.create("window_cutout_antialias", setup);
		}
	);
	
	public static final Function<Identifier, RenderType> WINDOW_TRANSLUCENT_ANTIALIAS = Util.memoize(
		(identifier) -> {
			RenderSetup setup = RenderSetup.builder(WINDOW_TRANSLUCENT_ANTIALIASING_PIPELINE)
					.withTexture("Sampler0", identifier, WINDOW_SAMPLER)
					.createRenderSetup();
			return RenderType.create("window_translucent_antialias", setup);
		}
	);
	
	// v1.6.7：最终显示分辨率 deband/dither 变体（/wl deband 开启时由
	// selectWindowRenderType 选中；关闭时逐值回退上面 4 个旧 RenderType）。
	public static final Function<Identifier, RenderType> WINDOW_CUTOUT_DEBAND = Util.memoize(
		(identifier) -> {
			RenderSetup setup = RenderSetup.builder(WINDOW_CUTOUT_DEBAND_PIPELINE)
					.withTexture("Sampler0", identifier, WINDOW_SAMPLER)
					.createRenderSetup();
			return RenderType.create("window_cutout_deband", setup);
		}
	);
	
	public static final Function<Identifier, RenderType> WINDOW_TRANSLUCENT_DEBAND = Util.memoize(
		(identifier) -> {
			RenderSetup setup = RenderSetup.builder(WINDOW_TRANSLUCENT_DEBAND_PIPELINE)
					.withTexture("Sampler0", identifier, WINDOW_SAMPLER)
					.createRenderSetup();
			return RenderType.create("window_translucent_deband", setup);
		}
	);
	
	public static final Function<Identifier, RenderType> WINDOW_CUTOUT_DEBAND_ANTIALIAS = Util.memoize(
		(identifier) -> {
			RenderSetup setup = RenderSetup.builder(WINDOW_CUTOUT_DEBAND_ANTIALIASING_PIPELINE)
					.withTexture("Sampler0", identifier, WINDOW_SAMPLER)
					.createRenderSetup();
			return RenderType.create("window_cutout_deband_antialias", setup);
		}
	);
	
	public static final Function<Identifier, RenderType> WINDOW_TRANSLUCENT_DEBAND_ANTIALIAS = Util.memoize(
		(identifier) -> {
			RenderSetup setup = RenderSetup.builder(WINDOW_TRANSLUCENT_DEBAND_ANTIALIASING_PIPELINE)
					.withTexture("Sampler0", identifier, WINDOW_SAMPLER)
					.createRenderSetup();
			return RenderType.create("window_translucent_deband_antialias", setup);
		}
	);
	
	/** v1.6.7：世界窗口正面 RenderType 选择（deband 开关 + RGSS 抗锯齿组合）。 */
	private static Function<Identifier, RenderType> selectWindowRenderType(boolean cutout, boolean antialias, boolean deband) {
		if(deband) {
			if(antialias) return cutout ? WINDOW_CUTOUT_DEBAND_ANTIALIAS : WINDOW_TRANSLUCENT_DEBAND_ANTIALIAS;
			return cutout ? WINDOW_CUTOUT_DEBAND : WINDOW_TRANSLUCENT_DEBAND;
		}
		if(antialias) return cutout ? WINDOW_CUTOUT_ANTIALIAS : WINDOW_TRANSLUCENT_ANTIALIAS;
		return cutout ? WINDOW_CUTOUT : WINDOW_TRANSLUCENT;
	}
	
	public static final Function<Identifier, RenderType> WINDOW_BACKGROUND_CUTOUT = Util.memoize(
		(identifier) -> {
			RenderSetup setup = RenderSetup.builder(WINDOW_CUTOUT_BACKGROUND_PIPELINE)
					.withTexture("Sampler0", identifier, WINDOW_SAMPLER)
					.createRenderSetup();
			return RenderType.create("window_cutout_background", setup);
		}
	);
	
	public static final Function<Identifier, RenderType> WINDOW_BACKGROUND_TRANSLUCENT = Util.memoize(
		(identifier) -> {
			RenderSetup setup = RenderSetup.builder(WINDOW_TRANSLUCENT_BACKGROUND_PIPELINE)
					.withTexture("Sampler0", identifier, WINDOW_SAMPLER)
					.createRenderSetup();
		return RenderType.create("window_translucent_background", setup);
		}
	);
	
	public static final RenderPipeline WINDOW_BLIT = RenderPipeline.builder(RenderPipelines.MATRICES_PROJECTION_SNIPPET)
		.withLocation(Identifier.fromNamespaceAndPath(WaylandCraftCommon.MOD_ID, "pipeline/window_blit"))
		.withVertexShader(Identifier.fromNamespaceAndPath(WaylandCraftCommon.MOD_ID, "core/window_blit"))
			.withFragmentShader(Identifier.fromNamespaceAndPath(WaylandCraftCommon.MOD_ID, "core/window_blit"))
			.withSampler("Sampler0")
			.withColorTargetState(new ColorTargetState(BlendFunction.TRANSLUCENT))
			.withVertexFormat(DefaultVertexFormat.POSITION_TEX_COLOR, VertexFormat.Mode.QUADS)
			.build();
	
	// === Iris（光影）兼容回退：使用原版管线替代自定义管线 ===
	// Iris 拦截所有自定义 RenderPipeline（iris$redirectIrisProgram），自定义 rendertype_window
	// 不被认识 → 抛异常。原版 entity 管线 Iris 认识，可正常渲染。
	//
	// v1.6.4 任务2（用户红线："窗口亮度不能被 Minecraft 光影或者亮度影响"）：
	// 上游 2aa56bc 为规避部分光影包对 FULL_BRIGHT 的 TAA/泛光副作用改用 FULL_SKY，
	// 但原版 lightmap.fsh 里 FULL_SKY 只有天空光（block=0, sky=15）→ 亮度乘
	// SkyFactor 随昼夜下降（夜里窗口变暗），且终段 mix(color, notGamma(color),
	// BrightnessFactor) 让 MC 亮度滑块影响窗口。这里改回 FULL_BRIGHT（pack 15+15）：
	// block_level=1 → get_brightness(1)=1，BlockFactor=1.4+flicker ≥1.4 → 颜色
	// clamp 到白；终段 notGamma(白)=白，与 SkyFactor/BrightnessFactor 完全无关。
	// 取舍：shaderpack 启用时若出现包级泛光/TAA 伪影，优先保证用户红线（昼夜/亮度
	// 无关）；composite 后处理的压暗/去饱和仍由既有 ShaderCompatPolicy 预补偿处理。
	//
	// v1.6.6 采样修复：RenderTypes.entityCutout/entityTranslucent 内部用 withTexture("Sampler0", id)
	// 不传显式 sampler，RenderSetup.getTextures 会回退到纹理默认 sampler（DynamicTexture 为
	// Repeat+NEAREST；WindowFramebuffer.FramebufferTexture 继承 AbstractTexture 默认
	// Repeat+NEAREST min / LINEAR mag）→ 窗口在缩放/曲面/透视下仍被最近邻采样，出现摩尔纹
	// 同心环（用户实报 "many rings following my viewpoint"）。这里改为仍用同一批原版管线
	// （RenderPipelines.ENTITY_CUTOUT / ENTITY_TRANSLUCENT，Iris 认得，不改 Iris 兼容路径），
	// 但显式绑定 WINDOW_SAMPLER（CLAMP_TO_EDGE + LINEAR/LINEAR）。RenderSetup 标志逐项照抄
	// 原版 RenderTypes.entityCutout/entityTranslucent（无参重载传 outline=true）：
	// useLightmap + useOverlay + affectsCrumbling + setOutline(AFFECTS_OUTLINE)，半透明再
	// sortOnUpload，保证光照图/Overlay/排序/轮廓语义与回退前完全一致。
	private static final Function<Identifier, RenderType> LINEAR_ENTITY_CUTOUT = Util.memoize(
		(Identifier identifier) -> {
			RenderSetup setup = RenderSetup.builder(RenderPipelines.ENTITY_CUTOUT)
					.withTexture("Sampler0", identifier, WINDOW_SAMPLER)
					.useLightmap()
					.useOverlay()
					.affectsCrumbling()
					.setOutline(OutlineProperty.AFFECTS_OUTLINE)
					.createRenderSetup();
			return RenderType.create("waylandcraft_entity_cutout_linear", setup);
		}
	);
	private static final Function<Identifier, RenderType> LINEAR_ENTITY_TRANSLUCENT = Util.memoize(
		(Identifier identifier) -> {
			RenderSetup setup = RenderSetup.builder(RenderPipelines.ENTITY_TRANSLUCENT)
					.withTexture("Sampler0", identifier, WINDOW_SAMPLER)
					.useLightmap()
					.useOverlay()
					.affectsCrumbling()
					.sortOnUpload()
					.setOutline(OutlineProperty.AFFECTS_OUTLINE)
					.createRenderSetup();
			return RenderType.create("waylandcraft_entity_translucent_linear", setup);
		}
	);
	
	/** entity 顶点格式的写顶点辅助（Position+Color+UV0+UV1(overlay)+UV2(light)+Normal） */
	private static void writeVanillaVertex(VertexConsumer buffer, Pose pose, Vec3 p, float u, float v, int r, int g, int b, int a) {
		buffer.addVertex(pose, p.toVector3f())
			.setColor(r, g, b, a)
			.setUv(u, v)
			.setOverlay(OverlayTexture.NO_OVERLAY)
			.setLight(LightCoordsUtil.FULL_BRIGHT) // v1.6.4：block+sky 全亮，clamp 到白，昼夜/SkyFactor/MC 亮度滑块无关（取代 FULL_SKY，见上方注释）
			.setNormal(0.0f, 0.0f, 1.0f);
	}
	
	/**
	 * Iris 兼容模式下的窗口几何实例 — 用原版 entity 管线渲染。
	 * 支持双面：正面（reverse=false）贴图白色，背面（reverse=true）反向绕序纯色，
	 * 与本地自定义管线的 front/back 双四边形行为一致。
	 */
	// v1.6.6（裁切/虚拟渲染）：VanillaWindowRenderInstance 增加 v0/v1（记录尾部），
	// 旧构造器（无 UV / 仅 u 区间）保留并委托全域 v，现有调用零改动。
	public static final record VanillaWindowRenderInstance(Vec3 tl, Vec3 bl, Vec3 br, Vec3 tr, boolean flipV, boolean reverse, int r, int g, int b, int a, float u0, float v0, float u1, float v1) implements CustomGeometryRenderer {

		/** 旧单 quad 调用零改动：u/v 全域 [0,1]。 */
		public VanillaWindowRenderInstance(Vec3 tl, Vec3 bl, Vec3 br, Vec3 tr, boolean flipV, boolean reverse, int r, int g, int b, int a) {
			this(tl, bl, br, tr, flipV, reverse, r, g, b, a, 0.0f, 0.0f, 1.0f, 1.0f);
		}

		/** 旧曲面分段调用零改动：仅 u 区间，v 全域 [0,1]。 */
		public VanillaWindowRenderInstance(Vec3 tl, Vec3 bl, Vec3 br, Vec3 tr, boolean flipV, boolean reverse, int r, int g, int b, int a, float u0, float u1) {
			this(tl, bl, br, tr, flipV, reverse, r, g, b, a, u0, 0.0f, u1, 1.0f);
		}

		@Override
		public void render(Pose pose, VertexConsumer buffer) {
			// flipV 仅交换 v0/v1 的上下端点：v0=0,v1=1 时与旧逐值路径完全一致
			float vt = flipV ? v1 : v0;
			float vb = flipV ? v0 : v1;
			if(!reverse) {
				writeVanillaVertex(buffer, pose, tl, u0, vt, r, g, b, a);
				writeVanillaVertex(buffer, pose, bl, u0, vb, r, g, b, a);
				writeVanillaVertex(buffer, pose, br, u1, vb, r, g, b, a);
				writeVanillaVertex(buffer, pose, tr, u1, vt, r, g, b, a);
			}
			else {
				writeVanillaVertex(buffer, pose, tr, u1, vt, r, g, b, a);
				writeVanillaVertex(buffer, pose, br, u1, vb, r, g, b, a);
				writeVanillaVertex(buffer, pose, bl, u0, vb, r, g, b, a);
				writeVanillaVertex(buffer, pose, tl, u0, vt, r, g, b, a);
			}
		}

	}
	
	public static void renderFramebuffer(WindowFramebuffer framebuffer, PoseStack poseStack, SubmitNodeCollector collector, boolean cutout, Vec3 tl, Vec3 bl, Vec3 br, Vec3 tr) {
		if(!framebuffer.isValid()) return;
		renderWindowTexture(framebuffer.getTextureLocation(), poseStack, collector, cutout, false, tl, bl, br, tr);
	}

	/** v1.6.6（裁切）：带 UV 矩形的本地帧缓冲渲染入口（裁掉 CSD 阴影等外部像素）。 */
	public static void renderFramebuffer(WindowFramebuffer framebuffer, PoseStack poseStack, SubmitNodeCollector collector, boolean cutout,
			Vec3 tl, Vec3 bl, Vec3 br, Vec3 tr, float u0, float v0, float u1, float v1) {
		if(!framebuffer.isValid()) return;
		renderWindowTexture(framebuffer.getTextureLocation(), poseStack, collector, cutout, false, tl, bl, br, tr, u0, v0, u1, v1);
	}
	
	/**
	 * 统一窗口纹理渲染入口 — 本地帧缓冲与远程共享纹理共用同一套渲染逻辑
	 * 
	 * 同一管线（WINDOW_CUTOUT/WINDOW_TRANSLUCENT + BACKGROUND），同一几何实例
	 * （WindowRenderInstance），仅通过 flipV 区分纹理来源：
	 * - flipV=false: 本地 Wayland framebuffer（bottom-up）
	 * - flipV=true:  远程共享纹理（glReadPixels 捕获为 top-down，需翻转 V）
	 * 
	 * cutout=true: WINDOW_CUTOUT管线（不透明内容）
	 * cutout=false: WINDOW_TRANSLUCENT管线（半透明内容）
	 */
	public static void renderWindowTexture(Identifier textureLocation, PoseStack poseStack, SubmitNodeCollector collector, boolean cutout, boolean flipV, Vec3 tl, Vec3 bl, Vec3 br, Vec3 tr) {
		renderWindowTexture(textureLocation, poseStack, collector, cutout, flipV, tl, bl, br, tr, 0.0f, 0.0f, 1.0f, 1.0f);
	}

	/**
	 * v1.6.6（裁切/虚拟渲染）：带纹理 UV 矩形 [u0,v0]–[u1,v1]（整纹理归一化分数）
	 * 的统一窗口纹理渲染入口。UV 全域 0,0,1,1 时逐值等价旧单 quad 路径；
	 * flipV 仅决定 v0/v1 上下翻转（与旧语义一致）。
	 */
	public static void renderWindowTexture(Identifier textureLocation, PoseStack poseStack, SubmitNodeCollector collector, boolean cutout, boolean flipV, Vec3 tl, Vec3 bl, Vec3 br, Vec3 tr,
			float u0, float v0, float u1, float v1) {
		if(textureLocation == null) return;
		
		// Iris 光影兼容：仅当光影包真正启用时 Iris 才重写自定义管线（已核对
		// MixinCompiledShaderProgram.shouldOverrideShaders / MixinRenderPipeline：
		// 无光影包时 Iris 不拦截）；此时改用原版 entity 管线。Iris 已加载但光影
		// 关闭（enableShaders=false）时继续走自定义管线，保留 DEBAND 去色带能力。
		if(IrisCompat.shaderPackActive()) {
			Function<Identifier, RenderType> rt = cutout ? LINEAR_ENTITY_CUTOUT : LINEAR_ENTITY_TRANSLUCENT;
			// 正面：贴图白色
			collector.submitCustomGeometry(poseStack, rt.apply(textureLocation),
					new VanillaWindowRenderInstance(tl, bl, br, tr, flipV, false, 255, 255, 255, 255, u0, v0, u1, v1));
			// 背面：纯黑（与本地 NO_COLOR 的 vec4(vec3(0.0)) 一致）。
			// 原版 entity 管线无 cull，若不偏移两面会 z-fighting；沿法线反向退后一点，
			// 从前面看正面获胜、从后面看背面纯黑获胜。
			Vec3 n = bl.subtract(tl).cross(br.subtract(tl)).normalize();
			Vec3 off = n.scale(-0.01);
			collector.submitCustomGeometry(poseStack, rt.apply(textureLocation), new VanillaWindowRenderInstance(
				tl.add(off), bl.add(off), br.add(off), tr.add(off), flipV, true, 0, 0, 0, 255, u0, v0, u1, v1));
			return;
		}
		
		// Front quad
		// native 不可用的纯查看端（Android 手机）settings 可能为 null，退回默认（无抗锯齿）
		boolean antialias = WaylandCraft.instance.settings != null && WaylandCraft.instance.settings.getAntialiasing();
		Function<Identifier, RenderType> renderType = selectWindowRenderType(cutout, antialias, WindowDeband.current());
		collector.submitCustomGeometry(poseStack, renderType.apply(textureLocation), new WindowRenderInstance(tl, bl, br, tr, false, flipV, u0, v0, u1, v1));
		
		// Back quad — 沿法线反向退 0.01 block：
		// 共面双四边形 + 严格 LESS 深度测试时，背面 quad 会因深度相等被 front 挡住，
		// 从背面看到的是 front 的镜像画面（与 Iris 单面时同样的问题）。偏移后背面
		// 从背面视角更近 → 深度测试通过 → NO_COLOR 纯黑正确显示；正面视角则被 front 挡掉。
		Vec3 n = bl.subtract(tl).cross(br.subtract(tl)).normalize();
		Vec3 off = n.scale(-0.01);
		renderType = cutout ? WINDOW_BACKGROUND_CUTOUT : WINDOW_BACKGROUND_TRANSLUCENT;
		collector.submitCustomGeometry(poseStack, renderType.apply(textureLocation), new WindowRenderInstance(tl.add(off), bl.add(off), br.add(off), tr.add(off), true, flipV, u0, v0, u1, v1));
	}
	
	/**
	 * 渲染远程共享纹理（薄封装）— V坐标翻转版本
	 * 远程纹理通过glReadPixels捕获是top-down的，但shader UV假设bottom-up
	 * 需要翻转V坐标(0↔1)来纠正上下方向
	 */
	public static void renderRemoteFramebufferTexture(Identifier textureLocation, PoseStack poseStack, SubmitNodeCollector collector, boolean cutout, Vec3 tl, Vec3 bl, Vec3 br, Vec3 tr) {
		renderWindowTexture(textureLocation, poseStack, collector, cutout, true, tl, bl, br, tr);
	}

	/**
	 * 当前客户端曲面角（度）——纯客户端本地视图状态（settings.screenCurveAngle，
	 * /wl screen 命令写入，不进网络协议；观众各自命令各自生效）。native 不可用
	 * 的纯查看端 settings 为 null → 直屏 0；越界值统一走 clampAngle 防御。
	 */
	public static double currentScreenCurveAngle() {
		WaylandCraft w = WaylandCraft.instance;
		if(w == null || w.settings == null) return 0.0;
		return WindowSurfaceGeometry.clampAngle(w.settings.getScreenCurveAngle());
	}

	/** 曲面 quad 带的每帧复用缓冲（渲染在固定线程；避免 render 里 new 集合）。 */
	private static final ThreadLocal<double[]> CURVE_STRIP_BUFFER = ThreadLocal.withInitial(
			() -> new double[WindowSurfaceGeometry.MAX_SEGMENTS * WindowSurfaceGeometry.SEG_STRIDE]);

	/**
	 * 曲面（IMAX 式内凹竖直弧）窗口纹理渲染入口 — 与 renderWindowTexture
	 * 同一套管线/双面语义，仅几何换成 quad 带（每段正面 + 沿该段自身法线
	 * 退 0.01 的背面；Iris 在场走 VanillaWindowRenderInstance 双面板分支）。
	 * 12 段 × 双面 = 至多 24 quad/窗，量级远小于多窗基线。
	 * angleDeg ≤ 0 直接委托原单 quad 路径（flat 红线：零行为差）。
	 * 几何/公式的单一实现见 {@link WindowSurfaceGeometry}（命中还原共用）。
	 */
	public static void renderWindowTextureCurved(Identifier textureLocation, PoseStack poseStack, SubmitNodeCollector collector, boolean cutout, boolean flipV,
			Vec3 center, Vec3 normal, Vec3 down, double width, double height, double angleDeg) {
		if(textureLocation == null) return;

		// flat 红线：逐值走既有单 quad 路径，不经过弧公式
		if(angleDeg <= 0) {
			Vec3 right = normal.cross(down);
			Vec3 tl = center.add(right.scale(-width / 2.0)).add(down.scale(-height / 2.0));
			Vec3 bl = tl.add(down.scale(height));
			Vec3 br = bl.add(right.scale(width));
			Vec3 tr = tl.add(right.scale(width));
			renderWindowTexture(textureLocation, poseStack, collector, cutout, flipV, tl, bl, br, tr);
			return;
		}

		double[] segs = CURVE_STRIP_BUFFER.get();
		int n = WindowSurfaceGeometry.quadStrip(center, normal, down, width, height, angleDeg, segs);

		if(IrisCompat.shaderPackActive()) {
			Function<Identifier, RenderType> rt = cutout ? LINEAR_ENTITY_CUTOUT : LINEAR_ENTITY_TRANSLUCENT;
			for(int i = 0; i < n; i++) {
				int b = i * WindowSurfaceGeometry.SEG_STRIDE;
				Vec3 tl = segCorner(segs, b, WindowSurfaceGeometry.SEG_OFF_TL);
				Vec3 bl = segCorner(segs, b, WindowSurfaceGeometry.SEG_OFF_BL);
				Vec3 br = segCorner(segs, b, WindowSurfaceGeometry.SEG_OFF_BR);
				Vec3 tr = segCorner(segs, b, WindowSurfaceGeometry.SEG_OFF_TR);
				float u0 = (float) segs[b + WindowSurfaceGeometry.SEG_OFF_U0];
				float u1 = (float) segs[b + WindowSurfaceGeometry.SEG_OFF_U1];
				collector.submitCustomGeometry(poseStack, rt.apply(textureLocation),
						new VanillaWindowRenderInstance(tl, bl, br, tr, flipV, false, 255, 255, 255, 255, u0, u1));
				// 背面沿该段自身法线退 0.01（与单 quad 分支同理：避免共面 z-fighting）
				Vec3 nseg = bl.subtract(tl).cross(br.subtract(tl)).normalize();
				Vec3 off = nseg.scale(-0.01);
				collector.submitCustomGeometry(poseStack, rt.apply(textureLocation),
						new VanillaWindowRenderInstance(tl.add(off), bl.add(off), br.add(off), tr.add(off), flipV, true, 0, 0, 0, 255, u0, u1));
			}
			return;
		}

		// 与单 quad 路径同款管线选择（settings 可能为 null 的纯查看端退回默认档）
		boolean antialias = WaylandCraft.instance.settings != null && WaylandCraft.instance.settings.getAntialiasing();
		Function<Identifier, RenderType> frontType = selectWindowRenderType(cutout, antialias, WindowDeband.current());
		Function<Identifier, RenderType> backType = cutout ? WINDOW_BACKGROUND_CUTOUT : WINDOW_BACKGROUND_TRANSLUCENT;

		for(int i = 0; i < n; i++) {
			int b = i * WindowSurfaceGeometry.SEG_STRIDE;
			Vec3 tl = segCorner(segs, b, WindowSurfaceGeometry.SEG_OFF_TL);
			Vec3 bl = segCorner(segs, b, WindowSurfaceGeometry.SEG_OFF_BL);
			Vec3 br = segCorner(segs, b, WindowSurfaceGeometry.SEG_OFF_BR);
			Vec3 tr = segCorner(segs, b, WindowSurfaceGeometry.SEG_OFF_TR);
			float u0 = (float) segs[b + WindowSurfaceGeometry.SEG_OFF_U0];
			float u1 = (float) segs[b + WindowSurfaceGeometry.SEG_OFF_U1];

			collector.submitCustomGeometry(poseStack, frontType.apply(textureLocation), new WindowRenderInstance(tl, bl, br, tr, false, flipV, u0, u1));

			Vec3 nseg = bl.subtract(tl).cross(br.subtract(tl)).normalize();
			Vec3 off = nseg.scale(-0.01);
			collector.submitCustomGeometry(poseStack, backType.apply(textureLocation), new WindowRenderInstance(tl.add(off), bl.add(off), br.add(off), tr.add(off), true, flipV, u0, u1));
		}
	}

	private static Vec3 segCorner(double[] segs, int base, int off) {
		return new Vec3(segs[base + off], segs[base + off + 1], segs[base + off + 2]);
	}

	/** 曲面版本地帧缓冲入口（flipV=false），与 renderFramebuffer 同款守卫。 */
	public static void renderFramebufferCurved(WindowFramebuffer framebuffer, PoseStack poseStack, SubmitNodeCollector collector, boolean cutout,
			Vec3 center, Vec3 normal, Vec3 down, double width, double height, double angleDeg) {
		if(!framebuffer.isValid()) return;
		renderWindowTextureCurved(framebuffer.getTextureLocation(), poseStack, collector, cutout, false, center, normal, down, width, height, angleDeg);
	}

	/**
	 * v1.6.6（裁切）：曲面 UV 子窗口渲染——只提交整窗弧同一圆柱上参数窗口
	 * [u0,u1]×[v0,v1] 的 quad 带，纹理 UV 重新映射到整纹理 [u0,u1]×[v0,v1]。
	 * 用途：本地窗口按 xdg geometry 裁掉 CSD 阴影边（整窗弧锚/尺寸仍是整 buffer
	 * 口径，命中/IME 数学不变）。全 UV / 退化区间走既有 renderWindowTextureCurved。
	 */
	public static void renderWindowTextureCurved(Identifier textureLocation, PoseStack poseStack, SubmitNodeCollector collector, boolean cutout, boolean flipV,
			Vec3 center, Vec3 normal, Vec3 down, double width, double height, double angleDeg,
			float u0, float v0, float u1, float v1) {
		if(textureLocation == null) return;
		// 红线：全 UV 区间逐值委托既有整窗曲面渲染
		if(u0 <= 0.0f && v0 <= 0.0f && u1 >= 1.0f && v1 >= 1.0f) {
			renderWindowTextureCurved(textureLocation, poseStack, collector, cutout, flipV, center, normal, down, width, height, angleDeg);
			return;
		}
		if(!(u1 > u0) || !(v1 > v0)) return;

		Vec3 nrm = normal.normalize();
		Vec3 dwn = down.normalize();
		if(angleDeg <= 0) {
			// flat 退化：整窗平面中心 + 法线/右下取 UV 子矩形单 quad（同纹理 UV 区间）
			Vec3 right = nrm.cross(dwn);
			Vec3 stepX = right.scale(width);
			Vec3 stepY = dwn.scale(height);
			Vec3 tl = center.add(stepX.scale(u0 - 0.5)).add(stepY.scale(v0 - 0.5));
			Vec3 tr = center.add(stepX.scale(u1 - 0.5)).add(stepY.scale(v0 - 0.5));
			Vec3 bl = center.add(stepX.scale(u0 - 0.5)).add(stepY.scale(v1 - 0.5));
			Vec3 br = center.add(stepX.scale(u1 - 0.5)).add(stepY.scale(v1 - 0.5));
			renderWindowTexture(textureLocation, poseStack, collector, cutout, flipV, tl, bl, br, tr, u0, v0, u1, v1);
			return;
		}

		// 整窗弧参数帧（center 已由调用方经 ArcFrame.anchored 矢高后移——这里不得再施加）
		WindowSurfaceGeometry.ArcFrame frame = new WindowSurfaceGeometry.ArcFrame(center, nrm, dwn, width, height, angleDeg);
		double[] segs = CURVE_STRIP_BUFFER.get();
		int n = WindowSurfaceGeometry.stripWindow(frame, u0, u1, v0, v1, 0.0, segs);
		if(n <= 0) return;
		// stripWindow 输出本片局部 U 0..1 → 还原为整纹理归一化 [u0,u1]
		submitCurvedStrip(textureLocation, poseStack, collector, cutout, flipV, segs, n, u0, u1, v0, v1);
	}

	/** v1.6.6（裁切）：带 UV 矩形的曲面本地帧缓冲入口（flipV=false）。 */
	public static void renderFramebufferCurved(WindowFramebuffer framebuffer, PoseStack poseStack, SubmitNodeCollector collector, boolean cutout,
			Vec3 center, Vec3 normal, Vec3 down, double width, double height, double angleDeg,
			float u0, float v0, float u1, float v1) {
		if(!framebuffer.isValid()) return;
		renderWindowTextureCurved(framebuffer.getTextureLocation(), poseStack, collector, cutout, false,
				center, normal, down, width, height, angleDeg, u0, v0, u1, v1);
	}

	/**
	 * v1.6.7 纯函数：整弧几何帧的段局部 u∈[0,1] → 纹理 UV 子矩形 [u0,u1] 的
	 * 采样坐标（tu = u0 + segU·(u1−u0)）。与曲面整弧 UV 裁切渲染同式，供单测
	 * 钉死 geometry 裁切纹理铺满逻辑弧的映射。
	 */
	public static float remapCurvedCropU(float segmentLocalU, float u0, float u1) {
		return u0 + segmentLocalU * (u1 - u0);
	}

	/**
	 * v1.6.7（逻辑分辨率缩放）：整弧几何帧 + 纹理 UV 子矩形渲染。
	 * 与 {@link #renderWindowTextureCurved(Identifier, PoseStack, SubmitNodeCollector, boolean, boolean,
	 * Vec3, Vec3, Vec3, double, double, double, float, float, float, float)} 的区别：
	 * 后者把 [u0,u1]×[v0,v1] 当作整 buffer 弧上的子弧参数窗口（用于未覆盖的
	 * buffer 弧裁切）；本方法几何恒为**整弧** 0..1×0..1（width/height 即逻辑
	 * 显示弧的宽/高，center 为显示中心帧），只把纹理 UV 裁切到整 buffer 的
	 * geometry 子矩形 [u0,v0]..[u1,v1]——用于客户端 snap 时把 geometry 内容
	 * 铺满逻辑显示弧（命中用同一 geometry 弧帧，u/v ∈[0,1] 即逻辑显示 px）。
	 * 全 UV 区间逐值委托既有整弧路径（无行为差）。
	 */
	public static void renderWindowTextureCurvedFullArc(Identifier textureLocation, PoseStack poseStack, SubmitNodeCollector collector, boolean cutout, boolean flipV,
			Vec3 center, Vec3 normal, Vec3 down, double width, double height, double angleDeg,
			float u0, float v0, float u1, float v1) {
		if(textureLocation == null) return;
		if(!(u1 > u0) || !(v1 > v0)) return;
		if(u0 <= 0.0f && v0 <= 0.0f && u1 >= 1.0f && v1 >= 1.0f) {
			renderWindowTextureCurved(textureLocation, poseStack, collector, cutout, flipV, center, normal, down, width, height, angleDeg);
			return;
		}
		Vec3 nrm = normal.normalize();
		Vec3 dwn = down.normalize();
		if(angleDeg <= 0) {
			// flat 退化：整显示平面单 quad + UV 子矩形（与整弧 flat 极限一致）
			Vec3 right = nrm.cross(dwn);
			Vec3 tl = center.add(right.scale(-width / 2.0)).add(dwn.scale(-height / 2.0));
			Vec3 bl = tl.add(dwn.scale(height));
			Vec3 br = bl.add(right.scale(width));
			Vec3 tr = tl.add(right.scale(width));
			renderWindowTexture(textureLocation, poseStack, collector, cutout, flipV, tl, bl, br, tr, u0, v0, u1, v1);
			return;
		}

		// 整显示弧几何帧（center 已由调用方经 ArcFrame.anchored 矢高后移，不得再施加）
		WindowSurfaceGeometry.ArcFrame frame = new WindowSurfaceGeometry.ArcFrame(center, nrm, dwn, width, height, angleDeg);
		double[] segs = CURVE_STRIP_BUFFER.get();
		int n = WindowSurfaceGeometry.stripWindow(frame, 0.0, 1.0, 0.0, 1.0, 0.0, segs);
		if(n <= 0) return;
		submitCurvedStrip(textureLocation, poseStack, collector, cutout, flipV, segs, n, u0, u1, v0, v1);
	}

	/**
	 * 曲面裁切/整弧条带共用提交（拼 v1.6.6 子弧窗口与 v1.6.7 整弧 UV 裁切共用
	 * 一个渲染路径/管线选择点；segs 的局部 U 0..1 经 remapCurvedCropU 映射到
	 * 纹理 [texU0,texU1]，V 直接用 [texV0,texV1]）。
	 */
	private static void submitCurvedStrip(Identifier textureLocation, PoseStack poseStack, SubmitNodeCollector collector,
			boolean cutout, boolean flipV, double[] segs, int n,
			float texU0, float texU1, float texV0, float texV1) {
		if(IrisCompat.shaderPackActive()) {
			Function<Identifier, RenderType> rt = cutout ? LINEAR_ENTITY_CUTOUT : LINEAR_ENTITY_TRANSLUCENT;
			for(int i = 0; i < n; i++) {
				int b = i * WindowSurfaceGeometry.SEG_STRIDE;
				Vec3 tl = segCorner(segs, b, WindowSurfaceGeometry.SEG_OFF_TL);
				Vec3 bl = segCorner(segs, b, WindowSurfaceGeometry.SEG_OFF_BL);
				Vec3 br = segCorner(segs, b, WindowSurfaceGeometry.SEG_OFF_BR);
				Vec3 tr = segCorner(segs, b, WindowSurfaceGeometry.SEG_OFF_TR);
				float tu0 = remapCurvedCropU((float) segs[b + WindowSurfaceGeometry.SEG_OFF_U0], texU0, texU1);
				float tu1 = remapCurvedCropU((float) segs[b + WindowSurfaceGeometry.SEG_OFF_U1], texU0, texU1);
				collector.submitCustomGeometry(poseStack, rt.apply(textureLocation),
						new VanillaWindowRenderInstance(tl, bl, br, tr, flipV, false, 255, 255, 255, 255, tu0, texV0, tu1, texV1));
				Vec3 nseg = bl.subtract(tl).cross(br.subtract(tl)).normalize();
				Vec3 off = nseg.scale(-0.01);
				collector.submitCustomGeometry(poseStack, rt.apply(textureLocation),
						new VanillaWindowRenderInstance(tl.add(off), bl.add(off), br.add(off), tr.add(off), flipV, true, 0, 0, 0, 255, tu0, texV0, tu1, texV1));
			}
			return;
		}

		boolean antialias = WaylandCraft.instance.settings != null && WaylandCraft.instance.settings.getAntialiasing();
		Function<Identifier, RenderType> frontType = selectWindowRenderType(cutout, antialias, WindowDeband.current());
		Function<Identifier, RenderType> backType = cutout ? WINDOW_BACKGROUND_CUTOUT : WINDOW_BACKGROUND_TRANSLUCENT;

		for(int i = 0; i < n; i++) {
			int b = i * WindowSurfaceGeometry.SEG_STRIDE;
			Vec3 tl = segCorner(segs, b, WindowSurfaceGeometry.SEG_OFF_TL);
			Vec3 bl = segCorner(segs, b, WindowSurfaceGeometry.SEG_OFF_BL);
			Vec3 br = segCorner(segs, b, WindowSurfaceGeometry.SEG_OFF_BR);
			Vec3 tr = segCorner(segs, b, WindowSurfaceGeometry.SEG_OFF_TR);
			float tu0 = remapCurvedCropU((float) segs[b + WindowSurfaceGeometry.SEG_OFF_U0], texU0, texU1);
			float tu1 = remapCurvedCropU((float) segs[b + WindowSurfaceGeometry.SEG_OFF_U1], texU0, texU1);
			collector.submitCustomGeometry(poseStack, frontType.apply(textureLocation),
					new WindowRenderInstance(tl, bl, br, tr, false, flipV, tu0, texV0, tu1, texV1));
			Vec3 nseg = bl.subtract(tl).cross(br.subtract(tl)).normalize();
			Vec3 off = nseg.scale(-0.01);
			collector.submitCustomGeometry(poseStack, backType.apply(textureLocation),
					new WindowRenderInstance(tl.add(off), bl.add(off), br.add(off), tr.add(off), true, flipV, tu0, texV0, tu1, texV1));
		}
	}

	/** v1.6.7（逻辑分辨率缩放）：带 UV 矩形的整弧几何本地帧缓冲入口（flipV=false）。 */
	public static void renderFramebufferCurvedFullArc(WindowFramebuffer framebuffer, PoseStack poseStack, SubmitNodeCollector collector, boolean cutout,
			Vec3 center, Vec3 normal, Vec3 down, double width, double height, double angleDeg,
			float u0, float v0, float u1, float v1) {
		if(!framebuffer.isValid()) return;
		renderWindowTextureCurvedFullArc(framebuffer.getTextureLocation(), poseStack, collector, cutout, false,
				center, normal, down, width, height, angleDeg, u0, v0, u1, v1);
	}

	/**
	 * 子弧带纹理渲染入口（v1.6.2 报障①：IME 候选窗贴合弧面）。
	 *
	 * 在整窗弧 {@code windowArc} 的同一圆柱上取参数窗口 [u0,u1]×[v0,v1]、沿局部
	 * 面法线向观看者抬升 lift 的弧面片，纹理 u/v 铺满该片自身（= 候选窗内容 1:1）。
	 * 管线/双面/Iris 语义与 {@link #renderWindowTextureCurved} 完全同款（共用
	 * strip 提交循环），几何来自 {@link WindowSurfaceGeometry#stripWindow}——
	 * 与窗口内容 quad 带、命中 hitArc 同一公式族，杜绝候选平面系分叉。
	 * angleDeg ≤ 0 或退化参数窗口（段数 0）不做任何提交：flat 调用方必须直接走
	 * {@link #renderWindowTexture}（红线：候选在直屏下与既有平面 quad 逐值一致，
	 * 不经过弧公式）。
	 */
	public static void renderWindowTextureArcBox(Identifier textureLocation, PoseStack poseStack, SubmitNodeCollector collector, boolean cutout, boolean flipV,
			WindowSurfaceGeometry.ArcFrame windowArc, double u0, double u1, double v0, double v1, double lift) {
		if(textureLocation == null) return;

		double[] segs = CURVE_STRIP_BUFFER.get();
		int n = WindowSurfaceGeometry.stripWindow(windowArc, u0, u1, v0, v1, lift, segs);
		if(n <= 0) return; // 退化参数窗口：不提交（调用方保证正常候选 rect 下 u1>u0）

		if(IrisCompat.shaderPackActive()) {
			Function<Identifier, RenderType> rt = cutout ? LINEAR_ENTITY_CUTOUT : LINEAR_ENTITY_TRANSLUCENT;
			for(int i = 0; i < n; i++) {
				int b = i * WindowSurfaceGeometry.SEG_STRIDE;
				Vec3 tl = segCorner(segs, b, WindowSurfaceGeometry.SEG_OFF_TL);
				Vec3 bl = segCorner(segs, b, WindowSurfaceGeometry.SEG_OFF_BL);
				Vec3 br = segCorner(segs, b, WindowSurfaceGeometry.SEG_OFF_BR);
				Vec3 tr = segCorner(segs, b, WindowSurfaceGeometry.SEG_OFF_TR);
				float ta0 = (float) segs[b + WindowSurfaceGeometry.SEG_OFF_U0];
				float ta1 = (float) segs[b + WindowSurfaceGeometry.SEG_OFF_U1];
				collector.submitCustomGeometry(poseStack, rt.apply(textureLocation),
						new VanillaWindowRenderInstance(tl, bl, br, tr, flipV, false, 255, 255, 255, 255, ta0, ta1));
				Vec3 nseg = bl.subtract(tl).cross(br.subtract(tl)).normalize();
				Vec3 off = nseg.scale(-0.01);
				collector.submitCustomGeometry(poseStack, rt.apply(textureLocation),
						new VanillaWindowRenderInstance(tl.add(off), bl.add(off), br.add(off), tr.add(off), flipV, true, 0, 0, 0, 255, ta0, ta1));
			}
			return;
		}

		boolean antialias = WaylandCraft.instance.settings != null && WaylandCraft.instance.settings.getAntialiasing();
		Function<Identifier, RenderType> frontType = selectWindowRenderType(cutout, antialias, WindowDeband.current());
		Function<Identifier, RenderType> backType = cutout ? WINDOW_BACKGROUND_CUTOUT : WINDOW_BACKGROUND_TRANSLUCENT;

		for(int i = 0; i < n; i++) {
			int b = i * WindowSurfaceGeometry.SEG_STRIDE;
			Vec3 tl = segCorner(segs, b, WindowSurfaceGeometry.SEG_OFF_TL);
			Vec3 bl = segCorner(segs, b, WindowSurfaceGeometry.SEG_OFF_BL);
			Vec3 br = segCorner(segs, b, WindowSurfaceGeometry.SEG_OFF_BR);
			Vec3 tr = segCorner(segs, b, WindowSurfaceGeometry.SEG_OFF_TR);
			float ta0 = (float) segs[b + WindowSurfaceGeometry.SEG_OFF_U0];
			float ta1 = (float) segs[b + WindowSurfaceGeometry.SEG_OFF_U1];

			collector.submitCustomGeometry(poseStack, frontType.apply(textureLocation), new WindowRenderInstance(tl, bl, br, tr, false, flipV, ta0, ta1));
			Vec3 nseg = bl.subtract(tl).cross(br.subtract(tl)).normalize();
			Vec3 off = nseg.scale(-0.01);
			collector.submitCustomGeometry(poseStack, backType.apply(textureLocation), new WindowRenderInstance(tl.add(off), bl.add(off), br.add(off), tr.add(off), true, flipV, ta0, ta1));
		}
	}

	/** 曲面版远程纹理入口（flipV=true），与 renderRemoteFramebufferTexture 同款。 */
	public static void renderRemoteFramebufferTextureCurved(Identifier textureLocation, PoseStack poseStack, SubmitNodeCollector collector, boolean cutout,
			Vec3 center, Vec3 normal, Vec3 down, double width, double height, double angleDeg) {
		renderWindowTextureCurved(textureLocation, poseStack, collector, cutout, true, center, normal, down, width, height, angleDeg);
	}

	/**
	 * 统一窗口几何实例 — 本地（flipV=false）与远程（flipV=true）共用
	 * reverse=true 渲染背面（内容翻转），flipV=true 时 UV 的 V 坐标上下翻转。
	 * v1.6.6（裁切/虚拟渲染）：支持完整 UV 矩形 [u0,v0]–[u1,v1]；旧构造器保留。
	 */
	public static final record WindowRenderInstance(Vec3 tl, Vec3 bl, Vec3 br, Vec3 tr, boolean reverse, boolean flipV, float u0, float v0, float u1, float v1) implements CustomGeometryRenderer {

		/** 旧单 quad 调用零改动：u/v 全域 [0,1]（flat 路径逐值不变的保证）。 */
		public WindowRenderInstance(Vec3 tl, Vec3 bl, Vec3 br, Vec3 tr, boolean reverse, boolean flipV) {
			this(tl, bl, br, tr, reverse, flipV, 0.0f, 0.0f, 1.0f, 1.0f);
		}

		/** 旧曲面分段调用零改动：仅 u 区间，v 全域 [0,1]。 */
		public WindowRenderInstance(Vec3 tl, Vec3 bl, Vec3 br, Vec3 tr, boolean reverse, boolean flipV, float u0, float u1) {
			this(tl, bl, br, tr, reverse, flipV, u0, 0.0f, u1, 1.0f);
		}

		@Override
		public void render(Pose pose, VertexConsumer buffer) {
			// flipV 仅交换 v0/v1 的上下端点：v0=0,v1=1 时与旧逐值路径完全一致
			float vt = flipV ? v1 : v0;
			float vb = flipV ? v0 : v1;
			if(!reverse) {
				buffer.addVertex(pose, tl.toVector3f()).setUv(u0, vt);
				buffer.addVertex(pose, bl.toVector3f()).setUv(u0, vb);
				buffer.addVertex(pose, br.toVector3f()).setUv(u1, vb);
				buffer.addVertex(pose, tr.toVector3f()).setUv(u1, vt);
			}
			else {
				buffer.addVertex(pose, tr.toVector3f()).setUv(u1, vt);
				buffer.addVertex(pose, br.toVector3f()).setUv(u1, vb);
				buffer.addVertex(pose, bl.toVector3f()).setUv(u0, vb);
				buffer.addVertex(pose, tl.toVector3f()).setUv(u0, vt);
			}
		}

	}
	
	/**
	 * 统一 2D 纹理渲染入口 — 本地帧缓冲与远程共享纹理共用 WINDOW_BLIT 管线
	 * 
	 * flipV=false: 本地 framebuffer（bottom-up）
	 * flipV=true:  远程共享纹理（top-down，需翻转 V）
	 */
	public static void renderTexture2D(GuiGraphicsExtractor context, Identifier textureLocation, int x, int y, int w, int h, boolean flipV) {
		if(textureLocation == null) return;
		// Iris 兼容：光影包真正启用时 2D GUI 改用原版 GUI_TEXTURED 管线（Iris 认识）；
		// Iris 仅加载但未启用光影包时不重写自定义管线，继续用 WINDOW_BLIT。
		RenderPipeline pipeline = IrisCompat.shaderPackActive() ? RenderPipelines.GUI_TEXTURED : WINDOW_BLIT;
		if(!flipV) {
			((IGuiGraphicsExtractor) context).invokeInnerBlit(pipeline, textureLocation, x, x + w, y, y + h, 0.0f, 1.0f, 0.0f, 1.0f, -1);
		}
		else {
			((IGuiGraphicsExtractor) context).invokeInnerBlit(pipeline, textureLocation, x, x + w, y, y + h, 0.0f, 1.0f, 1.0f, 0.0f, -1);
		}
	}
	
	public static void renderFramebuffer2D(GuiGraphicsExtractor context, WindowFramebuffer framebuffer, int x, int y, int w, int h) {
		if(!framebuffer.isValid()) return;
		renderTexture2D(context, framebuffer.getTextureLocation(), x, y, w, h, false);
	}

	/** v1.6.12：带归一化 UV 裁切矩形的 2D 帧缓冲绘制（菜单保持窗裁掉 CSD 阴影外区）。 */
	public static void renderFramebuffer2D(GuiGraphicsExtractor context, WindowFramebuffer framebuffer,
			int x, int y, int w, int h, float u0, float v0, float u1, float v1) {
		if(!framebuffer.isValid()) return;
		RenderPipeline pipeline = IrisCompat.shaderPackActive() ? RenderPipelines.GUI_TEXTURED : WINDOW_BLIT;
		((IGuiGraphicsExtractor) context).invokeInnerBlit(pipeline, framebuffer.getTextureLocation(),
				x, x + w, y, y + h, u0, u1, v0, v1, -1);
	}
	
	public static void renderLineStrip(PoseStack poseStack, SubmitNodeCollector collector, Vec3[] points, int color, float width) {
		collector.submitCustomGeometry(poseStack, RenderTypes.lines(), new LineStripDraw(points, color, width));
	}
	
	private static final record LineStripDraw(Vec3[] points, int color, float width) implements CustomGeometryRenderer {
		
		@Override
		public void render(Pose pose, VertexConsumer buffer) {
			for(int i = 1; i < points.length; i++) {
				Vec3 start = points[i - 1];
				Vec3 end = points[i];
				Vector3f normal = end.subtract(start).toVector3f();
				
				buffer.addVertex(pose, start.toVector3f()).setColor(color).setNormal(pose, normal).setLineWidth(width);
				buffer.addVertex(pose,   end.toVector3f()).setColor(color).setNormal(pose, normal).setLineWidth(width);
			}
		}
		
	}
	
}
