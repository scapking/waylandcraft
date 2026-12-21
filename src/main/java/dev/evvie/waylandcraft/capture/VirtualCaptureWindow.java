package dev.evvie.waylandcraft.capture;

import org.jetbrains.annotations.Nullable;

import dev.evvie.waylandcraft.bridge.WLCAbstractWindow;
import dev.evvie.waylandcraft.bridge.WLCSurface;
import dev.evvie.waylandcraft.shared.RemoteWindowRenderer;
import net.minecraft.resources.Identifier;

/**
 * v1.6.6：Portal/PipeWire 捕获的虚拟窗口对象。
 *
 * 捕获帧没有真实 Wayland 窗口/表面树（没有 toplevel/WLCSurface），但需要像
 * 普通本地窗口一样进入游戏世界（渲染/命中/布局/曲面/HUD）。本类用合成的
 * 虚句柄（PipeWire nodeId 异或固定偏移，避开真实窗口句柄）充当
 * {@link WLCAbstractWindow}，纹理由 {@link RemoteWindowRenderer} 按同一句柄
 * 管理；{@code getSurfaceTree()==null}、{@code isMapped()==false}——所有需要
 * 真实 surface 的交互/注入路径都必须按"虚拟捕获窗只读"跳过。
 */
public class VirtualCaptureWindow extends WLCAbstractWindow {

	/** 合成句柄偏移（与 v1.6.5 CaptureSession 的 displayHandle 公式保持一致）。 */
	private static final long SYNTHETIC_HANDLE_XOR = 0x7000000000000000L;

	/** 纹理管理器（帧由 CaptureSession 写入同一 textureHandle）。 */
	public final @Nullable RemoteWindowRenderer renderer;
	/** 远程渲染器内的纹理句柄（等于本窗合成句柄）。 */
	public final long textureHandle;
	/** 显示标题（生命周期/布局日志/曲面核心名称）。 */
	public final String title;

	private boolean alive = true;

	/**
	 * @param nodeId PipeWire 节点 ID（>0）；合成句柄 = nodeId ^ 固定偏移（保证非 0）
	 * @param title  显示标题
	 * @param renderer 纹理管理器（可为 null 仅作无纹理占位）
	 */
	public VirtualCaptureWindow(long nodeId, String title, @Nullable RemoteWindowRenderer renderer) {
		super(syntheticHandle(nodeId));
		this.renderer = renderer;
		this.textureHandle = getHandle();
		this.title = title == null || title.isBlank() ? "Portal Capture" : title;
		// 初始尺寸 0：首帧到达后由 CaptureSession 更新为 SurfaceGeometry(0,0,w,h)
		this.geometry = new SurfaceGeometry(0, 0, 0, 0);
	}

	/**
	 * 纯函数：PipeWire nodeId → 虚拟窗口/纹理合成句柄。
	 * 与真实窗口句柄空间隔离（旧 CaptureSession 同款公式），且永不为 0。
	 */
	public static long syntheticHandle(long nodeId) {
		long handle = nodeId ^ SYNTHETIC_HANDLE_XOR;
		return handle == 0 ? -1L : handle;
	}

	public String getTitle() {
		return title;
	}

	/** 标记会话结束/窗口销毁：之后 {@link #isAlive()} 恒 false，显示列表可回收。 */
	public void markDead() {
		alive = false;
	}

	@Override
	public boolean isAlive() {
		return alive;
	}

	/** 虚拟捕获窗没有真实表面树。 */
	@Override
	public @Nullable WLCSurface getSurfaceTree() {
		return null;
	}

	@Override
	public @Nullable WLCSurface getSurfaceTreeLast() {
		return null;
	}

	@Override
	public boolean isMapped() {
		return false;
	}

	/**
	 * 更新合成几何尺寸（首帧/帧尺寸变化时调用；geometry = (0,0,w,h)，
	 * 即虚拟窗 geometry 与 buffer 完全重合，裁切路径恒为 no-op）。
	 */
	public void setSize(int width, int height) {
		int w = Math.max(0, width);
		int h = Math.max(0, height);
		this.geometry = new SurfaceGeometry(0, 0, w, h);
	}

	/** 兼容旧 SharedWindowDisplay.updateSize 命名。 */
	public void updateSize(int width, int height) {
		setSize(width, height);
	}

	public int width() {
		return geometry != null ? geometry.width() : 0;
	}

	public int height() {
		return geometry != null ? geometry.height() : 0;
	}

	/** 纹理是否已由 RemoteWindowRenderer 创建（首帧前 false）。 */
	public boolean hasTexture() {
		return renderer != null && renderer.hasTexture(textureHandle);
	}

	/** 当前纹理 Identifier（无纹理/渲染器缺失返回 null）。 */
	public @Nullable Identifier textureLocation() {
		return renderer != null ? renderer.getTextureLocation_obj(textureHandle) : null;
	}

}
