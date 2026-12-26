package dev.evvie.waylandcraft.bridge;

import java.util.ArrayList;
import java.util.List;

import org.jetbrains.annotations.Nullable;

import dev.evvie.waylandcraft.WaylandCraft;
import dev.evvie.waylandcraft.render.BufferTexture;
import dev.evvie.waylandcraft.render.BufferTexture.DmabufTexture;
import dev.evvie.waylandcraft.render.BufferTexture.ShmBufferTexture;
import dev.evvie.waylandcraft.render.BufferTexture.SinglePixelBufferTexture;
import net.minecraft.util.Mth;

public class WLCSurface {
	
	// Set to zero when this surface no longer exists
	private long handle;
	
	// Used by native code to tag used surfaces
	protected boolean visited;

	/** v1.4.4：updateSurfaceData 异常的一次性告警位（恢复健康后重置）。 */
	boolean dataErrorWarned = false;
	
	@Nullable
	private BufferTexture buffer = null;
	
	// Either a child of this surface or one of its siblings
	@Nullable
	protected WLCSurface nextChild = null;
	
	@Nullable
	protected WLCSurface prevChild = null;
	
	protected long parentHandle = 0;
	
	@Nullable
	protected WLCSurface parent = null;
	
	// Surface size. By default the size of the attached buffer.
	private int width = 0;
	private int height = 0;
	
	@Nullable
	private ViewportSource sourceView = null;
	
	// X and Y offsets relative to parent coords
	protected int xoff = 0;
	protected int yoff = 0;

	/**
	 * wl_surface.set_buffer_scale 最新值（缺陷 3，v1.5.5——native
	 * update_surface_data 从 SurfaceAttributes.buffer_scale 透出）。
	 * attach 推来的 width/height 是**物理** buffer px；wl_pointer 注入坐标期望
	 * **逻辑** surface px。整数 scale 应用（无 viewporter）命中链须除以本值，
	 * 见 WindowAimMap / inputScale()。
	 */
	private int bufferScale = 1;

	/** viewporter 生效标记（src/dst 任一推送过）：dst 已是逻辑尺寸，不再叠加 bufferScale。 */
	private boolean viewportApplied = false;
	
	// Total calculated offsets
	public int xSubpos = 0;
	public int ySubpos = 0;
	
	private ArrayList<SurfaceDamage> damage = new ArrayList<>();

	/**
	 * v1.6.21 事件驱动渲染版本：任何会改变窗口合成结果的事件（buffer attach/
	 * viewport/scale/damage/树更新）都递增此值；WindowFramebuffer 据此跳过
	 * 无变化的整窗重合成，WindowShareManager 据此只捕获真正变化的内容。
	 */
	private long contentRevision = 1;
	
	protected WLCSurface(long handle) {
		this.handle = handle;
	}
	
	protected long getHandle() {
		return this.handle;
	}
	
	protected long takeHandle() {
		long old = this.handle;
		this.handle = 0;
		return old;
	}
	
	public boolean isAlive() {
		return handle != 0;
	}
	
	protected void destroy() {
		contentRevision++;
		if(buffer != null) buffer.release();
	}
	
	// Attach a shared memory buffer
	// The surface width and height are reset to the given buffer dimensions.
	protected void attachShmBuffer(long ptr, int width, int height, int format, int stride) {
		contentRevision++;
		if(this.buffer != null) {
			this.buffer.release();
		}
		this.buffer = new ShmBufferTexture(ptr, width, height, format, stride);
		this.width = width;
		this.height = height;
	}
	
	// Attach a single pixel buffer
	// The surface width and height are reset to 1.
	protected void attachSinglePixelBuffer(byte r, byte g, byte b, byte a) {
		contentRevision++;
		if(this.buffer != null) {
			this.buffer.release();
		}
		this.buffer = new SinglePixelBufferTexture(r, g, b, a);
		this.width = 1;
		this.height = 1;
	}
	
	// Attach an already known dmabuf
	// The surface width and height are reset to the given buffer dimensions.
	// Returns false if no DmabufTexture by that handle was found.
	protected boolean attachDmabuf(long handle) {
		contentRevision++;
		if(this.buffer != null) {
			this.buffer.release();
		}
		
		this.buffer = WaylandCraft.instance.bridge.getDmabuf(handle);
		if(this.buffer != null) {
			this.width = buffer.width;
			this.height = buffer.height;
			
			DmabufTexture dmabuf = (DmabufTexture) this.buffer;
			dmabuf.copyData();
		}
		return this.buffer != null;
	}
	
	// Create and attach a new DmabufTexture
	// MUST only be used when attachDmabuf returns false for this handle!
	protected void attachNewDmabuf(long handle, long eglImage, int width, int height) {
		contentRevision++;
		DmabufTexture dmabuf = new DmabufTexture(handle, eglImage, width, height);
		WaylandCraft.instance.bridge.addDmabuf(dmabuf);
		
		if(!attachDmabuf(handle)) {
			throw new RuntimeException("Failed to attach newly created dmabuf");
		}
	}
	
	protected void removeBuffer() {
		contentRevision++;
		if(buffer != null) buffer.release();
		this.buffer = null;
		this.width = this.height = 0;
	}
	
	// Set wl_surface.set_buffer_scale (physical px per logical px)
	// JNI callback (bind_java_type: set_buffer_scale). 缺陷 3（v1.5.5）。
	protected void setBufferScale(int scale) {
		int next = Math.max(1, scale);
		if(next != this.bufferScale) {
			contentRevision++;
			this.bufferScale = next;
		}
	}

	// Set viewport source dimensions
	// Crops the surface to the specified rectangle.
	protected void setViewportSrc(double x, double y, double width, double height) {
		ViewportSource next = new ViewportSource(x, y, width, height);
		int nextW = (int) width;
		int nextH = (int) height;
		if(!next.equals(this.sourceView) || !this.viewportApplied || nextW != this.width || nextH != this.height) {
			contentRevision++;
		}
		this.sourceView = next;
		this.viewportApplied = true;
		this.width = nextW;
		this.height = nextH;
	}
	
	// Set viewport destination dimensions
	// Overrides this surfaces width & height values.
	protected void setViewportDst(int width, int height) {
		if(!this.viewportApplied || this.width != width || this.height != height) {
			contentRevision++;
		}
		this.viewportApplied = true;
		this.width = width;
		this.height = height;
	}
	
	protected void clearDamage() {
		damage.clear();
	}
	
	protected void addSurfaceDamage(int x, int y, int width, int height) {
		contentRevision++;
		this.damage.add(new SurfaceDamage(x, y, width, height));
	}
	
	protected void addBufferDamage(int x, int y, int width, int height) {
		if(buffer == null) return;
		
		double sx = x;
		double sy = y;
		double sw = width;
		double sh = height;
		
		if(sourceView != null) {
			sx -= sourceView.x;
			sy -= sourceView.y;
		}
		
		sx *= this.width / buffer.width;
		sy *= this.height / buffer.height;
		sw *= this.width / buffer.width;
		sh *= this.height / buffer.height;
		
		addSurfaceDamage(Mth.floor(sx), Mth.floor(sy), Mth.ceil(sw), Mth.ceil(sh));
	}
	
	public List<SurfaceDamage> getDamage() {
		return damage;
	}
	
	/** v1.6.21：合成/共享事件版本（任何内容/布局/格式变更递增）。 */
	public long contentRevision() {
		return contentRevision;
	}

	/** 测试接缝：模拟 native 更新直接置入字段后标记变化。 */
	public void markContentChangedForTest() {
		contentRevision++;
	}

	public int width() {
		return width;
	}
	
	public int height() {
		return height;
	}

	/**
	 * 注入坐标换算因子（缺陷 3，见 WindowAimMap 类注释）：
	 * <ul>
	 *   <li>viewporter 应用（fractional scale 等）：dst 已是逻辑尺寸、width 已覆盖
	 *     → 1.0，命中值可直接注入；</li>
	 *   <li>无 viewporter 且 set_buffer_scale=k：width 是物理 px → k，
	 *     注入前须除以；</li>
	 *   <li>scale=1（常态）：与 v1.5.4 逐值一致。</li>
	 * </ul>
	 */
	public double inputScale() {
		return viewportApplied ? 1.0 : bufferScale;
	}

	/** 最近一次 set_buffer_scale 原始值（aimmap 诊断日志用）。 */
	public int bufferScale() {
		return bufferScale;
	}

	/** width() 的逻辑 px 口径（命中边界/inputRegion 判据用，缺陷 3）。 */
	public double logicalWidth() {
		return width / inputScale();
	}

	public double logicalHeight() {
		return height / inputScale();
	}
	
	public ViewportSource getViewportSource() {
		return sourceView;
	}
	
	@Nullable
	public BufferTexture getBuffer() {
		return this.buffer;
	}
	
	@Nullable
	public WLCSurface getParent() {
		return this.parent;
	}
	
	@Nullable
	public WLCSurface getNextChild() {
		return this.nextChild;
	}
	
	@Nullable
	public WLCSurface getPrevChild() {
		return this.prevChild;
	}
	
	// Surface-local dimensions of the source rectangle in a buffer
	public static final record ViewportSource(double x, double y, double width, double height) {
	}
	
	// Surface-local region describing contents damage
	public static final record SurfaceDamage(int x, int y, int width, int height) {
	}
	
}
