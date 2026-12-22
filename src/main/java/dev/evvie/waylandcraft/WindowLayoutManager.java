package dev.evvie.waylandcraft;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;

import org.jetbrains.annotations.Nullable;

import dev.evvie.waylandcraft.bridge.WLCAbstractWindow;
import dev.evvie.waylandcraft.bridge.WLCToplevel;
import dev.evvie.waylandcraft.settings.WaylandCraftSettings;
import net.minecraft.client.Minecraft;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.Vec3;

/**
 * 窗口自动布局管理器（v0.4）：窗口固定在初始化坐标周围，不再跟随玩家。
 *
 * 模板：
 *  - cube（方块）：以初始化坐标为中心、初始化朝向为基准，每层 layoutCubePerFace×4
 *    （默认 2×4 = 8）个窗口，按角度制排布（围绕中心一圈，宽窗口占角度大）。
 *  - sphere（圆球/VR）：以初始化坐标为圆心，窗口在球面上排布（纬度圈），
 *    法线始终指向圆心（从中心看每个窗口都是正对）。
 *
 * 核心改动（v0.4，用户实测反馈）：
 *  - 按"数量"排布，不按固定长宽高缩放：窗口保持原尺寸（不缩放），
 *    槽位/角度按窗口实际宽度自适应，相邻窗口弦长 ≥ 窗口宽 + spacing，
 *    数学上永不重叠（含 cube 拐角处）。
 *  - 半径自适应：如果 layoutRadius 太小放不下一层窗口，自动增大半径
 *    （接受边界宽），而不是缩小窗口。
 *  - 窗口中心对齐眼睛高度（/wl layout init 存眼睛高度），站在中心平视正对，不斜。
 *  - 向上堆叠严格：下一层中心 Y = 上一层中心 Y + (上一层最大高 + 下一层最大高)/2
 *    + stackSpacing，层与层之间保证间距 stackSpacing，不重叠。
 *  - Ctrl+方向键 = 核心标记移动到该方向相邻窗口（核心身份转移，窗口位置不动）。
 *
 * 其他行为：
 *  - 默认关闭（layoutEnabled=false），开启前必须先 /wl layout init 初始化坐标。
 *  - 新加入的窗口自动 resize 到 layoutDefaultWidth×layoutDefaultHeight。
 *  - 窗口底部始终 ≥ 地面 + groundClearance。
 */
public class WindowLayoutManager {

	private final WaylandCraft wlc;

	private boolean enabled = false;

	/** 手动加入布局的窗口句柄（layoutAutoJoin=false 时只排这些窗口） */
	private final HashSet<Long> manualHandles = new HashSet<>();

	/** 核心窗口句柄（0 = 未设置，自动选第一个） */
	private long coreHandle = 0;

	/** 持久排布顺序（新窗口追加，消失移除，不按 handle 重排） */
	private final List<WindowDisplay> ordered = new ArrayList<>();

	/** 下一个新窗口的交替序号（0=核心锚已预留给首个窗口；1=右1, 2=左1, 3=右2, 4=左2…，奇右偶左） */
	private int nextAltIndex = 1;

	/** 每层窗口数（cube: perFace×4；sphere: 每个纬度圈数量），用于上/下换层 */
	private final List<Integer> layerSizes = new ArrayList<>();

	public WindowLayoutManager(WaylandCraft wlc) {
		this.wlc = wlc;
	}

	public boolean isEnabled() {
		return enabled;
	}

	public void setEnabled(boolean enabled) {
		this.enabled = enabled;
	}

	public void addHandle(long handle) {
		manualHandles.add(handle);
	}

	public void removeHandle(long handle) {
		manualHandles.remove(handle);
	}

	public boolean containsHandle(long handle) {
		return manualHandles.contains(handle);
	}

	public long getCoreHandle() {
		return coreHandle;
	}

	public void setCoreHandle(long handle) {
		coreHandle = handle;
	}

	/** 布局是否已初始化坐标（未初始化不可用） */
	public boolean isInitialized() {
		return wlc.settings != null && wlc.settings.getLayoutInitialized();
	}

	/** 布局中心坐标（y = 眼睛高度） */
	public Vec3 centerPos() {
		return new Vec3(wlc.settings.getLayoutInitX(), wlc.settings.getLayoutInitY(), wlc.settings.getLayoutInitZ());
	}

	/** 布局基准朝向（弧度） */
	public double centerYawRad() {
		return Math.toRadians(wlc.settings.getLayoutInitYaw());
	}

	public List<WindowDisplay> participatingDisplays() {
		List<WindowDisplay> result = new ArrayList<>();
		if(wlc == null || wlc.bridge == null) return result;

		boolean autoJoin = wlc.settings != null && wlc.settings.getLayoutAutoJoin();
		for(WindowDisplay d : wlc.displays) {
			if(!isLayoutWindow(d)) continue;
			long handle = d.window.getHandle();
			// v1.6.12：新窗口/子窗直接替换目标槽位，所有本地 toplevel（含 auto-child 与
			// 接管窗口）都是布局成员；旧窗口有序后移保持可见（不再 parked/末尾追加）。
			if(autoJoin || manualHandles.contains(handle)) {
				result.add(d);
			}
		}
		return result;
	}

	/** 可参与布局的窗口 = 真实 WLCToplevel。 */
	private static boolean isLayoutWindow(WindowDisplay d) {
		return d != null && d.window instanceof WLCToplevel;
	}

	/** 布局日志用窗口名。 */
	private static String windowDisplayName(WLCAbstractWindow window) {
		if(window instanceof WLCToplevel t) return WaylandCraft.getWindowName(t);
		return window != null ? window.getClass().getSimpleName() : "?";
	}

	/** 每 tick 重排所有参与布局的窗口（围绕初始化坐标，不跟随玩家） */
	public void tick() {
		if(!enabled) return;
		if(wlc == null || wlc.settings == null) return;
		Minecraft mc = Minecraft.getInstance();
		if(mc.level == null) return;

		// 未初始化坐标：自动用玩家当前脚部位置+眼睛高度+朝向初始化（开箱即用，
		// 与 /wl layout init 无参行为一致；之后中心固定，不再跟随玩家）
		if(!wlc.settings.getLayoutInitialized()) {
			autoInit(mc);
		}

		List<WindowDisplay> list = participatingDisplays();
		// 同步持久顺序：移除消失/退出的窗口，新窗口追加到末尾（保留用户交换过的顺序）
		syncOrdered(list);
		layerSizes.clear();
		if(list.isEmpty()) {
			coreHandle = 0;
			return;
		}

		// 窗口保持用户自定义分辨率，布局按实际渲染尺寸自适应（不强制 resize）

		// 按模板排布（用持久顺序 ordered，Ctrl+方向键交换过的位置在这里生效）
		String template = wlc.settings.getLayoutTemplate();
		if("sphere".equals(template)) {
			arrangeSphere(ordered);
		} else {
			arrangeCube(ordered);
		}
		// 贴地钳制已并入 applyLayerHeights（逐层：下一层基于上一层实际最高点，含钳制抬升）

		// 核心窗口保底：默认第一个
		if(coreHandle == 0 || !containsHandleIn(ordered, coreHandle)) {
			coreHandle = ordered.get(0).window.getHandle();
		}
	}

	/** 用玩家当前脚部位置 + 眼睛高度 + 朝向初始化布局中心（与 /wl layout init 无参行为一致） */
	private void autoInit(Minecraft mc) {
		var player = mc.player;
		if(player == null || wlc.settingsManager == null) return;
		var pos = player.position();
		double yaw = -player.getYRot(); // MC yaw 逆时针 → 布局约定顺时针（0=朝+Z, 90=朝+X）
		wlc.settingsManager.setDoubleSetting(WaylandCraftSettings.LAYOUT_INIT_X, pos.x);
		wlc.settingsManager.setDoubleSetting(WaylandCraftSettings.LAYOUT_INIT_Y, pos.y + 1.62);
		wlc.settingsManager.setDoubleSetting(WaylandCraftSettings.LAYOUT_INIT_Z, pos.z);
		wlc.settingsManager.setDoubleSetting(WaylandCraftSettings.LAYOUT_INIT_YAW, yaw);
		wlc.settingsManager.setBooleanSetting(WaylandCraftSettings.LAYOUT_INITIALIZED, true);
		WaylandCraftCommon.LOGGER.info("[layout] auto-init center=({}, {}, {}) yaw={}° (player position + eye height)",
			String.format("%.2f", pos.x), String.format("%.2f", pos.y + 1.62), String.format("%.2f", pos.z), String.format("%.1f", yaw));
	}

	/**
	 * 同步持久顺序 ordered 与当前参与窗口列表：保留既有顺序，新窗口分配交替序号，消失移除。
	 *
	 * 布局锚点 = 初始化坐标 + 朝向（固定中心），核心标记只在窗口之间转移（moveCore），
	 * 窗口位置一旦分配就**永不移动**（绝不重排已有窗口）——模板稳定、切换无死循环。
	 * 新窗口按交替序号（0=核心锚正面中心，1=右1, 2=左1, 3=右2, 4=左2…）继续扩散。
	 */
	private void syncOrdered(List<WindowDisplay> list) {
		int before = ordered.size();
		ordered.removeIf(d -> !list.contains(d)); // 移除关闭窗口
		// 新窗口按参与列表顺序追加到末尾
		for(WindowDisplay d : list) {
			if(!ordered.contains(d)) {
				ordered.add(d);
			}
		}

		// 窗口集合发生变化（关闭或新增）时，按当前顺序实时重新紧凑分配交替序号：
		// 关闭窗口留下的空洞由后续窗口填补，布局排序实时更新，不再保留空洞/一直不变。
		// 序号 0..n-1 即窗口在 ordered 中的索引，与 arrangeCube 交替角度 [0°, +1, -1, +2, -2…] 严格对应。
		if(ordered.size() != before) {
			reindexAlt();
		}
	}

	/** 按 ordered 当前顺序重编 layoutAltIndex 0..n-1（核心锚/交替槽位唯一依据）。 */
	private void reindexAlt() {
		for(int i = 0; i < ordered.size(); i++) {
			ordered.get(i).layoutAltIndex = i;
		}
		nextAltIndex = ordered.size();
	}

	/**
	 * v1.6.12：新窗口直接替换目标槽位（不是追加到末尾）。
	 * 新窗插到 target 之前，target 及其后窗口有序后移一格；目标不在布局中时占首位。
	 */
	public void insertNewWindow(WindowDisplay newDisplay, @Nullable WindowDisplay target) {
		if(newDisplay == null) return;
		ordered.remove(newDisplay);
		int idx = target != null ? ordered.indexOf(target) : -1;
		if(idx >= 0) {
			ordered.add(idx, newDisplay);
		} else if(!ordered.isEmpty()) {
			ordered.add(0, newDisplay);
		} else {
			ordered.add(newDisplay);
		}
		reindexAlt();
	}

	/** v1.6.12：释放接管时让被释放窗口退到目标之后，目标回到原槽位。 */
	public void moveAfter(WindowDisplay display, @Nullable WindowDisplay target) {
		if(display == null) return;
		ordered.remove(display);
		int idx = target != null ? ordered.indexOf(target) : -1;
		if(idx >= 0) {
			ordered.add(Math.min(idx + 1, ordered.size()), display);
		} else {
			ordered.add(display);
		}
		reindexAlt();
	}

	/** 该窗口当前是否在布局顺序中。 */
	public boolean containsOrdered(WindowDisplay display) {
		return display != null && ordered.contains(display);
	}

	/**
	 * 核心标记移动到该方向相邻窗口（核心身份转移，窗口位置不动）。
	 * dir: 0=上 1=下 2=左 3=右。
	 * 左/右 = 同层内按世界角度几何相邻（右=顺时针/角度更大的窗口，左=逆时针/角度更小的窗口），
	 * 不受"交替序号插入顺序"约束——向右移动就是向右移动；同层内环绕，可一直切换。
	 * 上/下跨层（同槽位），无上层/下层时环绕到对侧。
	 * 返回是否移动成功。
	 */
	public boolean moveCore(int dir) {
		if(ordered.isEmpty()) return false;
		int n = ordered.size();
		int idx = indexOfCore();
		if(idx < 0) return false;

		int start = layerStartOf(idx);
		int size = layerSizeAt(idx);
		int slot = idx - start;
		int next;

		switch(dir) {
			case 0: { // 上：下一层同槽位（layer index 越大 = Y 越高，见 applyLayerHeights）；最高层环绕到第一层
				int nextStart = start + size;
				if(nextStart >= n) {
					int firstSize = layerSizes.isEmpty() ? 1 : layerSizes.get(0);
					next = Math.min(slot, firstSize - 1);
				} else {
					int nextSize = layerSizeAt(nextStart);
					next = nextStart + Math.min(slot, nextSize - 1);
				}
				break;
			}
			case 1: { // 下：上一层同槽位（Y 更低）；最底层环绕到最后一层
				if(start == 0) {
					int lastSize = layerSizes.isEmpty() ? n : layerSizes.get(layerSizes.size() - 1);
					int lastStart = n - lastSize;
					next = lastStart + Math.min(slot, lastSize - 1);
				} else {
					int prevStart = prevLayerStart(start);
					int prevSize = start - prevStart;
					next = prevStart + Math.min(slot, prevSize - 1);
				}
				break;
			}
			case 2: // 左：angleOf 更小的窗口（视觉左侧，玩家面向 baseYaw 时左 = 角度更小）；最左环绕到同层最右
				next = findLayerNeighbor(idx, start, size, -1);
				break;
			default: // 右：angleOf 更大的窗口（视觉右侧）；最右环绕到同层最左
				next = findLayerNeighbor(idx, start, size, +1);
				break;
		}

		if(next < 0 || next >= n || next == idx) return false;
		coreHandle = ordered.get(next).window.getHandle();
		WaylandCraftCommon.LOGGER.info("[move] 核心 -> {} (dir={}, layerIdx={}/{})",
			windowDisplayName(ordered.get(next).window), dir, next - start + 1, size);
		return true;
	}

	/**
	 * 核心窗口与该方向相邻窗口互换排序（位置互换，窗口真的移动）。
	 * dir: 0=上 1=下 2=左 3=右。
	 *
	 * 无任何范围限制（用户拍板：怎么排序都可以，不能有限制）：
	 *  - 左/右 = 同层内按世界方位角几何相邻（顺时针/逆时针最近），最左/最右环绕到对侧，可一直切换；
	 *  - 上/下 = 跨层同槽位，无上层/下层时环绕到对侧；
	 *  - 单窗口无邻居时返回 false，除此之外不做任何边界/数量限制。
	 *
	 * 交换 = ordered 顺序 + layoutAltIndex 同时交换：
	 *  - cube 模板按 layoutAltIndex 算槽位 → altIndex 互换即位置互换；
	 *  - sphere 模板按 ordered 顺序连续排布 → 顺序互换即位置互换。
	 * 核心身份跟随核心窗口（coreHandle 不变），交换后下一 tick 按新排序重排生效。
	 * 返回是否交换成功。
	 */
	public boolean swapCore(int dir) {
		if(ordered.isEmpty()) return false;
		int n = ordered.size();
		int idx = indexOfCore();
		if(idx < 0) return false;

		int start = layerStartOf(idx);
		int size = layerSizeAt(idx);
		int slot = idx - start;
		int next;

		switch(dir) {
			case 0: { // 上：下一层同槽位（layer index 越大 = Y 越高，见 applyLayerHeights）；最高层环绕到第一层
				int nextStart = start + size;
				if(nextStart >= n) {
					int firstSize = layerSizes.isEmpty() ? 1 : layerSizes.get(0);
					next = Math.min(slot, firstSize - 1);
				} else {
					int nextSize = layerSizeAt(nextStart);
					next = nextStart + Math.min(slot, nextSize - 1);
				}
				break;
			}
			case 1: { // 下：上一层同槽位（Y 更低）；最底层环绕到最后一层
				if(start == 0) {
					int lastSize = layerSizes.isEmpty() ? n : layerSizes.get(layerSizes.size() - 1);
					int lastStart = n - lastSize;
					next = lastStart + Math.min(slot, lastSize - 1);
				} else {
					int prevStart = prevLayerStart(start);
					int prevSize = start - prevStart;
					next = prevStart + Math.min(slot, prevSize - 1);
				}
				break;
			}
			case 2: // 左：angleOf 更小的窗口（视觉左侧，玩家面向 baseYaw 时左 = 角度更小）；最左环绕到同层最右
				next = findLayerNeighbor(idx, start, size, -1);
				break;
			default: // 右：angleOf 更大的窗口（视觉右侧）；最右环绕到同层最左
				next = findLayerNeighbor(idx, start, size, +1);
				break;
		}

		if(next < 0 || next >= n || next == idx) return false;

		WindowDisplay a = ordered.get(idx);
		WindowDisplay b = ordered.get(next);
		Collections.swap(ordered, idx, next);
		// layoutAltIndex 跟着窗口走：cube 按它算槽位，交换后位置互换
		int tmpAlt = a.layoutAltIndex;
		a.layoutAltIndex = b.layoutAltIndex;
		b.layoutAltIndex = tmpAlt;

		WaylandCraftCommon.LOGGER.info("[swap] 核心 {} <-> {} (dir={}, alt {}<->{})",
			windowDisplayName(a.window), windowDisplayName(b.window), dir,
			b.layoutAltIndex, a.layoutAltIndex);
		return true;
	}

	/**
	 * 同层内按世界方位角找左/右相邻窗口。
	 * dir=+1：角度更大的最近窗口（顺时针/向右）；dir=-1：角度更小的最近窗口（逆时针/向左）。
	 * 取"从核心沿该方向绕一圈的最小角差"，最右/最左自动环绕到对侧，可一直切换。
	 */
	private int findLayerNeighbor(int idx, int start, int size, int dir) {
		if(size <= 1) return idx;
		WindowDisplay core = ordered.get(idx);
		double a = angleOf(core);
		int best = -1;
		double bestDiff = 0;
		for(int i = start; i < start + size; i++) {
			if(i == idx) continue;
			double d = angleOf(ordered.get(i));
			double diff = dir > 0 ? d - a : a - d;
			if(diff < 0) diff += Math.PI * 2; // 绕一圈到另一侧
			if(best < 0 || diff < bestDiff) {
				best = i;
				bestDiff = diff;
			}
		}
		return best < 0 ? idx : best;
	}

	/** 窗口相对布局中心的方位角（与 arrange 的 x=center.x+r*sin(a), z=center.z+r*cos(a) 一致） */
	private double angleOf(WindowDisplay d) {
		Vec3 center = centerPos();
		return Math.atan2(d.pivot.x - center.x, d.pivot.z - center.z);
	}

	/** 当前核心窗口在 ordered 中的索引；不在列表中返回 -1 */
	private int indexOfCore() {
		for(int i = 0; i < ordered.size(); i++) {
			if(ordered.get(i).window.getHandle() == coreHandle) return i;
		}
		return -1;
	}

	/** idx 所在层的起始索引 */
	private int layerStartOf(int idx) {
		int acc = 0;
		for(int size : layerSizes) {
			if(idx < acc + size) return acc;
			acc += size;
		}
		return 0;
	}

	/** idx 所在层的大小 */
	private int layerSizeAt(int idx) {
		int acc = 0;
		for(int size : layerSizes) {
			if(idx < acc + size) return size;
			acc += size;
		}
		return layerSizes.isEmpty() ? 1 : layerSizes.get(layerSizes.size() - 1);
	}

	/** 给定某层起始索引 start，返回上一层起始索引 */
	private int prevLayerStart(int start) {
		int acc = 0;
		for(int size : layerSizes) {
			if(acc + size >= start) return acc;
			acc += size;
		}
		return 0;
	}

	private boolean containsHandleIn(List<WindowDisplay> list, long handle) {
		for(WindowDisplay d : list) {
			if(d.window.getHandle() == handle) return true;
		}
		return false;
	}

	/**
	 * 窗口世界宽度（格）：v1.6.9 改为显示逻辑尺寸（{@link WindowDisplay#widthBlocks()}，
	 * 逻辑目标优先，否则 geometry；不再用含 CSD 阴影的 framebuffer 物理尺寸）。
	 * v1.6.6 裁切渲染只画 geometry（/逻辑目标）区域，v1.6.7 逻辑分辨率同样
	 * 铺满显示矩形，故布局槽位/弦长/宽度必须与屏幕上实际可见矩形一致，否则
	 * 终端等带 CSD 阴影的窗口会按更大 footprint 排布，表现为"高矮/大小不遵守"。
	 */
	public static double worldWidth(WindowDisplay d) {
		return d.widthBlocks();
	}

	/** 窗口世界高度（格）：v1.6.9 改为显示逻辑尺寸（{@link WindowDisplay#heightBlocks()}），
	 * 与几何裁切/逻辑缩放后的可见世界高度一致（不再用 framebuffer 物理高度）。 */
	public static double worldHeight(WindowDisplay d) {
		return d.heightBlocks();
	}

	/**
	 * 渲染中心相对 pivot 的世界偏移。v1.6.9 起恒为 {@link Vec3#ZERO}：
	 * v1.6.6 geometry 裁切渲染以 pivot 为可见几何中心（origin = pivot − 半宽/半高，
	 * 只画 geometry/逻辑矩形），v1.6.7 逻辑缩放也铺满同一矩形；旧版按 framebuffer
	 * 与 geometry 差值计算的补偿（含 CSD 阴影半宽/半高与 xoff/yoff）会把窗口
	 * 整体错移，破坏层对齐与 0.4 格间距。保留方法作为布局"渲染中心"语义锚点。
	 */
	static Vec3 renderCenterOffset(WindowDisplay d) {
		return Vec3.ZERO;
	}

	// ⑨ v1.4.9：旧逐窗 clampToGround（以底部方块为基准、各窗抬到不同中心线=高低参差）
	// 已删除；防插地改为 applyLayerHeights 的整层统一兜底（居中对齐最高窗语义）

	// ==================== 角度制通用工具 ====================

	/** 窗口在半径 radius 的圆上所需的角度跨度（弧度），保证相邻窗口中心弦长 ≥ w + spacing */
	private double angleSpan(WindowDisplay d, double radius, double spacing) {
		double w = worldWidth(d);
		double half = (w + spacing) / (2.0 * radius);
		if(half >= 1.0) half = 0.9999; // 防御性压缩（正常由半径自适应保证 half < 1）
		return 2.0 * Math.asin(half);
	}

	/** 设置窗口朝向：法线水平指向中心、down 向下（竖直窗口，从中心平视正对不斜） */
	private void orientToCenter(WindowDisplay d, Vec3 center) {
		Vec3 toCenter = new Vec3(center.x - d.pivot.x, 0, center.z - d.pivot.z);
		if(toCenter.lengthSqr() < 1e-6) toCenter = new Vec3(0, 0, 1);
		d.rotate(toCenter.normalize(), new Vec3(0, -1, 0));
	}

	/**
	 * 逐层设置窗口渲染中心 Y。⑨ v1.4.9 改版（用户裁定：**居中对齐最高窗**）：
	 * 层内所有窗口的渲染中心对齐同一条水平线（= layerCenterY），不再逐窗贴地——
	 * 旧实现以"底部方块"（地面+净空）为逐窗基准，把不同高度的窗抬到各自不同的
	 * 中心线，视觉高低参差。防插地改为**整层统一兜底**：按层内最低的渲染底边与
	 * 层内最低地面计算缺口，需要时整层一起抬升（层内对齐关系保持不变）。
	 * 层基准：上一层"实际渲染最高点"（含兜底抬升） + stackSpacing + 本层半高——
	 * 上层窗口底部 = 下层最高区域 + stackSpacing，任何分辨率/scale/地面都永不重叠。
	 * v1.6.9：worldHeight 取显示逻辑高度、renderCenterOffset 恒 0（pivot 即可见
	 * 几何中心），层间净距精确等于 layoutStackSpacing（默认 0.4 格）。
	 */
	private void applyLayerHeights(List<WindowDisplay> list, List<Integer> sizes, List<Double> maxHeights, double firstCenterY, double stackSpacing) {
		Minecraft mc = Minecraft.getInstance();
		boolean groundGuard = mc != null && mc.level != null && wlc.settings != null;
		int pos = 0;
		double prevMaxTop = Double.NaN; // 上一层实际渲染最高点
		for(int l = 0; l < sizes.size(); l++) {
			int count = sizes.get(l);
			double thisMaxH = maxHeights.get(l);
			double layerCenterY = (l == 0) ? firstCenterY : stackLayerCenterY(prevMaxTop, thisMaxH, stackSpacing);
			// 1) 居中对齐：层内所有窗渲染中心 = layerCenterY（高低窗同一条中心线）
			for(int j = 0; j < count; j++) {
				WindowDisplay d = list.get(pos + j);
				Vec3 off = renderCenterOffset(d);
				d.pivot = new Vec3(d.pivot.x - off.x, layerCenterY - off.y, d.pivot.z - off.z);
			}
			// 2) 整层防插地兜底：以层内最低地面 + 层内最低渲染底边算缺口，整层统一抬
			if(groundGuard) {
				double clearance = wlc.settings.getGroundClearance();
				double groundY = Double.MAX_VALUE;
				double minBottom = Double.POSITIVE_INFINITY;
				for(int j = 0; j < count; j++) {
					WindowDisplay d = list.get(pos + j);
					double gy = mc.level.getHeight(Heightmap.Types.MOTION_BLOCKING, (int) Math.floor(d.pivot.x), (int) Math.floor(d.pivot.z));
					if(gy < groundY) groundY = gy;
					Vec3 off = renderCenterOffset(d);
					double bottom = d.pivot.y + off.y - worldHeight(d) / 2.0;
					if(bottom < minBottom) minBottom = bottom;
				}
				double lift = layerLiftDelta(minBottom, groundY, clearance);
				if(lift > 0) {
					for(int j = 0; j < count; j++) {
						WindowDisplay d = list.get(pos + j);
						d.pivot = new Vec3(d.pivot.x, d.pivot.y + lift, d.pivot.z);
					}
				}
			}
			// 3) 层顶（下一层堆叠基准；含兜底抬升效果）
			double layerMaxTop = Double.NEGATIVE_INFINITY;
			for(int j = 0; j < count; j++) {
				WindowDisplay d = list.get(pos + j);
				Vec3 off = renderCenterOffset(d);
				double top = d.pivot.y + off.y + worldHeight(d) / 2.0;
				if(top > layerMaxTop) layerMaxTop = top;
			}
			prevMaxTop = layerMaxTop;
			pos += count;
		}
	}
	
	/** ⑨ 纯函数（可单测）：整层防插地统一抬升量——层内最低底边低于 地面+净空 时补齐差额，否则 0 */
	static double layerLiftDelta(double minBottom, double groundY, double clearance) {
		double required = groundY + clearance;
		return minBottom < required ? required - minBottom : 0.0;
	}

	/**
	 * v1.6.12 纯函数（可单测）：下一层渲染中心 Y。
	 * = 上一层实际最高点 + 层间距 + 本层半高，保证层底与层顶净距精确为 stackSpacing。
	 */
	static double stackLayerCenterY(double previousLayerMaxTop, double thisLayerMaxHeight, double stackSpacing) {
		return previousLayerMaxTop + Math.max(0, stackSpacing) + thisLayerMaxHeight / 2.0;
	}

	// ==================== cube 方块模板 ====================

	/** 环上槽位：固定角度 + 该窗口实际世界宽度（格）。 */
	record RingSlot(double angleRad, double widthBlocks) {}

	/**
	 * v1.6.12 纯函数：旧交替顺序的整圈槽位角（弧度，索引 0..count-1）。
	 * 0=正面核心，随后右1/左1/右2/左2…；count=8 时逐值等于旧固定槽位
	 * [0, +45, -45, +90, -90, +135, -135, 180]；count<8 时按等分整圈铺满，
	 * 解决窗口少时只挤在正面一段、不成完整圆的问题。
	 */
	static double[] alternatingSlotAngles(int count) {
		if(count <= 0) return new double[0];
		double[] angles = new double[count];
		angles[0] = 0.0;
		if(count == 1) return angles;
		double step = Math.PI * 2.0 / count;
		int p = 1;
		for(int k = 1; p < count; k++) {
			angles[p++] = k * step;
			if(p < count) angles[p++] = -k * step;
		}
		return angles;
	}

	/** 槽位在半径 radius 下的俯视切向线段 [ax, az, bx, bz]。 */
	private static double[] ringSegment(RingSlot slot, double radius) {
		double a = slot.angleRad();
		double cx = radius * Math.sin(a);
		double cz = radius * Math.cos(a);
		double tx = Math.cos(a);
		double tz = -Math.sin(a);
		double half = slot.widthBlocks() / 2.0;
		return new double[] { cx - tx * half, cz - tz * half, cx + tx * half, cz + tz * half };
	}

	/**
	 * 纯函数：槽位布局在半径 radius 下任意两窗最近点距离（2D 俯视，格）。
	 * 用真实矩形切向线段最近距离，不再假设固定槽角公式；(单窗无相邻返回 +∞)。
	 */
	static double ringMinGap(List<RingSlot> slots, double radius) {
		if(slots == null || slots.size() < 2) return Double.POSITIVE_INFINITY;
		double best = Double.POSITIVE_INFINITY;
		for(int i = 0; i < slots.size(); i++) {
			double[] a = ringSegment(slots.get(i), radius);
			for(int j = i + 1; j < slots.size(); j++) {
				double[] b = ringSegment(slots.get(j), radius);
				double d = segmentDistance2D(a[0], a[1], a[2], a[3], b[0], b[1], b[2], b[3]);
				if(d < best) best = d;
			}
		}
		return best;
	}

	/**
	 * 纯函数：求满足 sprites 最近点净距 ≥ spacing 的最小半径（二分）。
	 * 旧公式 (W+gap)/(2·sin(22.5°)) 在默认尺寸下给 13.90 但实际净距仅 1.18；
	 * 此函数按真实几何求值（8 槽 1024×648 → 约 12.88，净距 0.40）。
	 */
	static double requiredRingRadius(List<RingSlot> slots, double spacing) {
		if(slots == null || slots.size() < 2) return 0.0;
		double target = Math.max(spacing, 1e-6);
		double maxW = 0;
		for(RingSlot slot : slots) maxW = Math.max(maxW, slot.widthBlocks());
		double hi = Math.max(1.0, maxW + target);
		int guard = 0;
		while(ringMinGap(slots, hi) < target && guard++ < 80) hi *= 1.6;
		double lo = 0.0;
		for(int it = 0; it < 70; it++) {
			double mid = (lo + hi) / 2.0;
			if(ringMinGap(slots, mid) >= target) hi = mid;
			else lo = mid;
		}
		return hi;
	}

	/**
	 * v1.6.12 纯函数：cube 环最终半径选择。
	 * 3 窗及以上严格按真实最近点净距 = spacing 求解（保证实际间距就是 0.4 格，
	 * 不再被 layoutRadius 下限放大成 1.2+）；1~2 窗几何上过近/退化，用 layoutRadius 落位。
	 */
	static double cubeRadius(double requiredRadius, int windowCount, double configuredRadius) {
		if(windowCount <= 2 || requiredRadius <= 0.0) {
			return Math.max(1.0, configuredRadius);
		}
		return Math.max(1.0, requiredRadius);
	}

	private static double pointSegmentDistance2D(double px, double pz, double ax, double az, double bx, double bz) {
		double abx = bx - ax;
		double abz = bz - az;
		double l2 = abx * abx + abz * abz;
		if(l2 <= 1e-12) return Math.hypot(px - ax, pz - az);
		double t = ((px - ax) * abx + (pz - az) * abz) / l2;
		t = Math.max(0, Math.min(1, t));
		return Math.hypot(px - (ax + t * abx), pz - (az + t * abz));
	}

	/** 两条 2D 线段最短距离；真正相交为 0。 */
	static double segmentDistance2D(double ax, double az, double bx, double bz,
			double cx, double cz, double dx, double dz) {
		if(segmentsProperlyIntersect(ax, az, bx, bz, cx, cz, dx, dz)) return 0.0;
		double d1 = pointSegmentDistance2D(ax, az, cx, cz, dx, dz);
		double d2 = pointSegmentDistance2D(bx, bz, cx, cz, dx, dz);
		double d3 = pointSegmentDistance2D(cx, cz, ax, az, bx, bz);
		double d4 = pointSegmentDistance2D(dx, dz, ax, az, bx, bz);
		return Math.min(Math.min(d1, d2), Math.min(d3, d4));
	}

	private static boolean segmentsProperlyIntersect(double ax, double az, double bx, double bz,
			double cx, double cz, double dx, double dz) {
		double d1 = cross2D(bx - ax, bz - az, cx - ax, cz - az);
		double d2 = cross2D(bx - ax, bz - az, dx - ax, dz - az);
		double d3 = cross2D(dx - cx, dz - cz, ax - cx, az - cz);
		double d4 = cross2D(dx - cx, dz - cz, bx - cx, bz - cz);
		return ((d1 > 0 && d2 < 0) || (d1 < 0 && d2 > 0))
				&& ((d3 > 0 && d4 < 0) || (d3 < 0 && d4 > 0));
	}

	private static double cross2D(double ax, double az, double bx, double bz) {
		return ax * bz - az * bx;
	}

	/**
	 * 方块布局（角度制/VR 屏墙）：每层最多 8 个窗口（第一圈上限 8，第二圈继续），
	 * 每圈按旧交替顺序铺满整圈；半径由全部圈层真实矩形最近点净距=spacing 求得。
	 * 围绕中心均匀分布一整圈（4 面，每面 perFace 个，面中心朝 baseYaw 的 4 个方向）。
	 * 半径自适应：若窗口角宽大于槽位角宽（会重叠），自动增大半径（接受边界宽），
	 * 不缩放窗口。相邻窗口（含拐角）弦长 ≥ 窗口宽 + spacing，永不重叠。
	 */
	private void arrangeCube(List<WindowDisplay> list) {
		WaylandCraftSettings s = wlc.settings;
		double spacing = Math.max(0, s.getLayoutSpacing());
		double stackSpacing = Math.max(0, s.getLayoutStackSpacing());
		int perFace = Math.max(1, s.getLayoutCubePerFace());
		Vec3 center = centerPos();
		double baseYaw = centerYawRad();

		// v1.6.12：第一圈上限 8（旧交替顺序 0,+45,-45,...）；第二圈起继续。
		int layerSize = Math.min(8, perFace * 4);

		int maxLayer = 0;
		for(WindowDisplay d : list) {
			int si = d.layoutAltIndex < 0 ? 0 : d.layoutAltIndex;
			maxLayer = Math.max(maxLayer, si / layerSize);
		}
		// 每圈：按圈内实际窗口数取整圈等分槽位（旧交替顺序；8 个时与旧固定槽位一致），
		// 半径用全部圈层所有窗口实际宽度 + 真实矩形最近点净距求全局最小半径。
		List<Integer> sizes = new ArrayList<>();
		List<Double> maxHeights = new ArrayList<>();
		double requiredRadius = 0;
		for(int l = 0; l <= maxLayer; l++) {
			List<WindowDisplay> layerWindows = new ArrayList<>();
			for(WindowDisplay d : list) {
				int si = d.layoutAltIndex < 0 ? 0 : d.layoutAltIndex;
				if(si / layerSize == l) layerWindows.add(d);
			}
			if(layerWindows.isEmpty()) continue;
			sizes.add(layerWindows.size());
			double layerMaxH = 0;
			for(WindowDisplay d : layerWindows) layerMaxH = Math.max(layerMaxH, worldHeight(d));
			maxHeights.add(layerMaxH);
			double[] angles = alternatingSlotAngles(layerWindows.size());
			// 若该圈不足 layerSize（最后半圈），用窗口在圈内原槽位顺序连续铺满整圈。
			List<RingSlot> slots = new ArrayList<>();
			for(int i = 0; i < layerWindows.size(); i++) {
				WindowDisplay d = layerWindows.get(i);
				slots.add(new RingSlot(baseYaw + angles[i], worldWidth(d)));
			}
			requiredRadius = Math.max(requiredRadius, requiredRingRadius(slots, spacing));
		}
		double radius = cubeRadius(requiredRadius, list.size(), s.getLayoutRadius());

		for(int l = 0; l <= maxLayer; l++) {
			List<WindowDisplay> layerWindows = new ArrayList<>();
			for(WindowDisplay d : list) {
				int si = d.layoutAltIndex < 0 ? 0 : d.layoutAltIndex;
				if(si / layerSize == l) layerWindows.add(d);
			}
			if(layerWindows.isEmpty()) continue;
			double[] angles = alternatingSlotAngles(layerWindows.size());
			for(int i = 0; i < layerWindows.size(); i++) {
				WindowDisplay d = layerWindows.get(i);
				double angle = baseYaw + angles[i];
				double x = center.x + radius * Math.sin(angle);
				double z = center.z + radius * Math.cos(angle);
				d.pivot = new Vec3(x, center.y, z); // Y 由 applyLayerHeights 统一设置
				orientToCenter(d, center);
			}
		}

		layerSizes.addAll(sizes);
		// 按层排序后再施加垂直层高/地面钳制（与 sizes/maxHeights 顺序一致）。
		List<WindowDisplay> sorted = new ArrayList<>(list);
		final int fs = layerSize;
		sorted.sort(java.util.Comparator.comparingInt(d -> cubeLayerOf(d.layoutAltIndex, fs)));
		applyLayerHeights(sorted, sizes, maxHeights, center.y, stackSpacing);
	}

	/** ⑨ 纯函数（可单测）：cube 模板交替序号 → 层号（负序号钳 0，与水平摆位/分组循环同口径） */
	static int cubeLayerOf(int layoutAltIndex, int layerSize) {
		int si = layoutAltIndex < 0 ? 0 : layoutAltIndex;
		return si / layerSize;
	}

	// ==================== sphere 圆球模板（VR） ====================

	/**
	 * 圆球布局（VR 屏墙）：以初始化坐标为圆心，窗口围绕中心分层排布。
	 * 水平：窗口按角度连续排布，相邻窗口中心弦长 ≥ 窗口宽 + spacing，永不重叠。
	 * 垂直：下一层中心 Y = 本层中心 Y + (本层最大高 + 下一层最大高)/2 + stackSpacing。
	 * 半径自适应：若 layoutRadius 放不下最宽窗口，自动增大半径。
	 * 窗口始终竖直放置（法线水平指向中心、down 向下），中心对齐眼睛高度，不斜。
	 */
	private void arrangeSphere(List<WindowDisplay> list) {
		WaylandCraftSettings s = wlc.settings;
		double spacing = Math.max(0, s.getLayoutSpacing());
		double stackSpacing = Math.max(0, s.getLayoutStackSpacing());
		double baseYaw = centerYawRad();
		Vec3 center = centerPos();

		// 半径自适应：至少使最宽窗口 half < 1（能放下）
		double radius = Math.max(1.0, s.getLayoutRadius());
		double maxW = 0;
		for(WindowDisplay d : list) {
			maxW = Math.max(maxW, worldWidth(d));
		}
		double need = (maxW + spacing) / 2.0;
		if(need >= radius) radius = need / 0.9999;

		List<Integer> sizes = new ArrayList<>();
		List<Double> maxHeights = new ArrayList<>();
		int i = 0;
		while(i < list.size()) {
			double lon = 0;
			int count = 0;
			double layerMaxH = 0;
			while(i < list.size()) {
				WindowDisplay d = list.get(i);
				double h = worldHeight(d);
				double span = angleSpan(d, radius, spacing);
				if(lon + span > 2 * Math.PI + 1e-9 && count > 0) break; // 圈满，升层

				double angle = baseYaw + lon + span / 2.0;
				double x = center.x + radius * Math.sin(angle);
				double z = center.z + radius * Math.cos(angle);
				d.pivot = new Vec3(x, center.y, z); // Y 由 applyLayerHeights 统一设置
				orientToCenter(d, center);

				lon += span;
				count++;
				layerMaxH = Math.max(layerMaxH, h);
				i++;
			}
			sizes.add(count);
			maxHeights.add(layerMaxH);
		}

		layerSizes.addAll(sizes);
		applyLayerHeights(list, sizes, maxHeights, center.y, stackSpacing);
	}

	/** 窗口世界尺寸统计（给命令用） */
	public static String describeWindow(WindowDisplay d) {
		return String.format("%.2f×%.2f", worldWidth(d), worldHeight(d));
	}

}
