package dev.evvie.waylandcraft;

import org.jetbrains.annotations.Nullable;

import dev.evvie.waylandcraft.utils.CursorShape;

/**
 * 真实桌面鼠标 / 窗口总览的纯策略判定（可单测）。
 *
 * <p>绑定窗口（G/J 本地键盘捕获）与 Super 总览期间由 mod 接管 GLFW 指针模式：
 * 绑定窗口使用真实绝对光标（应用请求隐藏/用户 hideCursor/指针锁时隐藏），
 * 总览始终显示系统光标；其余时刻把控制权还给 Minecraft 原版逻辑。
 */
public final class DesktopCursorPolicy {

	private DesktopCursorPolicy() {}

	public enum GlfwCursorMode {
		NORMAL,
		HIDDEN,
		DISABLED
	}

	public enum PointerKind {
		ARROW,
		IBEAM,
		HAND,
		CROSSHAIR,
		RESIZE_H,
		RESIZE_V,
		RESIZE_ALL,
		NOT_ALLOWED
	}

	/**
	 * 选择当前应施加的 GLFW 光标模式。
	 * - 总览：始终可见（真实光标用于点击卡片）。
	 * - 绑定窗口：J 隐藏限定模式或 pointer-lock 应用用 DISABLED（隐藏+相对移动）；
	 *   G 自由模式普通桌面应用用 NORMAL/HIDDEN，真实绝对光标轮询位置并换算成窗口内射线。
	 * - 未绑定：交还原版；屏幕打开或未 grab 时 NORMAL，游戏内 grab 时 DISABLED。
	 */
	public static GlfwCursorMode desiredMode(boolean overviewOpen, boolean desktopBound, boolean relativeLockedOrConfined,
			boolean cursorHidden, boolean screenOpen, boolean gameMouseGrabbed) {
		if(overviewOpen) return GlfwCursorMode.NORMAL;
		// 游戏内界面（聊天/背包/暂停等）打开时让原版拥有光标，桌面绑定暂挂。
		if(screenOpen) return GlfwCursorMode.NORMAL;
		if(desktopBound) {
			if(relativeLockedOrConfined) return GlfwCursorMode.DISABLED;
			return cursorHidden ? GlfwCursorMode.HIDDEN : GlfwCursorMode.NORMAL;
		}
		if(!gameMouseGrabbed) return GlfwCursorMode.NORMAL;
		return GlfwCursorMode.DISABLED;
	}

	/** 绑定窗口时是否应隐藏真实光标（应用 wl_pointer 隐藏或用户全局 hideCursor）。 */
	public static boolean cursorHidden(@Nullable CursorShape shape, boolean hideCursorSetting) {
		return hideCursorSetting || shape == CursorShape.HIDE;
	}

	/** 把 Wayland 光标形状映射为标准系统光标种类（不使用自绘十字准星）。 */
	public static PointerKind pointerKind(@Nullable CursorShape shape) {
		if(shape == null) return PointerKind.ARROW;
		return switch(shape) {
			case TEXT, VERTICAL_TEXT -> PointerKind.IBEAM;
			case POINTER, HELP -> PointerKind.HAND;
			case E_RESIZE, W_RESIZE, EW_RESIZE, COL_RESIZE -> PointerKind.RESIZE_H;
			case N_RESIZE, S_RESIZE, NS_RESIZE, ROW_RESIZE -> PointerKind.RESIZE_V;
			case NE_RESIZE, NW_RESIZE, SE_RESIZE, SW_RESIZE, NESW_RESIZE, NWSE_RESIZE, ALL_RESIZE -> PointerKind.RESIZE_ALL;
			case WAIT, ZOOM_IN, ZOOM_OUT -> PointerKind.ARROW;
			case HIDE, DEFAULT -> PointerKind.ARROW;
		};
	}
}
