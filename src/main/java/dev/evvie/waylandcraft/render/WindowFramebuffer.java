package dev.evvie.waylandcraft.render;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.OptionalInt;

import org.joml.Matrix4fc;
import org.joml.Vector4f;

import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.buffers.Std140Builder;
import com.mojang.blaze3d.buffers.Std140SizeCalculator;
import com.mojang.blaze3d.pipeline.BlendFunction;
import com.mojang.blaze3d.pipeline.ColorTargetState;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.pipeline.TextureTarget;
import com.mojang.blaze3d.platform.DestFactor;
import com.mojang.blaze3d.platform.SourceFactor;
import com.mojang.blaze3d.shaders.UniformType;
import com.mojang.blaze3d.systems.RenderPass;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.textures.FilterMode;
import com.mojang.blaze3d.textures.GpuTextureView;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexFormat;

import dev.evvie.waylandcraft.WaylandCraftCommon;
import dev.evvie.waylandcraft.bridge.WLCSurface;
import dev.evvie.waylandcraft.bridge.WLCSurface.SurfaceDamage;
import dev.evvie.waylandcraft.bridge.WLCSurface.ViewportSource;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.DynamicUniformStorage;
import net.minecraft.client.renderer.DynamicUniformStorage.DynamicUniform;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.client.renderer.texture.MissingTextureAtlasSprite;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.resources.Identifier;

public class WindowFramebuffer {
	
	public static final RenderPipeline WINDOW_PIPELINE = RenderPipelines.register(
		RenderPipeline.builder()
		.withLocation(Identifier.fromNamespaceAndPath(WaylandCraftCommon.MOD_ID, "pipeline/window"))
		.withVertexShader(Identifier.fromNamespaceAndPath(WaylandCraftCommon.MOD_ID, "window"))
		.withFragmentShader(Identifier.fromNamespaceAndPath(WaylandCraftCommon.MOD_ID, "window"))
		.withVertexFormat(DefaultVertexFormat.POSITION_TEX, VertexFormat.Mode.QUADS)
		.withSampler("Sampler0")
		.withUniform("WindowInfo", UniformType.UNIFORM_BUFFER)
		.withColorTargetState(new ColorTargetState(new BlendFunction(SourceFactor.ONE, DestFactor.ONE_MINUS_SRC_ALPHA)))
		.withCull(false)
		.build()
	);
	
	public static final RenderPipeline UNPREMULTIPLY_PIPELINE = RenderPipelines.register(
		RenderPipeline.builder()
		.withLocation(Identifier.fromNamespaceAndPath(WaylandCraftCommon.MOD_ID, "pipeline/unpremultiply"))
		.withVertexShader("core/screenquad")
		.withFragmentShader(Identifier.fromNamespaceAndPath(WaylandCraftCommon.MOD_ID, "unpremultiply"))
		.withVertexFormat(DefaultVertexFormat.EMPTY, VertexFormat.Mode.TRIANGLES)
		.withColorTargetState(ColorTargetState.DEFAULT)
		.withSampler("Sampler0")
		.build()
	);
	
	public static final RenderPipeline DAMAGE_PIPELINE = RenderPipelines.register(
		RenderPipeline.builder()
		.withLocation(Identifier.fromNamespaceAndPath(WaylandCraftCommon.MOD_ID, "pipeline/damage"))
		.withVertexShader(Identifier.fromNamespaceAndPath(WaylandCraftCommon.MOD_ID, "window"))
		.withFragmentShader(Identifier.fromNamespaceAndPath(WaylandCraftCommon.MOD_ID, "window_damage"))
		.withVertexFormat(DefaultVertexFormat.POSITION_TEX, VertexFormat.Mode.QUADS)
		.withUniform("WindowInfo", UniformType.UNIFORM_BUFFER)
		.withColorTargetState(new ColorTargetState(new BlendFunction(SourceFactor.ONE, DestFactor.ONE_MINUS_SRC_ALPHA)))
		.withCull(false)
		.build()
	);
	
	private static DynamicUniformStorage<WindowInfoUniform> uniformStorage = null;
	private static boolean debugDamage = false;
	
	public final WLCSurface surfaceTree;
	private TextureTarget tempTarget = null;
	private TextureTarget target = null;
	private FramebufferTexture texture = null;
	private Identifier location = null;
	
	private int width = 0;
	private int height = 0;
	private int xoff;
	private int yoff;

	// v1.6.21 事件驱动：签名未变的窗口跳过整窗重合成（省 GPU 两遍 pass + 顶点缓冲）
	private long lastRenderedSignature = Long.MIN_VALUE;
	private long renderVersion = 0;
	
	public WindowFramebuffer(WLCSurface surfaceTree) {
		this.surfaceTree = surfaceTree;
	}
	
	public static void endFrame() {
		if(uniformStorage != null) uniformStorage.endFrame();
	}
	
	private static void ensureUniformStorage() {
		if(uniformStorage == null) {
			uniformStorage = new DynamicUniformStorage<WindowInfoUniform>("window framebuffer", WindowInfoUniform.SIZE, 2);
		}
	}
	
	private void updateTarget() {
		int minX = 0;
		int minY = 0;
		int maxX = 0;
		int maxY = 0;
		
		for(WLCSurface surface = surfaceTree; surface != null; surface = surface.getNextChild()) {
			int sMinX = surface.xSubpos;
			int sMinY = surface.ySubpos;
			int sMaxX = sMinX + surface.width();
			int sMaxY = sMinY + surface.height();
			
			if(sMinX < minX) minX = sMinX;
			if(sMinY < minY) minY = sMinY;
			if(sMaxX > maxX) maxX = sMaxX;
			if(sMaxY > maxY) maxY = sMaxY;
		}
		
		int prevWidth = width;
		int prevHeight = height;
		
		this.xoff = -minX;
		this.yoff = -minY;
		this.width = maxX - minX;
		this.height = maxY - minY;
		
		if(width <= 0 || height <= 0) {
			destroy();
			return;
		}
		
		if(width != prevWidth || height != prevHeight) destroy();
		
		if(tempTarget == null) {
			tempTarget = new TextureTarget(name() + "-temp", width, height, false);
		}
		
		if(target == null) {
			target = new TextureTarget(name(), width, height, false);
		}
		
		if(texture == null) registerTexture();
	}
	
	private String name() {
		return "wayland-framebuffer-" + this.hashCode() + "-" + surfaceTree.hashCode();
	}
	
	/**
	 * v1.6.21：当前帧合成输入签名（任何变化都须使签名改变，否则静态窗口会冻结）。
	 * 包含：每个 surface 的对象身份/内容版本/子坐标/尺寸/buffer 身份 + 输出偏移尺寸 +
	 * 亮度/deband/Iris/光影补偿/debugDamage。
	 */
	private long computeRenderSignature() {
		long h = 1125899906842597L;
		h = 31 * h + Double.doubleToLongBits(WindowBrightness.current());
		h = 31 * h + (WindowDeband.current() ? 1 : 0);
		h = 31 * h + (IrisCompat.shaderPackActive() ? 1 : 0);
		h = 31 * h + (debugDamage ? 1 : 0);
		float[] compat = ShaderCompatPolicy.current();
		for(float f : compat) h = 31 * h + Float.floatToIntBits(f);
		h = 31 * h + width;
		h = 31 * h + height;
		h = 31 * h + xoff;
		h = 31 * h + yoff;
		int count = 0;
		for(WLCSurface s = surfaceTree; s != null; s = s.getNextChild()) {
			count++;
			h = 31 * h + System.identityHashCode(s);
			h = 31 * h + s.contentRevision();
			h = 31 * h + s.xSubpos;
			h = 31 * h + s.ySubpos;
			h = 31 * h + s.width();
			h = 31 * h + s.height();
			BufferTexture b = s.getBuffer();
			h = 31 * h + (b == null ? 0 : System.identityHashCode(b));
		}
		h = 31 * h + count;
		return h;
	}

	public void render() {
		// 快路径：先按 surface 引用/版本/子坐标/配置签名判断；静态窗口连 updateTarget
		// 的 surface 树扫描都省掉（v1.6.21 最大本地空闲/多窗降耗点）。
		long signature = computeRenderSignature();
		if(target != null && tempTarget != null && texture != null && signature == lastRenderedSignature) {
			return;
		}
		updateTarget();
		if(target == null || tempTarget == null || texture == null) return;
		signature = computeRenderSignature();
		if(signature == lastRenderedSignature) {
			return; // 目标重建但输入未变（如尺寸归一）无需重复合成
		}
		
		PoseStack poseStack = new PoseStack();
		poseStack.translate(-1.0, -1.0, 0.0);
		poseStack.scale(2.0f / width, 2.0f / height, 1.0f);
		
		ArrayList<CompiledBufferDraw> elements = new ArrayList<>();
		for(WLCSurface surface = surfaceTree; surface != null; surface = surface.getNextChild()) {
			BufferDraw draw = bakeSurface(surface, xoff + surface.xSubpos, yoff + surface.ySubpos);
			if(draw != null) elements.add(draw.compile());
		}
		
		ensureUniformStorage();
		// v1.4.7 光影兼容：离屏合成是本 mod 唯一可控的颜色出口（世界层提交后
		// 的 tonemap/色彩处理发生在其上游/下游，我们改不了），因此把**预补偿**
		// 烘进窗口纹理：shader 压暗一点、我们提前亮一点。参数数据驱动
		// （ShaderCompatPolicy 按光影包名匹配，新光影=加一行表，不动代码路径）。
		// v1.6.4 任务2：窗口全局亮度 /wl brightness 乘入 compat.x（effective = compat.x * windowBrightness）。
		// 亮度=1.0 时 effectiveCompat 逐值返回原 compat（恒等红线，不改既有光影预补偿）；所有经
		// WindowFramebuffer 离屏合成的本地窗口（普通/曲面/弧带/候选/预览等）统一经此颜色出口。
		float[] compat = WindowBrightness.effectiveCompat(ShaderCompatPolicy.current(), WindowBrightness.current());
		// v1.6.4 追加：窗口去色带开关（持久化 windowDeband，默认 true）。false 时
		// window.fsh 走原单次采样路径（无额外采样/噪声，逐 bit 旧行为）。
		// v1.6.7：该开关同时传给 RenderUtils 选择世界窗口 DEBAND 管线（最终显示
		// 分辨率平滑+屏幕像素抖动）；off 时离屏与世界两处都回退旧路径。
		// v1.6.9：避免正常路径双重 deband/dither——未启用 Iris 光影包时由世界着色器
		// rendertype_window.fsh 在最终显示分辨率完成去色带，离屏必须保持原始纹理
		// （deband=false），否则两处平滑/抖动叠加会放大颗粒并浪费采样；仅当 Iris
		// 光影包真正启用（RenderUtils 回退原版 LINEAR_ENTITY 管线、无世界 DEBAND）
		// 时，离屏窗口纹理才承担去色带（WindowDeband.current() 仍为总开关）。
		boolean deband = WindowDeband.current() && IrisCompat.shaderPackActive();
		GpuBufferSlice alphaUniforms = uniformStorage.writeUniform(new WindowInfoUniform(poseStack.last().pose(), true, compat, deband));
		GpuBufferSlice opaqueUniforms = uniformStorage.writeUniform(new WindowInfoUniform(poseStack.last().pose(), false, compat, deband));
		
		boolean pass1ok = false;
		try {
			try(RenderPass pass = RenderSystem.getDevice().createCommandEncoder().createRenderPass(() -> "window framebuffer", tempTarget.getColorTextureView(), OptionalInt.of(0x00000000))) {
				pass.setPipeline(WINDOW_PIPELINE);
				for(CompiledBufferDraw element : elements) {
					pass.setUniform("WindowInfo", element.alpha ? alphaUniforms : opaqueUniforms);
					pass.bindTexture("Sampler0", element.textureView, RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST));
					pass.setVertexBuffer(0, element.vertexBuffer);
					pass.setIndexBuffer(element.indexBuffer, element.indexType);
					pass.drawIndexed(0, 0, element.indexCount, 1);
				}
			}
			pass1ok = true;
		}
		catch(Throwable t) {
			// 防御：Iris（光影）若拦截自定义离屏管线，降级跳过本帧合成而不是崩游戏。
			// 离屏内容缺失时窗口会显示为空面板，但游戏本身不会崩溃；签名不推进，下帧重试。
			if(WaylandCraftCommon.LOGGER.isWarnEnabled()) {
				WaylandCraftCommon.LOGGER.warn("Window framebuffer composite skipped (shader conflict?): {}", t.toString());
			}
		}
		finally {
			for(CompiledBufferDraw element : elements) {
				element.vertexBuffer.close();
			}
		}
		if(!pass1ok) return;
		
		if(debugDamage) drawDebugDamage(opaqueUniforms);
		
		try {
			try(RenderPass pass = RenderSystem.getDevice().createCommandEncoder().createRenderPass(() -> "window framebuffer unpremultiply", target.getColorTextureView(), OptionalInt.empty())) {
				pass.setPipeline(UNPREMULTIPLY_PIPELINE);
				pass.bindTexture("Sampler0", tempTarget.getColorTextureView(), RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST));
				pass.draw(0, 3);
			}
			lastRenderedSignature = signature;
			renderVersion++;
		} catch(Throwable t) {
			if(WaylandCraftCommon.LOGGER.isWarnEnabled()) {
				WaylandCraftCommon.LOGGER.warn("Window framebuffer unpremultiply failed (will retry): {}", t.toString());
			}
		}
	}
	
	private void drawDebugDamage(GpuBufferSlice opaqueUniforms) {
		ArrayList<CompiledBufferDraw> damageElements = new ArrayList<>();
		for(WLCSurface surface = surfaceTree; surface != null; surface = surface.getNextChild()) {
			int sx = xoff + surface.xSubpos;
			int sy = yoff + surface.ySubpos;
			
			for(SurfaceDamage damage : surface.getDamage()) {
				damageElements.add(new BufferDraw(null, sx + damage.x(), sy + damage.y(), damage.width(), damage.height(), 0, 0, 0, 0, false).compile());
			}
		}
		
		try {
			try(RenderPass pass = RenderSystem.getDevice().createCommandEncoder().createRenderPass(() -> "window framebuffer damage", tempTarget.getColorTextureView(), OptionalInt.empty())) {
				pass.setPipeline(DAMAGE_PIPELINE);
				pass.setUniform("WindowInfo", opaqueUniforms);
				for(CompiledBufferDraw element : damageElements) {
					pass.setVertexBuffer(0, element.vertexBuffer);
					pass.setIndexBuffer(element.indexBuffer, element.indexType);
					pass.drawIndexed(0, 0, element.indexCount, 1);
				}
			}
		}
		catch(Throwable t) {
			// 防御：Iris 拦截自定义管线时跳过 debug damage 渲染
			if(WaylandCraftCommon.LOGGER.isWarnEnabled()) {
				WaylandCraftCommon.LOGGER.warn("Window damage debug skipped (shader conflict?): {}", t.toString());
			}
		}
		finally {
			for(CompiledBufferDraw element : damageElements) {
				element.vertexBuffer.close();
			}
		}
	}
	
	private BufferDraw bakeSurface(WLCSurface surface, float x, float y) {
		BufferTexture buf = surface.getBuffer();
		if(buf == null) return null;
		
		float w = surface.width();
		float h = surface.height();
		
		float crop_x1 = 0.0f;
		float crop_y1 = 0.0f;
		float crop_x2 = 1.0f;
		float crop_y2 = 1.0f;
		
		ViewportSource src = surface.getViewportSource();
		if(src != null) {
			crop_x1 = (float) (src.x() / buf.width);
			crop_y1 = (float) (src.y() / buf.height);
			crop_x2 = (float) ((src.x() + src.width()) / buf.width);
			crop_y2 = (float) ((src.y() + src.height()) / buf.height);
		}
		
		return new BufferDraw(buf.getTextureView(), x, y, w, h, crop_x1, crop_y1, crop_x2, crop_y2, buf.format != BufferTexture.FORMAT_XRGB8888);
	}
	
	private static record CompiledBufferDraw(GpuTextureView textureView, GpuBuffer vertexBuffer, GpuBuffer indexBuffer, int indexCount, VertexFormat.IndexType indexType, boolean alpha) {
	}
	
	private static record BufferDraw(GpuTextureView textureView, float x, float y, float w, float h, float u1, float v1, float u2, float v2, boolean alpha) {
		
		public CompiledBufferDraw compile() {
			try(ByteBufferBuilder byteBuilder = new ByteBufferBuilder(DefaultVertexFormat.POSITION_TEX.getVertexSize() * 4)) {
				BufferBuilder builder = new BufferBuilder(byteBuilder, VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_TEX);
				builder.addVertex(x, y, 0).setUv(u1, v1);
				builder.addVertex(x + w, y, 0).setUv(u2, v1);
				builder.addVertex(x + w, y + h, 0).setUv(u2, v2);
				builder.addVertex(x, y + h, 0).setUv(u1, v2);
				
				try(MeshData mesh = builder.buildOrThrow()) {
					int indexCount = mesh.drawState().indexCount();
					RenderSystem.AutoStorageIndexBuffer indices = RenderSystem.getSequentialBuffer(VertexFormat.Mode.QUADS);
					GpuBuffer vertexBuffer = RenderSystem.getDevice().createBuffer(null, GpuBuffer.USAGE_VERTEX | GpuBuffer.USAGE_COPY_DST, mesh.vertexBuffer());
					GpuBuffer indexBuffer = indices.getBuffer(indexCount);
					return new CompiledBufferDraw(textureView, vertexBuffer, indexBuffer, indexCount, indices.type(), alpha);
				}
			}
		}
		
	}
	
	private void registerTexture() {
		if(target == null) return;
		
		texture = new FramebufferTexture(getTextureView());
		location = Identifier.fromNamespaceAndPath(WaylandCraftCommon.MOD_ID, name());
		
		Minecraft.getInstance().getTextureManager().register(location, texture);
	}
	
	private void unregisterTexture() {
		TextureManager manager = Minecraft.getInstance().getTextureManager();
		manager.register(location, manager.getTexture(MissingTextureAtlasSprite.getLocation()));
		texture = null;
		location = null;
	}
	
	public void destroy() {
		lastRenderedSignature = Long.MIN_VALUE;
		if(target != null) target.destroyBuffers();
		if(tempTarget != null) tempTarget.destroyBuffers();
		if(texture != null) unregisterTexture();
		target = null;
		tempTarget = null;
	}
	
	public int getWidth() {
		return width;
	}
	
	public int getHeight() {
		return height;
	}

	/** v1.6.21：每次实际完成合成递增（事件驱动共享捕获用）。 */
	public long getRenderVersion() {
		return renderVersion;
	}
	
	public int getXOff() {
		return xoff;
	}
	
	public int getYOff() {
		return yoff;
	}
	
	public GpuTextureView getTextureView() {
		if(target == null) return null;
		return target.getColorTextureView();
	}
	
	public Identifier getTextureLocation() {
		return location;
	}
	
	public boolean isValid() {
		return target != null;
	}
	
	/**
	 * 获取底层RenderTarget，用于图像捕获时绑定FBO
	 */
	public com.mojang.blaze3d.pipeline.RenderTarget getRenderTarget() {
		return target;
	}
	
	private static class FramebufferTexture extends AbstractTexture {
		
		public FramebufferTexture(GpuTextureView textureView) {
			this.textureView = textureView;
			this.texture = textureView.texture();
		}
		
		@Override
		public void close() {
		}
		
	}
	
	// compat = 光影预补偿系数 (brightness, saturation, contrast, gamma)，
	// 由 ShaderCompatPolicy 数据表给出；恒等 (1,1,1,1) = 不干预（非光影模式默认）。
	// deband = v1.6.4 追加的去色带开关（1.0=开 0.0=关），与 window.vsh/fsh 的
	// WindowInfo 块同步：deband 填在 alphaBlend 后的 std140 对齐空洞（offset 68），
	// std140 布局 mat4@0(64) + alphaBlend@64(4) + deband@68(4) + compat@80(16) = 96，
	// 块大小与原实现相同（SIZE=96，计算：64+4+4→align16→80+16=96）。
	private static record WindowInfoUniform(Matrix4fc mat, boolean alpha, float[] compat, boolean deband) implements DynamicUniform {
		
		public static final int SIZE = new Std140SizeCalculator().putMat4f().putFloat().putFloat().putVec4().get();
		
		@Override
		public void write(ByteBuffer byteBuffer) {
			Std140Builder.intoBuffer(byteBuffer).putMat4f(mat).putFloat(alpha ? 0.0f : 1.0f)
					.putFloat(WindowDeband.shaderFlag(deband))
					.putVec4(new Vector4f(compat[0], compat[1], compat[2], compat[3]));
		}
		
	}
	
}
