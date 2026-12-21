package dev.evvie.waylandcraft.bridge;

import org.jetbrains.annotations.Nullable;

public class WLCToplevel extends WLCAbstractWindow {
	
	@Nullable
	public String title;
	
	@Nullable
	public String appID;
	
	/** 窗口所属客户端进程 PID（wayland SO_PEERCRED；0 = 未知/X11 窗口） */
	public int pid = 0;

	/**
	 * v1.6.4 任务2：xdg_toplevel parent（transient-for）解析出的父 toplevel 句柄；
	 * 0 = 无父窗/父窗不在本合成器句柄表。每 tick 在 WaylandCraftBridge.update
	 * 的 toplevel 刷新循环里从 native toplevelParent 更新。
	 */
	public long parentHandle = 0;

	/**
	 * v1.6.4 任务1：用户显式设定的首选窗口尺寸（/wl resize 或 ResizeGrab 写入；
	 * 0 = 未设）。仅全屏时使用（优先于 output.size()）；unfullscreen/最大化恢复、
	 * 模板等非用户显式 resize 路径不改这两个字段。
	 */
	public int preferredWidth = 0;
	public int preferredHeight = 0;
	
	public ToplevelRequests requests = new ToplevelRequests();
	public boolean fullscreen = false;
	
	@Nullable
	public SurfaceGeometry restoreGeometry = null;
	
	public WLCToplevel(long handle) {
		super(handle);
	}
	
	public static class ToplevelRequests {
		
		public boolean minimize = false;
		public boolean maximize = false;
		public boolean unmaximize = false;
		public boolean fullscreen = false;
		public boolean unfullscreen = false;
		
	}
	
}
