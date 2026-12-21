package dev.evvie.waylandcraft.item;

import java.util.Arrays;
import java.util.LinkedHashSet;

import dev.evvie.waylandcraft.WaylandCraft;
import dev.evvie.waylandcraft.bridge.WLCToplevel;
import dev.evvie.waylandcraft.capture.VirtualCaptureWindow;
import dev.evvie.waylandcraft.desktop.DesktopEntry;
import dev.evvie.waylandcraft.localmode.LocalModePolicy;
import dev.evvie.waylandcraft.network.ServerboundAliveWindowsPayload;
import dev.evvie.waylandcraft.network.ServerboundGiveItemsPayload;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;

public class WindowItemManager implements WindowItemInteractionProvider, ClientTickEvents.StartTick {
	
	private static Component UNKNOWN_WINDOW_TEXT = Component.literal("Unknown Window");
	
	// Toplevel handles last sent to the server for synchronization
	private long[] syncedToplevels = new long[0];
	
	// ⑩ vanilla 服务端下这些 payload 会被静默丢弃：直接不发，
	// 避免每 tick 每窗口往连接里灌无意义流量（窗口显示走 WaylandCraft 本地直显路径）。
	// 反作弊红线：物品/存活窗口 payload 的发送门**严格**跟随服务端 mod 存在性，
	// 任何 localItems 档位都不影响此处（items 档走下方客户端本地物品路径，不发包）。
	// instance==null（初始化前）按不放行处理——所有调用点都在客户端就绪后。
	private boolean serverCanTrackItems() {
		return WaylandCraft.instance != null && LocalModePolicy.itemPayloadSendAllowed(WaylandCraft.instance.serverHasMod);
	}

	/** 只读背包查询（零写入）：该 toplevel 是否已有窗口物品。give 回查/items 档去重共用。 */
	public boolean hasWindowItemFor(long toplevelHandle) {
		LocalPlayer player = Minecraft.getInstance().player;
		if(player == null) return false;

		Inventory inv = player.getInventory();
		WindowHandle searched = WindowHandle.forPlayer(player, toplevelHandle);
		for(int i = 0; i < inv.getContainerSize(); i++) {
			ItemStack stack = inv.getItem(i);
			if(!stack.is(WindowItem.WINDOW)) continue;
			WindowHandle data = stack.get(WindowItem.WINDOW_HANDLE);
			if(data != null && data.equals(searched)) return true;
		}
		return false;
	}

	/**
	 * 显式 items 档（服务端无 mod、用户手动开启）：客户端本地创建窗口物品。
	 * 这是客户端背包写入的唯一合法路径——调用方必须先经
	 * LocalModePolicy.clientItemWriteAllowed 判定（无 mod 服 + 显式档）。
	 * 反作弊服开启此项可能被判刷物品：用户自担风险，默认 auto 绝不走到这里。
	 * 服务端每次背包整包回同步后，updateWorld 的 items 档循环会自动补回。
	 */
	public boolean giveItemLocally(WLCToplevel toplevel) {
		return toplevel != null && giveHandleLocally(toplevel.getHandle());
	}

	/**
	 * v1.6.7：显式 items 档本地创建窗口物品（句柄入口——真实 toplevel / 虚拟捕获
	 * 合成句柄共用；红线复核与 WLCToplevel 版本一致）。
	 */
	public boolean giveHandleLocally(long handle) {
		// 纵深防御：即使调用侧的条件被将来重构破坏，这里也独立复核红线
		// （无 mod 服 + 显式 items 档），不放行即拒写背包并留日志线索。
		WaylandCraft gate = WaylandCraft.instance;
		if(gate == null || gate.serverHasMod
				|| !LocalModePolicy.clientItemWriteAllowed(false, gate.effectiveLocalItems())) {
			return false;
		}

		LocalPlayer player = Minecraft.getInstance().player;
		if(player == null) return false;

		if(hasWindowItemFor(handle)) return true;

		ItemStack stack = new ItemStack(WindowItem.WINDOW, 1);
		stack.set(WindowItem.WINDOW_HANDLE, WindowHandle.forPlayer(player, handle));
		return player.getInventory().add(stack);
	}

	/** items 档每 tick 幂等补给（与标准模式 giveItemsIfMissing 同形，纯客户端）。 */
	public void giveItemsLocallyIfMissing(WLCToplevel[] toplevels) {
		if(toplevels == null || toplevels.length == 0) return;
		long[] handles = new long[toplevels.length];
		for(int i = 0; i < toplevels.length; i++) handles[i] = toplevels[i].getHandle();
		giveHandlesLocallyIfMissing(handles);
	}

	/** v1.6.7：句柄数组版 items 档补给（含虚拟捕获句柄）。 */
	public void giveHandlesLocallyIfMissing(long[] handles) {
		if(handles == null) return;
		for(long h : handles) giveHandleLocally(h);
	}

	public void giveItem(WLCToplevel toplevel) {
		if(toplevel != null) giveHandle(toplevel.getHandle());
	}

	/** v1.6.7：显式 give 指定句柄（真实 toplevel 或虚拟捕获句柄）。 */
	public void giveHandle(long handle) {
		if(!serverCanTrackItems()) return;
		ClientPlayNetworking.send(new ServerboundGiveItemsPayload(new long[] {handle}, false));
	}
	
	public void giveItemsIfMissing(WLCToplevel... toplevels) {
		if(toplevels == null || toplevels.length < 1) return;
		long[] handles = new long[toplevels.length];
		for(int i = 0; i < toplevels.length; i++) handles[i] = toplevels[i].getHandle();
		giveHandlesIfMissing(handles);
	}

	/** v1.6.7：句柄数组版幂等补发（合并真实窗口 + 活动虚拟捕获句柄为同一 payload）。 */
	public void giveHandlesIfMissing(long[] handles) {
		if(!serverCanTrackItems()) return;
		if(handles == null || handles.length < 1) return;
		syncToplevels();
		ClientPlayNetworking.send(new ServerboundGiveItemsPayload(handles, true));
	}
	
	@Override
	public void onStartTick(Minecraft client) {
		if(client.level == null) return;
		if(WaylandCraft.instance.bridge == null) return;
		
		syncToplevels();
	}
	
	public void syncToplevels() {
		if(!serverCanTrackItems()) return;
		if(WaylandCraft.instance.bridge == null) return;
		long[] real = Arrays.stream(WaylandCraft.instance.bridge.getToplevels()).mapToLong((t) -> t.getHandle()).toArray();
		long[] virtual = WaylandCraft.instance.captureManager != null
				? WaylandCraft.instance.captureManager.aliveVirtualHandles() : new long[0];
		long[] handles = mergeAliveHandles(real, virtual);
		if(Arrays.equals(handles, syncedToplevels)) return;
		
		ClientPlayNetworking.send(new ServerboundAliveWindowsPayload(handles));
		syncedToplevels = handles;
	}

	/**
	 * v1.6.7 纯函数（可单测）：合并真实窗口句柄与活动虚拟捕获句柄（保持顺序、去重）。
	 * 服务端 alive_windows 据此把虚拟捕获句柄视为有效，捕获物品不会被清理。
	 */
	static long[] mergeAliveHandles(long[] real, long[] virtual) {
		if((real == null || real.length == 0) && (virtual == null || virtual.length == 0)) {
			return new long[0];
		}
		LinkedHashSet<Long> ordered = new LinkedHashSet<>();
		if(real != null) {
			for(long h : real) ordered.add(h);
		}
		if(virtual != null) {
			for(long h : virtual) ordered.add(h);
		}
		long[] out = new long[ordered.size()];
		int i = 0;
		for(long h : ordered) out[i++] = h;
		return out;
	}
	
	public void reset() {
		syncedToplevels = new long[0];
	}
	
	@Override
	public boolean isValid(ItemStack itemStack) {
		WLCToplevel toplevel = WaylandCraft.getToplevel(itemStack);
		if(toplevel != null) return true;
		// v1.6.7：捕获物品绑定合成虚拟句柄（会话存活期间有效）
		return WaylandCraft.getVirtualCapture(itemStack) != null;
	}

	/** v1.6.7 纯函数（可单测）：捕获物品显示名。 */
	public static String formatCaptureItemName(String title) {
		String t = title == null || title.isBlank() ? "Portal Capture" : title.trim();
		return t + "（桌面捕获）";
	}
	
	@Override
	public Component getName(ItemStack itemStack) {
		WLCToplevel toplevel = WaylandCraft.getToplevel(itemStack);
		if(toplevel != null) {
			DesktopEntry entry = WaylandCraft.instance.xdgManager.forAppId(toplevel.appID);
			if(entry == null) return UNKNOWN_WINDOW_TEXT;
			
			String name = entry.name;
			if(name == null) return UNKNOWN_WINDOW_TEXT;
			
			return Component.literal(name);
		}
		VirtualCaptureWindow capture = WaylandCraft.getVirtualCapture(itemStack);
		if(capture != null) {
			return Component.literal(formatCaptureItemName(capture.getTitle()));
		}
		return UNKNOWN_WINDOW_TEXT;
	}
	
}
