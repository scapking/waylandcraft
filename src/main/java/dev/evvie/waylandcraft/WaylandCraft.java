package dev.evvie.waylandcraft;

import java.io.File;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import org.jetbrains.annotations.Nullable;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.glfw.GLFWErrorCallback;

import com.mojang.blaze3d.platform.Window;

import com.mojang.blaze3d.platform.InputConstants;

import dev.evvie.waylandcraft.WindowDisplay.DisplayHitResult;
import dev.evvie.waylandcraft.bridge.WLCAbstractWindow;
import dev.evvie.waylandcraft.bridge.WLCAbstractWindow.SurfaceGeometry;
import dev.evvie.waylandcraft.bridge.WLCPopup;
import dev.evvie.waylandcraft.bridge.WLCSurface;
import dev.evvie.waylandcraft.bridge.WLCToplevel;
import dev.evvie.waylandcraft.bridge.WaylandCraftBridge;
import dev.evvie.waylandcraft.bridge.WaylandCraftBridge.ResizeRequest;
import dev.evvie.waylandcraft.bridge.WaylandCraftBridge.Size;
import dev.evvie.waylandcraft.desktop.XDGDesktopManager;
import dev.evvie.waylandcraft.grabs.DNDGrab;
import dev.evvie.waylandcraft.grabs.MoveGrab;
import dev.evvie.waylandcraft.grabs.PointerGrabMap;
import dev.evvie.waylandcraft.grabs.PointerGrabMap.ImplicitGrab;
import dev.evvie.waylandcraft.grabs.ResizeGrab;
import dev.evvie.waylandcraft.gui.WaylandHudRenderer;
import dev.evvie.waylandcraft.gui.WindowOverviewLayout;
import dev.evvie.waylandcraft.gui.WindowOverviewLayout.Rect;
import dev.evvie.waylandcraft.gui.WindowManagerScreen;
import dev.evvie.waylandcraft.localmode.LocalDirectDisplay;
import dev.evvie.waylandcraft.localmode.LocalModePolicy;
import dev.evvie.waylandcraft.localmode.LocalModePolicy.WindowDisplayMode;
import dev.evvie.waylandcraft.placement.WindowPlacementMemory;
import dev.evvie.waylandcraft.item.WindowHandle;
import dev.evvie.waylandcraft.item.WindowItem;
import dev.evvie.waylandcraft.item.WindowItemManager;
import dev.evvie.waylandcraft.render.RenderUtils;
import dev.evvie.waylandcraft.render.WindowSurfaceGeometry;
import dev.evvie.waylandcraft.render.WindowInHandRenderer;
import dev.evvie.waylandcraft.render.WindowInItemFrameRenderer;
import dev.evvie.waylandcraft.render.model.WindowItemModel;
import dev.evvie.waylandcraft.render.SharedWindowDisplay;
import dev.evvie.waylandcraft.shared.WindowShareManager;
import dev.evvie.waylandcraft.shared.AudioCaptureManager;
import dev.evvie.waylandcraft.shared.AudioPlaybackManager;
import dev.evvie.waylandcraft.settings.WaylandCraftSettings;
import dev.evvie.waylandcraft.settings.WaylandCraftSettingsManager;
import dev.evvie.waylandcraft.network.SharedWindowClientHandler;
import dev.evvie.waylandcraft.network.SharedWindowInteractionPayload;
import dev.evvie.waylandcraft.command.WaylandCraftCommand;
import dev.evvie.waylandcraft.utils.CursorShape;
import dev.evvie.waylandcraft.shared.RemoteWindowRenderer;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.item.v1.ItemTooltipCallback;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelExtractionContext;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderContext;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderEvents;
import net.fabricmc.fabric.api.networking.v1.PacketSender;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Camera;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.world.item.Item.TooltipContext;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.TooltipFlag;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

public class WaylandCraft implements ClientModInitializer {
	
	private static final KeyMapping.Category KEYBIND_CATEGORY = KeyMapping.Category.register(Identifier.fromNamespaceAndPath(WaylandCraftCommon.MOD_ID, "keys"));
	
	public static WaylandCraft instance;
	
	public WaylandCraftSettingsManager settingsManager;
	public WaylandCraftSettings settings;
	
	public WaylandCraftBridge bridge = null;
	public String waylandSocket = "";
	
	/** Set when the native bridge could not be initialized (e.g. Android launcher
	 * with a bionic runtime); the mod disables itself instead of crashing. */
	private boolean nativeDisabled = false;
	
	/** ⑥ /wl status：native 是否因加载失败被整体禁用 */
	public boolean isNativeDisabled() {
		return nativeDisabled;
	}
	
	public ArrayList<WindowDisplay> displays = new ArrayList<WindowDisplay>();
	
	public boolean overridePickBlock = false;
	public HitResult trueGameHitResult = null;
	
	public WLCToplevel pinnedToplevel = null;
	
	// 多人显示功能
	public RemoteWindowRenderer remoteWindowRenderer = new RemoteWindowRenderer();
	public ArrayList<SharedWindowDisplay> sharedDisplays = new ArrayList<SharedWindowDisplay>();
	public WindowShareManager windowShareManager;
	
	// 共享窗口音频：发送端捕获（PipeWire 按进程）+ 接收端播放（OpenAL）
	public AudioCaptureManager audioCaptureManager;
	public AudioPlaybackManager audioPlaybackManager = new AudioPlaybackManager();
	
	public WindowItemManager itemManager = new WindowItemManager();
	public XDGDesktopManager xdgManager;
	
	// 窗口实例别名（4 位随机，如 k7xq）
	public WindowAliasRegistry windowAliases = new WindowAliasRegistry();
	// 窗口模板（临时 + 永久）
	public WindowTemplateManager templateManager = new WindowTemplateManager();
	// 窗口自动布局（方块/圆球模板，围绕初始化坐标，默认关闭）
	public WindowLayoutManager layoutManager = new WindowLayoutManager(this);
	
	public KeyMapping keyOpenScreen;
	public KeyMapping keyCaptureKeyboard;
	// 切换鼠标隐藏（专注游玩；默认 H，可在按键设置改）
	public KeyMapping keyToggleCursor;
	
	public WindowInHandRenderer windowInHandRenderer = new WindowInHandRenderer();
	public WindowInItemFrameRenderer windowInItemFrameRenderer = new WindowInItemFrameRenderer();
	public WaylandHudRenderer hudRenderer = new WaylandHudRenderer(this);
	
	public PointerGrabMap pointerGrabs = new PointerGrabMap(this);

	// fix/app-launcher-lifecycle：单实例应用生命周期（陈旧检测/交接诊断/收养终止）
	public final dev.evvie.waylandcraft.appsession.AppLifecycle appLifecycle =
			new dev.evvie.waylandcraft.appsession.AppLifecycle(this);
	// v1.6.7 任务3：进入世界后按配置自动拉起应用（每进程只自动执行一次）
	public final dev.evvie.waylandcraft.applaunch.AutoLaunchManager autoLaunchManager =
			new dev.evvie.waylandcraft.applaunch.AutoLaunchManager();
	
	// HitResult of currently hovered WindowDisplay
	// Only non-null, when no exclusive pointer grabs are currently active
	public DisplayHitResult hoveredDisplay = null;
	
	// 诊断：本地键盘首次转发已打日志（避免每键刷屏）
	private boolean keyboardForwardLogged = false;
	// 诊断：tick 焦点日志降噪（窗口变化或 ≥5s 才打一次）
	private String lastFocusLogTitle = "";
	private long lastFocusLogTime = 0;
	
	// 当前 hover 的共享窗口（手机端 viewer-only 无本地窗口时也可用；与 hoveredDisplay 互斥）
	public SharedWindowDisplay hoveredSharedDisplay = null;
	// hover 共享窗口时的窗口内像素坐标（相对窗口左上角，含 xoff/yoff）
	public double hoveredSharedX = 0;
	public double hoveredSharedY = 0;
	// 键盘捕获绑定的共享窗口（G/J 后按键走网络转发；与 pointerCapture 对应）
	public SharedWindowDisplay sharedKeyboardCapture = null;
	// 共享窗口"游戏模式"指针捕获：J 绑定共享窗口后，鼠标事件全部转发该窗口（即使不 hover）
	public SharedPointerCapture sharedPointerCapture = null;
	// v1.6.20 远程控制 G 模式（共享窗口 CAPTURE）：真实系统光标自由模式（与本地 G 对齐）
	private boolean sharedDesktopCursorActive = false;
	private boolean sharedDesktopPointerOverWindow = false;
	private long sharedDesktopBoundHandle = 0;
	private double sharedDesktopX = 0;
	private double sharedDesktopY = 0;
	private long lastSharedDesktopMotionFrame = Long.MIN_VALUE;
	private long lastSharedDesktopMotionMs = 0;
	private double lastSharedDesktopMotionX = Double.NaN;
	private double lastSharedDesktopMotionY = Double.NaN;
	private final Map<Long, DesktopCursorMemory> sharedCursorMemory = new HashMap<>();
	private final java.util.HashSet<Integer> sharedDesktopPressedButtons = new java.util.HashSet<>();
	// 共享 hover 模式按住的按钮（hover 离开/权限撤销/断线时补发 release，防远端卡按键）
	private final java.util.HashSet<Integer> sharedHoverPressedButtons = new java.util.HashSet<>();
	private long sharedHoverButtonHandle = -1;
	private double sharedHoverButtonX = 0;
	private double sharedHoverButtonY = 0;
	private long lastNoSharedControlHintMs = 0;
	private long lastNoSharedControlHintHandle = -1;
	// 共享窗口键盘转发配对跟踪：press 记入、release 移除；hover/绑定窗口切换或退出绑定时
	// 向旧窗口补发 release——防止远端窗口一直维持 Shift/CapsLock 等按键状态（"卡住大小写"）
	private long lastKeyForwardHandle = -1;
	private final java.util.HashSet<Integer> pressedForwardKeys = new java.util.HashSet<>();
	// 已发送给共享窗口的修饰键掩码（GLFW_MOD_*）：转发普通键前把远端修饰键状态对齐到
	// 本次事件的 modifiers，保证 Ctrl/Shift/Alt 组合键在远端生效（GLFW 漏发修饰键事件时也能兜底）
	private int forwardedMods = 0;
	// MOUSE_MOVE 转发节流：上次发送的窗口/像素/时间
	private long lastSharedMouseHandle = -1;
	private double lastSharedMouseX = Double.NaN;
	private double lastSharedMouseY = Double.NaN;
	private long lastSharedMouseSend = 0;
	/** v1.4.6：hover 全 miss 诊断行的 2s 节流时间戳。 */
	private long lastHoverDiagMs = 0;

	// B5（v1.5.3, issue5）：hover 发送幂等去重状态。processPointerMotion 每渲染帧
	// 对命中窗口重发 sendMotionRefocus/focusSurface——kb.log 取证 enter/leave 成对
	// 风暴（~100ms 周期，clients 2↔4↔6）。去重见 hoverRepeatSendNeeded：目标/命中位
	// 未变的连续帧不发，仅保留 HOVER_HEARTBEAT_MS 心跳（enter 被外部打断后 ≤2s 自愈，
	// 维持 v1.4.5/1.4.6 "点击/滚动自足"语义——press 前强制 refocus 不在去重范围）。
	private long pointerFrameSeq = 0;
	private static final long HOVER_HEARTBEAT_MS = 2_000;
	private long lastHoverMotionFrame = Long.MIN_VALUE;
	private long lastHoverMotionSendMs = 0;
	private @Nullable WLCSurface lastHoverMotionSurface = null;
	private double lastHoverMotionX = Double.NaN;
	private double lastHoverMotionY = Double.NaN;
	private long lastFocusFrame = Long.MIN_VALUE;
	private long lastFocusSendMs = 0;
	private @Nullable WLCToplevel lastFocusedToplevel = null;

	// v0.13.4：状态日志——一个文件包含所有子系统状态（覆盖式）
	// 写入：每 STATUS_REFRESH_INTERVAL_MS 刷一次；初始化时立即刷一次。
	// 文件路径：<gameDir>/waylandcraft/status.log
	// v0.13.5 fallback：<gameDir>/waylandcraft-status.log（兼容老 user 没 waylandcraft/ 子目录）
	private File statusLogFile = null;
	private long lastStatusRefreshMs = 0;
	private static final long STATUS_REFRESH_INTERVAL_MS = 30_000; // 30 秒
	
	public KeyboardCaptureMode keyboardCaptureMode = KeyboardCaptureMode.NONE;
	
	/** v1.6.4 任务1 / v1.6.5 / v1.6.19：ESC 连续按 N 次退出 G 绑定的状态机（默认 3，随 escExitPresses 同步；J 单次；HUD 同线程读取）。 */
	public final EscExitSequence escExit = new EscExitSequence();
	
	public PointerCapture pointerCapture = null;
	
	private boolean playerWasUsingWindowItem = false;
	
	public @Nullable CursorShape cursorShape = null;

	// ═══ v1.6.15 真实桌面鼠标 & GNOME 风格窗口总览 ═══
	/** Super/Win+滚轮打开的总览是否显示中（HUD 渲染读取）。 */
	private boolean overviewOpen = false;
	/** 总览选中窗口句柄（窗口关闭后按 overviewLastIndex 兜底并重绑定）。 */
	private long overviewHandle = 0;
	private int overviewLastIndex = 0;
	private boolean superDown = false;
	private boolean superChordUsed = false;
	private boolean superGestureScrolled = false;
	private boolean superScrollQuickSwitch = false;

	/** 每个窗口独立的真实光标归一化位置（窗口内 geometry 全幅 0..1），切换绑定互不共用。 */
	private record DesktopCursorMemory(double u, double v) {}
	private final Map<Long, DesktopCursorMemory> desktopCursorMemory = new HashMap<>();
	private long desktopBoundHandle = 0;
	private boolean desktopPointerOverWindow = false;
	private boolean localDesktopCursorActive = false;
	/** 上一个实际绑定窗口句柄（退出绑定后仍保留，供未绑定准星双击换位用）。 */
	private long lastBoundWindowHandle = 0;
	/** 未绑定模式准星双击检测。 */
	private long lastUnboundClickHandle = 0;
	private long lastUnboundClickMs = 0;
	/** G 模式点击其它窗口换位的防连点冷却（避免双击导致来回交换）。 */
	private long lastGSwapMs = 0;
	/** 未绑定按 J 激活绑定时，吞掉该次 J 的配对 release/repeat。 */
	private boolean jBindPressHeldLocal = false;
	/** 共享窗口 G 绑定按键吞掉配对 release（进入捕获后避免 G release 漏进远端窗口）。 */
	private boolean gSharedBindPressHeld = false;
	private long lastDesktopMotionFrame = Long.MIN_VALUE;
	private long lastDesktopMotionMs = 0;
	private @Nullable WLCSurface lastDesktopMotionSurface = null;
	private double lastDesktopMotionX = Double.NaN;
	private double lastDesktopMotionY = Double.NaN;
	private @Nullable DesktopCursorPolicy.PointerKind appliedPointerKind = null;
	private final EnumMap<DesktopCursorPolicy.PointerKind, Long> standardCursorHandles =
			new EnumMap<>(DesktopCursorPolicy.PointerKind.class);
	
	@Override
	public void onInitializeClient() {
		WaylandCraftCommon.LOGGER.info("Initializing WaylandCraft");
		
		instance = this;
		
		keyOpenScreen = KeyMappingHelper.registerKeyMapping(new KeyMapping("waylandcraft.key.windowManager", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_B, KEYBIND_CATEGORY));
		keyCaptureKeyboard = KeyMappingHelper.registerKeyMapping(new KeyMapping("waylandcraft.key.captureKeyboard", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_G, KEYBIND_CATEGORY));
		keyToggleCursor = KeyMappingHelper.registerKeyMapping(new KeyMapping("waylandcraft.key.toggleCursor", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_H, KEYBIND_CATEGORY));
		
		LevelRenderEvents.COLLECT_SUBMITS.register(this::renderWorld);
		LevelRenderEvents.END_EXTRACTION.register(this::updateWorld);
		ClientTickEvents.END_CLIENT_TICK.register(this::onClientTick);
		ClientPlayConnectionEvents.JOIN.register(this::onClientJoin);
		ClientPlayConnectionEvents.DISCONNECT.register(this::onClientDisconnect);
		ItemTooltipCallback.EVENT.register(this::addWindowItemTooltip);
		ClientTickEvents.START_CLIENT_TICK.register(itemManager);
		
		WaylandCraftCommon.instance.windowItemInteractionProvider = itemManager;
		
		WindowItemModel.register();
		hudRenderer.register();
		SharedWindowClientHandler.register();

		// 初始化窗口共享管理器
		windowShareManager = new WindowShareManager(this);
		audioCaptureManager = new AudioCaptureManager(this);
		WaylandCraftCommand.register();
	}
	
	// upstream 7f1de7b: 设置变更响应器注册（后续 f23fdcb 接入终端启动链路）
	private void registerSettingsResponders() {
		settingsManager.registerResponder(WaylandCraftSettings.TERMINAL_CHOICE, (value) -> {
			// fork 惯例：新 native 入口包 try/catch（旧版 .so 缺符号时不致命，见 setAudioLogFile 等）
			try {
				bridge.setPreferredTerminal((String) value);
			} catch (Throwable t) {
				WaylandCraftCommon.LOGGER.warn("[terminal] setPreferredTerminal failed: {}", t.toString());
			}
		});
		// v0.14：嵌套输入法路由开关 imeNested（auto|on|off）。responder 在
		// 注册时立即触发一次，故这同时是启动期同步；后续 /wl settings set
		// 或 GUI 改动都会重新下发。隔离 HOME=gameDir/waylandcraft/ime-nested。
		settingsManager.registerResponder(WaylandCraftSettings.IME_NESTED, (value) -> {
			try {
				String home = new File(Minecraft.getInstance().gameDirectory,
						"waylandcraft/ime-nested").getAbsolutePath();
				bridge.setImeNested((String) value, home);
			} catch (Throwable t) {
				WaylandCraftCommon.LOGGER.warn("[ime][nested] setImeNested failed: {}", t.toString());
			}
		});
		// 内置引擎来源档 imeSource（auto|fcitx5|builtin）：responder 注册即
		// 触发启动期同步；Rust 侧校验非法值（不改状态、进 ime.log）。
		settingsManager.registerResponder(WaylandCraftSettings.IME_SOURCE, (value) -> {
			try {
				bridge.setImeSource((String) value);
			} catch (Throwable t) {
				WaylandCraftCommon.LOGGER.warn("[ime][source] setImeSource failed: {}", t.toString());
			}
		});
		// 日志分级 verboseLogging：responder 注册即触发启动期同步（Java 生效档
		// = 系统属性覆盖 > settings；WcLogging.applySetting 内部下发 Rust，
		// native 缺失静默）。分级表见 docs/LOGGING.md。
		settingsManager.registerResponder(WaylandCraftSettings.VERBOSE_LOGGING, (value) -> {
			try {
				dev.evvie.waylandcraft.utils.WcLogging.applySetting(
					value instanceof Boolean b ? b : true);
			} catch (Throwable t) {
				WaylandCraftCommon.LOGGER.warn("[logging] verboseLogging responder failed: {}", t.toString());
			}
		});
	}

	/* Update bridge and clients. May be called at any state of the game, even outside of a level
	 * Called after game render in Minecraft::runTick
	 */
	public void update() {
		if(bridge == null && !nativeDisabled) {
			try {
				// Rust 侧 [system_ime] 日志文件必须在 native start()（含 SystemIme 初始化）
				// 之前设置，否则 BUILD/PHASE 初始化日志进不了文件（eprintln 只进 stderr）。
				try {
					WaylandCraftBridge.setImeLogFileStatic(new File(Minecraft.getInstance().gameDirectory, "waylandcraft-ime.log").getAbsolutePath());
				} catch (Throwable t) {
					WaylandCraftCommon.LOGGER.warn("[system_ime] setImeLogFileStatic failed: {}", t.toString());
				}
				bridge = WaylandCraftBridge.start();
				waylandSocket = bridge.getSocket();
				// 进程退出也要终止本会话收养的应用树（hook 只装一次；native 升级 kill
				// 在 hook 线程内完成，防止 JVM 先死导致 SIGTERM 无后续）
				dev.evvie.waylandcraft.appsession.AppLifecycle.installShutdownHookOnce();
				// Rust 侧 [kb-debug] 日志写入独立文件（eprintln 只进 stderr，latest.log 看不到）。
				// 用户上传 waylandcraft-kb.log 即可定位 Rust 键盘链路（收到/焦点/发出）。
				try {
					bridge.setKbLogFile(new File(Minecraft.getInstance().gameDirectory, "waylandcraft-kb.log").getAbsolutePath());
				} catch (Throwable t) {
					WaylandCraftCommon.LOGGER.warn("[kb] setKbLogFile failed: {}", t.toString());
				}
				// Rust 侧 [audio] 全链路日志写入独立文件（PID→拓扑→节点→link→回调）。
				try {
					bridge.setAudioLogFile(new File(Minecraft.getInstance().gameDirectory, "waylandcraft-audio.log").getAbsolutePath());
				} catch (Throwable t) {
					WaylandCraftCommon.LOGGER.warn("[audio] setAudioLogFile failed: {}", t.toString());
				}
				// Rust 侧 [system_ime] 全链路日志写入独立文件
				// （probe→connect→registry→enter→enable→commit→错误）。
				try {
					bridge.setImeLogFile(new File(Minecraft.getInstance().gameDirectory, "waylandcraft-ime.log").getAbsolutePath());
				} catch (Throwable t) {
					WaylandCraftCommon.LOGGER.warn("[system_ime] setImeLogFile failed: {}", t.toString());
				}
				xdgManager = new XDGDesktopManager(this);
				settingsManager = new WaylandCraftSettingsManager(this);
				registerSettingsResponders();
				templateManager.init(Minecraft.getInstance().gameDirectory);
				layoutManager.setEnabled(settings != null && settings.getLayoutEnabled());
				
				WaylandCraftCommon.LOGGER.info("Server started on " + waylandSocket);
			} catch (Throwable t) {
				// Native library unavailable (e.g. Android launcher with a bionic
				// runtime): disable the mod instead of crashing the game.
				// P2-11：start() 成功但后续步骤（getSocket/setXxxLogFile/XDG 初始化）
				// 抛异常时必须把 bridge 置回 null——否则进入"bridge 非 null 但
				// nativeDisabled=true"的半死状态：update() 每 tick 继续对可能只初始化
				// 了一半的 native 实例调 bridge.update()，其他 null 检查路径全部失真。
				bridge = null;
				nativeDisabled = true;
				WaylandCraftCommon.LOGGER.error("WaylandCraft native is unavailable, disabling mod: {}", t.toString());
				return;
			}
		}
		// v1.6.21：共享窗口播放/上传改由每渲染帧推进（旧 END_CLIENT_TICK 仅 20Hz，
		// 直接把共享画面更新率钉死在 20fps）；纯 viewer（bridge==null）也要跑。
		if(remoteWindowRenderer != null) {
			try {
				remoteWindowRenderer.tick();
			} catch(Throwable t) {
				WaylandCraftCommon.LOGGER.debug("[waylandcraft] remoteWindowRenderer.tick failed: {}", t.toString());
			}
		}
		if(bridge == null) {
			return;
		}
		// v0.12.4 修：bridge.update() 内部调多个 native 方法（update / updateSurfaceTree /
		// updateSurfaceData 等），native 抛 RuntimeException 会穿透到 MC tick 致命崩溃。
		// 现实：wayland 异步模型下 surface 在两次 native 调用间暴毙（关窗口）是合法事件，
		// 不应该炸游戏。这里包一层 try/catch：失败仅本帧跳过更新，**不**致命。
		// 详见 bridge.update() 内部的细粒度 try/catch。
		try {
			bridge.update();
		} catch (RuntimeException e) {
			WaylandCraftCommon.LOGGER.error("[waylandcraft] bridge.update failed: {}", e.toString());
		}

		// 更新窗口共享（捕获+发送图像）
		if(windowShareManager != null) {
			try {
				windowShareManager.update();
			} catch (RuntimeException e) {
				WaylandCraftCommon.LOGGER.error("[waylandcraft] windowShareManager.update failed: {}", e.toString());
			}
		}
		
		// 更新共享窗口音频（poll native PCM + 发送）
		// B1（v1.5.3, issue8）：与 windowShareManager.update 同款兜底。tick 内含
		// 同步 JNI（poll/status）与 payload 发送，断线竞态窗/上游 native 异常时
		// RuntimeException 不允许上抛崩掉客户端 tick——本帧失败仅记 WARN，下帧继续。
		if(audioCaptureManager != null) {
			try {
				audioCaptureManager.tick();
			} catch (RuntimeException e) {
				WaylandCraftCommon.LOGGER.warn("[waylandcraft] audioCaptureManager.tick failed: {}", e.toString());
			}
		}

		// v1.5.3 A3：剪贴板桥（应用 ↔ 宿主），内部 500ms 节流，此处每帧调用安全
		tickClipboardBridge();

		// v0.13.4：状态日志——每 30s 刷一次 status.log（覆盖式）
		refreshStatusLogIfNeeded();
	}

	/**
	 * v0.13.4：把当前 native + Java 子系统状态写入覆盖式 status.log。
	 * 一个文件包含全部子系统状态（native lib / egl / host_bridge /
	 * ime_ti3 / xwayland-satellite / audio）——排查问题不必再
	 * 切 4 个独立日志。
	 * <p>每 {@link #STATUS_REFRESH_INTERVAL_MS} 刷一次；第一次调用时
	 * （bridge 刚初始化后）立即刷。
	 * <p>写入失败不抛异常——日志写不出不能影响游戏运行。
	 */
	private void refreshStatusLogIfNeeded() {
		if(bridge == null) return;
		long now = System.currentTimeMillis();
		boolean firstTime = (statusLogFile == null);
		if(!firstTime && (now - lastStatusRefreshMs) < STATUS_REFRESH_INTERVAL_MS) return;
		lastStatusRefreshMs = now;
		if(statusLogFile == null) {
			// v0.13.5：fallback 路径——优先 waylandcraft/status.log，失败回退到 gameDir 根。
			// 一些老 user 没 waylandcraft/ 子目录权限，FileWriter 写不进。
			File primary = new File(Minecraft.getInstance().gameDirectory, "waylandcraft/status.log");
			File fallback = new File(Minecraft.getInstance().gameDirectory, "waylandcraft-status.log");
			statusLogFile = primary.canWrite() || canCreateParentDir(primary) ? primary : fallback;
		}
		try {
			String json = bridge.getStatusReport(Thread.currentThread().getName());
			// v0.13.5：写前确保父目录存在（防御 gameDir 没 waylandcraft/ 子目录）。
			File parent = statusLogFile.getParentFile();
			if(parent != null && !parent.exists()) parent.mkdirs();
			// 覆盖式写入：FileWriter(file, false) = 不 append，直接覆盖。
			try (java.io.FileWriter w = new java.io.FileWriter(statusLogFile, false)) {
				w.write(json);
			}
		} catch (Throwable t) {
			// 日志写不出不影响游戏——但用最高级日志（ERROR）以便 grep
			WaylandCraftCommon.LOGGER.error("[waylandcraft] status.log write failed: {}", t.toString());
		}
	}

	/** v0.13.5：检查能否创建给定文件的父目录（写权限 + 可创建）。 */
	private static boolean canCreateParentDir(File f) {
		File parent = f.getParentFile();
		if(parent == null) return false;
		if(parent.exists()) return parent.canWrite();
		// 父目录不存在——试创建
		try {
			return parent.mkdirs() || parent.exists();
		} catch (SecurityException e) {
			return false;
		}
	}
	
	public void renderWorld(LevelRenderContext ctx) {
		// 本地窗口需要 bridge（native）才能渲染；共享窗口走网络层数据，
		// 不依赖本地 bridge —— Android 手机端（native 不可用）也能查看共享窗口。
		if(bridge != null) {
			displays.forEach((d) -> d.render(ctx));
		}
		
		// 渲染共享窗口（网络层数据，bridge 为 null 时也必须渲染）
		for(SharedWindowDisplay sharedDisplay : sharedDisplays) {
			sharedDisplay.clampIfResized();
			sharedDisplay.render(ctx);
		}

		// sync14：IME 候选窗世界形态（键盘捕获往应用窗口打字时贴在窗口旁的
		// 候选 quad）。放在窗口之后提交：同深度序下后画在上层，且候选 quad
		// 自身沿窗口法线向相机抬升——候选永远盖在窗口内容上。内部自带全套门
		// 判定（未显示即空操作），bridge==null 时恒静默。
		dev.evvie.waylandcraft.ime.ImeCandidateWorld.render(ctx);
	}
	
	// P2-12：本 tick 的 toplevel 列表快照（updateWorld 帧首失效，帧内复用）
	private WLCToplevel[] tickToplevels = null;
	private WLCToplevel[] tickMappedToplevels = null;

	private WLCToplevel[] toplevelsThisTick() {
		if(tickToplevels == null) tickToplevels = bridge.getToplevels();
		return tickToplevels;
	}

	private WLCToplevel[] mappedToplevelsThisTick() {
		if(tickMappedToplevels == null) tickMappedToplevels = bridge.getMappedToplevels();
		return tickMappedToplevels;
	}

	public void updateWorld(LevelExtractionContext ctx) {
		Camera camera = ctx.camera();
		// v1.6.2（任务3）：曲面归属缓存帧首失效——本帧内所有 render/intersect/候选
		// 命中读同一结果（失效语义见 curvedCoreLocal 字段注释）。
		curvedCoreTickGen++;
		// 共享窗口 hover/交互检测：不依赖 bridge —— 手机端 viewer-only（bridge==null）
		// 也要运行，否则 hoveredSharedDisplay 永远为 null，共享窗口交互全部失效。
		processPointerMotion(camera);
		
		if(bridge == null) return; // native disabled (e.g. Android launcher): stay inert, never crash
		// P2-12：tick 级快照失效点。updateWorld → updateDisplayRequests → giveItemsIfMissing
		// 一帧内多处 getToplevels()/getMappedToplevels()——后者对**每个** toplevel 调一次
		// isMapped()（JNI 跨界×N×多次/tick）。帧首失效、本帧首次使用时建立，之后复用。
		tickToplevels = null;
		tickMappedToplevels = null;
		for(WLCPopup popup : bridge.getMappedPopups()) {
			WLCAbstractWindow root = popup;
			while((root = ((WLCPopup) root).getParent()) instanceof WLCPopup);
			
			WLCToplevel toplevel = (WLCToplevel) root;
			boolean toplevelHasWindow = hasDisplayFor(toplevel);
			boolean popupHasWindow = hasDisplayFor(popup);
			if(toplevelHasWindow && !popupHasWindow) {
				getOrCreateDisplay(popup);
			}
			else if(!toplevelHasWindow && popupHasWindow) {
				displays.removeIf((w) -> w.window == popup);
			}
		}
		
		displays.removeIf((d) -> !d.isValid());
		displays.forEach((d) -> {
			d.updateGeometry();
			// v1.6.7：100% 遵守分辨率——按逻辑目标覆盖显示尺寸（终端等客户端
			// 自行 snap 到字符网格时，合成器在显示层强制缩放到目标尺寸）。
			applyLogicalSize(d);
		});
		
		// 窗口分辨率变化后重新执行垂直钳制（底部不低于地面 0.4 格）
		displays.forEach((d) -> d.clampIfResized());
		
		// 维护窗口实例别名（清理已消失窗口，为新窗口分配随机别名）
		HashSet<Long> aliveHandles = new HashSet<>();
		for(WLCToplevel t : toplevelsThisTick()) {
			aliveHandles.add(t.getHandle());
			windowAliases.getOrCreate(t.getHandle());
		}
		windowAliases.cleanup(aliveHandles);
		// v1.6.4 任务2：auto-child 标记与父窗跟随记录随窗口句柄死亡清理（避免泄漏；
		// WindowDisplay 自身由上方 displays.removeIf(!isValid()) 随 handle=0 回收）。
		autoChildHandles.retainAll(aliveHandles);
		autoChildParentTracks.keySet().retainAll(aliveHandles);
		autoChildParents.keySet().retainAll(aliveHandles);
		desktopCursorMemory.keySet().retainAll(aliveHandles);
		// v1.6.7 任务1：已消失句柄不再算"新窗口"（同句柄复用时重新按新窗口处理）
		seenMappedHandles.retainAll(aliveHandles);
		
		// 窗口自动布局：每 tick 围绕初始化坐标重排（默认关闭，需先 /wl layout init）
		layoutManager.tick();
		
		for(WLCPopup popup : bridge.getMappedPopups()) {
			anchorToParent(popup);
		}
		
		updateDisplayRequests();
		
		// v1.6.4 任务2：Chrome 等应用的子窗口（xdg_toplevel.parent 指向已有显示的父窗）
		// 自动创建展示并贴随父窗；必须在下方 ITEM 模式发物品前完成，当帧新判定的
		// auto-child 才能同时被物品过滤挡掉。
		updateAutoChildWindows();

		// v1.6.7 任务1：新 mapped toplevel 自动进世界 + 绑定/核心接管（在任何模式都生效；
		// 已由模板管理/auto-child/已有显示处理的窗口跳过）
		processNewMappedWindows(camera);
		// v1.6.7 任务1：接管窗口关闭/隐藏/失效 → 弹栈并恢复旧绑定/核心
		reconcileTakeoverWindows();
		// v1.6.12：模板等待窗（processNewMappedWindows 已跳过接管位移）在识别后再落盘坐标
		templateManager.tick(this);

		// 对所有已映射窗口幂等地尝试给物品（服务端 giveItemIfMissing 检查背包已有则不重复给）。
		// 不用 getNewToplevels()（一次性消费）：若服务端 10 tick 冷却或时序错过，
		// 新窗口的物品会永久漏发；改为每 tick 全量检查，窗口出现后总能补上。
		// ⑩ 服务端无 mod 时物品体系整体不存在（give 被静默丢弃）：改走本地直显——
		// 不再依赖"手持物品"路径，为新 toplevel 直接建 display 并以初始姿态摆放，
		// 窗口照样可见/可点/可拖（拖拽走 PointerGrabMap 世界射线，本就纯客户端）。
		if(effectiveDisplayMode() == WindowDisplayMode.ITEM) {
			// v1.6.4 任务2：auto-child 已在父窗旁自动展示，不进入物品体系
			// （普通/父窗口/父窗未显示的窗口仍按既有幂等路径发物品）。
			WLCToplevel[] giveTargets = ChildWindowPolicy.filterItemGiveTargets(
					java.util.Arrays.asList(mappedToplevelsThisTick()),
					WLCToplevel::getHandle, autoChildHandles).toArray(WLCToplevel[]::new);
			if(giveTargets.length > 0) {
				if(serverHasMod) {
					// 标准档：payload 仅在服务端真有 mod 时发送（反作弊红线：客户端零背包写入）
					itemManager.giveItemsIfMissing(giveTargets);
				}
				else {
					// 显式 items 档（无 mod、无反作弊的可信服）：客户端自维护物品，
					// 服务端每次背包回同步后由本循环补回——风险与语义见 LocalModePolicy。
					itemManager.giveItemsLocallyIfMissing(giveTargets);
				}
			}
		}
		else {
			// 本地直显。目标判定放宽为"存活 且（mapped 或 Java 层已有 framebuffer）"
			// 且必须用 toplevelsThisTick 全量枚举——旧实现只看 isMapped 单信号
			// （缺陷 C：buffer attach 事件丢失/协商噪声时窗口恒不显示且无报错）。
			for(WLCToplevel t : toplevelsThisTick()) {
				LocalDirectDisplay.DisplayTarget target = new LocalDirectDisplay.DisplayTarget(
						t.getHandle(),
						t.isAlive(),
						isMappedSafe(t),
						framebufferReady(t),
						hasDisplayFor(t),
						localHiddenHandles.contains(t.getHandle()));
				if(!LocalDirectDisplay.shouldCreateDisplay(target)) continue;

				WindowDisplay d = getOrCreateDisplay(t);
				placeNewLocalDisplay(d, t, camera);
			}
		}
		
		boolean inWMScreen = Minecraft.getInstance().screen instanceof WindowManagerScreen;
		
		// Make sure the toplevels are focused in their respective order and being refocused when a toplevel disappears
		if(!inWMScreen) {
			// 绑定模式下焦点跟随 hover 的窗口（用户鼠标指向哪个窗口，键盘就进哪个窗口）；
			// 未绑定才按"最近焦点"排序。之前无条件用最近焦点 —— 如果 hover 窗口不是最近焦点，
			// 每 tick 会把焦点从 hover 窗口抢走/或 focus 为 null 时清掉焦点 → 按键进不去窗口。
			if(keyboardCaptureMode != KeyboardCaptureMode.NONE && hoveredSharedDisplay == null) {
				ensureKeyboardFocus("tick");
			} else {
				WLCToplevel focus = bridge.getMostToLeastRecentFocus()
						.filter((t) -> hasDisplayFor(t))
						.findFirst()
						.orElse(null);
				
				bridge.focusSurface(focus);
			}
		}
		
		ItemStack useItem;
		if((useItem = getPlayerUseWindowItem()) != null) {
			WLCToplevel toplevel = getToplevel(useItem);
			WindowDisplay display = toplevel != null ? getOrCreateDisplay(toplevel) : null;
			if(display != null) {
				if(!playerWasUsingWindowItem) {
					display.anchorDistance = 2.0;
				}
				
				display.doGrabMove(camera.position(), new Vec3(camera.forwardVector()), new Vec3(camera.upVector()), camera.yRot());
				
				if(toplevel != null) {
					WaylandCraft.instance.bridge.focusSurface(toplevel);
				}
			}
		}
		playerWasUsingWindowItem = useItem != null;
		
		updateOutputSize(inWMScreen);
	}
	
	/** isMapped() 在 surface 尚未挂上的极早期帧会 NPE；判活 + 判 surface 后再问。 */
	private static boolean isMappedSafe(WLCToplevel t) {
		return t.isAlive() && t.getSurfaceTree() != null && t.isMapped();
	}

	/** Java 渲染层已有真实尺寸 framebuffer：buffer attach 丢失时的兜底可显示信号。 */
	private static boolean framebufferReady(WLCToplevel t) {
		return t.isAlive() && t.framebuffer != null && t.geometry != null
				&& t.geometry.width() > 0 && t.geometry.height() > 0;
	}

	/**
	 * 新建本地直显显示的首帧姿态（需求 A：布局优先）。
	 *  - 布局开启且该窗口参与布局 → 摆到布局中心，下一 tick 由 WindowLayoutManager
	 *    精排到槽位（与物品窗口同一条布局路径；/wl place 只是临时偏移）。
	 *  - 布局不活跃但有按服记忆 → 直接回位。
	 *  - 否则玩家面前默认距离（旧行为）。
	 */
	private void placeNewLocalDisplay(WindowDisplay d, WLCToplevel t, Camera camera) {
		boolean layoutActive = layoutManager != null && layoutManager.isEnabled() && layoutManager.isInitialized()
				&& (settings == null || settings.getLayoutAutoJoin() || layoutManager.containsHandle(t.getHandle()));
		WindowPlacementMemory.Placement remembered = layoutActive ? null : lookupRememberedPlacement(t);

		switch(LocalDirectDisplay.chooseInitialPose(layoutActive, remembered != null)) {
			case LAYOUT -> {
				d.pivot = layoutManager.centerPos();
				d.rotateToYawDegrees(settings.getLayoutInitYaw());
				d.clampVertical();
			}
			case REMEMBERED -> {
				d.pivot = new Vec3(remembered.x(), remembered.y(), remembered.z());
				d.rotateToYawDegrees(remembered.yawDeg());
				d.anchorDistance = LocalDirectDisplay.clampPlaceDistance(remembered.distance());
			}
			case CAMERA_FRONT -> {
				d.anchorDistance = LocalDirectDisplay.DEFAULT_PLACE_DISTANCE;
				d.doGrabMove(camera.position(), new Vec3(camera.forwardVector()), new Vec3(camera.upVector()), camera.yRot());
			}
		}
	}

	public @Nullable ItemStack getPlayerUseWindowItem() {
		LocalPlayer player = Minecraft.getInstance().player;
		if(player == null) return null;
		
		ItemStack useItem = player.getUseItem();
		if(useItem == null) return null;
		
		return useItem.getItem() instanceof WindowItem ? useItem : null;
	}
	
	/**
	 * 绑定窗口（G/J 或 /wl target bind）：
	 *  - 本地窗口：键盘焦点 + 真实桌面光标模式（PointerCapture 一律创建；
	 *    视角冻结，真实系统光标只作用于该绑定窗口，空闲时退出绑定才恢复游玩）。
	 *  - 共享窗口：沿用网络转发模型（J 建共享 PointerCapture；G 仅键盘）。
	 */
	public void enableKeyboardCapture(boolean hardCapture) {
		if(keyboardCaptureMode != KeyboardCaptureMode.NONE) return;

		// 上游 3822b75：进入捕获前释放所有按住的 MC 键位。捕获期间按键释放事件被
		// 转发给窗口、不再回到 KeyMapping，若不 releaseAll，进捕获前按住的键会卡住。
		KeyMapping.releaseAll();

		WaylandCraftCommon.LOGGER.info("[kb-debug] enableKeyboardCapture hardCapture={} hoveredShared={} hoveredLocal={} bridge={}",
			hardCapture,
			hoveredSharedDisplay != null ? "yes" : "no",
			hoveredDisplay != null ? (hoveredDisplay.dist >= 0 ? "hit" : "miss") : "none",
			bridge != null ? "yes" : "no");
		
		// 共享窗口优先：hover 共享窗口时绑定到共享窗口（网络转发，与本地 G/J 对齐）。
		if(hoveredSharedDisplay != null) {
			if(!SharedWindowClientHandler.isRemoteControlEnabled()) return;
			SharedWindowDisplay shared = hoveredSharedDisplay;
			if(!canControlShared(shared)) {
				notifyNoSharedControl(shared);
				return;
			}
			// 若 hover 点击仍有按住按钮，进入绑定前先补发 release（避免切换瞬间残留）
			releaseHoverSharedButtons();
			keyboardCaptureMode = hardCapture ? KeyboardCaptureMode.HARD_CAPTURE : KeyboardCaptureMode.CAPTURE;
			escExit.setCaptureActive(true);
			sharedKeyboardCapture = shared;
			long sharedHandle = shared.getWindowHandle();
			if(hardCapture) {
				// J：隐藏限定鼠标，虚拟光标用窗口内归一化记忆（钳制在窗口内）
				sharedPointerCapture = new SharedPointerCapture(
					sharedHandle, shared, hoveredSharedX, hoveredSharedY);
				sharedDesktopCursorActive = false;
				sharedDesktopPointerOverWindow = false;
				sharedDesktopBoundHandle = 0;
			}
			else {
				// G：真实系统光标自由可见（可离开窗口）；视角冻结；点击其它共享窗口切换控制
				sharedPointerCapture = null;
				sharedDesktopCursorActive = true;
				sharedDesktopPointerOverWindow = false;
				sharedDesktopBoundHandle = 0;
				sharedCursorMemory.putIfAbsent(sharedHandle, sharedInitialMemory(shared));
				sharedDesktopPressedButtons.clear();
				lastNoSharedControlHintMs = 0;
			}
			// 通知 owner 进入远程控制会话（可激活应用请求的指针锁）
			sendSharedControlStart(shared, hoveredSharedX, hoveredSharedY, hardCapture);
			syncNativeCursorMode();
			return;
		}
		
		if(bridge == null) return; // native disabled: no bridge to activate
		
		keyboardCaptureMode = hardCapture ? KeyboardCaptureMode.HARD_CAPTURE : KeyboardCaptureMode.CAPTURE;
		escExit.setCaptureActive(true);
		bridge.activateKeyboard();
		
		// 绑定后立即确定焦点（hover 的本地窗口 → 最近焦点 → 首个可聚焦窗口）。
		ensureKeyboardFocus("enableKeyboardCapture");
		
		// 本地绑定统一进入真实桌面鼠标模式：为绑定目标创建 PointerCapture（无论应用是否
		// 申请过 pointer lock）。之后光标位置由真实 OS 光标射线换算，onMouseTurn 冻结视角。
		WindowDisplay target = boundDisplayTarget();
		if(target == null && hoveredDisplay != null && hoveredDisplay.dist >= 0) target = hoveredDisplay.target;
		if(target != null && target.isValid() && target.window != null) {
			lastBoundWindowHandle = target.window.getHandle();
			initializeDesktopCursorMemory(target);
			if(retargetPointerCaptureTo(target, true)) {
				localDesktopCursorActive = true;
				desktopBoundHandle = 0; // 下一帧投影记忆位置并移动真实光标
				ensureDisplayInViewForDesktop(target);
			}
		}
		syncNativeCursorMode();
	}
	/**
	 * 确保本地键盘焦点存在且正确。优先级：
	 *   1. 当前 hover 的本地窗口（绑定模式下焦点跟随鼠标指向的窗口）；
	 *   2. 最近焦点窗口（有对应 display 的）；
	 *   3. 兜底：displays 里第一个 toplevel —— 保证绑定后**必有**焦点。
	 * Rust keyboard_key 只有在某 wl_keyboard 有 focus 时才转发按键；
	 * 之前 G 键如果既没 hover 窗口、最近焦点列表又为空 → kbFocus == null →
	 * focusSurface 不调用 → 按键全被 Rust 丢弃 → "键盘输入不能穿透窗口"。
	 * focusSurface 是幂等的（Rust 侧 "Surface already focused" 短路），每帧调用成本极低。
	 */
	private void ensureKeyboardFocus(String origin) {
		if(bridge == null) return;
		WLCToplevel kbFocus = null;
		String source = "none";
		// v1.6.7 任务1：绑定接管激活时焦点锁定在接管窗口，hover/最近焦点不得抢走
		if(keyboardCaptureMode != KeyboardCaptureMode.NONE && sharedKeyboardCapture == null) {
			long takeoverHandle = takeovers.topBindTakeoverHandle();
			if(takeoverHandle != 0) {
				WLCToplevel takeoverToplevel = bridge.getToplevel(takeoverHandle);
				if(takeoverToplevel != null && getDisplay(takeoverToplevel) != null && takeoverToplevel.isAlive()) {
					kbFocus = takeoverToplevel;
					source = "takeover";
				}
			}
		}
		if(kbFocus == null && hoveredDisplay != null && hoveredDisplay.dist >= 0 && hoveredDisplay.target.window instanceof WLCToplevel t) {
			kbFocus = t;
			source = "hover";
		}
		else if(kbFocus == null) {
			kbFocus = bridge.getMostToLeastRecentFocus()
					.filter((t) -> hasDisplayFor(t))
					.findFirst()
					.orElse(null);
			if(kbFocus != null) source = "recent";
		}
		if(kbFocus == null) {
			for(WindowDisplay d : displays) {
				if(d.window instanceof WLCToplevel t) {
					kbFocus = t;
					source = "fallback";
					break;
				}
			}
		}
		if(kbFocus != null) {
			// B5（issue5）：仅 tick 的每帧调用参与去重——绑定态下 hover 路径与
			// ensureKeyboardFocus 同帧对同一 toplevel 各发一次 focusSurface 是纯重复
			// （lastFocusedToplevel 缓存两处共用，同帧/连续帧同目标只发一次 + 2s 心跳
			// 兜底焦点被外部抢走）。绑定键/按键等用户事件来源不去重，必须即时生效。
			long focusNowMs = System.currentTimeMillis();
			boolean sendFocus = !"tick".equals(origin)
					|| hoverRepeatSendNeeded(pointerFrameSeq, lastFocusFrame, kbFocus == lastFocusedToplevel,
							focusNowMs, lastFocusSendMs, HOVER_HEARTBEAT_MS);
			if(sendFocus) {
				bridge.focusSurface(kbFocus);
				lastFocusFrame = pointerFrameSeq;
				lastFocusSendMs = focusNowMs;
				lastFocusedToplevel = kbFocus;
			}
			// 日志降噪：tick 每帧调用，只在"焦点窗口变化"或"距上次 ≥5 秒"时打一次，
			// 避免每秒刷 20 行淹没按键日志；onKeyPress 入口不打（高频）。
			if(!"onKeyPress".equals(origin)) {
				String title = WaylandCraft.getWindowName(kbFocus);
				long now = System.currentTimeMillis();
				boolean changed = !title.equals(lastFocusLogTitle);
				if(changed || now - lastFocusLogTime > 5000) {
					lastFocusLogTitle = title;
					lastFocusLogTime = now;
					WaylandCraftCommon.LOGGER.info("[kb] {} 焦点={} (来源={}, hovered={}, displays={})",
						origin, title, source,
						hoveredDisplay != null ? "yes" : "no", displays.size());
				}
			}
		} else {
			WaylandCraftCommon.LOGGER.warn("[kb] {} 无任何可聚焦窗口（displays={} toplevels={}）——按键将全部被 Rust 丢弃",
				origin, displays.size(), bridge.getToplevels().length);
		}
	}
	
	/**
	 * sync14 世界形态候选窗的目标窗口：与 ensureKeyboardFocus **同一条优先链**
	 * （hover 的本地窗口 → 最近焦点窗口），但不做"displays 第一个"兜底——
	 * 候选窗锚错窗口比不显示更糟。native 的 ti3 光标矩形/候选帧都源自当前
	 * 聚焦会话，与此处按键入 focusSurface 的窗口一致。null = 无有效目标。
	 */
	public @Nullable WindowDisplay imeWorldTargetDisplay() {
		// v1.6.7 任务1：绑定接管窗口优先（与 ensureKeyboardFocus 同口径）
		if(keyboardCaptureMode != KeyboardCaptureMode.NONE && sharedKeyboardCapture == null) {
			long takeoverHandle = takeovers.topBindTakeoverHandle();
			if(takeoverHandle != 0) {
				WindowDisplay takeoverDisplay = displayForHandle(takeoverHandle);
				if(takeoverDisplay != null && takeoverDisplay.isValid()) return takeoverDisplay;
			}
		}
		if(hoveredDisplay != null && hoveredDisplay.dist >= 0 && hoveredDisplay.target.window instanceof WLCToplevel t) {
			WindowDisplay d = getDisplay(t);
			if(d != null && d.isValid()) return d;
		}
		if(bridge == null) return null;
		WLCToplevel recent = bridge.getMostToLeastRecentFocus()
				.filter((w) -> hasDisplayFor(w))
				.findFirst()
				.orElse(null);
		if(recent == null) return null;
		WindowDisplay d = getDisplay(recent);
		return d != null && d.isValid() ? d : null;
	}

	// ═══ v1.6.1 曲面归属（用户报障#4：同一时刻仅核心窗口呈曲面）═══

	// v1.6.2（报障③性能项）：归属判定结果按**帧代际**缓存。旧实现每次调用拷贝+排序
	// 全 displays 列表，而它被每窗 render/intersect 多处调用（每帧数十次 × 窗数 =
	// O(N²)·常数）。现在 updateWorld 帧首递增代际、缓存过期才重算：
	// - 同帧内 render 与 intersect（含 IME 候选命中）读**同一缓存值** → 门不再逐调用
	//   漂移（报障①的"渲染弯了命中还走平面"类分叉从结构上杜绝）；
	// - 归属输入（hover/capture/keyboardCaptureMode）在回调间变化 → 最多滞后 1 帧，
	//   曲面归属是视觉语义，无感；
	// - 选择次序语义逐值不变（capture→hover→layoutOrder 首，selectCurvedCore 原样复用）。
	// 失效点：updateWorld 帧首（每渲染帧一次）；onClientDisconnect 清列表时同步 bump
	// （立即丢弃对旧窗对象的引用，不等下一帧）。
	private long curvedCoreTickGen = 0;
	private long curvedCoreLocalGen = -1;
	private long curvedCoreSharedGen = -1;
	private @Nullable WindowDisplay curvedCoreLocalCached;
	private @Nullable SharedWindowDisplay curvedCoreSharedCached;

	/**
	 * 缓存失效判定（纯函数，WaylandCraftCurvedCoreCacheTest 直测）：
	 * 代际不一致（新帧 / displays 变更后 bump）→ 需重算；一致 → 命中。
	 */
	static boolean curvedCoreCacheExpired(long cachedGeneration, long currentGeneration) {
		return cachedGeneration != currentGeneration;
	}

	/**
	 * 本地曲面归属窗（选择次序见 WindowSurfaceGeometry.selectCurvedCore）：
	 * 键盘捕获目标（绑定态下最近焦点窗）→ hover 焦点窗 → 布局序号 1（主窗，
	 * layoutAltIndex 最小；未分配 -1 排最后）。纯本端视图判定，不进协议。
	 */
	public @Nullable WindowDisplay curvedCoreLocal() {
		if(curvedCoreCacheExpired(curvedCoreLocalGen, curvedCoreTickGen)) {
			curvedCoreLocalGen = curvedCoreTickGen;
			curvedCoreLocalCached = computeCurvedCoreLocal();
		}
		return curvedCoreLocalCached;
	}

	/** 缓存未命中时的实际计算（原 live 实现逐字平移，选择次序零改动）。 */
	private @Nullable WindowDisplay computeCurvedCoreLocal() {
		WindowDisplay capture = null;
		if(keyboardCaptureMode != KeyboardCaptureMode.NONE) {
			WLCToplevel t = lastFocusedToplevel;
			if(t != null) capture = getDisplay(t);
		}
		DisplayHitResult h = hoveredDisplay;
		WindowDisplay hover = h != null && h.dist >= 0 ? h.target : null;
		List<WindowDisplay> layout = new ArrayList<>(displays);
		layout.sort(java.util.Comparator.comparingInt(
				(WindowDisplay d) -> d.layoutAltIndex >= 0 ? d.layoutAltIndex : Integer.MAX_VALUE));
		return WindowSurfaceGeometry.selectCurvedCore(capture, hover, layout);
	}

	/** 观众侧曲面归属窗：共享键盘捕获目标 → hover 共享窗 → 列表首位（序号 1）。 */
	public @Nullable SharedWindowDisplay curvedCoreShared() {
		if(curvedCoreCacheExpired(curvedCoreSharedGen, curvedCoreTickGen)) {
			curvedCoreSharedGen = curvedCoreTickGen;
			curvedCoreSharedCached = WindowSurfaceGeometry.selectCurvedCore(
					sharedKeyboardCapture, hoveredSharedDisplay, sharedDisplays);
		}
		return curvedCoreSharedCached;
	}

	/**
	 * 本地窗口曲面角门：核心窗取 settings 角，**其余一律 0**——非核心窗逐值走
	 * 平面渲染/命中路径（红线：曲面归属是唯一差异，flat 分支代码不动）。
	 */
	public double screenCurveAngleFor(@Nullable WindowDisplay d) {
		if(d == null || d != curvedCoreLocal()) return 0.0;
		return RenderUtils.currentScreenCurveAngle();
	}

	/** 观众侧共享窗口曲面角门（语义同 screenCurveAngleFor，按本端共享焦点判定）。 */
	public double sharedCurveAngleFor(@Nullable SharedWindowDisplay d) {
		if(d == null || d != curvedCoreShared()) return 0.0;
		return RenderUtils.currentScreenCurveAngle();
	}

	/**
	 * surface 所属的窗口对象（沿 surface 树上溯到根，再匹配各 display 的树根）。
	 * HARD_CAPTURE 候选窗命中判定用：虚拟光标在 surface 局部，需知道它属于
	 * 哪个窗口才能换算到该窗口的平面局部像素。无匹配 → null。
	 */
	public @Nullable WLCAbstractWindow windowOfSurface(WLCSurface s) {
		if(s == null) return null;
		WLCSurface root = s;
		while(root.getParent() != null) root = root.getParent();
		for(WindowDisplay d : displays) {
			if(d.window.getSurfaceTree() == root) return d.window;
		}
		return null;
	}

	/**
	 * 退出键盘捕获。顺序：**先解除键盘绑定，再解除鼠标绑定**——
	 * 玩家先恢复 WASD/空格等角色控制，鼠标视角随后恢复，
	 * 避免鼠标先解锁时玩家还按着键导致视角乱转（用户要求的游戏优化）。
	 */
	public void disableKeyboardCapture() {
		// v1.5.3 A3：解绑即清剪贴板基线——重新绑定后宿主内容按全新文本对待。
		// 放在 NONE 早退之前：断线（onClientDisconnect）等未绑定状态下的调用同样生效。
		lastHostClipboard = null;
		// v1.6.4 任务1：序列随模式同步清零（保留第 N 次退出后的 pending release 消费标记）。
		escExit.setCaptureActive(false);
		// 先记住 hover 的共享窗口再清引用：后面补发 hover 按住键/按钮 release 需要它。
		long hoverSharedHandle = hoveredSharedDisplay != null ? hoveredSharedDisplay.getWindowHandle() : -1;
		// v1.6.20：先补发远端按住按钮的 release（含共享 J/G 指针捕获与 hover 点击），
		// 再解除绑定——避免退出控制/断线后远端窗口卡住鼠标按键。
		releaseAllSharedPointerButtons();
		releaseAllSharedDesktopButtons();
		releaseHoverSharedButtons();
		sharedDesktopCursorActive = false;
		sharedDesktopPointerOverWindow = false;
		sharedDesktopBoundHandle = 0;
		hoveredSharedDisplay = null;
		lastSharedMouseHandle = -1;
		lastSharedDesktopMotionFrame = Long.MIN_VALUE;
		lastSharedDesktopMotionMs = 0;
		lastSharedDesktopMotionX = Double.NaN;
		lastSharedDesktopMotionY = Double.NaN;
		// v1.6.7 任务1：退出捕获清理 BIND 接管栈（被接管窗口恢复普通窗口）；核心栈按需恢复。
		// 放在 NONE 早退前：断线/未绑定状态下的调用也能清理残留状态。
		if(!takeovers.isEmpty()) {
			List<WindowTakeoverPolicy.Entry> removedBind = takeovers.clearKind(WindowTakeoverPolicy.Kind.BIND);
			if(!removedBind.isEmpty()) {
				for(WindowTakeoverPolicy.Entry e : removedBind) replacementAnchors.remove(e.handle());
				WaylandCraftCommon.LOGGER.info("[takeover] 退出键盘捕获清除 {} 个 BIND 接管条目（窗口保持可见）", removedBind.size());
			}
			WindowTakeoverPolicy.Entry topCore = takeovers.topOfKind(WindowTakeoverPolicy.Kind.CORE);
			if(topCore != null && layoutManager != null && isLiveTakeoverTarget(topCore.handle())) {
				layoutManager.setCoreHandle(topCore.handle());
			}
		}
		if(keyboardCaptureMode == KeyboardCaptureMode.NONE) {
			releaseAllForwardedKeys(hoverSharedHandle);
			localDesktopCursorActive = false;
			desktopBoundHandle = 0;
			desktopPointerOverWindow = false;
			jBindPressHeldLocal = false;
			gSharedBindPressHeld = false;
			lastUnboundClickHandle = 0;
			lastUnboundClickMs = 0;
			syncNativeCursorMode();
			return;
		}
		
		WaylandCraftCommon.LOGGER.info("[kb-debug] disableKeyboardCapture mode={} sharedCap={}",
			keyboardCaptureMode, sharedKeyboardCapture != null ? "yes" : "no");
		
		// 第零步：补发所有仍按住的共享键 release（防止退出绑定后远端窗口卡 Shift/CapsLock）
		long fwd = sharedKeyboardCapture != null ? sharedKeyboardCapture.getWindowHandle() : hoverSharedHandle;
		releaseAllForwardedKeys(fwd);
		if(sharedKeyboardCapture != null) {
			double ex = sharedPointerCapture != null ? sharedPointerCapture.x : sharedDesktopX;
			double ey = sharedPointerCapture != null ? sharedPointerCapture.y : sharedDesktopY;
			sendSharedControlEnd(sharedKeyboardCapture.getWindowHandle(), ex, ey);
		}
		
		// 第一步：解除键盘绑定（恢复 Minecraft 角色控制）
		keyboardCaptureMode = KeyboardCaptureMode.NONE;
		sharedKeyboardCapture = null;
		sharedPointerCapture = null;
		forwardedMods = 0;
		// 第二步：解除鼠标绑定（恢复视角控制）
		if(bridge != null) {
			bridge.deactivateKeyboard();
			disablePointerCapture();
		}
		localDesktopCursorActive = false;
		desktopBoundHandle = 0;
		desktopPointerOverWindow = false;
		jBindPressHeldLocal = false;
		gSharedBindPressHeld = false;
		lastUnboundClickHandle = 0;
		lastUnboundClickMs = 0;
		lastDesktopMotionFrame = Long.MIN_VALUE;
		lastDesktopMotionSurface = null;
		lastDesktopMotionX = Double.NaN;
		lastDesktopMotionY = Double.NaN;
		syncNativeCursorMode();
	}

	// ═══ v1.5.3 A3 剪贴板桥（宿主 ↔ 应用）═══
	// native 契约（实现见 native/src/ddm.rs，wrapper 见 WaylandCraftBridge）：
	//  - clipboardPoll()：自上次 poll 以来**应用**复制的新文本，null = 无
	//    （宿主注入的回声已由 native 按代际吞掉）；
	//  - clipboardPasteToFocus(text)：把宿主文本以 text/plain 注入焦点 surface，
	//    false = 暂无焦点（native 已缓存、聚焦后自动补发，Java 无需重试）。
	// 防回环：lastHostClipboard 记录"最近一次跨界文本"——app→host 写入后同步
	// 更新，宿主回读到同文本不再推回；poll 返回等于基线的文本（回声）跳过写入。
	// 绑定门：仅 keyboardCaptureMode != NONE 时把宿主文本推给应用，未绑定不打扰。
	// 判定逻辑全部抽成 static 纯函数，由 WaylandCraftClipboardBridgeTest 覆盖。
	//
	// v1.6.2（报障③-1，实测 v1.6.1 latest.log：X11 "Failed to convert selection
	// to string" 235 次 ≈2/s，每条伴随三行 GL ERROR 块）：X11 剪贴板读是
	// **owner-mediated 同步往返**——慢/无响应对端可在渲染线程阻塞数百 ms，且失败
	// 走 GLFW 线程级 error callback（Java try/catch 拦不住打印）。三管齐下：
	//  1) 所有 GLFW 剪贴板调用包进线程局部静默 callback（glfwClipboardCall，
	//     push/pop 等价——lwjgl-glfw 3.4.1 jar 无 static push/pop，javap 实证）；
	//  2) 连续失败退避：宿主读间隔 500ms→2s→8s 封顶（clipboardIntervalMs），
	//     成功即复位（clipboardStreakAfter）；
	//  3) 宿主读方向改**焦点沿触发优先**：未聚焦 MC 窗口不读（owner 往返与渲染
	//     无关的场景直接归零），聚焦上升沿立即读并复位退避；聚焦期间保留到期
	//     轮询兜底（持续聚焦期间外部复制不漏）。
	// app→host 方向不变（poll 是 native epoch 判定、set 是本地 claim ownership，
	// 均无慢速往返）。
	static final long CLIPBOARD_POLL_INTERVAL_MS = 500;

	/** 退避阶梯（宿主读间隔，ms）：streak=0 正常、每连败一轮下一档、封顶 8s。 */
	static final long[] CLIPBOARD_BACKOFF_MS = { 500, 2000, 8000 };
	/** 连败计数封顶（= 阶梯末档索引）。 */
	static final long CLIPBOARD_MAX_FAIL_STREAK = CLIPBOARD_BACKOFF_MS.length - 1L;

	private long lastClipboardSyncMs = 0;
	private long lastClipboardReadMs = 0;
	private long clipboardFailStreak = 0;
	private boolean clipboardWasFocused = false;
	private boolean clipboardWasBound = false;
	private String lastHostClipboard = null;
	private boolean clipboardBridgeWarned = false;

	/** 节流判定（含时钟回拨保护：now < last 视为未到期）。 */
	static boolean clipboardTickDue(long nowMs, long lastMs, long intervalMs) {
		return nowMs >= lastMs && nowMs - lastMs >= intervalMs;
	}

	/**
	 * 退避间隔纯函数：连败 streak 档的宿主读间隔；越界 streak 钳到末档（8s）。
	 * streak ≤ 0 或越界负值 → 基准 500ms（现行为）。
	 */
	static long clipboardIntervalMs(long streak) {
		if(streak >= CLIPBOARD_MAX_FAIL_STREAK) return CLIPBOARD_BACKOFF_MS[CLIPBOARD_BACKOFF_MS.length - 1];
		if(streak < 0) return CLIPBOARD_BACKOFF_MS[0];
		return CLIPBOARD_BACKOFF_MS[(int) streak];
	}

	/** 退避状态转移纯函数：本轮成功 → 复位 0；失败 → +1（封顶，间隔不再涨）。 */
	static long clipboardStreakAfter(boolean success, long streak) {
		if(success) return 0;
		return Math.min(streak + 1, CLIPBOARD_MAX_FAIL_STREAK);
	}

	/**
	 * 宿主读是否放行（纯函数，状态机语义锁死）：仅 MC 窗口**聚焦**时读——
	 * X11 selection 往返与"用户此刻在看 MC"同义（绑定态下 OS 焦点恒在 MC 窗，
	 * 失焦 = 在切桌面/其他应用，宿主→应用推送无语境）。edge 仅作复位/提前触发，
	 * 不放宽 focused 门（未聚焦时焦点沿不可存在：edge 蕴含 focused）。
	 */
	static boolean clipboardHostReadAllowed(boolean focused, boolean due, boolean edge) {
		return focused && (due || edge);
	}

	/** 应用→宿主：返回要写入 GLFW 剪贴板的文本；null = 跳过（无新内容或宿主注入回声）。 */
	static String appClipboardToApply(String copied, String lastHostClipboard) {
		if(copied == null || copied.isEmpty()) return null;
		if(copied.equals(lastHostClipboard)) return null;
		return copied;
	}

	/** 宿主→应用：返回要注入应用的文本；null = 跳过（未绑定 / 空 / 与上次一致）。 */
	static String hostClipboardToPush(String hostText, String lastHostClipboard, boolean keyboardBound) {
		if(!keyboardBound) return null;
		if(hostText == null || hostText.isEmpty()) return null;
		if(hostText.equals(lastHostClipboard)) return null;
		return hostText;
	}

	/** glfwClipboardCall 的结果：文本 + 本轮 GLFW 错误码 + 是否 Java 级异常。 */
	record ClipboardProbe(@Nullable String text, int error, boolean threw) {
		/** 本轮是否失败（计入退避）：GLFW 报错码或 Java 异常；"空剪贴板无错误"不算。 */
		boolean failed() { return threw || error != GLFW.GLFW_NO_ERROR; }
	}

	/**
	 * 线程局部错误回调包裹下执行一次 GLFW 剪贴板调用（LWJGL push/pop 惯用法的
	 * 3.4.1 等价实现——javap 实证该机 jar 的 GLFWErrorCallback 只有
	 * create/set，无 static push/pop）。
	 *
	 * 原理：glfwSetErrorCallback 在 GLFW（3.3+）与 LWJGL 中是**线程局部**的，
	 * nglfwSetErrorCallback 返回前一个回调指针；调用结束后把指针原样装回 =
	 * pop 恢复。效果：本轮 X11 selection 失败只被我们的静默回调吞掉（转成错误码
	 * 返回值），不再打 MC/LWJGL 全局回调的 stderr 三行 GL ERROR 块；本线程之外的
	 * 回调（如有）不受影响。
	 *
	 * 纪律：cb 用完必须 free（LWJGL callback 槽泄漏会耗尽全局回调缓存）；
	 * prev 恢复放在 finally（含异常路径）。返回值语义见 ClipboardProbe。
	 */
	private static ClipboardProbe glfwClipboardCall(long window, boolean read, @Nullable String text) {
		final int[] err = { GLFW.GLFW_NO_ERROR };
		GLFWErrorCallback cb = GLFWErrorCallback.create((e, desc) -> err[0] = e);
		long prev;
		try {
			prev = GLFW.nglfwSetErrorCallback(cb.address());
			try {
				if(read) {
					return new ClipboardProbe(GLFW.glfwGetClipboardString(window), err[0], false);
				}
				GLFW.glfwSetClipboardString(window, text);
				return new ClipboardProbe(null, err[0], false);
			} catch(Throwable t) {
				// LWJGL 的"检查后抛异常"路径与 GLFW 回调路径并存（glfwFailError 在
				// JNI 边界直接 throw）：异常与错误码都计为失败。
				if(dev.evvie.waylandcraft.utils.WcLogging.verbose()) {
					WaylandCraftCommon.LOGGER.info("[clipboard] glfw call threw (suppressed): {}", t.toString());
				}
				return new ClipboardProbe(null, err[0], true);
			} finally {
				GLFW.nglfwSetErrorCallback(prev);
			}
		} finally {
			cb.free();
		}
	}

	/**
	 * 客户端 tick 内的剪贴板双向同步。顺序不变：先 poll→写宿主（更新基线），
	 * 再回读宿主→推应用——同一轮内宿主已是应用新复制的文本，回读命中基线即被
	 * 跳过，天然断环（防回环语义与 WaylandCraftClipboardBridgeTest 逐值保留）。
	 * GLFW 调用全部走 glfwClipboardCall 静默包裹；失败进退避、成功/焦点沿复位；
	 * JNI 异常仍只 WARN 一次（持续失败不刷屏）。
	 */
	private void tickClipboardBridge() {
		if(bridge == null) return;
		long now = System.currentTimeMillis();

		Minecraft mc = Minecraft.getInstance();
		// MC 26.x：blaze3d Window 的 GLFW 句柄访问器是 handle()、聚焦查询 isFocused()（javap 已验证）
		com.mojang.blaze3d.platform.Window mcWindow = mc != null ? mc.getWindow() : null;
		long window = mcWindow != null ? mcWindow.handle() : 0L;
		boolean focused = mcWindow != null && mcWindow.isFocused();
		boolean bound = keyboardCaptureMode != KeyboardCaptureMode.NONE;
		boolean focusEdge = focused && !clipboardWasFocused;
		boolean bindEdge = bound && !clipboardWasBound;
		clipboardWasFocused = focused;
		clipboardWasBound = bound;
		if(focusEdge || bindEdge) {
			clipboardFailStreak = 0; // 聚焦/绑定变化即复位退避（任务书：成功或窗口聚焦变化）
		}

		boolean writeDue = clipboardTickDue(now, lastClipboardSyncMs, CLIPBOARD_POLL_INTERVAL_MS);
		boolean readDue = window != 0 && clipboardHostReadAllowed(focused,
				clipboardTickDue(now, lastClipboardReadMs, clipboardIntervalMs(clipboardFailStreak)),
				focusEdge || bindEdge);
		if(!writeDue && !readDue) return;

		try {
			boolean roundFailed = false;
			// 退避只跟随**真实发起过 GLFW 调用**的轮次：写方向无内容（poll=null）
			// 的 500ms 轮次不得复位 streak——否则读方向永远退不了避（无调用轮每
			// 500ms 把计数清零）。
			boolean attempted = false;

			// 应用 → 宿主：MC 聊天框 Ctrl+V 可直接粘贴应用复制的内容
			if(writeDue) {
				lastClipboardSyncMs = now;
				String apply = appClipboardToApply(bridge.clipboardPoll(), lastHostClipboard);
				if(apply != null && window != 0) {
					ClipboardProbe res = glfwClipboardCall(window, false, apply);
					attempted = true;
					roundFailed |= res.failed();
					// 基线同步更新：宿主剪贴板此刻就是 apply，阻止下面回读把它推回应用
					lastHostClipboard = apply;
				}
			}

			// 宿主 → 应用：仅聚焦时读（owner 往返门），绑定中推送（防回环语义不变）
			if(readDue) {
				lastClipboardReadMs = now;
				ClipboardProbe res = glfwClipboardCall(window, true, null);
				attempted = true;
				roundFailed |= res.failed();
				String push = hostClipboardToPush(res.text(), lastHostClipboard, bound);
				if(push != null) {
					// 无论投递与否（无焦点时 native 已缓存待补发）都推进基线，避免重复推
					bridge.clipboardPasteToFocus(push);
					lastHostClipboard = push;
				}
			}

			if(attempted) {
				clipboardFailStreak = clipboardStreakAfter(!roundFailed, clipboardFailStreak);
				if(roundFailed && clipboardFailStreak == 1 && !clipboardBridgeWarned) {
					clipboardBridgeWarned = true;
					WaylandCraftCommon.LOGGER.warn("[waylandcraft] clipboard bridge GLFW failures detected — host reads back off to {}ms and error output suppressed (further notices muted)",
							clipboardIntervalMs(clipboardFailStreak));
				}
			}
		} catch (Throwable t) {
			clipboardFailStreak = clipboardStreakAfter(false, clipboardFailStreak);
			if(!clipboardBridgeWarned) {
				clipboardBridgeWarned = true;
				WaylandCraftCommon.LOGGER.warn("[waylandcraft] clipboard bridge failed (further failures muted): {}", t.toString());
			}
		}
	}

	public void onClientTick(Minecraft minecraft) {
		if(minecraft.player == null) return;
		if(overviewOpen && (minecraft.screen != null || overviewDisplays().isEmpty())) {
			closeOverview();
		}
		updateServerModCapability();
		tickGiveVerification();
		appLifecycle.tick();
		autoLaunchManager.tick(this);
		// v1.4.7 光影兼容：刷新一帧补偿系数（内部对 Iris API 探测 2s 节流，
		// settings 为 null/未装 Iris 恒恒等，零成本）。渲染侧读 current() 无锁。
		dev.evvie.waylandcraft.render.ShaderCompatPolicy.refresh(
			settings != null ? settings.getShaderCompat() : "auto");
		checkKeybinds(minecraft);
	}
	
	// ===== ⑩ 服务端能力检测 =====
	// 窗口物品的"存在性"（物品注册、give、背包持有、失效清理）全部锚定在服务端
	// ServerItemManager + ServerPlayerMixin + 静态注册表；vanilla 服务端对未知
	// payload 静默丢弃、对未知物品 ID 直接拒绝，客户端收不到任何错误。
	// 唯一可靠的探测是 Fabric 的通道注册可见性：服务端装了 mod 才会注册
	// ServerboundGiveItemsPayload 的接收通道，canSend 才为 true。
	// 探测结果驱动运行模式：true=标准模式（物品体系），false=本地直显模式。
	public volatile boolean serverHasMod = true;
	private int serverModCheckCountdown = 0;

	/**
	 * 运行期强制本地直显（C 自愈）：give 后窗口物品迟迟不回背包 = 服务端并不会
	 * 管物品（canSend 探得 true 但实际无响应，典型为反作弊/代理服协商噪声）。
	 * 仅影响当前连接，重连归零重探；/wl localitems 任一档设置也会清掉。
	 */
	private volatile boolean localDisplayOverride = false;

	/** 本地直显模式下被 /wl hide 主动隐藏的窗口：自动摆位不得"复活"它们（否则下帧即重建）。 */
	public final Set<Long> localHiddenHandles = new HashSet<Long>();

	/**
	 * v1.6.4 任务2：已自动创建展示的 xdg_toplevel 子窗口（parent/transient-for 且父窗
	 * 已有 WindowDisplay）。这些窗口不进入 ITEM 模式的发物品候选（不再变成背包物品），
	 * 不参与布局槽位，随父窗刚性跟随；窗口句柄死亡/断线时清理（见 updateWorld）。
	 */
	public final Set<Long> autoChildHandles = new HashSet<Long>();

	/** auto-child handle → 上次记录的父窗姿态（刚性跟随 delta 基准；随 handle 死亡清理）。 */
	private final Map<Long, ChildWindowPolicy.ParentTrack> autoChildParentTracks = new HashMap<Long, ChildWindowPolicy.ParentTrack>();
	/**
	 * auto-child handle → 父窗 handle（LinkedHashMap 保持创建顺序；随 handle 死亡/断线清理）。
	 * 新子窗 siblingIndex = 同父已存在数量，多子窗按创建顺序逐层错开（above 向上 / left|right 向外）。
	 * 与跟随记录分开保存：父/子 display 暂缺时跟随记录会清空重锚，但兄弟占位顺序不能丢。
	 */
	private final Map<Long, Long> autoChildParents = new LinkedHashMap<Long, Long>();

	/** 该 handle 是否已判为 auto-child（布局排除/物品过滤共用判定）。 */
	public boolean isAutoChild(long handle) {
		return autoChildHandles.contains(handle);
	}

	// ═══ v1.6.7 任务1：新窗口自动进入世界 + 绑定/核心接管栈 ═══
	/** 本连接已见过（不视为新窗口）的 mapped toplevel 句柄；断线清空。 */
	private final Set<Long> seenMappedHandles = new HashSet<Long>();
	/** 是否已在进入世界时用当前 toplevel 句柄播种 seen 集合（stdout/标题界面已有窗口不算新）。 */
	private boolean newWindowTrackingSeeded = false;
	/** 新窗口接管栈（BIND/CORE，支持嵌套；纯逻辑在 WindowTakeoverPolicy）。 */
	private final WindowTakeoverPolicy takeovers = new WindowTakeoverPolicy();
	/** v1.6.12：非布局模式下替换链的基准姿态（新窗占基准位，被替换窗有序上移）。 */
	private record ReplacementAnchor(Vec3 basePivot, double baseYaw) {}
	private final Map<Long, ReplacementAnchor> replacementAnchors = new HashMap<Long, ReplacementAnchor>();

	/** BIND 接管窗口布局排除判定（WindowLayoutManager.participatingDisplays 调用）。 */
	public boolean isTakeoverHandle(long handle) {
		return takeovers.isBindTakeover(handle);
	}

	/** 当前本地键盘/鼠标绑定的显示（顶层 BIND 接管窗 → lastFocusedToplevel → hover）；无则 null。 */
	public @Nullable WindowDisplay boundDisplayTarget() {
		if(bridge != null) {
			long top = takeovers.topBindTakeoverHandle();
			if(top != 0) {
				WindowDisplay d = displayForHandle(top);
				if(d != null && d.window != null && d.window.isAlive()) return d;
			}
		}
		if(keyboardCaptureMode != KeyboardCaptureMode.NONE && sharedKeyboardCapture == null) {
			if(lastFocusedToplevel != null) {
				WindowDisplay d = displayForHandle(lastFocusedToplevel.getHandle());
				if(d != null && d.window != null && d.window.isAlive()) return d;
			}
			if(hoveredDisplay != null && hoveredDisplay.dist >= 0 && hoveredDisplay.target.window instanceof WLCToplevel) {
				return hoveredDisplay.target;
			}
		}
		return null;
	}

	/** 按句柄查找当前世界显示。 */
	public @Nullable WindowDisplay findDisplayByHandle(long handle) {
		return displayForHandle(handle);
	}

	private @Nullable WindowDisplay displayForHandle(long handle) {
		if(handle == 0) return null;
		for(WindowDisplay d : displays) {
			if(d.window != null && d.window.getHandle() == handle) return d;
		}
		return null;
	}

	private boolean isLocalKeyboardCaptureActive() {
		return keyboardCaptureMode != KeyboardCaptureMode.NONE && sharedKeyboardCapture == null;
	}

	private boolean isBindTakeoverActive() {
		long h = takeovers.topBindTakeoverHandle();
		return h != 0 && isLiveTakeoverTarget(h);
	}

	/** 接管目标是否仍存活（真实 toplevel 存在且世界中有 display）。 */
	private boolean isLiveTakeoverTarget(long handle) {
		if(handle == 0 || bridge == null) return false;
		WLCToplevel t = bridge.getToplevel(handle);
		if(t == null || !t.isAlive()) return false;
		return getDisplay(t) != null;
	}

	/** 进入世界时播种 seen：当前已存在的句柄全部视为"旧窗口"（不触发接管/自动摆位）。 */
	private void seedNewWindowTracking() {
		seenMappedHandles.clear();
		if(bridge != null) {
			WLCToplevel[] toplevels = bridge.getToplevels();
			if(toplevels != null) {
				for(WLCToplevel t : toplevels) {
					if(t != null && t.getHandle() != 0) seenMappedHandles.add(t.getHandle());
				}
			}
		}
		newWindowTrackingSeeded = true;
	}

	/** 立即把键盘焦点给某 toplevel 并更新去重缓存（新窗口接管/恢复用）。 */
	private void focusToplevelImmediately(@Nullable WLCToplevel toplevel, String reason) {
		if(bridge == null || toplevel == null) return;
		bridge.focusSurface(toplevel);
		lastFocusedToplevel = toplevel;
		lastFocusFrame = pointerFrameSeq;
		lastFocusSendMs = System.currentTimeMillis();
		if(dev.evvie.waylandcraft.utils.WcLogging.verbose()) {
			WaylandCraftCommon.LOGGER.info("[takeover] focus {} ({})", getWindowName(toplevel), reason);
		}
	}

	/**
	 * 把 HARD_CAPTURE 的 PointerCapture 重定向到目标窗口根 surface 中心。
	 * 目标无可用 surface 时优雅丢弃 pointerCapture（不让点击落到死 surface）。
	 * @param createIfMissing true=当前没有 pointerCapture 也创建（显式绑定用）
	 */
	private boolean retargetPointerCaptureTo(@Nullable WindowDisplay display, boolean createIfMissing) {
		if(bridge == null) return false;
		if(pointerCapture == null && !createIfMissing) return false;
		WLCSurface surface = null;
		if(display != null && display.window != null) {
			WLCSurface root = display.window.getSurfaceTree();
			if(root == null) root = display.window.getSurfaceTreeLast();
			if(root != null && root.isAlive()) surface = root;
		}
		if(surface == null) {
			disablePointerCapture();
			return false;
		}
		double w = surface.logicalWidth();
		if(!(w > 0)) w = surface.width();
		double h = surface.logicalHeight();
		if(!(h > 0)) h = surface.height();
		double cx = w > 0 ? w / 2.0 : 0.0;
		double cy = h > 0 ? h / 2.0 : 0.0;
		PointerCapture pc = new PointerCapture(surface, cx, cy);
		pc.relativeLocked = isLocalJMode() && bridge.maybeLockPointer(surface);
		pointerCapture = pc;
		// 桌面真实光标模式：下一帧由真实 OS 光标射线决定位置，不先注入中心造成跳变；
		// 共享捕获/非本地绑定仍保持原立即 refocus 语义。
		if(!isLocalCaptureMode()) {
			bridge.sendMotionRefocus(surface, cx, cy);
		}
		return true;
	}

	/** 查找接管栈中某句柄的条目；无则 null。 */
	private @Nullable WindowTakeoverPolicy.Entry takeoverEntry(long handle) {
		if(handle == 0) return null;
		for(WindowTakeoverPolicy.Entry e : takeovers.entries()) {
			if(e.handle() == handle) return e;
		}
		return null;
	}

	/**
	 * v1.6.12：新窗口目标选择。
	 * 绑定激活且有存活绑定 → 绑定窗；否则子窗优先同族核心/父窗；否则核心窗。
	 */
	private @Nullable WindowDisplay chooseNewWindowTarget(@Nullable WLCToplevel t, boolean autoChild,
			boolean captureActive, @Nullable WindowDisplay bound, @Nullable WindowDisplay core) {
		if(captureActive && bound != null) return bound;
		WLCToplevel parent = null;
		WindowDisplay parentDisplay = null;
		if(autoChild && t != null && t.parentHandle != 0 && bridge != null) {
			parent = bridge.getToplevel(t.parentHandle);
			parentDisplay = parent != null ? getDisplay(parent) : null;
		}
		if(core != null && (!autoChild || sameReplacementFamily(core, t, parentDisplay))) {
			return core;
		}
		if(autoChild && parentDisplay != null) return parentDisplay;
		if(core != null) return core;
		return null;
	}

	/** core 是否与子窗同属一个父窗/替换链（避免子窗误替换无关核心窗）。 */
	private boolean sameReplacementFamily(@Nullable WindowDisplay core, @Nullable WLCToplevel child,
			@Nullable WindowDisplay parentDisplay) {
		if(core == null || child == null) return false;
		long coreHandle = core.window != null ? core.window.getHandle() : 0;
		long parentHandle = child.parentHandle;
		if(coreHandle == 0) return false;
		if(coreHandle == parentHandle) return true;
		if(parentDisplay != null && parentDisplay.window != null && parentDisplay.window.getHandle() == coreHandle) return true;
		Long cp = autoChildParents.get(coreHandle);
		if(cp != null && cp.longValue() == parentHandle) return true;
		// 嵌套：core 可能是父链上的子窗（递归向上找 parentHandle）
		long cur = coreHandle;
		for(int depth = 0; depth < 8 && cur != 0; depth++) {
			Long p = autoChildParents.get(cur);
			if(p == null) break;
			if(p.longValue() == parentHandle) return true;
			cur = p;
		}
		return false;
	}

	/**
	 * 非布局模式：按替换链从 base 锚点重排 [top, prev, prev2...]：
	 * top 占基准位，被替换窗口依次垂直上移 0.4 格，全部保持可见、有序。
	 */
	private void applyFreeReplacementChain(long topHandle, @Nullable ReplacementAnchor anchor) {
		if(topHandle == 0 || anchor == null) return;
		List<Long> chain = new ArrayList<Long>();
		java.util.Set<Long> seen = new java.util.HashSet<Long>();
		long h = topHandle;
		while(h != 0 && seen.add(h)) {
			if(displayForHandle(h) != null) chain.add(h);
			WindowTakeoverPolicy.Entry e = takeoverEntry(h);
			h = e != null ? e.previousHandle() : 0;
		}
		WindowDisplay lower = null;
		for(Long boxed : chain) {
			long hh = boxed.longValue();
			WindowDisplay d = displayForHandle(hh);
			if(d == null) continue;
			d.rotateToYawDegrees(anchor.baseYaw());
			d.updateGeometry();
			if(lower == null) d.pivot = anchor.basePivot();
			else d.pivot = WindowTakeoverPolicy.placeAboveTarget(lower.pivot, lower.heightBlocks(),
					d.heightBlocks(), ChildWindowPolicy.PLACE_GAP);
			d.clampVertical();
			replacementAnchors.put(hh, anchor);
			lower = d;
		}
	}

	/** 新窗口进入绑定接管：压栈 + 立即聚焦 + HARD_CAPTURE 指针重定向。 */
	private void pushBindTakeover(@Nullable WLCToplevel toplevel, WindowDisplay display, @Nullable WindowDisplay previousBound) {
		if(display == null || display.window == null) return;
		long newHandle = display.window.getHandle();
		long prev = previousBound != null && previousBound.window != null ? previousBound.window.getHandle() : 0;
		takeovers.push(newHandle, WindowTakeoverPolicy.Kind.BIND, prev);
		lastBoundWindowHandle = newHandle;
		if(toplevel != null) focusToplevelImmediately(toplevel, "new-bind-takeover");
		if(isLocalCaptureMode() || pointerCapture != null) {
			retargetPointerCaptureTo(display, true);
			desktopBoundHandle = 0;
			localDesktopCursorActive = true;
		}
		WaylandCraftCommon.LOGGER.info("[takeover] 新窗口 0x{} 接管键盘绑定（previous=0x{}，栈深={}）",
			Long.toHexString(newHandle), Long.toHexString(prev), takeovers.size());
	}

	/** 无本地键盘绑定时新窗口接管核心窗口：记录旧核心 + 设为新核心。 */
	private void pushCoreTakeover(WindowDisplay display, long previousCoreHandle) {
		if(display == null || display.window == null) return;
		long newHandle = display.window.getHandle();
		takeovers.push(newHandle, WindowTakeoverPolicy.Kind.CORE, previousCoreHandle);
		if(layoutManager != null) layoutManager.setCoreHandle(newHandle);
		WaylandCraftCommon.LOGGER.info("[takeover] 新窗口 0x{} 接管核心窗口（previous=0x{}，栈深={}）",
			Long.toHexString(newHandle), Long.toHexString(previousCoreHandle), takeovers.size());
	}

	/**
	 * 恢复/释放某个接管条目（关闭/失效/Ctrl+方向键离开共用）：
	 * BIND → 恢复上一存活绑定焦点与指针捕获（无存活回退正常 hover/最近焦点）；
	 * CORE → 恢复上一核心句柄（无存活回 0 由布局下 tick 自动重选）。
	 */
	private void applyTakeoverRestore(WindowTakeoverPolicy.Entry released, long restoreHandle, String reason) {
		if(released == null) return;
		if(released.kind() == WindowTakeoverPolicy.Kind.BIND) {
			if(isLocalKeyboardCaptureActive()) {
				WindowDisplay prev = displayForHandle(restoreHandle);
				if(prev != null && prev.window instanceof WLCToplevel prevTl && isLiveTakeoverTarget(restoreHandle)) {
					lastBoundWindowHandle = restoreHandle;
					focusToplevelImmediately(prevTl, reason + "-restore");
					if(isLocalCaptureMode() || pointerCapture != null) {
						retargetPointerCaptureTo(prev, true);
						desktopBoundHandle = 0;
						localDesktopCursorActive = true;
						ensureDisplayInViewForDesktop(prev);
					}
					WaylandCraftCommon.LOGGER.info("[takeover] {} 释放 0x{}，绑定恢复为 0x{}（{}）",
						reason, Long.toHexString(released.handle()), Long.toHexString(restoreHandle),
						prev.window != null ? windowDisplayLabel(prev.window) : "?");
				} else {
					if(pointerCapture != null) disablePointerCapture();
					WaylandCraftCommon.LOGGER.info("[takeover] {} 释放 0x{}，无存活前绑定（falls back to hover/recent）",
						reason, Long.toHexString(released.handle()));
					boolean anyFocusable = false;
					for(WindowDisplay d : displays) {
						if(d.window instanceof WLCToplevel) { anyFocusable = true; break; }
					}
					if(anyFocusable) {
						ensureKeyboardFocus("takeover-restore");
					} else if(bridge != null) {
						bridge.focusSurface(null);
					}
				}
			}
		} else {
			long prev = restoreHandle;
			if(prev != 0 && isLiveTakeoverTarget(prev)) {
				if(layoutManager != null) layoutManager.setCoreHandle(prev);
				WaylandCraftCommon.LOGGER.info("[takeover] {} 释放核心 0x{}，核心恢复为 0x{}",
					reason, Long.toHexString(released.handle()), Long.toHexString(prev));
			} else {
				if(layoutManager != null) layoutManager.setCoreHandle(0);
				WaylandCraftCommon.LOGGER.info("[takeover] {} 释放核心 0x{}，无存活前核心（core=0，布局自动重选）",
					reason, Long.toHexString(released.handle()));
			}
		}
	}

	/** 用户按 Ctrl+方向键让最新接管窗口"离开"：弹栈/恢复 + 解除 auto-child 跟随 + 移到布局槽位/方向偏移。 */
	private boolean releaseTopTakeover(int dir) {
		if(takeovers.isEmpty()) return false;
		WindowTakeoverPolicy.ReleaseResult res = takeovers.releaseTop(this::isLiveTakeoverTarget);
		if(res == null) return false;
		WindowTakeoverPolicy.Entry released = res.released();
		long releasedHandle = released.handle();
		// 曾为 auto-child 的窗口释放后不再贴随父窗，成为普通布局/世界窗口
		boolean wasAutoChild = autoChildHandles.remove(releasedHandle);
		if(wasAutoChild) {
			autoChildParents.remove(releasedHandle);
			autoChildParentTracks.remove(releasedHandle);
		}
		if(released.kind() == WindowTakeoverPolicy.Kind.BIND) {
			applyTakeoverRestore(released, res.restoreHandle(), "Ctrl+方向键");
		} else {
			long prev = res.restoreHandle();
			if(prev != 0 && isLiveTakeoverTarget(prev)) {
				if(layoutManager != null) layoutManager.setCoreHandle(prev);
			} else if(layoutManager != null) {
				layoutManager.setCoreHandle(0);
			}
			WaylandCraftCommon.LOGGER.info("[takeover] Ctrl+方向键 释放核心接管 0x{} → 核心恢复 0x{}",
				Long.toHexString(releasedHandle), Long.toHexString(prev));
		}
		WindowDisplay releasedDisplay = displayForHandle(releasedHandle);
		boolean layoutActive = layoutManager != null && layoutManager.isEnabled() && layoutManager.isInitialized();
		ReplacementAnchor releasedAnchor = replacementAnchors.remove(releasedHandle);
		if(releasedDisplay != null) {
			if(layoutActive) {
				// 让被释放窗口退到恢复目标之后，恢复目标回到原槽位；被释放窗仍留在布局中可见。
				if(settings == null || !settings.getLayoutAutoJoin()) layoutManager.addHandle(releasedHandle);
				WindowDisplay restoreDisplay = displayForHandle(res.restoreHandle());
				if(restoreDisplay != null && layoutManager.containsOrdered(releasedDisplay)) {
					layoutManager.moveAfter(releasedDisplay, restoreDisplay);
				} else {
					moveDisplayInDirection(releasedDisplay, dir);
				}
			} else {
				if(res.restoreHandle() != 0 && releasedAnchor != null) {
					applyFreeReplacementChain(res.restoreHandle(), releasedAnchor);
				}
				moveDisplayInDirection(releasedDisplay, dir);
			}
		}
		return true;
	}

	/** 每帧对账：接管窗口关闭/消失/被隐藏时弹栈并恢复旧绑定/核心。 */
	private void reconcileTakeoverWindows() {
		if(takeovers.isEmpty()) return;
		for(WindowTakeoverPolicy.ReleaseResult res : takeovers.reconcile(this::isLiveTakeoverTarget)) {
			ReplacementAnchor anchor = replacementAnchors.remove(res.released().handle());
			boolean layoutActive = layoutManager != null && layoutManager.isEnabled() && layoutManager.isInitialized();
			if(res.wasTop()) {
				if(!layoutActive && res.restoreHandle() != 0 && anchor != null) {
					applyFreeReplacementChain(res.restoreHandle(), anchor);
				}
				applyTakeoverRestore(res.released(), res.restoreHandle(), "关闭");
			} else {
				if(!layoutActive && res.activeTop() != null && anchor != null) {
					applyFreeReplacementChain(res.activeTop().handle(), anchor);
				}
				if(dev.evvie.waylandcraft.utils.WcLogging.verbose()) {
					WaylandCraftCommon.LOGGER.info("[takeover] 中间接管窗口 0x{} 消失，链式修补（activeTop={}）",
						Long.toHexString(res.released().handle()),
						res.activeTop() != null ? "0x" + Long.toHexString(res.activeTop().handle()) : "none");
				}
			}
		}
		// 本地绑定接管：首次创建时新窗口 surface 可能尚未就绪导致 pointerCapture
		// 被优雅丢弃——后续 tick 在 surface 可用时补建，避免绑定态点击一直落到 hover。
		if(isLocalCaptureMode() && pointerCapture == null) {
			long takeoverHandle = takeovers.topBindTakeoverHandle();
			if(takeoverHandle != 0) {
				WindowDisplay takeoverDisplay = displayForHandle(takeoverHandle);
				if(takeoverDisplay != null && takeoverDisplay.isValid()) {
					retargetPointerCaptureTo(takeoverDisplay, true);
				}
			}
		}
	}

	private static String windowDisplayLabel(WLCAbstractWindow w) {
		if(w instanceof WLCToplevel t) return getWindowName(t);
		return w != null ? w.getClass().getSimpleName() : "?";
	}

	/**
	 * v1.6.12：新 mapped toplevel 自动建显示并直接替换当前绑定/核心/父窗槽位：
	 * - 布局开启：插入到目标窗口之前（新窗占目标槽位，旧窗有序后移，全部保持可见）；
	 * - 布局关闭：新窗占目标基准位，旧窗及替换链依次垂直上移 0.4 格（全部可见）；
	 * - 键盘捕获中接管绑定，否则接管核心；目标不存在（首个窗口）按默认摆位并成为核心；
	 * - 模板等待窗口跳过接管位移，由模板恢复其坐标。
	 */
	private void processNewMappedWindows(@Nullable Camera camera) {
		if(bridge == null) return;
		if(!newWindowTrackingSeeded) seedNewWindowTracking();
		WLCToplevel[] mapped = mappedToplevelsThisTick();
		if(mapped == null || mapped.length == 0) return;
		for(WLCToplevel t : mapped) {
			if(t == null) continue;
			long handle = t.getHandle();
			if(!WindowTakeoverPolicy.isUnseenMappedHandle(handle, seenMappedHandles)) continue;
			seenMappedHandles.add(handle);
			if(localHiddenHandles.contains(handle)) continue;
			if(!isMappedSafe(t)) continue;

			boolean autoChild = autoChildHandles.contains(handle);
			WindowDisplay existing = getDisplay(t);
			if(existing != null && !autoChild) {
				// 模板恢复/已显示/显式 show：不是新窗口
				continue;
			}
			if(!autoChild && t.parentHandle != 0 && t.parentHandle != handle) {
				// 同帧新父+新子：updateAutoChildWindows 后父显示才出现 → 这里补 auto-child 归类
				WLCToplevel parent = bridge.getToplevel(t.parentHandle);
				WindowDisplay parentDisplay = parent != null ? getDisplay(parent) : null;
				if(parent != null && parentDisplay != null) {
					existing = createOrPlaceAutoChild(t, parent, parentDisplay);
					autoChild = existing != null;
				}
			}

			// 模板永久应用等待中的窗口：不参与新窗替换/接管，由模板 tick 放回保存坐标
			if(t.appID != null && templateManager != null && templateManager.isPendingWindow(t.appID)) {
				WindowDisplay tplDisplay = existing != null ? existing : getOrCreateDisplay(t);
				if(existing == null) placeNewLocalDisplay(tplDisplay, t, camera);
				if(dev.evvie.waylandcraft.utils.WcLogging.verbose()) {
					WaylandCraftCommon.LOGGER.info("[takeover] 模板窗口 \"{}\" (0x{}) 跳过新窗接管，保留模板坐标",
						getWindowName(t), Long.toHexString(handle));
				}
				continue;
			}

			WindowDisplay display = existing != null ? existing : getOrCreateDisplay(t);
			boolean captureActive = isLocalKeyboardCaptureActive();
			WindowDisplay bound = captureActive ? boundDisplayTarget() : null;
			WindowDisplay core = layoutManager != null ? findCoreDisplay() : null;
			WindowDisplay target = chooseNewWindowTarget(t, autoChild, captureActive, bound, core);
			boolean layoutActive = layoutManager != null && layoutManager.isEnabled() && layoutManager.isInitialized();
			boolean willJoinLayout = layoutActive && (settings == null || settings.getLayoutAutoJoin()
					|| layoutManager.containsHandle(handle));

			if(willJoinLayout) {
				if(target != null && target != display) {
					display.rotateToYawDegrees(target.yawDegrees());
					display.updateGeometry();
					display.pivot = target.pivot;
				} else {
					display.rotateToYawDegrees(settings != null ? settings.getLayoutInitYaw() : 0);
					display.pivot = layoutManager.centerPos();
				}
				layoutManager.insertNewWindow(display, target);
			} else if(target == null && existing == null) {
				placeNewLocalDisplay(display, t, camera);
				if(!autoChild) autoChildHandles.remove(handle);
			}

			long previousCore = core != null && core.window != null ? core.window.getHandle() : 0;
			if(captureActive) {
				pushBindTakeover(t, display, bound != null ? bound : target);
			} else {
				// 新窗默认成为核心；关闭/释放后恢复旧核心（无核心时回退目标窗）
				if(previousCore == 0 && target != null && target.window != null) {
					previousCore = target.window.getHandle();
				}
				pushCoreTakeover(display, previousCore);
			}

			if(!willJoinLayout && target != null && target != display) {
				ReplacementAnchor anchor = new ReplacementAnchor(target.pivot, target.yawDegrees());
				applyFreeReplacementChain(handle, anchor);
			}

			if(dev.evvie.waylandcraft.utils.WcLogging.verbose()) {
				WaylandCraftCommon.LOGGER.info("[takeover] 新窗口 \"{}\" (0x{}) 自动进入世界 kind={} target={} layout={} autoChild={}",
					getWindowName(t), Long.toHexString(handle), captureActive ? "BIND" : "CORE",
					target != null && target.window != null ? windowDisplayLabel(target.window) : "none",
					willJoinLayout, autoChild);
			}
		}
	}

	/** 任务2（/wl target core）用：设为核心并清理该句柄的 CORE 接管条目。 */
	public boolean setCoreWindowDisplay(@Nullable WindowDisplay display) {
		if(display == null || display.window == null || layoutManager == null) return false;
		long handle = display.window.getHandle();
		takeovers.remove(handle, WindowTakeoverPolicy.Kind.CORE);
		layoutManager.setCoreHandle(handle);
		display.updateGeometry();
		curvedCoreTickGen++;
		// 未处于键盘捕获时同步聚焦该窗口（捕获中不打断当前绑定焦点；下帧 ensureKeyboardFocus 仍以绑定为准）
		if(keyboardCaptureMode == KeyboardCaptureMode.NONE && sharedKeyboardCapture == null && bridge != null
				&& display.window instanceof WLCToplevel toplevel) {
			focusToplevelImmediately(toplevel, "target-core");
		}
		if(dev.evvie.waylandcraft.utils.WcLogging.verbose()) {
			WaylandCraftCommon.LOGGER.info("[target] 核心窗口设为 0x{} ({})", Long.toHexString(handle), windowDisplayLabel(display.window));
		}
		return true;
	}

	/** /wl select none / 清除核心指定：清 CORE 接管栈并让布局自动重选核心。 */
	public void clearCoreSelection() {
		if(takeovers != null) takeovers.clearKind(WindowTakeoverPolicy.Kind.CORE);
		if(layoutManager != null) layoutManager.setCoreHandle(0);
	}

	/** 任务2（/wl target bind / 总览确认）用：把本地绑定切到指定显示并进入真实桌面光标模式。 */
	public boolean bindKeyboardToDisplay(WindowDisplay display) {
		if(display == null || display.window == null) return false;
		if(!(display.window instanceof WLCToplevel toplevel)) return false;
		if(bridge == null) return false;
		// 清理 BIND 接管栈（被接管窗口成为普通窗口），核心栈保持
		List<WindowTakeoverPolicy.Entry> removedBind = takeovers.clearKind(WindowTakeoverPolicy.Kind.BIND);
		if(!removedBind.isEmpty() && dev.evvie.waylandcraft.utils.WcLogging.verbose()) {
			WaylandCraftCommon.LOGGER.info("[takeover] /wl bind 清除 {} 个 BIND 接管条目", removedBind.size());
		}
		if(keyboardCaptureMode == KeyboardCaptureMode.NONE) {
			KeyMapping.releaseAll();
			keyboardCaptureMode = KeyboardCaptureMode.CAPTURE;
			escExit.setCaptureActive(true);
			bridge.activateKeyboard();
		}
		// 已捕获：保持当前模式；统一重定向焦点 + 真实桌面指针（两种模式同一桌面体验）
		focusToplevelImmediately(toplevel, "bind-command");
		lastBoundWindowHandle = display.window != null ? display.window.getHandle() : lastBoundWindowHandle;
		initializeDesktopCursorMemory(display);
		ensureDisplayInViewForDesktop(display);
		if(isLocalCaptureMode()) {
			retargetPointerCaptureTo(display, true);
			localDesktopCursorActive = true;
			desktopBoundHandle = 0;
			desktopPointerOverWindow = false;
			syncNativeCursorMode();
		}
		return true;
	}

	// give 静默失败探测：记录句柄 + 5s（100 tick）倒计时，到点背包仍无该物品 → 判探测虚高
	private long giveVerifyHandle = -1;
	private int giveVerifyTicks = 0;

	/** 命令面在发出 give payload 后调用：安排一次"物品是否真的回来了"的回查。 */
	public void armGiveVerification(long toplevelHandle) {
		giveVerifyHandle = toplevelHandle;
		giveVerifyTicks = 100;
	}

	private void tickGiveVerification() {
		if(giveVerifyTicks <= 0) return;
		if(--giveVerifyTicks > 0) return;
		long handle = giveVerifyHandle;
		giveVerifyHandle = -1;
		if(handle < 0 || !serverHasMod || localDisplayOverride) return;
		// 只读背包（零写入）：真实 mod 服务端此时应已把物品同步回来
		if(!itemManager.hasWindowItemFor(handle)) {
			localDisplayOverride = true;
			WaylandCraftCommon.LOGGER.info("[servermod] give payload unanswered after 5s despite canSend=true - forcing local direct-display until rejoin");
			Minecraft.getInstance().getChatListener().handleSystemMessage(Component.literal("§eWaylandCraft: 服务端声称支持物品但 5 秒无回包（疑似代理/反作弊服协商噪声），本连接已切换本地直显——用 §e/wl place <handle>§e 摆位，重连会重新探测"), false);
			maybeShowLocalModeTutorial();
		}
	}

	private void updateServerModCapability() {
		if(Minecraft.getInstance().level == null) return;
		if(serverModCheckCountdown-- > 0) return;
		serverModCheckCountdown = 20; // 每秒复测一次：容忍配置期注册延迟/换服时序

		boolean has = net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking.canSend(
				dev.evvie.waylandcraft.network.ServerboundGiveItemsPayload.TYPE);
		if(has == serverHasMod) return;

		serverHasMod = has;
		WaylandCraftCommon.LOGGER.info("[servermod] server-side WaylandCraft {}", has ? "PRESENT - item system active" : "MISSING - local direct-display mode");
		if(!has) {
			Minecraft.getInstance().getChatListener().handleSystemMessage(Component.literal("§eWaylandCraft 本地模式：服务端未安装 mod。窗口以本地直显方式运行（可见/可拖/键盘鼠标交互正常）；物品持久化与多人共享需服务端安装 waylandcraft-server.jar"), false);
			// 教学聊天与上面这条合并呈现：仅本服首次进入本地模式时追加（每服一次，不刷屏）
			maybeShowLocalModeTutorial();
		}
	}

	/** 命令/共享入口的能力守卫：vanilla 服务端下给出明确错误而非静默失败 */
	public boolean requireServerMod(String feature) {
		if(LocalModePolicy.serverModFeatureAllowed(serverHasMod)) return true;
		Minecraft.getInstance().getChatListener().handleSystemMessage(Component.literal("§c✘ " + feature + "需要服务端安装 WaylandCraft mod（waylandcraft-server.jar）；当前为本地模式，该功能静默不可用"), false);
		return false;
	}

	// ===== ⑩ 显示模式解析（能力探测 × localItems 档 × 运行期自愈覆盖）=====

	/** 生效显示档：按服务器记忆优先于全局（/wl localitems 在世界内设置时写按服记录）。 */
	public String effectiveLocalItems() {
		String global = settings != null ? settings.getLocalItems() : LocalModePolicy.LOCAL_ITEMS_AUTO;
		Map<String, String> per = settings != null ? settings.localItemsByServer() : Map.of();
		return WindowPlacementMemory.resolveLocalItems(currentServerKey(), per, global);
	}

	/** 当前世界内窗口驱动模式（updateWorld/命令面共用；纯读，无副作用）。 */
	public WindowDisplayMode effectiveDisplayMode() {
		return LocalModePolicy.resolveDisplayMode(serverHasMod, effectiveLocalItems(), localDisplayOverride);
	}

	/** give 静默失败自愈触发后清掉运行期覆盖（/wl localitems 设置命令调用；重连也会自动清）。 */
	public void clearLocalDisplayOverride() {
		localDisplayOverride = false;
	}

	/**
	 * 当前服务器标识：多人=服务器 IP；单人=存档目录名（=经 sanitize 的世界名，
	 * 跨会话稳定，单人同理）；无法确定（标题界面等）→ ""（不做持久化）。
	 */
	public String currentServerKey() {
		Minecraft mc = Minecraft.getInstance();
		ServerData sd = mc.getCurrentServer();
		if(sd != null) {
			return WindowPlacementMemory.serverKey(sd.ip, null);
		}
		var integrated = mc.getSingleplayerServer();
		if(integrated != null) {
			try {
				String folder = integrated.getWorldPath(net.minecraft.world.level.storage.LevelResource.ROOT)
						.getFileName().toString();
				return WindowPlacementMemory.serverKey(null, folder);
			} catch(Exception ignored) {
				// 存档路径异常不应阻断游戏——退化为"无标识不持久化"
			}
		}
		return "";
	}

	/**
	 * handle → 记忆别名（标题 slug + 同名编号）。保存与恢复共用本方法对
	 * bridge.getToplevels() 的同一枚举顺序，编号才稳定；只在窗口新建/摆位
	 * 命令/断开时调用，不在每 tick 热路径。
	 */
	public Map<Long, String> memoryAliases() {
		Map<Long, String> out = new HashMap<Long, String>();
		if(bridge == null) return out;
		List<Long> handles = new ArrayList<Long>();
		List<String> titles = new ArrayList<String>();
		for(WLCToplevel t : bridge.getToplevels()) {
			handles.add(t.getHandle());
			titles.add(getWindowName(t));
		}
		return WindowPlacementMemory.memoryAliasesByHandle(handles, titles);
	}

	/** 记一个窗口的摆位并落盘（place/move/rotate/grab 命令与断开清理共用）。 */
	public void rememberPlacementFor(WindowDisplay d, WLCToplevel t) {
		if(settings == null || settingsManager == null || d == null || t == null) return;
		String key = currentServerKey();
		if(key.isEmpty()) return;
		String alias = memoryAliases().get(t.getHandle());
		if(alias == null) return;
		WindowPlacementMemory.remember(settings.localWindowPlacements(), key, alias,
				new WindowPlacementMemory.Placement(d.pivot.x, d.pivot.y, d.pivot.z, d.yawDegrees(), d.anchorDistance));
		settingsManager.writeSettings();
	}

	/** 断开/换服前把当前全部显示摆位写入按服记忆（单人存档同理）。 */
	public void saveAllLocalPlacements() {
		if(settings == null || settingsManager == null || bridge == null) return;
		String key = currentServerKey();
		if(key.isEmpty()) return;
		Map<Long, String> aliases = memoryAliases();
		boolean touched = false;
		for(WindowDisplay d : displays) {
			if(!(d.window instanceof WLCToplevel t)) continue;
			String alias = aliases.get(t.getHandle());
			if(alias == null) continue;
			WindowPlacementMemory.remember(settings.localWindowPlacements(), key, alias,
					new WindowPlacementMemory.Placement(d.pivot.x, d.pivot.y, d.pivot.z, d.yawDegrees(), d.anchorDistance));
			touched = true;
		}
		if(touched) settingsManager.writeSettings();
	}

	private WindowPlacementMemory.Placement lookupRememberedPlacement(WLCToplevel t) {
		if(settings == null) return null;
		String key = currentServerKey();
		if(key.isEmpty()) return null;
		String alias = memoryAliases().get(t.getHandle());
		if(alias == null) return null;
		return WindowPlacementMemory.lookup(settings.localWindowPlacements(), key, alias);
	}

	/** 首次（每服一次）进入本地直显模式的教学聊天；标记持久化在 settings。 */
	public void maybeShowLocalModeTutorial() {
		if(settings == null || settingsManager == null || bridge == null) return;
		if(effectiveDisplayMode() != WindowDisplayMode.LOCAL_DIRECT) return;
		String key = currentServerKey();
		if(key.isEmpty() || WindowPlacementMemory.isMarked(settings.localModeTutorialShown(), key)) return;
		var chat = Minecraft.getInstance().getChatListener();
		chat.handleSystemMessage(Component.literal("§e▬ WaylandCraft 本地直显模式（服务端无 mod，无需背包物品）▬"), false);
		chat.handleSystemMessage(Component.literal(" §e1) 启动：§f/wl launch <应用>"), false);
		chat.handleSystemMessage(Component.literal(" §e2) 摆位：§f窗口出现即自动进世界；§f/wl place <handle> [距离1-6] §e重摆到面前"), false);
		chat.handleSystemMessage(Component.literal(" §7（布局开启时以布局槽位为准，place 为临时偏移会被布局重排覆盖；位置/朝向按本服务器记忆，重进自动回位）"), false);
		chat.handleSystemMessage(Component.literal(" §e3) 交互：§7看向窗口按 §fG §7绑定键盘（ESC 连按退出）；按 §fB §7开窗口管理屏（TAB 切换窗口）"), false);
		chat.handleSystemMessage(Component.literal(" §7默认不碰背包物品（反作弊安全）。可信服可用 §f/wl localitems items §7启用客户端物品手感——反作弊服开启可能被判定刷物品，风险自负。"), false);
		WindowPlacementMemory.mark(settings.localModeTutorialShown(), key);
		settingsManager.writeSettings();
	}
		
	private void checkKeybinds(Minecraft minecraft) {
		if(keyOpenScreen.consumeClick()) {
			if(bridge == null) {
				minecraft.getChatListener().handleSystemMessage(Component.literal("WaylandCraft viewer-only mode: local window capture unavailable on this platform; you can still view shared windows"), false);
				return;
			}
			closeOverview();
			disableKeyboardCapture();
			pointerGrabs.releaseAll();
			minecraft.setScreen(new WindowManagerScreen(WaylandCraft.instance));
			return;
		}
		
		if(keyCaptureKeyboard.consumeClick()) {
			// G 键：绑定窗口（enableKeyboardCapture(false)）——真实桌面鼠标、视角冻结、逐窗独立光标。
			// 共享窗口 hover 时（含手机端 viewer-only）也能进入键盘捕获；无窗口可绑定时提示
			if(bridge == null && hoveredSharedDisplay == null) {
				minecraft.getChatListener().handleSystemMessage(Component.literal("WaylandCraft: 没有可捕获的共享窗口（对准一个共享窗口再按）"), false);
				return;
			}
			enableKeyboardCapture(false);
			return;
		}
		
		if(keyToggleCursor.consumeClick()) {
			if(settingsManager == null) return;
			boolean hide = !settings.getHideCursor();
			settingsManager.setBooleanSetting(WaylandCraftSettings.HIDE_CURSOR, hide);
			minecraft.getChatListener().handleSystemMessage(Component.literal("WaylandCraft: 鼠标隐藏已" + (hide ? "开启" : "关闭")), false);
			return;
		}
	}
	
	private void onClientJoin(ClientPacketListener listener, PacketSender sender, Minecraft minecraft) {
		if(bridge == null) {
			// Native library unavailable (e.g. Android launcher, Windows, macOS):
			// never pretend the compositor is running and never dereference the
			// null bridge. The mod stays in viewer-only mode — shared windows
			// (SharedWindowClientHandler) still render; local window features stay inert.
			minecraft.getChatListener().handleSystemMessage(Component.literal("WaylandCraft viewer-only mode: local window capture unavailable on this platform; you can still view shared windows"), false);
			return;
		}
		minecraft.getChatListener().handleSystemMessage(Component.literal("Wayland compositor running on " + waylandSocket), false);
		// v1.6.12：窗口/接管栈/布局/auto-child/隐藏状态跨世界保留（退出世界时未销毁），
		// 仅把当前已有句柄播种为“旧窗口”，避免重新进入时被再次当作新窗接管。
		seedNewWindowTracking();
		autoLaunchManager.onWorldJoin(this);
		// 换服立即重探能力（运行期直显覆盖/回查按连接重置；窗口状态不动）
		serverModCheckCountdown = 0;
		localDisplayOverride = false;
		giveVerifyTicks = 0;
		giveVerifyHandle = -1;
		updateServerModCapability();
		if(effectiveDisplayMode() == WindowDisplayMode.ITEM) {
			if(serverHasMod) itemManager.giveItemsIfMissing(bridge.getMappedToplevels());
			else itemManager.giveItemsLocallyIfMissing(bridge.getMappedToplevels());
		}
		// 同一进程重进同一 vanilla 服不会发生 serverHasMod 翻转，join 路径必须
		// 自己负责教学触发（内部按 serverKey 去重，每服一次）
		maybeShowLocalModeTutorial();
	}
	
	private void onClientDisconnect(ClientPacketListener listener, Minecraft minecraft) {
		dev.evvie.waylandcraft.utils.ShutdownTrace.stage(10, "onClientDisconnect 进入 listener="
				+ (listener == null ? "null" : listener.getClass().getSimpleName())
				+ " displays=" + displays.size());
		// v1.6.12：退出世界不再清 displays/不杀应用树——只要 MC 进程存活，窗口/应用保持。
		// 摆位照常落盘（进入世界时按服记忆/布局恢复）。
		saveAllLocalPlacements();
		dev.evvie.waylandcraft.utils.ShutdownTrace.stage(11, "摆位已落盘（displays 保持 " + displays.size() + "，应用会话保留）");
		// 退出键盘/指针捕获（界面可正常操作）；同时清理 BIND 接管条目，窗口保持可见。
		overviewOpen = false;
		overviewHandle = 0;
		superDown = false;
		superChordUsed = false;
		superGestureScrolled = false;
		superScrollQuickSwitch = false;
		desktopBoundHandle = 0;
		desktopPointerOverWindow = false;
		disableKeyboardCapture();
		hoveredDisplay = null;
		hoveredSharedDisplay = null;
		lastHoverMotionSurface = null;
		lastFocusedToplevel = null;
		itemManager.reset();
		// 注意：localHiddenHandles / autoChildHandles / takeovers / 布局排序均保留，
		// 以便回到世界或进入其他存档时原样恢复窗口（菜单界面不绘制窗口，保持原版画面）。
		dev.evvie.waylandcraft.utils.ShutdownTrace.stage(12, "键盘/指针捕获已解除，hover/焦点缓存已清（displays=" + displays.size() + "）");
		// v1.6.12：不再在断线时终止收养应用树；仅在 JVM 退出（shutdown hook，native 侧
		// installShutdownHookOnce 已装）时清理。autoLaunch 待发队列停止即可。
		autoLaunchManager.onWorldDisconnect();
		dev.evvie.waylandcraft.utils.ShutdownTrace.stage(13, "断线收尾完成：窗口与应用保持，等待重新进入世界");
	}

	@Nullable
	public static WLCToplevel getToplevel(ItemStack item) {
		if(item == null) return null;
		if(WaylandCraft.instance == null || WaylandCraft.instance.bridge == null) return null;
		
		WindowHandle data = item.get(WindowItem.WINDOW_HANDLE);
		if(data == null) return null;
		if(!data.matchesPlayer(Minecraft.getInstance().player)) return null;
		
		return WaylandCraft.instance.bridge.getToplevel(data.handle());
	}

	private void addWindowItemTooltip(ItemStack itemStack, TooltipContext ctx, TooltipFlag flag, List<Component> list) {
		WindowHandle handle = itemStack.get(WindowItem.WINDOW_HANDLE);
		if(handle != null) {
			String text = "Handle 0x" + Long.toHexString(handle.handle());
			Component component = Component
					.literal(text)
					.withStyle(ChatFormatting.GRAY);
			list.add(component);
			String owner = "Owner " + handle.player();
			component = Component
					.literal(owner)
					.withStyle(ChatFormatting.GRAY);
			list.add(component);
		}
	}
	
	// v1.6.6：每帧同步新窗口默认尺寸的缓存（哨兵 -1 保证首帧即使 (0,0) 也下发一次）
	private int lastDefaultWindowWidth = -1;
	private int lastDefaultWindowHeight = -1;

	/**
	 * v1.6.7：统一关闭入口（命令共用）。
	 * 真实 toplevel → 请求合成器发送 xdg_toplevel.close（优雅关闭）。
	 */
	public boolean closeWindowDisplay(@Nullable WindowDisplay d) {
		if(d == null) return false;
		if(d.window instanceof WLCToplevel toplevel && bridge != null) {
			bridge.closeToplevel(toplevel);
			return true;
		}
		return false;
	}

	/** v1.6.7：关闭当前悬停的窗口，否则关闭键盘绑定（最近聚焦）的窗口。 */
	public boolean closeHoveredOrBoundWindow() {
		WindowDisplay target = null;
		if(hoveredDisplay != null && hoveredDisplay.dist >= 0) {
			target = hoveredDisplay.target;
		}
		if(target == null && keyboardCaptureMode != KeyboardCaptureMode.NONE) {
			if(lastFocusedToplevel != null) {
				target = getDisplay(lastFocusedToplevel);
			}
			if(target == null && bridge != null) {
				WLCToplevel recent = bridge.getMostRecentFocus();
				if(recent != null) target = getDisplay(recent);
			}
		}
		if(target == null) return false;
		return closeWindowDisplay(target);
	}

	private void updateDisplayRequests() {
		// Hide all windows that were minimized and unset minimize requested state
		// 钉住的窗口（pinnedToplevel）不受 minimize 影响，保持在世界中显示
		displays.removeIf((w) -> w.window instanceof WLCToplevel && ((WLCToplevel) w.window) != pinnedToplevel && ((WLCToplevel) w.window).requests.minimize);
		Stream.of(toplevelsThisTick()).forEach((t) -> t.requests.minimize = false);

		// Handle any maximize or unmaximize requests
		for(WLCToplevel toplevel : mappedToplevelsThisTick()) {
			if(toplevel.requests.maximize && toplevel.requests.unmaximize) {
				// Both requests shouldn't happen at the same time
				toplevel.restoreGeometry = null;
			}
			else if(toplevel.requests.maximize) {
				// Maximize toplevel and store its old geometry
				toplevel.restoreGeometry = toplevel.geometry;
				bridge.maximizeToplevel(toplevel);
			}
			else if(toplevel.requests.unmaximize) {
				// Unmaximize toplevel and attempt to restore old geometry
				SurfaceGeometry newGeometry = toplevel.restoreGeometry;
				if(newGeometry == null) newGeometry = toplevel.geometry;
				
				// resizeToplevel also unsets the maximize flag
				bridge.resizeToplevel(toplevel, newGeometry.width(), newGeometry.height());
				toplevel.restoreGeometry = null;
			}
			
			toplevel.requests.maximize = toplevel.requests.unmaximize = false;
		}
		
		// Handle any fullscreen or unfullscreen requests
		for(WLCToplevel toplevel : toplevelsThisTick()) {
			if(toplevel.requests.fullscreen && toplevel.requests.unfullscreen) {
				// Both requests shouldn't happen at the same time
				toplevel.restoreGeometry = null;
			}
			else if(toplevel.requests.fullscreen) {
				// Fullscreen toplevel and store its old geometry
				toplevel.restoreGeometry = toplevel.geometry;
				bridge.fullscreenToplevel(toplevel);
			}
			else if(toplevel.requests.unfullscreen) {
				// Unfullscreen toplevel and attempt to restore old geometry
				SurfaceGeometry newGeometry = toplevel.restoreGeometry;
				if(newGeometry == null) newGeometry = toplevel.geometry;
				
				// resizeToplevel also unsets the fullscreen flag
				bridge.resizeToplevel(toplevel, newGeometry.width(), newGeometry.height());
				toplevel.restoreGeometry = null;
			}
			
			toplevel.requests.fullscreen = toplevel.requests.unfullscreen = false;
		}
		
		Integer moveRequest = bridge.checkMoveRequest();
		if(moveRequest != null) {
			ImplicitGrab implicit = pointerGrabs.dropImplicitMatching(moveRequest.intValue());
			if(implicit != null) {
				// The serial matched an active implicit grab
				pointerGrabs.startExclusive(new MoveGrab(implicit));
			}
		}
		
		ResizeRequest resizeRequest = bridge.checkResizeRequest();
		if(resizeRequest != null) {
			ImplicitGrab implicit = pointerGrabs.dropImplicitMatching(resizeRequest.serial());
			if(implicit != null) {
				// The serial matched an active implicit grab
				pointerGrabs.startExclusive(new ResizeGrab(implicit, resizeRequest.edges()));
			}
		}
		
		Integer dndRequest = bridge.checkDndRequest();
		if(dndRequest != null) {
			ImplicitGrab implicit = pointerGrabs.dropImplicitMatching(dndRequest);
			if(implicit != null) {
				WaylandCraftCommon.LOGGER.info("DND STARTED");
				// The serial matched an active implicit grab
				pointerGrabs.startExclusive(new DNDGrab(implicit));
			}
			else {
				// Couldn't match implicit grab, have to cancel dnd
				WaylandCraftCommon.LOGGER.info("drag and drop did not match implicit grab");
				bridge.dndCancel();
			}
		}
	}
	
	/**
	 * v1.6.4 任务1：每帧同步 output 尺寸。
	 *  - settings.globalResolution = auto（显式回退档）→ 目标 = MC 窗口 framebuffer
	 *    尺寸，与旧实现逐值等价（仅尺寸不一致才 resizeOutput/setOutputBounds）。
	 *  - 显式档（WxH，v1.6.5 出厂默认 1024x648）→ 目标恒为全局 (gw,gh)
	 *    （MC 窗口变化不影响）；同时非 WindowManagerScreen 时 bounds 也跟随全局，
	 *    使 maximize 与全屏/输出一致。
	 */
	private void updateOutputSize(boolean inWMScreen) {
		int windowWidth = Minecraft.getInstance().getWindow().getWidth();
		int windowHeight = Minecraft.getInstance().getWindow().getHeight();
		String globalSetting = settings != null ? settings.getGlobalResolution() : WindowSizePolicy.AUTO;
		WindowSizePolicy.Resolution target = WindowSizePolicy.resolveOutputTarget(globalSetting, windowWidth, windowHeight);
		int outputWidth = target.width();
		int outputHeight = target.height();
		boolean explicit = WindowSizePolicy.isExplicit(globalSetting);
		
		Size size = bridge.getOutputSize();
		boolean sizeChanged = size.width() != outputWidth || size.height() != outputHeight;
		if(sizeChanged) {
			bridge.resizeOutput(outputWidth, outputHeight);
			if(!inWMScreen) bridge.setOutputBounds(outputWidth, outputHeight);
		}
		// v1.6.6：显式全局分辨率作为新窗口默认尺寸下发（native set_default_window_size）；
		// auto 档发 (0,0) 清除、回到跟随 output 的旧行为。缓存值变化才发（首帧哨兵 -1
		// 保证 (0,0) 也会下发一次）。
		int defaultWidth = explicit ? outputWidth : 0;
		int defaultHeight = explicit ? outputHeight : 0;
		if(lastDefaultWindowWidth != defaultWidth || lastDefaultWindowHeight != defaultHeight) {
			lastDefaultWindowWidth = defaultWidth;
			lastDefaultWindowHeight = defaultHeight;
			bridge.setDefaultWindowSize(defaultWidth, defaultHeight);
		}
		// 显式全局档：离开窗口管理屏或首次进入时补设 bounds（尺寸未变也不漏），
		// 让 maximize 尺寸与全局分辨率一致；auto 档不追加调用，保持旧行为逐值不变。
		if(!inWMScreen && !sizeChanged && explicit) {
			Size bounds = bridge.getOutputBounds();
			if(bounds.width() != outputWidth || bounds.height() != outputHeight) {
				bridge.setOutputBounds(outputWidth, outputHeight);
			}
		}
	}

	/**
	 * v1.6.4 任务2：xdg_toplevel 子窗口自动展示 + 父窗刚性跟随。
	 *
	 * <p>首次识别：父 toplevel 存在且有 WindowDisplay、子窗口已 mapped、未被
	 * 用户隐藏、此前未判过 → 建 display 并按设置 childWindowPlacement
	 * （above|left|right|auto，默认 above 父窗正上方；overlay 为兼容别名同 above
	 * 垂直堆叠 0.40 格间距）摆在父窗对应位置（朝向复制父窗，纯函数公式见
	 * ChildWindowPolicy.placeChild：尺寸按像素→世界方块 width*pxScale*viewScale
	 * 换算；above 沿世界 +Y 抬升不受曲面影响，left/right 同高度并附加父窗曲面
	 * 矢高安全余量），加入 autoChildHandles（同时让同帧 ITEM 发物品过滤掉它）；
	 * 父窗无显示/已关闭则不做 auto-child，回退既有发物品行为。
	 * 已经被 /wl hide 的 auto-child 不再重建（尊重隐藏）。设置只影响新子窗，
	 * 已存在子窗不会因改设置瞬移；同父多子窗按 siblingIndex 逐层错开。
	 *
	 * <p>跟随：记录每子窗上次父窗 pivot/yaw；父窗变化时把刚性 delta 施加到子
	 * 窗 pivot/yaw（ChildWindowPolicy.followParent），只动 pivot/yaw、不改
	 * anchorDistance；用户单独拖拽子窗后的相对偏移自然保留（= 用户覆写摆位）。
	 * 子/父 display 暂缺（隐藏/最小化/未显示）时清跟随记录，重新出现从当前父姿态
	 * 起跟，不瞬移。曲面兼容：只依赖 anchor 的 pivot/yaw 与世界方块尺寸，不读
	 * 弧面渲染顶点、不关闭曲面、不改 selectCurvedCore；子窗 hover/捕获成为曲面
	 * 核心时走既有 ArcFrame 共享管线。
	 */
	private void updateAutoChildWindows() {
		// 1) 首次识别 auto-child
		for(WLCToplevel child : mappedToplevelsThisTick()) {
			long handle = child.getHandle();
			if(handle == 0 || autoChildHandles.contains(handle)) continue;
			WLCToplevel parent = child.parentHandle != 0 ? bridge.getToplevel(child.parentHandle) : null;
			ChildWindowPolicy.Candidate candidate = new ChildWindowPolicy.Candidate(
					handle,
					child.parentHandle,
					parent != null,
					parent != null && hasDisplayFor(parent),
					isMappedSafe(child),
					false,
					localHiddenHandles.contains(handle));
			if(!ChildWindowPolicy.shouldAutoCreateChild(candidate)) continue;
			WindowDisplay parentDisplay = parent != null ? getDisplay(parent) : null;
			if(parentDisplay == null) continue; // 判定已要求 parentHasDisplay，防御性判空
			createOrPlaceAutoChild(child, parent, parentDisplay);
		}
		// 2) 已有 auto-child 跟随父窗刚性 delta
		for(Long boxed : new ArrayList<Long>(autoChildHandles)) {
			long handle = boxed != null ? boxed : 0L;
			if(handle == 0) continue;
			WLCToplevel child = bridge.getToplevel(handle);
			WindowDisplay childDisplay = child != null ? getDisplay(child) : null;
			if(childDisplay == null) {
				autoChildParentTracks.remove(handle);
				continue;
			}
			WLCToplevel parent = child.parentHandle != 0 ? bridge.getToplevel(child.parentHandle) : null;
			WindowDisplay parentDisplay = parent != null ? getDisplay(parent) : null;
			if(parentDisplay == null) {
				autoChildParentTracks.remove(handle);
				continue;
			}
			double parentYaw = parentDisplay.yawDegrees();
			ChildWindowPolicy.ParentTrack track = autoChildParentTracks.get(handle);
			if(track == null || track.parentHandle() != child.parentHandle) {
				autoChildParentTracks.put(handle, new ChildWindowPolicy.ParentTrack(
						child.parentHandle, parentDisplay.pivot, parentYaw));
				continue;
			}
			// v1.6.12：子窗改为直接替换父窗槽位（有序移位），不再刚性跟随父窗位移；
			// 布局/替换链负责位置，这里只刷新跟踪记录。
			autoChildParentTracks.put(handle, new ChildWindowPolicy.ParentTrack(
					child.parentHandle, parentDisplay.pivot, parentYaw));
		}
	}

	/** 首次识别 auto-child 的公共实现（updateAutoChildWindows 与同帧新父+新子补判共用）。 */
	private @Nullable WindowDisplay createOrPlaceAutoChild(WLCToplevel child, @Nullable WLCToplevel parent, WindowDisplay parentDisplay) {
		if(child == null || parentDisplay == null) return null;
		long handle = child.getHandle();
		if(handle == 0) return null;
		WindowDisplay childDisplay = getOrCreateDisplay(child);
		childDisplay.rotateToYawDegrees(parentDisplay.yawDegrees());
		childDisplay.pivot = parentDisplay.pivot;
		childDisplay.clampVertical();
		autoChildHandles.add(handle);
		autoChildParents.put(handle, child.parentHandle);
		autoChildParentTracks.put(handle, new ChildWindowPolicy.ParentTrack(
				child.parentHandle, parentDisplay.pivot, parentDisplay.yawDegrees()));
		if(dev.evvie.waylandcraft.utils.WcLogging.verbose()) {
			WaylandCraftCommon.LOGGER.info("[auto-child] 子窗口 \"{}\" (0x{}) 已识别（主窗口 \"{}\" 0x{}；v1.6.12 直接替换主窗槽位、有序移位，不发 WindowItem）",
					getWindowName(child), Long.toHexString(handle),
					parent != null ? getWindowName(parent) : "?", Long.toHexString(child.parentHandle));
		}
		return childDisplay;
	}
	
	public @Nullable WindowDisplay getDisplay(WLCAbstractWindow window) {
		return displays.stream().filter((w) -> w.window == window).findAny().orElse(null);
	}
	
	public WindowDisplay getOrCreateDisplay(WLCAbstractWindow window) {
		WindowDisplay display = getDisplay(window);
		if(display != null) return display;
		
		display = new WindowDisplay(window);
		displays.add(display);
		
		return display;
	}

	/**
	 * v1.6.7（用户项 3：100% 遵守分辨率）：每 tick 为显示计算逻辑目标尺寸。
	 * 常规 toplevel：/wl resize 首选（两维 >0）优先，否则显式全局分辨率
	 * （无 per-window 尺寸时），与 physical geometry 相同/auto/无效 → 0/0 清除；
	 * 非 toplevel 一律清除（永不覆盖）。实际缩放/命中换算在
	 * WindowDisplay 内完成。
	 */
	private void applyLogicalSize(WindowDisplay d) {
		if(!(d.window instanceof WLCToplevel toplevel)) {
			d.setLogicalSize(0, 0);
			return;
		}
		int geometryWidth = toplevel.geometry != null ? toplevel.geometry.width() : 0;
		int geometryHeight = toplevel.geometry != null ? toplevel.geometry.height() : 0;
		String globalResolution = settings != null ? settings.getGlobalResolution() : WindowSizePolicy.AUTO;
		WindowSizePolicy.Resolution target = WindowSizePolicy.resolveLogicalDisplaySize(
				toplevel.preferredWidth, toplevel.preferredHeight,
				globalResolution, geometryWidth, geometryHeight);
		if(target != null) {
			d.setLogicalSize(target.width(), target.height());
		}
		else {
			d.setLogicalSize(0, 0);
		}
	}
	
	public @Nullable WindowDisplay findCoreDisplay() {
		if(layoutManager == null) return null;
		long handle = layoutManager.getCoreHandle();
		for(WindowDisplay d : displays) {
			if(d.window != null && d.window.getHandle() == handle) return d;
		}
		return null;
	}
	
	public static String getWindowName(WLCToplevel toplevel) {
		return toplevel.title != null && !toplevel.title.isBlank() ? toplevel.title : "Unknown";
	}
	
	public boolean hasDisplayFor(WLCAbstractWindow window) {
		return getDisplay(window) != null;
	}
	
	public void disablePointerCapture() {
		if(pointerCapture == null) return;
		bridge.unlockPointer();
		pointerCapture = null;
	}
	
	/**
	 * 控制窗口时显示的光标。
	 * - pointerCapture 激活（窗口绑定模式）→ **强制隐藏**虚拟光标：鼠标事件全部
	 *   在绑定窗口内，专注游玩；被控应用自身渲染的光标在窗口画面里仍可见。
	 * - 仅 hover 未绑定 → 按 hideCursor 设置（H 键切换）决定显示窗口真实光标或隐藏。
	 * - 非窗口状态 → 返回 null（Minecraft 默认光标）。
	 */
	private CursorShape controlCursor() {
		if(sharedPointerCapture != null) return CursorShape.HIDE;
		if(pointerCapture != null) return CursorShape.HIDE;
		if(settings != null && settings.getHideCursor()) return CursorShape.HIDE;
		return bridge.getCursorShape();
	}
	
	// ═══ v1.6.15 真实桌面鼠标：绑定窗口独占、逐窗独立光标记忆 ═══

	/** 本地键盘绑定激活（不含共享窗口转发模式）。 */
	private boolean isLocalCaptureMode() {
		return keyboardCaptureMode != KeyboardCaptureMode.NONE && sharedKeyboardCapture == null;
	}

	/** J 隐藏限定鼠标模式（本地键盘+鼠标绑定 / HARD_CAPTURE）。 */
	private boolean isLocalJMode() {
		return keyboardCaptureMode == KeyboardCaptureMode.HARD_CAPTURE && sharedKeyboardCapture == null;
	}

	private boolean isLocalDesktopPointerMode() {
		if(overviewOpen || !isLocalCaptureMode()) return false;
		Minecraft mc = Minecraft.getInstance();
		if(mc == null || mc.screen != null || mc.level == null) return false;
		return pointerCapture != null || desktopBoundDisplay() != null;
	}

	/** 桌面绑定目标：顶层接管 → 最近焦点 → 核心 → 首个有效本地窗口。 */
	private @Nullable WindowDisplay desktopBoundDisplay() {
		WindowDisplay d = boundDisplayTarget();
		if(d != null && d.isValid() && d.window instanceof WLCToplevel) return d;
		if(!isLocalCaptureMode()) return null;
		if(bridge != null) {
			WLCToplevel recent = bridge.getMostToLeastRecentFocus()
					.filter((t) -> hasDisplayFor(t))
					.findFirst()
					.orElse(null);
			if(recent != null) {
				WindowDisplay rd = getDisplay(recent);
				if(rd != null && rd.isValid()) return rd;
			}
		}
		WindowDisplay core = findCoreDisplay();
		if(core != null && core.isValid()) return core;
		for(WindowDisplay cand : displays) {
			if(cand != null && cand.window instanceof WLCToplevel && cand.isValid()) return cand;
		}
		return null;
	}

	/** 上一个实际绑定窗口（退出绑定后仍作为准星双击换位目标；死亡则回退核心）。 */
	private @Nullable WindowDisplay lastBoundDisplay() {
		if(lastBoundWindowHandle == 0) return null;
		WindowDisplay d = displayForHandle(lastBoundWindowHandle);
		return d != null && d.isValid() ? d : null;
	}

	/** 交换两个窗口的布局槽位/世界姿态（位置互换；不直接改 coreHandle）。 */
	private void swapDisplayPositions(@Nullable WindowDisplay a, @Nullable WindowDisplay b) {
		if(a == null || b == null || a == b) return;
		if(layoutManager != null && layoutManager.isEnabled() && layoutManager.isInitialized()) {
			layoutManager.swapDisplays(a, b);
		}
		Vec3 pa = a.pivot;
		double ya = a.yawDegrees();
		a.rotateToYawDegrees(b.yawDegrees());
		a.pivot = b.pivot;
		b.rotateToYawDegrees(ya);
		b.pivot = pa;
		a.updateGeometry();
		b.updateGeometry();
		a.clampVertical();
		b.clampVertical();
	}

	/** 用真实屏幕光标射线选择一个非绑定/非排除的本地窗口（G 模式点击换窗用）。 */
	private @Nullable WindowDisplay pickDisplayAtScreenCursor(@Nullable Camera camera, @Nullable WindowDisplay exclude) {
		if(camera == null) return null;
		Minecraft mc = Minecraft.getInstance();
		Window win = mc.getWindow();
		double[] cx = new double[1];
		double[] cy = new double[1];
		GLFW.glfwGetCursorPos(win.handle(), cx, cy);
		Vec3 dir = WindowCursorMath.rayDirection(
				new Vec3(camera.forwardVector()), new Vec3(camera.upVector()), new Vec3(camera.leftVector()),
				cx[0], cy[0], win.getScreenWidth(), win.getScreenHeight(), camera.getFov());
		Vec3 pos = camera.position();
		WindowDisplay best = null;
		double bestDist = Double.POSITIVE_INFINITY;
		for(WindowDisplay d : displays) {
			if(d == null || d == exclude || !d.isValid() || !(d.window instanceof WLCToplevel)) continue;
			DisplayHitResult hit = d.intersect(pos, dir);
			if(hit == null || hit.isMiss()) continue;
			double dist = hit.position.distanceToSqr(pos);
			if(dist < bestDist) {
				best = d;
				bestDist = dist;
			}
		}
		return best;
	}

	/** G 模式点击其它窗口：把它与当前绑定窗口互换位置，并成为新的绑定+核心窗口。 */
	private void swapGClickedWindow(@Nullable WindowDisplay clicked) {
		if(clicked == null || clicked.window == null) return;
		WindowDisplay bound = desktopBoundDisplay();
		if(bound != null && bound != clicked) {
			swapDisplayPositions(clicked, bound);
		} else {
			WindowDisplay core = findCoreDisplay();
			if(core != null && core != clicked) swapDisplayPositions(clicked, core);
		}
		setCoreWindowDisplay(clicked);
		bindKeyboardToDisplay(clicked);
		lastBoundWindowHandle = clicked.window.getHandle();
		WaylandCraftCommon.LOGGER.info("[swap] G 模式点击换窗：{} 占据绑定/核心位置", windowDisplayLabel(clicked.window));
	}

	/** 未绑定模式准星双击：与上一个绑定窗口互换位置；没有则与核心窗口互换并设为核心。 */
	private void swapUnboundDoubleClick(@Nullable WindowDisplay clicked) {
		if(clicked == null || clicked.window == null) return;
		WindowDisplay target = lastBoundDisplay();
		if(target == clicked) target = null;
		if(target == null) {
			WindowDisplay core = findCoreDisplay();
			if(core != clicked) target = core;
		}
		if(target != null) {
			swapDisplayPositions(clicked, target);
		}
		setCoreWindowDisplay(clicked);
		if(bridge != null && clicked.window instanceof WLCToplevel t) {
			focusToplevelImmediately(t, "crosshair-double-click");
		}
		WaylandCraftCommon.LOGGER.info("[swap] 准星双击换位：{} <-> {}",
			windowDisplayLabel(clicked.window), target != null ? windowDisplayLabel(target.window) : "none");
	}

	/** Ctrl+方向键布局换窗后：本地捕获中自动把绑定/鼠标焦点切到新核心窗口。 */
	private void refreshBindingAfterCoreSwitch(@Nullable WindowDisplay newCore, String reason) {
		if(!isLocalCaptureMode() || newCore == null || newCore.window == null || !newCore.isValid()) return;
		WindowDisplay core = newCore;
		if(!core.window.isAlive()) return;
		bindKeyboardToDisplay(core);
		if(dev.evvie.waylandcraft.utils.WcLogging.verbose()) {
			WaylandCraftCommon.LOGGER.info("[swap] {} 自动更新绑定 -> {}", reason, windowDisplayLabel(core.window));
		}
	}

	/** 首次/新窗口进入绑定时初始化独立光标记忆（已有记忆则保留）。 */
	private void initializeDesktopCursorMemory(@Nullable WindowDisplay display) {
		if(display == null || display.window == null) return;
		long h = display.window.getHandle();
		double[] norm = {0.5, 0.5};
		if(hoveredDisplay != null && hoveredDisplay.dist >= 0 && hoveredDisplay.target == display) {
			norm = display.normalizedFromHit(hoveredDisplay);
		}
		desktopCursorMemory.putIfAbsent(h, new DesktopCursorMemory(norm[0], norm[1]));
	}

	/** 桌面鼠标切到不在视野内的窗口时，仅在这种情况下把玩家视角转向窗口中心。 */
	private void ensureDisplayInViewForDesktop(@Nullable WindowDisplay display) {
		if(display == null || display.window == null || bridge == null) return;
		Minecraft mc = Minecraft.getInstance();
		if(mc == null || mc.player == null || mc.level == null || mc.gameRenderer == null) return;
		Camera cam = mc.gameRenderer.getMainCamera();
		if(cam == null) return;
		Vec3 eye = cam.position();
		Vec3 to = display.pivot.subtract(eye);
		if(to.lengthSqr() < 1e-4) return;
		Vec3 fwd = new Vec3(cam.forwardVector());
		boolean facing = fwd.lengthSqr() > 1e-8 && fwd.normalize().dot(to.normalize()) > 0.1;
		Vec3 ndc = mc.gameRenderer.projectPointToScreen(display.pivot);
		boolean onScreen = facing && Double.isFinite(ndc.x) && Double.isFinite(ndc.y)
				&& Math.abs(ndc.x) <= 0.85 && Math.abs(ndc.y) <= 0.85;
		if(onScreen) return;
		float yaw = (float) WindowCursorMath.yawToLookAt(eye, display.pivot);
		float pitch = (float) Math.max(-89.0, Math.min(89.0, WindowCursorMath.pitchToLookAt(eye, display.pivot)));
		mc.player.setYRot(yaw);
		mc.player.setXRot(pitch);
		if(dev.evvie.waylandcraft.utils.WcLogging.verbose()) {
			WaylandCraftCommon.LOGGER.info("[desktop] 视角转向绑定窗口 yaw={} pitch={}", yaw, pitch);
		}
	}

	private double[] projectDisplayPointToScreen(WindowDisplay display, double u, double v) {
		Minecraft mc = Minecraft.getInstance();
		Window win = mc.getWindow();
		double w = Math.max(1, display.width());
		double h = Math.max(1, display.height());
		Vec3 world = display.localToWorld(u * w, v * h, 0.05);
		Vec3 ndc = mc.gameRenderer.projectPointToScreen(world);
		double sw = win.getScreenWidth();
		double sh = win.getScreenHeight();
		double[] out = WindowCursorMath.screenFromNdc(ndc.x, ndc.y, sw, sh);
		if(!Double.isFinite(out[0]) || !Double.isFinite(out[1])) {
			return new double[] { sw / 2.0, sh / 2.0 };
		}
		return out;
	}

	/** 把真实系统光标瞬移到该窗口独立记忆的位置（窗口内归一化点投影）。 */
	private void warpCursorToDisplayMemory(WindowDisplay display) {
		if(display == null || display.window == null) return;
		Minecraft mc = Minecraft.getInstance();
		if(mc == null || mc.getWindow() == null || mc.level == null) return;
		long h = display.window.getHandle();
		DesktopCursorMemory mem = desktopCursorMemory.getOrDefault(h, new DesktopCursorMemory(0.5, 0.5));
		double[] screen = projectDisplayPointToScreen(display, mem.u(), mem.v());
		Window win = mc.getWindow();
		double[] clamped = WindowCursorMath.clampToScreen(screen[0], screen[1], win.getScreenWidth(), win.getScreenHeight());
		GLFW.glfwSetCursorPos(win.handle(), clamped[0], clamped[1]);
	}

	/**
	 * 每帧绑定鼠标逻辑：
	 * - G（CAPTURE）：真实系统光标自由移动（可离开窗口），仅绑定窗口内注入指针；
	 *   光标在窗口上时按相机射线换算 surface-local 坐标。
	 * - J（HARD_CAPTURE）：隐藏并限定在窗口内（GLFW relative 模式），onMouseTurn 调整
	 *   每窗归一化虚拟光标坐标并钳制在窗口范围内，用 hitAtNormalized 注入。
	 */
	private void updateLocalDesktopPointer(Camera camera, long frame) {
		localDesktopCursorActive = true;
		Minecraft mc = Minecraft.getInstance();
		WindowDisplay display = desktopBoundDisplay();
		if(display == null || !display.isValid() || display.window == null || bridge == null) {
			desktopPointerOverWindow = false;
			this.cursorShape = CursorShape.HIDE;
			syncNativeCursorMode();
			return;
		}
		long handle = display.window.getHandle();
		boolean jMode = isLocalJMode();
		if(handle != desktopBoundHandle) {
			desktopBoundHandle = handle;
			desktopPointerOverWindow = false;
			lastDesktopMotionFrame = Long.MIN_VALUE;
			lastDesktopMotionMs = 0;
			lastDesktopMotionSurface = null;
			lastDesktopMotionX = Double.NaN;
			lastDesktopMotionY = Double.NaN;
			if(pointerCapture == null || pointerCapture.surface == null || !pointerCapture.surface.isAlive()) {
				retargetPointerCaptureTo(display, true);
			}
			if(jMode) {
				desktopCursorMemory.putIfAbsent(handle, new DesktopCursorMemory(0.5, 0.5));
				syncNativeCursorMode();
			} else {
				syncNativeCursorMode();
				warpCursorToDisplayMemory(display);
			}
		}
		if(jMode) {
			if(pointerCapture == null || pointerCapture.surface == null || !pointerCapture.surface.isAlive()) {
				retargetPointerCaptureTo(display, true);
			}
			if(pointerCapture != null && pointerCapture.relativeLocked) {
				// 应用申请指针锁：保留相对位移路径，光标同样隐藏、不能离开窗口。
				desktopPointerOverWindow = false;
				this.cursorShape = CursorShape.HIDE;
				syncNativeCursorMode();
				return;
			}
			DesktopCursorMemory mem = desktopCursorMemory.getOrDefault(handle, new DesktopCursorMemory(0.5, 0.5));
			double u = Math.max(0.002, Math.min(0.998, mem.u()));
			double v = Math.max(0.002, Math.min(0.998, mem.v()));
			if(u != mem.u() || v != mem.v()) {
				desktopCursorMemory.put(handle, new DesktopCursorMemory(u, v));
			}
			DisplayHitResult hit = display.hitAtNormalized(u, v);
			boolean over = hit != null && !hit.isMiss() && hit.surface != null
					&& hit.surface.isAlive() && hit.surfaceLocalRelative != null;
			desktopPointerOverWindow = over;
			if(over) {
				applyDesktopPointerHit(display, handle, hit, frame);
			}
			this.cursorShape = CursorShape.HIDE;
			syncNativeCursorMode();
			return;
		}
		// G 模式：真实系统光标自由移动（可离开窗口/屏幕上的任意窗口）
		if(pointerCapture != null && pointerCapture.relativeLocked) {
			// 兼容旧状态：CAPTURE 不应进入相对锁
			desktopPointerOverWindow = false;
			this.cursorShape = CursorShape.HIDE;
			syncNativeCursorMode();
			return;
		}
		Window win = mc.getWindow();
		double[] cx = new double[1];
		double[] cy = new double[1];
		GLFW.glfwGetCursorPos(win.handle(), cx, cy);
		Vec3 dir = WindowCursorMath.rayDirection(
				new Vec3(camera.forwardVector()), new Vec3(camera.upVector()), new Vec3(camera.leftVector()),
				cx[0], cy[0], win.getScreenWidth(), win.getScreenHeight(), camera.getFov());
		DisplayHitResult hit = display.intersect(camera.position(), dir);
		boolean over = hit != null && !hit.isMiss() && hit.surface != null
				&& hit.surface.isAlive() && hit.surfaceLocalRelative != null;
		desktopPointerOverWindow = over;
		if(over) {
			applyDesktopPointerHit(display, handle, hit, frame);
		}
		this.cursorShape = CursorShape.HIDE;
		syncNativeCursorMode();
	}

	/** 命中绑定窗口 → 更新 PointerCapture 目标 surface/坐标并注入 motion（按变化或心跳）。 */
	private void applyDesktopPointerHit(WindowDisplay display, long handle, DisplayHitResult hit, long frame) {
		if(hit == null || hit.isMiss() || hit.surface == null || !hit.surface.isAlive() || hit.surfaceLocalRelative == null) return;
		if(bridge == null) return;
		WLCSurface surface = hit.surface;
		Vec3 rel = hit.surfaceLocalRelative;
		boolean changed;
		if(pointerCapture == null) {
			pointerCapture = new PointerCapture(surface, rel.x, rel.y);
			changed = true;
		} else {
			changed = pointerCapture.surface != surface
					|| Math.abs(pointerCapture.x - rel.x) > 0.01
					|| Math.abs(pointerCapture.y - rel.y) > 0.01;
			pointerCapture.surface = surface;
			pointerCapture.x = rel.x;
			pointerCapture.y = rel.y;
		}
		double[] norm = display.normalizedFromHit(hit);
		desktopCursorMemory.put(handle, new DesktopCursorMemory(norm[0], norm[1]));
		long now = System.currentTimeMillis();
		if(changed || hoverRepeatSendNeeded(frame, lastDesktopMotionFrame,
				surface == lastDesktopMotionSurface && rel.x == lastDesktopMotionX && rel.y == lastDesktopMotionY,
				now, lastDesktopMotionMs, HOVER_HEARTBEAT_MS)) {
			bridge.sendMotionRefocus(surface, rel.x, rel.y);
			lastDesktopMotionFrame = frame;
			lastDesktopMotionMs = now;
			lastDesktopMotionSurface = surface;
			lastDesktopMotionX = rel.x;
			lastDesktopMotionY = rel.y;
		}
	}

	// ═══ v1.6.20 远端共享窗口控制：权限门、共享 G 自由光标、归一化 J 记忆、清理 ═══

	/** 纯函数（可单测）：共享窗口交互权限门（VIEW 不足，至少 INTERACT）。 */
	static boolean allowsSharedInteraction(@org.jetbrains.annotations.Nullable dev.evvie.waylandcraft.shared.WindowPermission permission) {
		return permission != null && permission.hasPermission(dev.evvie.waylandcraft.shared.WindowPermission.INTERACT);
	}

	/** 当前观众是否可控制该共享窗口（viewer 本地权限门，避免无权限时吞键/刷包）。 */
	public boolean canControlShared(@Nullable SharedWindowDisplay display) {
		return SharedWindowClientHandler.isRemoteControlEnabled()
			&& display != null && allowsSharedInteraction(display.getPermission());
	}

	/** 纯函数（可单测）：共享 J 归一化虚拟光标移动并钳制在窗口内 [0.002, 0.998]。 */
	static double clampSharedCursorNormalized(double value) {
		if(!Double.isFinite(value)) return 0.5;
		return Math.max(0.002, Math.min(0.998, value));
	}

	private void notifyNoSharedControl(SharedWindowDisplay display) {
		if(display == null || !SharedWindowClientHandler.isRemoteControlEnabled()) return;
		long now = System.currentTimeMillis();
		long handle = display.getWindowHandle();
		if(handle == lastNoSharedControlHintHandle && now - lastNoSharedControlHintMs < 2500) return;
		lastNoSharedControlHintHandle = handle;
		lastNoSharedControlHintMs = now;
		Minecraft mc = Minecraft.getInstance();
		if(mc != null && mc.getChatListener() != null) {
			mc.getChatListener().handleSystemMessage(Component.literal(
				"§c[WaylandCraft] 该共享窗口当前仅观看权限（需要房主执行 §f/wl share grant 0x"
					+ Long.toHexString(handle) + " <你> INTERACT§c 才能远程控制）"), false);
		}
	}

	private void sendSharedControlStart(SharedWindowDisplay display, double x, double y, boolean allowPointerLock) {
		if(display == null) return;
		SharedWindowClientHandler.sendInteraction(display.getWindowHandle(),
			SharedWindowInteractionPayload.InteractionType.CONTROL_START, x, y, allowPointerLock ? 1 : 0, 0);
	}

	private void sendSharedControlEnd(long handle, double x, double y) {
		if(handle == 0) return;
		SharedWindowClientHandler.sendInteraction(handle,
			SharedWindowInteractionPayload.InteractionType.CONTROL_END, x, y, 0, 0);
	}

	private DesktopCursorMemory sharedInitialMemory(SharedWindowDisplay display) {
		double w = Math.max(1.0, display.getWidth());
		double h = Math.max(1.0, display.getHeight());
		if(display == hoveredSharedDisplay) {
			return new DesktopCursorMemory(
				Math.max(0.0, Math.min(1.0, hoveredSharedX / w)),
				Math.max(0.0, Math.min(1.0, hoveredSharedY / h)));
		}
		return new DesktopCursorMemory(0.5, 0.5);
	}

	private boolean isSharedDesktopPointerMode() {
		if(sharedKeyboardCapture == null || keyboardCaptureMode != KeyboardCaptureMode.CAPTURE) return false;
		Minecraft mc = Minecraft.getInstance();
		return mc != null && mc.screen == null && mc.level != null;
	}

	private double[] projectSharedDisplayPointToScreen(SharedWindowDisplay display, double u, double v) {
		Minecraft mc = Minecraft.getInstance();
		Window win = mc.getWindow();
		double w = Math.max(1.0, display.getWidth());
		double h = Math.max(1.0, display.getHeight());
		Vec3 world = display.imagePixelToWorld(
			Math.max(0.0, Math.min(1.0, u)) * w,
			Math.max(0.0, Math.min(1.0, v)) * h);
		Vec3 ndc = mc.gameRenderer.projectPointToScreen(world);
		double sw = win.getScreenWidth();
		double sh = win.getScreenHeight();
		double[] out = WindowCursorMath.screenFromNdc(ndc.x, ndc.y, sw, sh);
		if(!Double.isFinite(out[0]) || !Double.isFinite(out[1])) {
			return new double[] { sw / 2.0, sh / 2.0 };
		}
		return out;
	}

	private void warpCursorToSharedDisplayMemory(SharedWindowDisplay display, DesktopCursorMemory mem) {
		Minecraft mc = Minecraft.getInstance();
		if(mc == null || mc.getWindow() == null || mc.level == null) return;
		double[] screen = projectSharedDisplayPointToScreen(display, mem.u(), mem.v());
		Window win = mc.getWindow();
		double[] clamped = WindowCursorMath.clampToScreen(screen[0], screen[1], win.getScreenWidth(), win.getScreenHeight());
		GLFW.glfwSetCursorPos(win.handle(), clamped[0], clamped[1]);
	}

	/**
	 * 共享窗口 G 自由光标每帧逻辑（与本地 G 对齐）：真实系统光标可见可离开
	 * 窗口，落在绑定共享窗口上时按相机射线换算图像坐标并转发 motion。
	 */
	private void updateSharedDesktopPointer(Camera camera, long frame) {
		sharedDesktopCursorActive = true;
		SharedWindowDisplay display = sharedKeyboardCapture;
		if(display == null || !display.isValid() || !canControlShared(display)) {
			if(sharedKeyboardCapture != null) {
				disableKeyboardCapture();
			}
			sharedDesktopPointerOverWindow = false;
			syncNativeCursorMode();
			return;
		}
		long handle = display.getWindowHandle();
		if(handle != sharedDesktopBoundHandle) {
			sharedDesktopBoundHandle = handle;
			sharedDesktopPointerOverWindow = false;
			lastSharedDesktopMotionFrame = Long.MIN_VALUE;
			lastSharedDesktopMotionMs = 0;
			lastSharedDesktopMotionX = Double.NaN;
			lastSharedDesktopMotionY = Double.NaN;
			DesktopCursorMemory mem = sharedCursorMemory.computeIfAbsent(handle, h -> new DesktopCursorMemory(0.5, 0.5));
			warpCursorToSharedDisplayMemory(display, mem);
			syncNativeCursorMode();
		}
		Window win = Minecraft.getInstance().getWindow();
		double[] cx = new double[1];
		double[] cy = new double[1];
		GLFW.glfwGetCursorPos(win.handle(), cx, cy);
		Vec3 dir = WindowCursorMath.rayDirection(
			new Vec3(camera.forwardVector()), new Vec3(camera.upVector()), new Vec3(camera.leftVector()),
			cx[0], cy[0], win.getScreenWidth(), win.getScreenHeight(), camera.getFov());
		SharedWindowDisplay.SharedHit hit = display.intersect(camera.position(), dir);
		int dw = display.getWidth();
		int dh = display.getHeight();
		boolean over = hit != null && hit.dist() >= 0 && hit.x() >= 0 && hit.y() >= 0
			&& (dw <= 0 || hit.x() <= dw) && (dh <= 0 || hit.y() <= dh);
		sharedDesktopPointerOverWindow = over;
		if(over) {
			sharedDesktopX = hit.x();
			sharedDesktopY = hit.y();
			double u = Math.max(0.0, Math.min(1.0, hit.x() / Math.max(1.0, dw)));
			double v = Math.max(0.0, Math.min(1.0, hit.y() / Math.max(1.0, dh)));
			sharedCursorMemory.put(handle, new DesktopCursorMemory(u, v));
			long now = System.currentTimeMillis();
			boolean changed = Math.abs(hit.x() - lastSharedDesktopMotionX) > 0.01
				|| Math.abs(hit.y() - lastSharedDesktopMotionY) > 0.01;
			if(changed || hoverRepeatSendNeeded(frame, lastSharedDesktopMotionFrame, true,
					now, lastSharedDesktopMotionMs, HOVER_HEARTBEAT_MS)) {
				SharedWindowClientHandler.sendInteraction(handle,
					SharedWindowInteractionPayload.InteractionType.MOUSE_MOVE, hit.x(), hit.y(), 0, 0);
				lastSharedDesktopMotionFrame = frame;
				lastSharedDesktopMotionMs = now;
				lastSharedDesktopMotionX = hit.x();
				lastSharedDesktopMotionY = hit.y();
			}
		}
		cursorShape = CursorShape.HIDE;
		syncNativeCursorMode();
	}

	private @Nullable SharedWindowDisplay pickSharedDisplayAtScreenCursor(Camera camera) {
		Minecraft mc = Minecraft.getInstance();
		if(mc == null || mc.getWindow() == null || camera == null) return null;
		Window win = mc.getWindow();
		double[] cx = new double[1];
		double[] cy = new double[1];
		GLFW.glfwGetCursorPos(win.handle(), cx, cy);
		Vec3 dir = WindowCursorMath.rayDirection(
			new Vec3(camera.forwardVector()), new Vec3(camera.upVector()), new Vec3(camera.leftVector()),
			cx[0], cy[0], win.getScreenWidth(), win.getScreenHeight(), camera.getFov());
		SharedWindowDisplay best = null;
		double bestDist = Double.POSITIVE_INFINITY;
		for(SharedWindowDisplay d : sharedDisplays) {
			if(d == null || !d.isValid() || !canControlShared(d)) continue;
			SharedWindowDisplay.SharedHit hit = d.intersect(camera.position(), dir);
			if(hit == null || hit.dist() < 0) continue;
			if(hit.dist() < bestDist) {
				bestDist = hit.dist();
				best = d;
			}
		}
		return best;
	}

	/**
	 * G 模式下点击其它共享窗口：切换远端控制对象（与本地 G 点击换窗体验对齐：
	 * 先释放旧窗仍按住的键/按钮，再把新窗口设为绑定；房间内窗口位置由房主决定不改）。
	 */
	private void switchSharedControlTo(@Nullable SharedWindowDisplay next) {
		if(next == null || !canControlShared(next)) return;
		if(sharedKeyboardCapture != null && sharedKeyboardCapture.getWindowHandle() == next.getWindowHandle()) return;
		long oldHandle = sharedKeyboardCapture != null ? sharedKeyboardCapture.getWindowHandle() : -1;
		double oldX = sharedPointerCapture != null ? sharedPointerCapture.x : sharedDesktopX;
		double oldY = sharedPointerCapture != null ? sharedPointerCapture.y : sharedDesktopY;
		releaseAllForwardedKeys(oldHandle);
		releaseAllSharedPointerButtons();
		releaseAllSharedDesktopButtons();
		if(oldHandle > 0) sendSharedControlEnd(oldHandle, oldX, oldY);
		sharedKeyboardCapture = next;
		long handle = next.getWindowHandle();
		sharedDesktopBoundHandle = 0;
		sharedDesktopPointerOverWindow = false;
		lastSharedDesktopMotionFrame = Long.MIN_VALUE;
		lastSharedDesktopMotionX = Double.NaN;
		lastSharedDesktopMotionY = Double.NaN;
		double startX, startY;
		if(keyboardCaptureMode == KeyboardCaptureMode.HARD_CAPTURE) {
			DesktopCursorMemory mem = sharedCursorMemory.computeIfAbsent(handle, h -> new DesktopCursorMemory(0.5, 0.5));
			startX = mem.u() * Math.max(1, next.getWidth());
			startY = mem.v() * Math.max(1, next.getHeight());
			sharedPointerCapture = new SharedPointerCapture(handle, next, startX, startY);
			sharedDesktopCursorActive = false;
		}
		else {
			sharedPointerCapture = null;
			sharedDesktopCursorActive = true;
			DesktopCursorMemory mem = sharedCursorMemory.computeIfAbsent(handle, h -> new DesktopCursorMemory(0.5, 0.5));
			sharedDesktopPressedButtons.clear();
			startX = mem.u() * Math.max(1, next.getWidth());
			startY = mem.v() * Math.max(1, next.getHeight());
		}
		hoveredSharedDisplay = null;
		lastSharedMouseHandle = -1;
		sendSharedControlStart(next, startX, startY, keyboardCaptureMode == KeyboardCaptureMode.HARD_CAPTURE);
		syncNativeCursorMode();
		WaylandCraftCommon.LOGGER.info("[remote] 切换远程控制窗口 -> 0x{} ({})",
			Long.toHexString(handle), next.getWindowTitle());
	}

	private void releaseAllSharedPointerButtons() {
		SharedPointerCapture cap = sharedPointerCapture;
		if(cap == null || cap.pressedButtons.isEmpty()) return;
		for(int b : new ArrayList<>(cap.pressedButtons)) {
			SharedWindowClientHandler.sendInteraction(cap.windowHandle,
				SharedWindowInteractionPayload.InteractionType.MOUSE_RELEASE,
				cap.x, cap.y, glfwButtonToX11(b), 0);
		}
		cap.pressedButtons.clear();
	}

	private void releaseAllSharedDesktopButtons() {
		if(sharedDesktopPressedButtons.isEmpty()) return;
		if(sharedKeyboardCapture != null) {
			long handle = sharedKeyboardCapture.getWindowHandle();
			for(int b : new ArrayList<>(sharedDesktopPressedButtons)) {
				SharedWindowClientHandler.sendInteraction(handle,
					SharedWindowInteractionPayload.InteractionType.MOUSE_RELEASE,
					sharedDesktopX, sharedDesktopY, glfwButtonToX11(b), 0);
			}
		}
		sharedDesktopPressedButtons.clear();
	}

	private void releaseHoverSharedButtons() {
		if(!sharedHoverPressedButtons.isEmpty() && sharedHoverButtonHandle >= 0) {
			for(int b : new ArrayList<>(sharedHoverPressedButtons)) {
				SharedWindowClientHandler.sendInteraction(sharedHoverButtonHandle,
					SharedWindowInteractionPayload.InteractionType.MOUSE_RELEASE,
					sharedHoverButtonX, sharedHoverButtonY, glfwButtonToX11(b), 0);
			}
		}
		sharedHoverPressedButtons.clear();
		sharedHoverButtonHandle = -1;
	}

	/** 共享窗口权限更新（allow/revoke）：失去 INTERACT 立即退出远程控制并释放按住输入。 */
	public void onSharedWindowPermissionChanged(long handle, dev.evvie.waylandcraft.shared.WindowPermission permission) {
		boolean canInteract = allowsSharedInteraction(permission);
		if(sharedKeyboardCapture != null && sharedKeyboardCapture.getWindowHandle() == handle && !canInteract) {
			disableKeyboardCapture();
		}
		if(sharedHoverButtonHandle == handle && !canInteract) {
			releaseHoverSharedButtons();
		}
		if(hoveredSharedDisplay != null && hoveredSharedDisplay.getWindowHandle() == handle) {
			hoveredSharedDisplay.setPermission(permission);
		}
	}

	/** 共享窗口被拆除/列表移除：若正被控制则退出控制并清状态。 */
	public void onSharedWindowRemoved(long handle) {
		if(sharedKeyboardCapture != null && sharedKeyboardCapture.getWindowHandle() == handle) {
			disableKeyboardCapture();
		}
		if(hoveredSharedDisplay != null && hoveredSharedDisplay.getWindowHandle() == handle) {
			hoveredSharedDisplay = null;
		}
		sharedCursorMemory.remove(handle);
		if(sharedHoverButtonHandle == handle) {
			sharedHoverPressedButtons.clear();
			sharedHoverButtonHandle = -1;
		}
	}

	/** 共享窗口列表刷新后重新对齐绑定/命中对象到新 SharedWindowDisplay 实例。 */
	public void onSharedDisplaysRebuilt() {
		if(sharedKeyboardCapture != null) {
			long h = sharedKeyboardCapture.getWindowHandle();
			SharedWindowDisplay fresh = null;
			for(SharedWindowDisplay d : sharedDisplays) {
				if(d != null && d.getWindowHandle() == h) { fresh = d; break; }
			}
			if(fresh == null || !canControlShared(fresh)) {
				disableKeyboardCapture();
			}
			else {
				sharedKeyboardCapture = fresh;
				if(sharedPointerCapture != null && sharedPointerCapture.windowHandle == h) {
					sharedPointerCapture.display = fresh;
				}
			}
		}
		if(hoveredSharedDisplay != null) {
			long h = hoveredSharedDisplay.getWindowHandle();
			SharedWindowDisplay fresh = null;
			for(SharedWindowDisplay d : sharedDisplays) {
				if(d != null && d.getWindowHandle() == h) { fresh = d; break; }
			}
			hoveredSharedDisplay = fresh;
		}
	}

	/** 按当前状态施加真实 OS 光标模式/形状；离开绑定/总览时把控制权还给 Minecraft。 */
	private void syncNativeCursorMode() {
		Minecraft mc = Minecraft.getInstance();
		if(mc == null || mc.getWindow() == null) return;
		CursorShape shape = desktopPointerOverWindow && bridge != null ? bridge.getCursorShape() : null;
		boolean hideCursorSetting = settings != null && settings.getHideCursor();
		boolean hidden = localDesktopCursorActive && desktopPointerOverWindow
				&& DesktopCursorPolicy.cursorHidden(shape, hideCursorSetting);
		boolean relative = localDesktopCursorActive && pointerCapture != null && pointerCapture.relativeLocked;
		boolean sharedBound = sharedKeyboardCapture != null && keyboardCaptureMode != KeyboardCaptureMode.NONE;
		// J 模式整体为隐藏限定鼠标（DISABLED 相对模式），即使应用未申请指针锁；
		// 共享 J 同理（v1.6.20 远端控制与本地 1:1）。共享 G 为自由可见系统光标。
		boolean confinedOrLocked = relative
				|| (localDesktopCursorActive && isLocalJMode())
				|| (sharedBound && keyboardCaptureMode == KeyboardCaptureMode.HARD_CAPTURE);
		boolean desktopOwned = localDesktopCursorActive || sharedDesktopCursorActive || sharedBound;
		boolean grabbed = mc.mouseHandler != null && mc.mouseHandler.isMouseGrabbed();
		DesktopCursorPolicy.GlfwCursorMode desired = DesktopCursorPolicy.desiredMode(
				overviewOpen, desktopOwned, confinedOrLocked, hidden, mc.screen != null, grabbed);
		applyGlfwCursorMode(mc, desired, shape);
	}

	private void applyGlfwCursorMode(Minecraft mc, DesktopCursorPolicy.GlfwCursorMode desired, @Nullable CursorShape shape) {
		Window win = mc.getWindow();
		long wh = win.handle();
		int target = switch(desired) {
			case NORMAL -> GLFW.GLFW_CURSOR_NORMAL;
			case HIDDEN -> GLFW.GLFW_CURSOR_HIDDEN;
			case DISABLED -> GLFW.GLFW_CURSOR_DISABLED;
		};
		int current = GLFW.glfwGetInputMode(wh, GLFW.GLFW_CURSOR);
		if(current != target) {
			if(target == GLFW.GLFW_CURSOR_DISABLED) {
				double cx = win.getScreenWidth() / 2.0;
				double cy = win.getScreenHeight() / 2.0;
				InputConstants.grabOrReleaseMouse(win, GLFW.GLFW_CURSOR_DISABLED, cx, cy);
				if(mc.mouseHandler != null) mc.mouseHandler.setIgnoreFirstMove();
			} else {
				GLFW.glfwSetInputMode(wh, GLFW.GLFW_CURSOR, target);
				if(current == GLFW.GLFW_CURSOR_DISABLED && mc.mouseHandler != null) {
					mc.mouseHandler.setIgnoreFirstMove();
				}
			}
		}
		boolean ours = overviewOpen || ((localDesktopCursorActive || sharedDesktopCursorActive)
				&& mc.screen == null && mc.level != null);
		if(ours && target == GLFW.GLFW_CURSOR_NORMAL) {
			DesktopCursorPolicy.PointerKind kind = overviewOpen
					? DesktopCursorPolicy.PointerKind.ARROW
					: DesktopCursorPolicy.pointerKind(shape);
			applyStandardCursor(wh, kind);
		} else if(appliedPointerKind != null) {
			GLFW.glfwSetCursor(wh, 0L);
			appliedPointerKind = null;
		}
	}

	private void applyStandardCursor(long windowHandle, DesktopCursorPolicy.PointerKind kind) {
		if(appliedPointerKind == kind) return;
		long cursor = 0L;
		if(kind != null && kind != DesktopCursorPolicy.PointerKind.ARROW) {
			Long cached = standardCursorHandles.get(kind);
			if(cached == null) {
				int glfwShape = switch(kind) {
					case IBEAM -> GLFW.GLFW_IBEAM_CURSOR;
					case HAND -> GLFW.GLFW_POINTING_HAND_CURSOR;
					case CROSSHAIR -> GLFW.GLFW_CROSSHAIR_CURSOR;
					case RESIZE_H -> GLFW.GLFW_RESIZE_EW_CURSOR;
					case RESIZE_V -> GLFW.GLFW_RESIZE_NS_CURSOR;
					case RESIZE_ALL -> GLFW.GLFW_RESIZE_ALL_CURSOR;
					case NOT_ALLOWED -> GLFW.GLFW_NOT_ALLOWED_CURSOR;
					default -> GLFW.GLFW_ARROW_CURSOR;
				};
				cached = GLFW.glfwCreateStandardCursor(glfwShape);
				standardCursorHandles.put(kind, cached);
			}
			cursor = cached != null ? cached : 0L;
		}
		GLFW.glfwSetCursor(windowHandle, cursor);
		appliedPointerKind = kind;
	}

	// ═══ v1.6.15 GNOME 风格窗口总览（Super/Win + 滚轮）═══

	public boolean isOverviewOpen() {
		return overviewOpen;
	}

	public boolean isLocalDesktopCursorActive() {
		return localDesktopCursorActive;
	}

	/** 总览候选窗口（有效本地 toplevel，创建顺序稳定）。 */
	public List<WindowDisplay> overviewDisplays() {
		List<WindowDisplay> out = new ArrayList<>();
		for(WindowDisplay d : displays) {
			if(d != null && d.isValid() && d.window instanceof WLCToplevel) out.add(d);
		}
		return out;
	}

	/** 当前选中索引；若句柄已消失按上次索引钳制并重绑定句柄。 */
	public int overviewSelectedIndex(List<WindowDisplay> items) {
		if(items == null || items.isEmpty()) return 0;
		for(int i = 0; i < items.size(); i++) {
			if(items.get(i).window != null && items.get(i).window.getHandle() == overviewHandle) {
				overviewLastIndex = i;
				return i;
			}
		}
		int idx = Math.max(0, Math.min(items.size() - 1, overviewLastIndex));
		overviewHandle = items.get(idx).window.getHandle();
		overviewLastIndex = idx;
		return idx;
	}

	private void openOverview() {
		Minecraft mc = Minecraft.getInstance();
		if(overviewOpen || mc == null || mc.level == null || mc.screen != null) return;
		List<WindowDisplay> items = overviewDisplays();
		if(items.isEmpty()) return;
		WindowDisplay target = desktopBoundDisplay();
		if(target == null) target = findCoreDisplay();
		if(target == null && lastFocusedToplevel != null) target = getDisplay(lastFocusedToplevel);
		if(target == null) target = items.get(0);
		int idx = 0;
		long h = target.window != null ? target.window.getHandle() : 0;
		for(int i = 0; i < items.size(); i++) {
			if(items.get(i).window != null && items.get(i).window.getHandle() == h) { idx = i; break; }
		}
		overviewOpen = true;
		overviewHandle = items.get(idx).window.getHandle();
		overviewLastIndex = idx;
		hoveredDisplay = null;
		hoveredSharedDisplay = null;
		cursorShape = CursorShape.HIDE;
		syncNativeCursorMode();
		WaylandCraftCommon.LOGGER.info("[overview] 打开：选中 {}/{} ({})", idx + 1, items.size(),
				windowDisplayLabel(items.get(idx).window));
	}

	private void closeOverview() {
		if(!overviewOpen) return;
		overviewOpen = false;
		overviewHandle = 0;
		desktopBoundHandle = 0;
		desktopPointerOverWindow = false;
		lastDesktopMotionFrame = Long.MIN_VALUE;
		lastDesktopMotionSurface = null;
		lastDesktopMotionX = Double.NaN;
		lastDesktopMotionY = Double.NaN;
		localDesktopCursorActive = isLocalCaptureMode();
		syncNativeCursorMode();
	}

	private void cycleOverview(int step) {
		if(!overviewOpen || step == 0) return;
		List<WindowDisplay> items = overviewDisplays();
		if(items.isEmpty()) return;
		int idx = overviewSelectedIndex(items);
		int next = WindowOverviewLayout.wrapIndex(idx, items.size(), step);
		overviewHandle = items.get(next).window.getHandle();
		overviewLastIndex = next;
	}

	/** 确认总览选中窗口：设为绑定目标（捕获中）并同步核心窗口。 */
	private void activateOverviewSelection() {
		List<WindowDisplay> items = overviewDisplays();
		if(items.isEmpty()) return;
		int idx = overviewSelectedIndex(items);
		WindowDisplay display = items.get(idx);
		if(display == null || display.window == null || display.window.getHandle() == 0) return;
		if(sharedKeyboardCapture != null) disableKeyboardCapture();
		if(isLocalCaptureMode()) {
			takeovers.clearKind(WindowTakeoverPolicy.Kind.BIND);
			bindKeyboardToDisplay(display);
			setCoreWindowDisplay(display);
		} else {
			setCoreWindowDisplay(display);
			if(bridge != null && display.window instanceof WLCToplevel t) {
				focusToplevelImmediately(t, "overview-confirm");
			}
		}
		WaylandCraftCommon.LOGGER.info("[overview] 确认窗口 {} ({})", idx + 1, windowDisplayLabel(display.window));
	}

	private static double overviewMouseGuiX() {
		Minecraft mc = Minecraft.getInstance();
		Window win = mc.getWindow();
		double[] x = new double[1];
		double[] y = new double[1];
		GLFW.glfwGetCursorPos(win.handle(), x, y);
		int sw = win.getScreenWidth();
		return sw > 0 ? x[0] * win.getGuiScaledWidth() / (double) sw : 0.0;
	}

	private static double overviewMouseGuiY() {
		Minecraft mc = Minecraft.getInstance();
		Window win = mc.getWindow();
		double[] x = new double[1];
		double[] y = new double[1];
		GLFW.glfwGetCursorPos(win.handle(), x, y);
		int sh = win.getScreenHeight();
		return sh > 0 ? y[0] * win.getGuiScaledHeight() / (double) sh : 0.0;
	}

	private boolean handleOverviewScroll(double scrollX, double scrollY) {
		Minecraft mc = Minecraft.getInstance();
		if(mc == null || mc.level == null || mc.screen != null) return false;
		boolean superKeyHeld = GLFW.glfwGetKey(mc.getWindow().handle(), GLFW.GLFW_KEY_LEFT_SUPER) == GLFW.GLFW_PRESS
				|| GLFW.glfwGetKey(mc.getWindow().handle(), GLFW.GLFW_KEY_RIGHT_SUPER) == GLFW.GLFW_PRESS;
		// 备用入口：宿主 GNOME 通常会把 Super 键抢占为宿主总览快捷键，导致游戏收不到 Win。
		// Alt+滚轮（不与 Ctrl+Alt+滚轮缩放冲突）同样打开/驱动游戏内总览。
		boolean altHeld = GLFW.glfwGetKey(mc.getWindow().handle(), GLFW.GLFW_KEY_LEFT_ALT) == GLFW.GLFW_PRESS
				|| GLFW.glfwGetKey(mc.getWindow().handle(), GLFW.GLFW_KEY_RIGHT_ALT) == GLFW.GLFW_PRESS;
		boolean ctrlHeld = GLFW.glfwGetKey(mc.getWindow().handle(), GLFW.GLFW_KEY_LEFT_CONTROL) == GLFW.GLFW_PRESS
				|| GLFW.glfwGetKey(mc.getWindow().handle(), GLFW.GLFW_KEY_RIGHT_CONTROL) == GLFW.GLFW_PRESS;
		boolean altNav = altHeld && !ctrlHeld;
		boolean superHeld = superDown || superKeyHeld || altNav;
		if(!overviewOpen && !superHeld) return false;
		if(superDown) {
			superChordUsed = true;
			superGestureScrolled = true;
		}
		if(!overviewOpen) {
			openOverview();
			if(overviewOpen) superScrollQuickSwitch = superDown;
		}
		if(overviewOpen) {
			int step = WindowOverviewLayout.stepForScroll(scrollX, scrollY);
			if(step != 0) cycleOverview(step);
		}
		return true;
	}

	private boolean handleOverviewClick(int button, int action) {
		if(action == GLFW.GLFW_RELEASE) {
			// 总览打开前若绑定窗口正按住鼠标键，释放事件仍须送达窗口，避免拖拽/选中卡住
			if(isLocalCaptureMode() && bridge != null && pointerCapture != null
					&& pointerCapture.surface != null && pointerCapture.surface.isAlive()
					&& pointerCapture.pressedButtons.contains(button)) {
				bridge.sendButton(0x110 + button, 0);
				pointerCapture.pressedButtons.remove(button);
			}
			return true;
		}
		if(button == GLFW.GLFW_MOUSE_BUTTON_RIGHT) {
			if(action == GLFW.GLFW_PRESS) closeOverview();
			return true;
		}
		if(button == GLFW.GLFW_MOUSE_BUTTON_LEFT) {
			if(action == GLFW.GLFW_PRESS) {
				Minecraft mc = Minecraft.getInstance();
				List<WindowDisplay> items = overviewDisplays();
				if(items.isEmpty()) {
					closeOverview();
					return true;
				}
				int idx = overviewSelectedIndex(items);
				int guiW = mc.getWindow().getGuiScaledWidth();
				int guiH = mc.getWindow().getGuiScaledHeight();
				double mx = overviewMouseGuiX();
				double my = overviewMouseGuiY();
				int hit = WindowOverviewLayout.hitThumbnail(guiW, guiH, mx, my, idx, items.size());
				if(hit >= 0) {
					overviewHandle = items.get(hit).window.getHandle();
					overviewLastIndex = hit;
					activateOverviewSelection();
					closeOverview();
					return true;
				}
				WindowDisplay sel = items.get(idx);
				Rect card = WindowOverviewLayout.mainCardRect(guiW, guiH, sel.overviewAspect());
				if(card.contains(mx, my)) {
					activateOverviewSelection();
				}
				closeOverview();
			}
			return true;
		}
		return true;
	}

	/**
	 * B5 纯函数（可单测）：hover 的 motion/focus 每帧重发是否需要照发。
	 * 输入全是原始值（对象身份由调用方折成 sameTarget），判定：
	 *  - 目标变化、或帧不连续（上一帧没走过这条发送路径——screen/捕获/leave/
	 *    grab 都会打断）→ 必须发（重新建立 enter）；
	 *  - 目标未变且帧连续 → 稳态，降级为每 heartbeatMs 一次心跳
	 *    （enter 若被外部打断，≤2s 自愈；较每帧重发降噪约 30–60 倍）；
	 *  - 同帧重复调用（hover 路径 + tick 焦点路径同目标）→ 天然被 curFrame
	 *    == lastFrame + 心跳未到挡下。
	 * lastFrame=Long.MIN_VALUE 初始值：curFrame-1 不会误撞（seq 从 1 起）。
	 */
	static boolean hoverRepeatSendNeeded(long curFrame, long lastFrame, boolean sameTarget,
			long nowMs, long lastSendMs, long heartbeatMs) {
		if(!sameTarget) return true;
		if(lastFrame != curFrame && lastFrame != curFrame - 1) return true;
		return nowMs - lastSendMs >= heartbeatMs;
	}

	/**
	 * B3 纯函数（可单测，v1.5.3 issue6）：是否把原版大准星换成 mod 自绘小准星。
	 * 26.1.2 的 Options（javap 取证：无任何 crosshair 相关成员）没有准星缩放/可访问性
	 * 选项，无法用"临时调选项"实现——改走 HUD 方案：由 GuiMixin.crosshairExtractCancel
	 * 取消原版 extractCrosshair，WaylandHudRenderer 自绘 1px×8px 小十字。
	 * 原版可见性时机（F1 隐藏 HUD、第三人称、旁观模式、调试 3D 准星开启）由
	 * WaylandHudRenderer.smallCrosshairVisible 按 extractCrosshair 同款判定同步——
	 * 绘制点挂在 CROSSHAIR HUD 元素层内，F1/加载屏由原版调用门天然一致。
	 *
	 * <p><b>B3v3（v1.5.5，1.5.4 真机取证修订）："默认全取消"</b>。v1.5.4 只在
	 * shape null/DEFAULT 时返回 true——但 processPointerMotion 每帧把
	 * cursorShape 设为 controlCursor()，悬停共享窗口即得到应用自有光标
	 * （POINTER/TEXT/WAIT/HELP 等）→ false → 原版大准星回来了。用户实测
	 * "准星还是那个大小（全程小未生效）"。裁定语义是<b>全程固定 1px×8px，
	 * 不许一会儿大一会儿小</b>。现反转默认：除两个例外，任何 shape 一律取消
	 * 原版+常画小十字：
	 *  - shape==HIDE：用户 hideCursor/指针锁语义 = <b>完全无准星</b>（原版仍由
	 *    GuiMixin 的 HIDE 专用分支取消，此处返回 false 表示也不画小十字）；
	 *  - grab 拖拽进行中（MoveGrab/ResizeGrab 独占 grab，shape 有 sprite 映射）：
	 *    sprite 顶替通道保留（move/resize 的方向反馈），grab 结束即恢复小十字。
	 *    没有 sprite 映射的 shape（null/DEFAULT）在 grab 期间也画小十字。
	 */
	public static boolean useSmallCrosshair(@Nullable CursorShape shape, boolean exclusiveGrabActive) {
		if(shape == CursorShape.HIDE) return false;
		if(exclusiveGrabActive && hasCrosshairSprite(shape)) return false;
		return true;
	}

	/**
	 * B3v3 纯函数：该 shape 在 GuiMixin.crosshairForCursor 是否有 sprite 顶替映射
	 * （与 mixin 侧 switch 同步：除 HIDE/DEFAULT 外全部有映射）。
	 */
	static boolean hasCrosshairSprite(@Nullable CursorShape shape) {
		return shape != null && shape != CursorShape.DEFAULT && shape != CursorShape.HIDE;
	}

	private void processPointerMotion(Camera camera) {
		this.cursorShape = null;
		localDesktopCursorActive = false;
		// B5：渲染帧序号（updateWorld 每帧恰好调本方法一次，同帧后续 ensureKeyboardFocus("tick")
		// 共用该序号做"连续帧"去重判定）
		long frame = ++pointerFrameSeq;

		// v1.6.15：GNOME 风格窗口总览——背景遮罩 + 相机冻结 + 真实系统光标可见
		if(overviewOpen) {
			this.hoveredDisplay = null;
			this.hoveredSharedDisplay = null;
			this.overridePickBlock = false;
			this.cursorShape = CursorShape.HIDE;
			syncNativeCursorMode();
			return;
		}
		
		// 共享窗口"游戏模式"：指针已锁定到绑定窗口，跳过 hover 检测（视角不转、鼠标全进窗口）
		if(sharedPointerCapture != null) {
			if(sharedPointerCapture.display == null || !sharedPointerCapture.display.isValid()
					|| !canControlShared(sharedPointerCapture.display)) {
				disableKeyboardCapture();
				return;
			}
			this.hoveredDisplay = null;
			this.hoveredSharedDisplay = null;
			this.overridePickBlock = false;
			this.cursorShape = CursorShape.HIDE;
			return;
		}
		
		// v1.6.20 共享窗口 G 模式：真实系统光标自由可见，命中绑定共享窗口时转发 motion
		if(isSharedDesktopPointerMode()) {
			this.hoveredDisplay = null;
			this.hoveredSharedDisplay = null;
			this.overridePickBlock = false;
			this.cursorShape = CursorShape.HIDE;
			updateSharedDesktopPointer(camera, frame);
			return;
		}
		
		// v1.6.15：本地绑定窗口——真实 OS 光标 + 仅绑定窗口的桌面鼠标模式
		if(isLocalDesktopPointerMode()) {
			this.hoveredDisplay = null;
			this.hoveredSharedDisplay = null;
			this.overridePickBlock = false;
			this.cursorShape = CursorShape.HIDE;
			updateLocalDesktopPointer(camera, frame);
			return;
		}

		if(pointerCapture != null) {
			if(!pointerCapture.surface.isAlive()) {
				pointerCapture = null;
				return;
			}
			
			this.cursorShape = controlCursor();
			syncNativeCursorMode();
			
			// 修复：不再因 maybeLockPointer 失败就解除捕获（浏览器从未申请指针锁）。
			// 捕获是否激活由 onMouseTurn 里的 relativeLocked 决定相对/绝对光标，
			// 这里只保留捕获本身（surface 存活即有效），鼠标事件全部转发绑定窗口。
			
			return;
		}
		
		// Reset hovered display and pick block override
		this.hoveredDisplay = null;
		this.hoveredSharedDisplay = null;
		this.overridePickBlock = false;
		
		if(Minecraft.getInstance().screen instanceof WindowManagerScreen) {
			return;
		}
		else if(Minecraft.getInstance().screen != null) {
			pointerGrabs.releaseAll();
			if(bridge != null) bridge.sendMotionOutside();
			return;
		}
		
		Vec3 pos = camera.position();
		Vec3 look = new Vec3(camera.forwardVector());
		Vec3 up = new Vec3(camera.upVector());
		
		DisplayHitResult finalHitResult = null;
		double finalDistance = Double.POSITIVE_INFINITY;
		for(WindowDisplay display : displays) {
			DisplayHitResult hit = display.intersect(pos, look);
			if(hit == null || hit.isMiss()) continue;
			
			double dist = hit.position.distanceToSqr(pos);
			if(finalHitResult == null || dist < finalDistance) {
				finalHitResult = hit;
				finalDistance = dist;
			}
		}
		
		// 共享窗口射线检测（viewer-only 无本地窗口时也能 hover/交互）
		SharedWindowDisplay.SharedHit finalSharedHit = null;
		double finalSharedDistance = Double.POSITIVE_INFINITY;
		for(SharedWindowDisplay sharedDisplay : sharedDisplays) {
			if(!sharedDisplay.isValid()) continue;
			SharedWindowDisplay.SharedHit hit = sharedDisplay.intersect(pos, look);
			if(hit == null || hit.dist() < 0) continue; // 只命中正面
			
			if(finalSharedHit == null || hit.dist() < finalSharedDistance) {
				finalSharedHit = hit;
				finalSharedDistance = hit.dist();
			}
		}
		
		// Check if game hit result closer
		// Must use trueGameHitResult because the game hit result is overridden by overridePickBlock
		HitResult gameHitResult = trueGameHitResult;
		double gameHitDistance = (gameHitResult == null || gameHitResult.getType() == HitResult.Type.MISS) ? Double.POSITIVE_INFINITY : gameHitResult.getLocation().distanceToSqr(pos);
		
		// 统一比较（直线距离：本地/共享命中点的 distanceToSqr == dist^2，量纲一致）：
		// 最近者胜出；共享窗口比本地窗口/方块近时，共享窗口接管 hover。
		double localDist = finalHitResult != null ? Math.sqrt(finalDistance) : Double.POSITIVE_INFINITY;
		double sharedDist = finalSharedHit != null ? finalSharedDistance : Double.POSITIVE_INFINITY;
		double gameDist = gameHitDistance == Double.POSITIVE_INFINITY ? Double.POSITIVE_INFINITY : Math.sqrt(gameHitDistance);
		
		if(sharedDist < localDist && sharedDist < gameDist) {
			// 共享窗口优先（比本地窗口和方块都近）
			finalHitResult = null;
		}
		else if(localDist < gameDist) {
			finalSharedHit = null;
		}
		else {
			finalHitResult = null;
			finalSharedHit = null;
		}
		
		// 窗口控制距离无上限：不限制玩家与窗口的交互距离（原版 blockInteractionRange 仅作用于挖矿/放方块，不作用于窗口）
		// 只要窗口正面在视线内（dist >= 0），多远都能 hover/点击/滚轮控制窗口。
		
		if(!pointerGrabs.isExclusiveGrabActive()) {
			hoveredDisplay = finalHitResult;
			hoveredSharedDisplay = finalSharedHit != null ? finalSharedHit.display() : null;
			if(hoveredSharedDisplay != null) {
				hoveredSharedX = finalSharedHit.x();
				hoveredSharedY = finalSharedHit.y();
			}
		}

		// v1.4.6 hover 诊断（用户反馈"点击还是 Minecraft 十字架"）：有窗口却
		// 始终命中不了时，2s 节流打一行各 display 的命中要素——plane 是否相交、
		// surface 链/尺寸、区域判定结果。第一因从"零线索"变成一行日志。
		if(finalHitResult == null && !displays.isEmpty() && bridge != null) {
			long now = System.currentTimeMillis();
			if(now - lastHoverDiagMs >= 2000) {
				lastHoverDiagMs = now;
				StringBuilder sb = new StringBuilder();
				int i = 0;
				for(WindowDisplay d : displays) {
					if(i++ >= 4) { sb.append(" +").append(displays.size() - 4).append(" more"); break; }
					WLCAbstractWindow w = d.window;
					WLCSurface root = w.getSurfaceTree();
					sb.append('[').append(i).append(" geom=").append(w.geometry)
							.append(" root=").append(root == null ? "null"
									: (root.isAlive() ? "ok" : "DEAD") + "/" + root.width() + "x" + root.height())
							.append(" last=").append(w.getSurfaceTreeLast() == null ? "null" : "chain")
							.append(']');
				}
				WaylandCraftCommon.LOGGER.info("[wlcraft][hover-diag] displays={} misses: {}", displays.size(), sb);
			}
		}
		
		// Check for pointer grab and short-circuit if any
		if(pointerGrabs.isGrabActive()) {
			this.overridePickBlock = true;
			if(bridge != null) this.cursorShape = controlCursor();
			
			pointerGrabs.moveWorld(pos, look, up, camera.yRot(), camera.xRot());
			if(finalHitResult != null && finalHitResult.surfaceLocalRelative != null) {
				pointerGrabs.hover(finalHitResult.target.window, finalHitResult.surface, finalHitResult.surfaceLocalRelative.x, finalHitResult.surfaceLocalRelative.y);
			}
			else {
				pointerGrabs.hoverNone();
			}
			
			return;
		}
		
		/* All of the following code will only be executed when there aren't any active pointer grabs */
		
		if(hoveredSharedDisplay != null) {
			// 共享窗口 hover：远程控制接线开启时才拦截拾取/转发；v1.6.21 默认关闭。
			boolean remote = SharedWindowClientHandler.isRemoteControlEnabled();
			this.overridePickBlock = remote;
			if(bridge != null) this.cursorShape = remote ? controlCursor() : null;
			
			if(remote && canControlShared(hoveredSharedDisplay)) {
				long now = System.currentTimeMillis();
				long handle = hoveredSharedDisplay.getWindowHandle();
				if(handle != lastSharedMouseHandle
						|| Math.abs(hoveredSharedX - lastSharedMouseX) > 0.5
						|| Math.abs(hoveredSharedY - lastSharedMouseY) > 0.5) {
					if(now - lastSharedMouseSend >= 30) {
						lastSharedMouseSend = now;
						lastSharedMouseHandle = handle;
						lastSharedMouseX = hoveredSharedX;
						lastSharedMouseY = hoveredSharedY;
						SharedWindowClientHandler.sendInteraction(handle, SharedWindowInteractionPayload.InteractionType.MOUSE_MOVE,
								hoveredSharedX, hoveredSharedY, 0, 0);
					}
				}
			}
			return;
		}
		
		if(hoveredDisplay != null && !canStartInteracting()) hoveredDisplay = null;
		
		if(hoveredDisplay != null) {
			this.overridePickBlock = true;
		}
		
		if(hoveredDisplay != null && hoveredDisplay.dist >= 0) {
			WLCSurface surface = hoveredDisplay.surface;
			Vec3 rel = hoveredDisplay.surfaceLocalRelative;
			// 无 surface 的几何命中 → 只读 hover：不注入
			// motion/refocus/focus/pointerCapture（仍已置 overridePickBlock，拦住 MC 拾取）。
			if(surface == null || rel == null) {
				if(bridge != null) bridge.sendMotionOutside();
				return;
			}
			
			if(bridge != null) this.cursorShape = controlCursor();
			// B5（issue5）：motion 幂等去重——同一 surface 同一命中位连续帧重发只产生
			// 冗余 enter/motion/frame（enter/leave 风暴主因之一）。目标或命中位变化、
			// 帧不连续（曾被 screen/捕获/outside 打断）照发；稳态降级为 2s 心跳。
			// press/scroll 前的强制 refocus 兜底（v1.4.5/1.4.6）不在本路径，保持原样。
			long nowMs = System.currentTimeMillis();
			if(hoverRepeatSendNeeded(frame, lastHoverMotionFrame,
					surface == lastHoverMotionSurface && rel.x == lastHoverMotionX && rel.y == lastHoverMotionY,
					nowMs, lastHoverMotionSendMs, HOVER_HEARTBEAT_MS)) {
				bridge.sendMotionRefocus(surface, rel.x, rel.y);
				lastHoverMotionFrame = frame;
				lastHoverMotionSendMs = nowMs;
				lastHoverMotionSurface = surface;
				lastHoverMotionX = rel.x;
				lastHoverMotionY = rel.y;
			}

			// 只有 HARD_CAPTURE（J）hover 到窗口才锁鼠标；CAPTURE（G）是纯键盘绑定，
			// 鼠标必须保持自由（hover 只负责选焦点窗口，不拦截视角）。
			// v1.6.7 任务1：绑定接管激活时不得把 HARD_CAPTURE 指针重定向到 hover 窗口
			if(keyboardCaptureMode == KeyboardCaptureMode.HARD_CAPTURE && !isBindTakeoverActive()) {
				// 绑定中 hover 到窗口 → 立即锁定鼠标（不再要求应用申请过指针锁）
				PointerCapture pc = new PointerCapture(surface, rel.x, rel.y);
				pc.relativeLocked = bridge.maybeLockPointer(surface);
				pointerCapture = pc;
			}
			
			// Focus on hover：绑定模式（G/J）下 hover 窗口即切换键盘焦点——
			// 这是绑定后键盘输入跟随窗口的关键（Rust keyboard_key 只转发给有 focus 的 surface）；
			// 未捕获时才尊重 focusOnHover 设置。
			if((keyboardCaptureMode != KeyboardCaptureMode.NONE || settings.getFocusOnHover())
					&& !isBindTakeoverActive()
					&& hoveredDisplay.target.window instanceof WLCToplevel toplevel) {
				// B5：同一 toplevel 的连续 focusSurface 去重（与 ensureKeyboardFocus("tick")
				// 共用 lastFocusedToplevel 缓存——绑定时两条每帧路径同帧对同一目标只发一次）。
				if(hoverRepeatSendNeeded(frame, lastFocusFrame, toplevel == lastFocusedToplevel,
						nowMs, lastFocusSendMs, HOVER_HEARTBEAT_MS)) {
					bridge.focusSurface(toplevel);
					lastFocusFrame = frame;
					lastFocusSendMs = nowMs;
					lastFocusedToplevel = toplevel;
				}
			}
		}
		else if(bridge != null) {
			// B5：出窗发 leave。缓存无需显式失效——本帧没走 hover 发送路径，
			// lastHoverMotionFrame 自然断号，再入窗第一帧必重发 enter（不等心跳）。
			bridge.sendMotionOutside();
		}
	}
	
	/* Handle mouse button input
	 * Returns true when the mouse button action has been consumed
	 */
	/** GUI 逻辑坐标鼠标位置（MC 26.1.2 mouseHandler，与 overlay 绘制同坐标系）。 */
	private static double imeMouseX() {
		Minecraft mc = Minecraft.getInstance();
		return mc.mouseHandler.getScaledXPos(mc.getWindow());
	}

	private static double imeMouseY() {
		Minecraft mc = Minecraft.getInstance();
		return mc.mouseHandler.getScaledYPos(mc.getWindow());
	}

	public boolean onButtonPress(long windowHandle, int button, int action, int modifiers) {
		// v1.6.15：总览打开时点击卡片/缩略图确认窗口，右键/Esc/点空处取消。
		if(overviewOpen) return handleOverviewClick(button, action);

		// 绑定窗口真实桌面光标：点击前按真实光标位置刷新绑定窗口命中（帧间点击不丢）。
		boolean desktopBound = isLocalDesktopPointerMode();
		if(desktopBound) {
			updateLocalDesktopPointer(Minecraft.getInstance().gameRenderer.getMainCamera(), pointerFrameSeq);
		}
		// 共享 G 自由光标同样在点击前刷新命中（共享窗口射线）。
		if(isSharedDesktopPointerMode()) {
			updateSharedDesktopPointer(Minecraft.getInstance().gameRenderer.getMainCamera(), pointerFrameSeq);
		}

		// IME 候选窗 overlay 优先拦截（Phase 3）：仅在 overlay 显示期间且点在
		// 其区域内才消费——事件经 imePopupClick 回传嵌套 fcitx5 的 popup
		// surface（引擎自绘命中，waylandpointer.cpp 取证）。不满足则整段跳过，
		// 既有窗口直通语义零改变；键盘（含 ESC 关聊天框）不经此路径，无影响。
		if(dev.evvie.waylandcraft.ime.ImeCandidateOverlay.handleClick(
				imeMouseX(), imeMouseY(), button, action != 0)) {
			return true;
		}

		// sync14 世界形态候选 quad 优先命中（键盘捕获 → 应用窗口旁的候选窗）：
		// 与 GUI 拦截同款规则——仅候选显示中且输入点（HARD_CAPTURE=窗口虚拟
		// 光标，CAPTURE=准星射线）落在候选 quad 上才消费；拖拽/缩放窗口独占
		// 时不抢。press/release 配对由 ImeCandidateWorld 内部跟踪。
		if(!pointerGrabs.isExclusiveGrabActive()
				&& dev.evvie.waylandcraft.ime.ImeCandidateWorld.handleClick(button, action != 0)) {
			return true;
		}

		// G 模式：真实鼠标自由移动；点击其它窗口 → 该窗口与当前绑定窗换位并成为新绑定/核心。
		if(desktopBound && keyboardCaptureMode == KeyboardCaptureMode.CAPTURE
				&& button == GLFW.GLFW_MOUSE_BUTTON_LEFT && action == GLFW.GLFW_PRESS
				&& !desktopPointerOverWindow) {
			WindowDisplay other = pickDisplayAtScreenCursor(
					Minecraft.getInstance().gameRenderer.getMainCamera(), desktopBoundDisplay());
			if(other != null) {
				long now = System.currentTimeMillis();
				if(now - lastGSwapMs >= 350) {
					lastGSwapMs = now;
					swapGClickedWindow(other);
				}
				return true;
			}
		}
		if(desktopBound && (pointerCapture == null || pointerCapture.surface == null || !pointerCapture.surface.isAlive())) {
			return true; // 绑定窗口暂无可用 surface：吞掉按钮，避免落到 Minecraft 世界
		}
		if(desktopBound && !desktopPointerOverWindow && pointerCapture != null && !pointerCapture.relativeLocked
				&& !(action == 0 && pointerCapture.pressedButtons.contains(button))) {
			// 真实光标不在绑定窗口上：不操控其它窗口，也不穿透到游戏；
			// 但已按下的按键释放仍必须送达窗口，避免卡住按住状态。
			return true;
		}

		if(pointerCapture != null) {
			if(action == 1 && !pointerCapture.pressedButtons.contains(button)) {
				// v1.4.5：button 自足——按下前强制 refocus 当前虚拟光标位。
				// button 只在 pointer 已有焦点时才发出（seat.rs），而 enter 靠
				// hover 轮询建立；任何一次 hover 中断（切屏/树重建）都会让
				// 随后的点击静默丢弃（用户症状"点击几乎不可用"）。重发
				// motion_refocus 使 enter→frame→button 永远成序。
				// 缺陷 3（v1.5.5）：verbose 下每次点击一行 aimmap（量化残余偏差）。
				if(dev.evvie.waylandcraft.utils.WcLogging.verbose()) {
					WLCSurface s = pointerCapture.surface;
					WaylandCraftCommon.LOGGER.info(String.format(
							"[wlcraft][aimmap] capture-press: surf=%dx%d(scale=%d) → px=(%.1f,%.1f)",
							s.width(), s.height(), s.bufferScale(), pointerCapture.x, pointerCapture.y));
				}
				bridge.sendMotionRefocus(pointerCapture.surface, pointerCapture.x, pointerCapture.y);
				bridge.sendButton(0x110 + button, 1);
				pointerCapture.pressedButtons.add(button);
			}
			else if(action == 0 && pointerCapture.pressedButtons.contains(button)) {
				bridge.sendButton(0x110 + button, 0);
				pointerCapture.pressedButtons.remove(button);
			}
			else if(action == 0) {
				// Forward release to minecraft only if it wasn't part of this pointer capture
				// and we are not in desktop-bound mode (bound mode consumes all mouse input).
				return desktopBound;
			}
			return true;
		}
		
		// 共享窗口"游戏模式"：点击/释放发往绑定窗口的虚拟光标位置（不再依赖 hover）
		if(sharedPointerCapture != null) {
			if(sharedPointerCapture.display == null || !canControlShared(sharedPointerCapture.display)) {
				disableKeyboardCapture();
				return true;
			}
			long handle = sharedPointerCapture.windowHandle;
			if(action == 1) {
				if(!sharedPointerCapture.pressedButtons.contains(button)) {
					SharedWindowClientHandler.sendInteraction(handle, SharedWindowInteractionPayload.InteractionType.MOUSE_CLICK,
							sharedPointerCapture.x, sharedPointerCapture.y, glfwButtonToX11(button), 0);
					sharedPointerCapture.pressedButtons.add(button);
				}
			} else if(action == 0 && sharedPointerCapture.pressedButtons.contains(button)) {
				SharedWindowClientHandler.sendInteraction(handle, SharedWindowInteractionPayload.InteractionType.MOUSE_RELEASE,
						sharedPointerCapture.x, sharedPointerCapture.y, glfwButtonToX11(button), 0);
				sharedPointerCapture.pressedButtons.remove(button);
			}
			return true;
		}

		// v1.6.20 共享窗口 G 模式：真实系统光标自由可见；点击绑定窗注入到光标位，
		// 点击其它共享窗口切换控制对象（与本地 G 点击换窗体验对齐）。
		if(sharedKeyboardCapture != null && keyboardCaptureMode == KeyboardCaptureMode.CAPTURE) {
			SharedWindowDisplay bound = sharedKeyboardCapture;
			if(bound == null || !canControlShared(bound)) {
				disableKeyboardCapture();
				return true;
			}
			long handle = bound.getWindowHandle();
			if(action == GLFW.GLFW_PRESS && button == GLFW.GLFW_MOUSE_BUTTON_LEFT) {
				SharedWindowDisplay other = pickSharedDisplayAtScreenCursor(
					Minecraft.getInstance().gameRenderer.getMainCamera());
				if(other != null && other != bound && canControlShared(other)) {
					switchSharedControlTo(other);
					return true;
				}
			}
			if(action == GLFW.GLFW_RELEASE && sharedDesktopPressedButtons.contains(button)) {
				SharedWindowClientHandler.sendInteraction(handle, SharedWindowInteractionPayload.InteractionType.MOUSE_RELEASE,
						sharedDesktopX, sharedDesktopY, glfwButtonToX11(button), 0);
				sharedDesktopPressedButtons.remove(button);
				return true;
			}
			if(!sharedDesktopPointerOverWindow) return true;
			if(action == GLFW.GLFW_PRESS) {
				if(!sharedDesktopPressedButtons.contains(button)) {
					SharedWindowClientHandler.sendInteraction(handle, SharedWindowInteractionPayload.InteractionType.MOUSE_CLICK,
							sharedDesktopX, sharedDesktopY, glfwButtonToX11(button), 0);
					sharedDesktopPressedButtons.add(button);
				}
			} else if(action == GLFW.GLFW_RELEASE && sharedDesktopPressedButtons.contains(button)) {
				SharedWindowClientHandler.sendInteraction(handle, SharedWindowInteractionPayload.InteractionType.MOUSE_RELEASE,
						sharedDesktopX, sharedDesktopY, glfwButtonToX11(button), 0);
				sharedDesktopPressedButtons.remove(button);
			}
			return true;
		}
		
		if(action == 0 && pointerGrabs.isGrabActive(button)) {
			pointerGrabs.release(button);
			return true;
		}
		
		if(pointerGrabs.isExclusiveGrabActive()) return true;

		// hover 离开后补发仍按住的共享按钮 release（防止远端窗口卡住鼠标键）
		if(action == GLFW.GLFW_RELEASE && sharedHoverButtonHandle >= 0
				&& sharedHoverPressedButtons.remove(button)) {
			SharedWindowClientHandler.sendInteraction(sharedHoverButtonHandle,
					SharedWindowInteractionPayload.InteractionType.MOUSE_RELEASE,
					sharedHoverButtonX, sharedHoverButtonY, glfwButtonToX11(button), 0);
			if(sharedHoverPressedButtons.isEmpty()) sharedHoverButtonHandle = -1;
			return true;
		}

		// 共享窗口点击：转发到发送端注入真实窗口（X11 XTest；wayland 注入待接入）。
		// 手机端 viewer-only（bridge==null）本地窗口不可交互，共享窗口是唯一交互对象。
		if(hoveredSharedDisplay != null && canStartInteracting()) {
			if(!SharedWindowClientHandler.isRemoteControlEnabled()) return false;
			if(!canControlShared(hoveredSharedDisplay)) {
				if(action == GLFW.GLFW_PRESS) notifyNoSharedControl(hoveredSharedDisplay);
				return true;
			}
			long handle = hoveredSharedDisplay.getWindowHandle();
			if(action == 1) {
				if(sharedHoverButtonHandle >= 0 && sharedHoverButtonHandle != handle) {
					releaseHoverSharedButtons();
				}
				sharedHoverButtonHandle = handle;
				sharedHoverButtonX = hoveredSharedX;
				sharedHoverButtonY = hoveredSharedY;
				sharedHoverPressedButtons.add(button);
				SharedWindowClientHandler.sendInteraction(handle, SharedWindowInteractionPayload.InteractionType.MOUSE_CLICK,
						hoveredSharedX, hoveredSharedY, glfwButtonToX11(button), 0);
			}
			else if(action == 0) {
				if(sharedHoverButtonHandle == handle && sharedHoverPressedButtons.remove(button)) {
					SharedWindowClientHandler.sendInteraction(handle, SharedWindowInteractionPayload.InteractionType.MOUSE_RELEASE,
							sharedHoverButtonX, sharedHoverButtonY, glfwButtonToX11(button), 0);
					if(sharedHoverPressedButtons.isEmpty()) sharedHoverButtonHandle = -1;
				}
			}
			return true;
		}
		
		// 未绑定模式：模拟准星左键双击窗口 → 与上一个绑定窗口互换位置；无上一个绑定则换到核心窗口。
		if(action == GLFW.GLFW_PRESS && button == GLFW.GLFW_MOUSE_BUTTON_LEFT
				&& keyboardCaptureMode == KeyboardCaptureMode.NONE && sharedPointerCapture == null) {
			boolean hitToplevel = hoveredDisplay != null && hoveredDisplay.dist >= 0
					&& hoveredDisplay.target != null && hoveredDisplay.target.window instanceof WLCToplevel;
			if(hitToplevel) {
				long h = hoveredDisplay.target.window.getHandle();
				long now = System.currentTimeMillis();
				if(h == lastUnboundClickHandle && now - lastUnboundClickMs <= 400) {
					lastUnboundClickHandle = 0;
					lastUnboundClickMs = 0;
					pointerGrabs.releaseAll();
					swapUnboundDoubleClick(hoveredDisplay.target);
					return true;
				}
				lastUnboundClickHandle = h;
				lastUnboundClickMs = now;
			} else {
				lastUnboundClickHandle = 0;
				lastUnboundClickMs = 0;
			}
		}

		// Handle implicit pointer grab button presses
		if(action == 1) {
			// Start new implicit grab when conditions are met
			if(!pointerGrabs.isImplicitActive() && hoveredDisplay != null && hoveredDisplay.dist >= 0
					&& hoveredDisplay.surface != null) {
				// v1.4.5：按下前强制 enter（同 pointerCapture 分支的理由）——
				// button 只在 pointer 有焦点时才发，enter 依赖上一 tick 的
				// hover；树重建/hover 中断后的第一次点击最易整颗丢失。
				// 缺陷 3（v1.5.5）：verbose 下每次点击一行 aimmap（hit→geo→surf→px），
				// 供真机量化 WindowAimMap 收敛后的残余偏差。
				if(hoveredDisplay.surface != null && hoveredDisplay.surfaceLocalRelative != null) {
					if(dev.evvie.waylandcraft.utils.WcLogging.verbose()) {
						WLCSurface s = hoveredDisplay.surface;
						WaylandCraftCommon.LOGGER.info(String.format(
									// v1.6：curve=θ 标注本击是否经曲面弧还原（θ=0 直屏），
									// 真机量化曲面命中→注入偏差用。v1.6.1：读该窗实际
									// 生效角（非归属窗恒 0），与 intersect 判定一致。
									"[wlcraft][aimmap] press: geo=(%.1f,%.1f) surf=%dx%d sub=(%d,%d) k=%d curve=%.0f° → px=(%.1f,%.1f)",
									hoveredDisplay.geometryLocal.x(), hoveredDisplay.geometryLocal.y(),
									s.width(), s.height(), s.xSubpos, s.ySubpos, s.bufferScale(),
									hoveredDisplay.target.curveAngle(),
									hoveredDisplay.surfaceLocalRelative.x, hoveredDisplay.surfaceLocalRelative.y));
					}
					bridge.sendMotionRefocus(hoveredDisplay.surface,
							hoveredDisplay.surfaceLocalRelative.x, hoveredDisplay.surfaceLocalRelative.y);
				}
				pointerGrabs.startImplicit(hoveredDisplay);
				WLCAbstractWindow window = hoveredDisplay.target.window;
				if(window instanceof WLCToplevel) bridge.focusSurface((WLCToplevel) window);
			}
			
			// If an implicit pointer grab is now active, capture the button press
			if(pointerGrabs.isImplicitActive()) {
				pointerGrabs.sendImplicitButton(button);
				return true;
			}
			
			// If clicking on a window at all, the button press should be captured, even if it wasn't passed on to the application
			if(hoveredDisplay != null) return true;
		}
		
		return false;
	}
	
	private boolean canStartInteracting() {
		LocalPlayer player = Minecraft.getInstance().player;
		if(player == null) return false;
		if(player.isUsingItem()) return false;
		return true;
	}
	
	/* Handle mouse being turned in game
	 * Returns true when the mouse move has been consumed
	 */
	public boolean onMouseTurn(double dx, double dy) {
		// 总览打开：冻结视角（真实光标由 HUD 点击/滚轮选择使用）
		if(overviewOpen) return true;

		// 本地绑定窗口：冻结玩家视角
		if(isLocalDesktopPointerMode()) {
			if(isLocalJMode()) {
				if(pointerCapture != null && pointerCapture.relativeLocked) {
					// pointer-lock 应用保持相对位移
					if(bridge != null) bridge.sendRelativeMotion(dx, dy);
				} else {
					// J 模式隐藏限定鼠标：相对位移推动窗口内归一化虚拟光标并钳制在 [0.002,0.998]，
					// 坐标永远不会离开绑定窗口；每窗独立记忆。
					WindowDisplay display = desktopBoundDisplay();
					if(display != null && display.window != null) {
						long handle = display.window.getHandle();
						DesktopCursorMemory mem = desktopCursorMemory.getOrDefault(handle, new DesktopCursorMemory(0.5, 0.5));
						double du = dx / Math.max(1.0, display.width());
						double dv = dy / Math.max(1.0, display.height());
						double nu = Math.max(0.002, Math.min(0.998, mem.u() + du));
						double nv = Math.max(0.002, Math.min(0.998, mem.v() + dv));
						if(nu != mem.u() || nv != mem.v()) {
							desktopCursorMemory.put(handle, new DesktopCursorMemory(nu, nv));
						}
					}
				}
				return true;
			}
			// G 模式自由真实光标：位置由真实光标轮询更新，不收相对位移
			return true;
		}

		// 共享窗口"游戏模式"（J）：归一化虚拟光标 + 钳制在窗口内（与本地 J 1:1）
		if(sharedPointerCapture != null) {
			SharedWindowDisplay d = sharedPointerCapture.display;
			if(d == null || !d.isValid() || !canControlShared(d)) {
				disableKeyboardCapture();
				return true;
			}
			long handle = sharedPointerCapture.windowHandle;
			double w = d.getWidth() > 0 ? d.getWidth() : 1;
			double h = d.getHeight() > 0 ? d.getHeight() : 1;
			DesktopCursorMemory mem = sharedCursorMemory.get(handle);
			if(mem == null) {
				mem = new DesktopCursorMemory(
					Math.max(0.0, Math.min(1.0, sharedPointerCapture.x / w)),
					Math.max(0.0, Math.min(1.0, sharedPointerCapture.y / h)));
			}
			double nu = clampSharedCursorNormalized(mem.u() + dx / w);
			double nv = clampSharedCursorNormalized(mem.v() + dy / h);
			if(nu != mem.u() || nv != mem.v()) {
				sharedCursorMemory.put(handle, new DesktopCursorMemory(nu, nv));
				sharedPointerCapture.x = nu * w;
				sharedPointerCapture.y = nv * h;
				SharedWindowClientHandler.sendInteraction(handle,
						SharedWindowInteractionPayload.InteractionType.MOUSE_MOVE,
						sharedPointerCapture.x, sharedPointerCapture.y, 0, 0);
			}
			if(dx != 0.0 || dy != 0.0) {
				// 远端应用若持有指针锁，owner 消费此相对位移（游戏视角/相对鼠标）；
				// 普通桌面应用忽略它，仍走上面的绝对虚拟光标。
				SharedWindowClientHandler.sendInteraction(handle,
						SharedWindowInteractionPayload.InteractionType.RELATIVE_MOVE, dx, dy, 0, 0);
			}
			return true;
		}

		// 共享 G（自由真实光标）：位置由真实光标轮询更新，视角冻结不收相对位移
		if(sharedKeyboardCapture != null) {
			return true;
		}
		
		if(pointerCapture == null) return false;
		
		// 应用申请过指针锁（游戏类）→ 相对移动（原路径）
		if(pointerCapture.relativeLocked) {
			bridge.sendRelativeMotion(dx, dy);
		}
		else {
			// 浏览器/桌面应用未申请指针锁 → 绝对虚拟光标：鼠标移动换算成窗口内像素移动，
			// 用 sendMotionRefocus 移动窗口内光标（应用自身光标会跟随，点击落在光标处）。
			// 缺陷 3（v1.5.5）：x/y 是注入（逻辑）px，钳制边界同步用 logical 尺寸
			// （旧 width() 是物理 px，scale≠1 时虚拟光标可游出客户端坐标域）。
			double w = Math.max(1, pointerCapture.surface.logicalWidth());
			double h = Math.max(1, pointerCapture.surface.logicalHeight());
			double nx = Math.max(0, Math.min(w, pointerCapture.x + dx));
			double ny = Math.max(0, Math.min(h, pointerCapture.y + dy));
			if(nx != pointerCapture.x || ny != pointerCapture.y) {
				pointerCapture.x = nx;
				pointerCapture.y = ny;
				bridge.sendMotionRefocus(pointerCapture.surface, pointerCapture.x, pointerCapture.y);
			}
		}
		return true;
	}
	
	/* Handle mouse scroll input
	 * Returns true when the mouse scroll action has been consumed
	 */
	public boolean onScroll(long windowHandle, double scrollX, double scrollY) {
		// v1.6.15：Win/Super + 滚轮（或总览已打开）水平切换窗口总览；消费滚动
		if(handleOverviewScroll(scrollX, scrollY)) return true;

		boolean desktopBound = isLocalDesktopPointerMode();
		if(desktopBound) {
			updateLocalDesktopPointer(Minecraft.getInstance().gameRenderer.getMainCamera(), pointerFrameSeq);
		}
		if(isSharedDesktopPointerMode()) {
			updateSharedDesktopPointer(Minecraft.getInstance().gameRenderer.getMainCamera(), pointerFrameSeq);
		}

		// IME 候选窗 overlay 优先拦截（Phase 3，与 onButtonPress 同规则：
		// 仅 overlay 区域内消费；窗外滚轮维持窗口缩放/聊天历史等既有语义）。
		if(dev.evvie.waylandcraft.ime.ImeCandidateOverlay.handleScroll(
				imeMouseX(), imeMouseY(), scrollY)) {
			return true;
		}

		// sync14 世界形态候选 quad 滚轮优先（翻页 > 手持窗口的距离缩放）：
		// 仅候选显示中且输入点命中 quad 才消费，与 onButtonPress 同款规则。
		if(!pointerGrabs.isExclusiveGrabActive()
				&& dev.evvie.waylandcraft.ime.ImeCandidateWorld.handleScroll(scrollY)) {
			return true;
		}

		// v1.6.15：绑定窗口真实桌面模式独占滚轮——只滚绑定窗口；游标不在窗上/无 surface 时吞掉
		if(desktopBound) {
			if(pointerCapture != null && pointerCapture.surface != null && pointerCapture.surface.isAlive()) {
				if(!desktopPointerOverWindow && !pointerCapture.relativeLocked) return true;
				bridge.sendMotionRefocus(pointerCapture.surface, pointerCapture.x, pointerCapture.y);
				bridge.sendScroll(0, -scrollY);
				bridge.sendScroll(1, -scrollX);
				return true;
			}
			return true;
		}

		ItemStack useItem = getPlayerUseWindowItem();
		if(useItem != null) {
			WLCToplevel toplevel = getToplevel(useItem);
			WindowDisplay display = toplevel != null ? getDisplay(toplevel) : null;
			if(display != null) {
				display.adjustAnchorDistance(scrollY);
				return true;
			}
		}

		if(pointerGrabs.isExclusiveGrabActive()) {
			pointerGrabs.onScroll(scrollX, scrollY);
			return true;
		}

		// v1.4.6（用户反馈"部分场景 app 无法滑动但可点击，过一会又自己恢复"）：
		// axis 与 button 同款前提——pointer 有焦点才发；焦点被 hover 中断/leave
		// 清掉后 scroll 静默丢弃，而点击路径 v1.4.5 已有 refocus 兜底所以"能点
		// 不能滚"，下一次 hover/点击重建焦点后又"自己恢复"。此分支把 J 模式
		// 的滚轮按最后虚拟光标位强制 refocus 后再发，滚动从此自足。
		if(pointerCapture != null && pointerCapture.surface.isAlive()) {
			if(desktopBound && !desktopPointerOverWindow && !pointerCapture.relativeLocked) {
				return true; // 真实光标不在绑定窗口：不滚动其它窗口/物品
			}
			bridge.sendMotionRefocus(pointerCapture.surface, pointerCapture.x, pointerCapture.y);
			bridge.sendScroll(0, -scrollY);
			bridge.sendScroll(1, -scrollX);
			return true;
		}
		if(desktopBound) return true;

		// 共享窗口"游戏模式"：滚轮发往绑定窗口（即使不 hover）
		if(sharedPointerCapture != null) {
			if(sharedPointerCapture.display == null || !canControlShared(sharedPointerCapture.display)) {
				disableKeyboardCapture();
				return true;
			}
			int data = ((int) Math.round(scrollX * 100) & 0xFFFF) | (((int) Math.round(scrollY * 100) & 0xFFFF) << 16);
			SharedWindowClientHandler.sendInteraction(sharedPointerCapture.windowHandle,
					SharedWindowInteractionPayload.InteractionType.SCROLL,
					sharedPointerCapture.x, sharedPointerCapture.y, data, 0);
			return true;
		}

		// v1.6.20 共享 G 自由光标：光标在绑定窗口上时滚轮发往该窗口（与本地捕获一致）
		if(sharedKeyboardCapture != null && keyboardCaptureMode == KeyboardCaptureMode.CAPTURE) {
			if(!canControlShared(sharedKeyboardCapture)) {
				disableKeyboardCapture();
				return true;
			}
			if(sharedDesktopPointerOverWindow) {
				int data = ((int) Math.round(scrollX * 100) & 0xFFFF) | (((int) Math.round(scrollY * 100) & 0xFFFF) << 16);
				SharedWindowClientHandler.sendInteraction(sharedKeyboardCapture.getWindowHandle(),
						SharedWindowInteractionPayload.InteractionType.SCROLL,
						sharedDesktopX, sharedDesktopY, data, 0);
			}
			return true;
		}
		
		// 共享窗口滚轮：转发到发送端（无修饰键时滚动内容；修饰键组合暂不支持共享窗口变换）
		if(hoveredSharedDisplay != null) {
			if(!SharedWindowClientHandler.isRemoteControlEnabled()) return false;
			if(!canControlShared(hoveredSharedDisplay)) return true;
			boolean ctrl = InputConstants.isKeyDown(Minecraft.getInstance().getWindow(), GLFW.GLFW_KEY_LEFT_CONTROL);
			boolean alt = InputConstants.isKeyDown(Minecraft.getInstance().getWindow(), GLFW.GLFW_KEY_LEFT_ALT);
			if(!ctrl && !alt) {
				// 编码：低16位 = scrollX*100，高16位 = scrollY*100（与 handleInteraction SCROLL 解码一致）
				int data = ((int) Math.round(scrollX * 100) & 0xFFFF) | (((int) Math.round(scrollY * 100) & 0xFFFF) << 16);
				SharedWindowClientHandler.sendInteraction(hoveredSharedDisplay.getWindowHandle(),
						SharedWindowInteractionPayload.InteractionType.SCROLL,
						hoveredSharedX, hoveredSharedY, data, 0);
			}
			return true;
		}
		
		// 悬停在窗口上时，修饰键+滚轮控制窗口变换
		if(hoveredDisplay != null && hoveredDisplay.dist >= 0) {
			boolean ctrl = InputConstants.isKeyDown(Minecraft.getInstance().getWindow(), GLFW.GLFW_KEY_LEFT_CONTROL);
			boolean alt = InputConstants.isKeyDown(Minecraft.getInstance().getWindow(), GLFW.GLFW_KEY_LEFT_ALT);
			
			if(ctrl || alt) {
				WLCAbstractWindow window = hoveredDisplay.target.window;
				if(window instanceof WLCToplevel) {
					WindowDisplay display = getDisplay((WLCToplevel) window);
					if(display != null) {
						if(ctrl && alt) {
							// Ctrl+Alt+滚轮 = 缩放
							display.adjustScale(scrollY);
						} else if(ctrl) {
							// Ctrl+滚轮 = 旋转
							display.rotateBy(scrollY * 0.1);
						}
						return true;
					}
				}
			}
			// 无修饰键 → 不拦截，继续执行下面的 bridge.sendScroll
		}
		
		if(hoveredDisplay != null) {
			if(hoveredDisplay.dist < 0) return true;
			
			// v1.4.6：滚动自足（与点击同款）——axis 需要 pointer focus，hover 曾
			// 中断（leave 已发）时直接滚会静默丢；先按当前命中位 refocus 再发。
			if(hoveredDisplay.surface != null && hoveredDisplay.surfaceLocalRelative != null) {
				bridge.sendMotionRefocus(hoveredDisplay.surface,
						hoveredDisplay.surfaceLocalRelative.x, hoveredDisplay.surfaceLocalRelative.y);
				bridge.sendScroll(0, -scrollY);
				bridge.sendScroll(1, -scrollX);
				
				WLCAbstractWindow window = hoveredDisplay.target.window;
				if(window instanceof WLCToplevel) bridge.focusSurface((WLCToplevel) window);
			}
			
			return true;
		}
		
		return false;
	}
	
	/* Handle keyboard input
	 * Returns true when the key press action has been consumed
	 * This code just completely naively assumes that the scancode received by GLFW
	 * is also the correct matching Wayland scancode for the default XKBConfig.
	 * For X11 and Wayland hosts, this is a huge hack but should mostly work for now
	 */
	/**
	 * 纯函数（可单测）：J 键事件是否被绑定逻辑**本地消费**。
	 * v1.6.18：仅 NONE 模式（按 J 触发进入绑定）本地消费；CAPTURE/HARD_CAPTURE
	 * 下 J 都是绑定窗口的普通按键（修复 J 模式无法输入 j / 循环提示的历史 bug）。
	 */
	static boolean consumeJKeyLocally(KeyboardCaptureMode mode, int action) {
		return mode == KeyboardCaptureMode.NONE;
	}

	// Ctrl + 方向键：调整面前的窗口（优先 hover 的窗口，否则视线中心最近的窗口）
	public boolean onKeyPress(long windowHandle, int key, int scancode, int action, int modifiers) {
		// v1.6.15：Win/Super 总览控制键（在捕获转发/ESC 序列之前拦截）
		boolean superKey = key == GLFW.GLFW_KEY_LEFT_SUPER || key == GLFW.GLFW_KEY_RIGHT_SUPER;
		if(superKey) {
			if(action == GLFW.GLFW_PRESS) {
				if(!superDown) {
					superDown = true;
					superChordUsed = false;
					superGestureScrolled = false;
					superScrollQuickSwitch = false;
				}
				return true;
			}
			if(action == GLFW.GLFW_RELEASE) {
				boolean wasDown = superDown;
				boolean quick = superScrollQuickSwitch && overviewOpen && wasDown;
				boolean tap = wasDown && !superChordUsed && !superGestureScrolled;
				superDown = false;
				superChordUsed = false;
				superGestureScrolled = false;
				superScrollQuickSwitch = false;
				if(quick) {
					// Win+滚轮快速切换：松开 Win 立即确认选中窗口并关闭总览
					activateOverviewSelection();
					closeOverview();
				} else if(tap) {
					// 点按 Win 打开/关闭总览
					if(overviewOpen) closeOverview();
					else openOverview();
				}
				return true;
			}
			return true;
		}
		if(superDown && action == GLFW.GLFW_PRESS && (key == GLFW.GLFW_KEY_DOWN || key == GLFW.GLFW_KEY_UP)) {
			// Win+↑/↓（或滚轮）快速打开总览并左右切换：松开 Win 确认选中窗口
			superChordUsed = true;
			superGestureScrolled = true;
			if(!overviewOpen) {
				openOverview();
				if(overviewOpen) superScrollQuickSwitch = true;
			}
			if(overviewOpen) cycleOverview(key == GLFW.GLFW_KEY_DOWN ? 1 : -1);
			return true;
		}
		if(superDown && action == GLFW.GLFW_PRESS) {
			superChordUsed = true;
			superScrollQuickSwitch = false;
		}
		if(overviewOpen) {
			if(action == GLFW.GLFW_RELEASE) {
				// 总览打开前按住的键（如 Alt+滚轮 的 Alt）释放时补发给绑定窗口，避免修饰键卡住
				if(isLocalCaptureMode() && bridge != null) {
					forwardKeyInCapture(key, scancode, action, modifiers);
				}
				return true;
			}
			if(action == GLFW.GLFW_PRESS || action == GLFW.GLFW_REPEAT) {
				if(key == GLFW.GLFW_KEY_ESCAPE) {
					if(action == GLFW.GLFW_PRESS) closeOverview();
					return true;
				}
				if(key == GLFW.GLFW_KEY_ENTER || key == GLFW.GLFW_KEY_KP_ENTER || key == GLFW.GLFW_KEY_SPACE) {
					if(action == GLFW.GLFW_PRESS) {
						activateOverviewSelection();
						closeOverview();
					}
					return true;
				}
				if(key == GLFW.GLFW_KEY_LEFT || key == GLFW.GLFW_KEY_UP || key == GLFW.GLFW_KEY_PAGE_UP) {
					cycleOverview(-1);
					return true;
				}
				if(key == GLFW.GLFW_KEY_RIGHT || key == GLFW.GLFW_KEY_DOWN || key == GLFW.GLFW_KEY_PAGE_DOWN || key == GLFW.GLFW_KEY_TAB) {
					cycleOverview(1);
					return true;
				}
			}
			return true; // 总览期间吞掉全部按键，避免误输入到窗口/游戏
		}

		// [kb-debug] onKeyPress 入口：P2-13 每键刷屏 → debug（发布模式默认 INFO 不再逐键打）
		WaylandCraftCommon.LOGGER.debug("[kb-debug] onKeyPress 入口 key={} scancode={} action={} mode={} bridge={} sharedCap={} hoveredLocal={} hoveredShared={}",
			key, scancode, action, keyboardCaptureMode,
			bridge != null ? "yes" : "no",
			sharedKeyboardCapture != null ? "yes" : "no",
			hoveredDisplay != null ? (hoveredDisplay.dist >= 0 ? "hit" : "miss") : "none",
			hoveredSharedDisplay != null ? "yes" : "no");

		// v1.6.4 任务1：ESC 连续计数状态机与当前模式同步；非 ESC 键 press/repeat 重置序列。
		long escNowMs = System.currentTimeMillis();
		escExit.setCaptureActive(keyboardCaptureMode != KeyboardCaptureMode.NONE);
		if(key != GLFW.GLFW_KEY_ESCAPE) {
			escExit.onKey(action, false, true, escNowMs);
		}

		// 共享窗口 G 绑定配对 release 优先消费（必须早于下面 G 分支：权限拒绝等
		// 未进入捕获时 release 仍会到达这里，否则 flag 不清会吞掉后续所有按键）。
		if(gSharedBindPressHeld) {
			if(action == GLFW.GLFW_RELEASE) gSharedBindPressHeld = false;
			return true;
		}
		// 共享窗口 G 绑定：NONE + hover 共享窗口时进入 G 自由光标远程控制
		// （本地窗口 hover 时 onKeyPress 不拦截 G，由 KeyMapping 走同样入口）。
		if(key == GLFW.GLFW_KEY_G && action == GLFW.GLFW_PRESS
				&& keyboardCaptureMode == KeyboardCaptureMode.NONE
				&& hoveredSharedDisplay != null
				&& SharedWindowClientHandler.isRemoteControlEnabled()) {
			enableKeyboardCapture(false);
			gSharedBindPressHeld = true;
			return true;
		}

		// J 键：仅未绑定时作为进入 J 隐藏限定鼠标游戏模式的按键；绑定后 J（以及 G）
		// 都是绑定窗口的普通按键（不再用作取消绑定；统一由 ESC 退出：J 1 次 / G 3 次）。
		if(key == GLFW.GLFW_KEY_J) {
			if(keyboardCaptureMode == KeyboardCaptureMode.NONE) {
				if(hoveredSharedDisplay != null && !SharedWindowClientHandler.isRemoteControlEnabled()) {
					return false; // 远程控制关闭：不吞 J，交还游戏原版
				}
				if(action == GLFW.GLFW_PRESS) {
					if(bridge == null && hoveredSharedDisplay == null) {
						Minecraft.getInstance().getChatListener().handleSystemMessage(Component.literal("WaylandCraft: 没有可捕获的窗口（对准一个窗口再按 J）"), false);
						jBindPressHeldLocal = true;
						return true;
					}
					enableKeyboardCapture(true);
				}
				jBindPressHeldLocal = true;
				if(action == GLFW.GLFW_RELEASE) jBindPressHeldLocal = false;
				return true;
			}
			if(jBindPressHeldLocal) {
				if(action == GLFW.GLFW_RELEASE) jBindPressHeldLocal = false;
				return true;
			}
			// CAPTURE / HARD_CAPTURE：J 作为普通键转发给绑定窗口
		}

		// J 隐藏限定模式（本地与共享窗口 v1.6.20 一致）：单次 ESC 立即退出绑定（不转发）
		if(key == GLFW.GLFW_KEY_ESCAPE && action == GLFW.GLFW_PRESS
				&& keyboardCaptureMode == KeyboardCaptureMode.HARD_CAPTURE) {
			disableKeyboardCapture();
			return true;
		}

		// ESC（v1.6.4 任务1 / v1.6.5）：捕获中照常转发给当前窗口（VSCode 等应用继续用 ESC 取消/关菜单），
		// G 模式连续按 N 次（默认 3，可由 /wl escpress 2-20 配置；J 模式单次 ESC 立即退出；间隔 ≤1500ms、中间无其他键 press/repeat）
		// 才退出捕获（键盘+鼠标全部解绑）。
		// 第 N 次触发退出后的配对 ESC release 由状态机 pending 标记消费，不漏给游戏菜单或 hover 的共享窗口。
		// 未捕获且无 pending 时 ESC 照常转发给 hover 的共享窗口或漏给游戏（打开游戏菜单，旧语义不动）。
		if(key == GLFW.GLFW_KEY_ESCAPE) {
			boolean captureActive = keyboardCaptureMode != KeyboardCaptureMode.NONE;
			EscExitSequence.Result escResult = escExit.onKey(action, true, false, escNowMs);
			if(escResult.consumed()) {
				if(captureActive) {
					forwardKeyInCapture(key, scancode, action, modifiers);
				}
				if(escResult.exitTriggered()) {
					if(dev.evvie.waylandcraft.utils.WcLogging.verbose()) {
						int escTotal = escExit.requiredPresses();
						WaylandCraftCommon.LOGGER.info("[kb] ESC 连续 {}/{} 次 → 退出键盘捕获 (action={}, shared={})",
							escTotal, escTotal, action, sharedKeyboardCapture != null);
					}
					disableKeyboardCapture();
				}
				else if(dev.evvie.waylandcraft.utils.WcLogging.verbose()) {
					if(captureActive) {
						WaylandCraftCommon.LOGGER.info("[kb] ESC 转发 action={} 进度 {}/{}",
							action, escResult.count(), escExit.requiredPresses());
					}
					else {
						WaylandCraftCommon.LOGGER.info("[kb] 消费退出后的 ESC action={}（防泄漏到菜单/共享 hover）", action);
					}
				}
				return true;
			}
		}

		// Ctrl + 方向键：**与相邻窗口交换位置**（0=上 1=下 2=左 3=右）。
		// 布局启用并初始化时：核心窗口与该方向相邻窗口交换排序（位置真的互换），
		// 左/右环绕、上/下跨层环绕。布局未启用时：无条件调用 moveFrontWindow(dir)
		// （v0.2.37 语义自由移动窗口）。
		if(action == GLFW.GLFW_PRESS && (modifiers & GLFW.GLFW_MOD_CONTROL) != 0) {
			int dir = switch(key) {
				case GLFW.GLFW_KEY_UP -> 0;
				case GLFW.GLFW_KEY_DOWN -> 1;
				case GLFW.GLFW_KEY_LEFT -> 2;
				case GLFW.GLFW_KEY_RIGHT -> 3;
				default -> -1;
			};
			if(dir >= 0) {
				WaylandCraftCommon.LOGGER.info("[swap] Ctrl+方向键 dir={} layoutEnabled={} layoutInit={} localDisplays={} sharedDisplays={} takeover={}",
					dir, layoutManager.isEnabled(), layoutManager.isInitialized(), displays.size(), sharedDisplays.size(), takeovers.size());
				// v1.6.7 任务1：接管激活时 Ctrl+方向键让最新接管窗口“离开”（恢复旧绑定/核心），
				// 无接管时保持既有 swapCore/moveFrontWindow 语义不变
				if(!takeovers.isEmpty() && releaseTopTakeover(dir)) {
					return true;
				}
				if(layoutManager.isEnabled() && layoutManager.isInitialized()) {
					if(layoutManager.swapCore(dir)) {
						refreshBindingAfterCoreSwitch(findCoreDisplay(), "Ctrl+方向键");
					}
				} else {
					moveFrontWindow(dir);
				}
				return true;
			}
		}

		if(keyboardCaptureMode == KeyboardCaptureMode.NONE) {
			// 未捕获：hover 共享窗口时按键直接转发（对准窗口即操作窗口，无需先绑定）；
			// 仅观看权限不发包并在按下时提示（本地权限门）。
			if(hoveredSharedDisplay != null) {
				if(!SharedWindowClientHandler.isRemoteControlEnabled()) return false;
				if(!canControlShared(hoveredSharedDisplay)) {
					if(action == GLFW.GLFW_PRESS) notifyNoSharedControl(hoveredSharedDisplay);
					return true;
				}
				forwardSharedKey(hoveredSharedDisplay.getWindowHandle(), key, action, modifiers);
				return true;
			}
			// hover 已丢失：补发旧窗口仍按住的键 release（防止远端窗口卡 Shift/CapsLock）
			if(!pressedForwardKeys.isEmpty() && lastKeyForwardHandle >= 0) {
				releaseAllForwardedKeys(lastKeyForwardHandle);
			}
			return false;
		}

		// 共享键盘捕获：按键走网络转发到发送端注入真实窗口
		if(sharedKeyboardCapture != null) {
			if(!canControlShared(sharedKeyboardCapture)) {
				disableKeyboardCapture();
				return true;
			}
			forwardSharedKey(sharedKeyboardCapture.getWindowHandle(), key, action, modifiers);
			return true;
		}

		if(bridge == null) return true;

		// 本地路径焦点自愈：转发前确保焦点在 hover 窗口（幂等；防止焦点被意外清掉
		// 后按键被 Rust 丢弃——这是"键盘输入不能穿透窗口"的最后一道保险）。
		ensureKeyboardFocus("onKeyPress");

		// [kb-debug] 本地转发：P2-13 每键刷屏 → debug（诊断时 -Dwaylandcraft.debug 或 log4j 配置开）
		WaylandCraftCommon.LOGGER.debug("[kb-debug] 本地转发 key={} scancode={} action={} ({} -> bridge)",
			key, scancode, action,
			action == GLFW.GLFW_PRESS ? "pressKey" : action == GLFW.GLFW_RELEASE ? "releaseKey" : "repeatKey");

		// 本地 bridge 路径三态完整透传（Rust keyboardInput 0=release 1=press 2=repeat）。
		// 之前 REPEAT 在这里被吞掉 → 长按失效（窗口收不到重复按键）。
		// pressedForwardKeys/forwardedMods 只属于共享窗口网络转发，本地路径直接透传。
		if(action == GLFW.GLFW_PRESS) {
			bridge.pressKey(scancode);
		}
		else if(action == GLFW.GLFW_RELEASE) {
			bridge.releaseKey(scancode);
		}
		else if(action == GLFW.GLFW_REPEAT) {
			bridge.repeatKey(scancode);
		}

		return true;
	}

	/**
	 * 捕获态单键转发（ESC 与普通键共用）：共享捕获走网络 forwardSharedKey，
	 * 本地捕获走 bridge.pressKey/repeatKey/releaseKey（三态完整透传，先自愈焦点）。
	 */
	private void forwardKeyInCapture(int key, int scancode, int action, int modifiers) {
		if(sharedKeyboardCapture != null) {
			if(!canControlShared(sharedKeyboardCapture)) {
				disableKeyboardCapture();
				return;
			}
			forwardSharedKey(sharedKeyboardCapture.getWindowHandle(), key, action, modifiers);
			return;
		}
		if(bridge == null) return;
		ensureKeyboardFocus("onKeyPress");
		if(action == GLFW.GLFW_PRESS) {
			bridge.pressKey(scancode);
		}
		else if(action == GLFW.GLFW_RELEASE) {
			bridge.releaseKey(scancode);
		}
		else if(action == GLFW.GLFW_REPEAT) {
			bridge.repeatKey(scancode);
		}
	}

	/**
	 * 转发单个按键到共享窗口（配对跟踪：press 记入、release 移除；目标窗口切换时先补发旧窗口 release，防卡键）。
	 *
	 * 修饰键处理（修复"浏览器快捷键失效/只有单键有效"）：
	 *  - 修饰键事件本身：立即转发 press/release，并更新 forwardedMods；
	 *  - 普通键事件：先调用 syncForwardedModifiers 把远端修饰键状态对齐到本次事件的
	 *    modifiers（只发差异），再转发该键。这样即使某些平台（如 Android 物理键盘）
	 *    GLFW 漏发修饰键事件，只要普通键事件的 modifiers 正确，组合键就能在远端生效。
	 */
	private void forwardSharedKey(long handle, int key, int action, int modifiers) {
		if(handle != lastKeyForwardHandle) {
			releaseAllForwardedKeys(lastKeyForwardHandle);
			lastKeyForwardHandle = handle;
		}

		// 修饰键：按事件本身更新状态并转发（忽略 event.modifiers，避免重复/错乱）
		int modBit = glfwModifierBit(key);
		if(modBit != 0) {
			if(action == GLFW.GLFW_PRESS) {
				if((forwardedMods & modBit) == 0) {
					forwardedMods |= modBit;
					forwardModifierKey(handle, key, true);
				}
			}
			else if(action == GLFW.GLFW_RELEASE) {
				if((forwardedMods & modBit) != 0) {
					forwardedMods &= ~modBit;
					forwardModifierKey(handle, key, false);
				}
			}
			return;
		}

		// 普通键：先把远端修饰键状态同步到本次事件的 modifiers，再转发该键。
		// ⑨ v1.4.9：key 字段由 X11 keysym 改为 **GLFW keycode** 原值——
		// wayland owner 直接走 scancode 注入链（glfwGetKeyScancode→bridge），
		// X11 owner 在本地 glfwKeyToKeysym 转换（两端同批交付，协议语义同步变更）。
		syncForwardedModifiers(handle, modifiers);

		if(action == GLFW.GLFW_PRESS) {
			pressedForwardKeys.add(key);
			SharedWindowClientHandler.sendInteraction(handle, SharedWindowInteractionPayload.InteractionType.KEY_PRESS,
					0, 0, 0, key);
		}
		else if(action == GLFW.GLFW_RELEASE) {
			pressedForwardKeys.remove(key);
			SharedWindowClientHandler.sendInteraction(handle, SharedWindowInteractionPayload.InteractionType.KEY_RELEASE,
					0, 0, 0, key);
		}
		else if(action == GLFW.GLFW_REPEAT) {
			// 长按透传（需求1 补全）：共享窗口网络转发路径之前只处理 PRESS/RELEASE，
			// REPEAT 被静默丢弃 → 远端窗口长按失效。⑨ 改发 KEY_REPEAT 专用类型：
			// wayland owner 走 bridge.repeatKey（wl repeat 语义），X11 owner 降级重复 down；
			// 配对集合保持原有记录（press 已加入），只确保万一漏记时补上。
			pressedForwardKeys.add(key);
			SharedWindowClientHandler.sendInteraction(handle, SharedWindowInteractionPayload.InteractionType.KEY_REPEAT,
					0, 0, 0, key);
		}
	}

	/** 转发单个修饰键 press/release（与普通键同一配对集合，releaseAllForwardedKeys 统一兜底） */
	private void forwardModifierKey(long handle, int key, boolean pressed) {
		if(pressed) {
			pressedForwardKeys.add(key);
			SharedWindowClientHandler.sendInteraction(handle, SharedWindowInteractionPayload.InteractionType.KEY_PRESS,
					0, 0, 0, key);
		}
		else {
			pressedForwardKeys.remove(key);
			SharedWindowClientHandler.sendInteraction(handle, SharedWindowInteractionPayload.InteractionType.KEY_RELEASE,
					0, 0, 0, key);
		}
	}

	/**
	 * 把远端修饰键状态对齐到 desiredMods（GLFW_MOD_* 掩码），只发差异。
	 * 保证 Ctrl+B / Shift+字母 / Ctrl+C/V 等组合键在远端 X11 窗口生效。
	 */
	private void syncForwardedModifiers(long handle, int desiredMods) {
		final int[] modKeys = {
			GLFW.GLFW_KEY_LEFT_CONTROL, GLFW.GLFW_KEY_LEFT_SHIFT,
			GLFW.GLFW_KEY_LEFT_ALT, GLFW.GLFW_KEY_LEFT_SUPER
		};
		final int[] modBits = {
			GLFW.GLFW_MOD_CONTROL, GLFW.GLFW_MOD_SHIFT,
			GLFW.GLFW_MOD_ALT, GLFW.GLFW_MOD_SUPER
		};
		for(int i = 0; i < modBits.length; i++) {
			boolean want = (desiredMods & modBits[i]) != 0;
			boolean have = (forwardedMods & modBits[i]) != 0;
			if(want && !have) {
				forwardedMods |= modBits[i];
				forwardModifierKey(handle, modKeys[i], true);
			}
			else if(!want && have) {
				forwardedMods &= ~modBits[i];
				forwardModifierKey(handle, modKeys[i], false);
			}
		}
	}

	/** GLFW key → GLFW_MOD_* 位（非修饰键返回 0） */
	private static int glfwModifierBit(int key) {
		return switch(key) {
			case GLFW.GLFW_KEY_LEFT_CONTROL, GLFW.GLFW_KEY_RIGHT_CONTROL -> GLFW.GLFW_MOD_CONTROL;
			case GLFW.GLFW_KEY_LEFT_SHIFT, GLFW.GLFW_KEY_RIGHT_SHIFT -> GLFW.GLFW_MOD_SHIFT;
			case GLFW.GLFW_KEY_LEFT_ALT, GLFW.GLFW_KEY_RIGHT_ALT -> GLFW.GLFW_MOD_ALT;
			case GLFW.GLFW_KEY_LEFT_SUPER, GLFW.GLFW_KEY_RIGHT_SUPER -> GLFW.GLFW_MOD_SUPER;
			default -> 0;
		};
	}

	/** 向窗口补发所有仍按住的键的 release（窗口切换/退出绑定时调用，防止远端窗口卡 Shift/CapsLock） */
	private void releaseAllForwardedKeys(long handle) {
		forwardedMods = 0;
		if(handle < 0 || pressedForwardKeys.isEmpty()) return;
		for(int key : pressedForwardKeys) {
			SharedWindowClientHandler.sendInteraction(handle, SharedWindowInteractionPayload.InteractionType.KEY_RELEASE,
					0, 0, 0, key);
		}
		pressedForwardKeys.clear();
		lastKeyForwardHandle = -1;
	}

	/**
	 * GLFW keycode → X11 keysym。
	 * ⑨ v1.4.9 起 owner X11 分支在本地做此转换（wire 上 key=GLFW keycode）；
	 * wayland owner 不用此函数（走 scancode 链）。
	 * 覆盖字母/数字/功能键/方向键/修饰键/常用符号；未知键原样返回（可能无效但不会崩）。
	 */
	public static int glfwKeyToKeysym(int key) {
		if(key >= GLFW.GLFW_KEY_A && key <= GLFW.GLFW_KEY_Z) {
			return key + 0x20; // 'A'-'Z' (0x41-0x5A) → 'a'-'z' (0x61-0x7A)
		}
		if(key >= GLFW.GLFW_KEY_0 && key <= GLFW.GLFW_KEY_9) {
			return key; // '0'-'9' (0x30-0x39) 与 X11 数字 keysym 一致
		}
		if(key >= GLFW.GLFW_KEY_F1 && key <= GLFW.GLFW_KEY_F25) {
			return 0xFFBE + (key - GLFW.GLFW_KEY_F1); // XK_F1 = 0xFFBE
		}
		if(key >= GLFW.GLFW_KEY_KP_0 && key <= GLFW.GLFW_KEY_KP_9) {
			return 0xFFB0 + (key - GLFW.GLFW_KEY_KP_0); // XK_KP_0 = 0xFFB0
		}
		return switch(key) {
			case GLFW.GLFW_KEY_ESCAPE -> 0xFF1B;      // XK_Escape
			case GLFW.GLFW_KEY_ENTER, GLFW.GLFW_KEY_KP_ENTER -> 0xFF0D; // XK_Return
			case GLFW.GLFW_KEY_TAB -> 0xFF09;         // XK_Tab
			case GLFW.GLFW_KEY_BACKSPACE -> 0xFF08;   // XK_BackSpace
			case GLFW.GLFW_KEY_SPACE -> 0x20;         // XK_space
			case GLFW.GLFW_KEY_LEFT_SHIFT -> 0xFFE1;  // XK_Shift_L
			case GLFW.GLFW_KEY_RIGHT_SHIFT -> 0xFFE2; // XK_Shift_R
			case GLFW.GLFW_KEY_LEFT_CONTROL -> 0xFFE3; // XK_Control_L
			case GLFW.GLFW_KEY_RIGHT_CONTROL -> 0xFFE4; // XK_Control_R
			case GLFW.GLFW_KEY_LEFT_ALT -> 0xFFE9;    // XK_Alt_L
			case GLFW.GLFW_KEY_RIGHT_ALT -> 0xFE03;   // ISO_Level3_Shift (AltGr)
			case GLFW.GLFW_KEY_LEFT_SUPER -> 0xFFEB;  // XK_Super_L
			case GLFW.GLFW_KEY_RIGHT_SUPER -> 0xFFEC; // XK_Super_R
			case GLFW.GLFW_KEY_CAPS_LOCK -> 0xFFE5;   // XK_Caps_Lock
			case GLFW.GLFW_KEY_PRINT_SCREEN -> 0xFF61; // XK_Print
			case GLFW.GLFW_KEY_PAUSE -> 0xFF13;        // XK_Pause
			case GLFW.GLFW_KEY_SCROLL_LOCK -> 0xFF14;  // XK_Scroll_Lock
			case GLFW.GLFW_KEY_MENU -> 0xFF67;         // XK_Menu
			case GLFW.GLFW_KEY_KP_DECIMAL -> 0xFFAE;   // XK_KP_Decimal
			case GLFW.GLFW_KEY_UP -> 0xFF52;          // XK_Up
			case GLFW.GLFW_KEY_DOWN -> 0xFF54;        // XK_Down
			case GLFW.GLFW_KEY_LEFT -> 0xFF51;        // XK_Left
			case GLFW.GLFW_KEY_RIGHT -> 0xFF53;       // XK_Right
			case GLFW.GLFW_KEY_HOME -> 0xFF50;        // XK_Home
			case GLFW.GLFW_KEY_END -> 0xFF57;         // XK_End
			case GLFW.GLFW_KEY_PAGE_UP -> 0xFF55;     // XK_Page_Up
			case GLFW.GLFW_KEY_PAGE_DOWN -> 0xFF56;   // XK_Page_Down
			case GLFW.GLFW_KEY_DELETE -> 0xFFFF;      // XK_Delete
			case GLFW.GLFW_KEY_INSERT -> 0xFF63;      // XK_Insert
			case GLFW.GLFW_KEY_MINUS -> 0x2D;         // '-'
			case GLFW.GLFW_KEY_EQUAL -> 0x3D;         // '='
			case GLFW.GLFW_KEY_LEFT_BRACKET -> 0x5B;  // '['
			case GLFW.GLFW_KEY_RIGHT_BRACKET -> 0x5D; // ']'
			case GLFW.GLFW_KEY_BACKSLASH -> 0x5C;     // '\'
			case GLFW.GLFW_KEY_SEMICOLON -> 0x3B;     // ';'
			case GLFW.GLFW_KEY_APOSTROPHE -> 0x27;    // '\''
			case GLFW.GLFW_KEY_GRAVE_ACCENT -> 0x60;  // '`'
			case GLFW.GLFW_KEY_COMMA -> 0x2C;         // ','
			case GLFW.GLFW_KEY_PERIOD -> 0x2E;        // '.'
			case GLFW.GLFW_KEY_SLASH -> 0x2F;         // '/'
			case GLFW.GLFW_KEY_KP_ADD -> 0xFFAB;      // XK_KP_Add
			case GLFW.GLFW_KEY_KP_SUBTRACT -> 0xFFAD; // XK_KP_Subtract
			case GLFW.GLFW_KEY_KP_MULTIPLY -> 0xFFAA; // XK_KP_Multiply
			case GLFW.GLFW_KEY_KP_DIVIDE -> 0xFFAF;   // XK_KP_Divide
			default -> key;
		};
	}
	
	/**
	 * GLFW 鼠标按钮 → X11 按钮号（XTest / wire 协议用）：1=左 2=中 3=右，
	 * 侧键 8/9（v1.6.20 修复旧默认 button+1 把侧键 3 映射成滚轮上 4 的 bug）。
	 */
	public static int glfwButtonToX11(int button) {
		return switch(button) {
			case 0 -> 1;  // 左键
			case 1 -> 3;  // 右键
			case 2 -> 2;  // 中键
			case 3 -> 8;  // 后退/侧键
			case 4 -> 9;  // 前进
			default -> button + 5;
		};
	}
	
	/**
	 * 键码校正。**实测证据：GLFW 在 Linux（X11 与 Wayland）返回的 scancode 已经是
	 * X11/xkb keycode（= evdev + 8）**：
	 *   - 实测日志 mixin onPress key=87(W) scancode=25、key=280(CapsLock) scancode=66
	 *     —— W 的 X11 keycode=25（evdev=17）、CapsLock 的 X11 keycode=66（evdev=58）。
	 *
	 * Rust 侧（keyboard_update_xkb / keyboard_key）统一用 `key - 8` 把这里传过去的
	 * X11 keycode 还原为 evdev 键码：xkb_state 更新、pressed_keys、以及发往窗口的
	 * wl_keyboard.key 键码（协议要求 evdev）全部正确。
	 *
	 * **曾经在这里 wayland 平台 `scancode += 8` 是"键盘穿透"总根因**：GLFW 已给
	 * X11 keycode，再 +8 → evdev+16，Rust -8 还原后仍是 X11 keycode（evdev+8）→
	 * 发给窗口的键码全部错位 +8：
	 *   - Caps Lock 发 66（evdev 66 不是 Caps Lock）→ xkb 锁定位不翻转、Firefox 不切换 → 永远小写；
	 *   - Ctrl_L 发 37（evdev 37 不是 Ctrl）→ 修饰键错位 → Ctrl+C/L 等快捷键全部失效；
	 *   - 普通字母（W=25 → evdev 25=KEY_P）→ 窗口收到别的键。
	 * 修复：不再 +8，原样返回（两个平台 GLFW 都已是 X11 keycode）。
	 */
	public static int correctScancode(int scancode) {
		return scancode;
	}
	
	/**
	 * 用 Ctrl+方向键调整"面前的窗口"位置。
	 * @param dir 0=上 1=下 2=左 3=右（以玩家视角为基准）
	 */
	private void moveFrontWindow(int dir) {
		if(settings == null) return;
		
		WindowDisplay target = null;
		if(hoveredDisplay != null && hoveredDisplay.dist >= 0) {
			target = hoveredDisplay.target;
		}
		else {
			Camera cam = Minecraft.getInstance().gameRenderer.getMainCamera();
			Vec3 pos = cam.position();
			Vec3 look = new Vec3(cam.forwardVector());
			double best = Double.POSITIVE_INFINITY;
			for(WindowDisplay d : displays) {
				DisplayHitResult hit = d.intersect(pos, look);
				if(hit == null || hit.isMiss()) continue;
				double dist = hit.position.distanceToSqr(pos);
				if(dist < best) {
					best = dist;
					target = d;
				}
			}
		}
		if(target == null) {
			return;
		}
		moveDisplayInDirection(target, dir);
	}

	/** 按玩家视角方向平移指定窗口（moveFrontWindow / 接管窗口释放共用；布局关闭时用）。 */
	private void moveDisplayInDirection(@Nullable WindowDisplay target, int dir) {
		if(target == null || settings == null) return;
		double step = settings.getMoveStep();
		if(step <= 0) step = 0.5;
		Camera cam = Minecraft.getInstance().gameRenderer.getMainCamera();
		if(cam == null) return;
		Vec3 look = new Vec3(cam.forwardVector());
		look = new Vec3(look.x, 0, look.z);
		if(look.lengthSqr() < 1e-6) look = new Vec3(0, 0, 1);
		look = look.normalize();
		Vec3 right = look.cross(new Vec3(0, 1, 0)); // 玩家右手方向（水平）

		Vec3 move = switch(dir) {
			case 0 -> new Vec3(0, step, 0);   // 上
			case 1 -> new Vec3(0, -step, 0);  // 下
			case 2 -> right.scale(-step);     // 左
			case 3 -> right.scale(step);      // 右
			default -> Vec3.ZERO;
		};

		target.pivot = target.pivot.add(move);
		target.clampVertical();
	}
	
	private void anchorToParent(WLCPopup popup) {
		WindowDisplay window = displays.stream().filter((w) -> w.window == popup).findAny().orElse(null);
		WindowDisplay parent = displays.stream().filter((w) -> w.window == popup.getParent()).findAny().orElse(null);
		
		if(window == null || parent == null) return;
		
		// If the parent is also a popup, first make it anchor itself
		if(parent.window instanceof WLCPopup) {
			anchorToParent((WLCPopup) parent.window);
		}
		
		window.rotate(parent.normal(), parent.down());
		window.moveOrigin(parent.localToWorld(popup.offsetX, popup.offsetY, 0.01));
	}
	
	public static enum KeyboardCaptureMode {
		
		NONE, CAPTURE, HARD_CAPTURE;
		
	}
	
	public static class PointerCapture {
		
		public WLCSurface surface;
		
		// Pointer capture entry surface-local coordinates
		public double x;
		public double y;
		
		// 应用是否申请过 zwp_pointer_constraints 指针锁（游戏类）：
		// true → onMouseTurn 用 sendRelativeMotion（相对移动，锁内标准路径）；
		// false（浏览器/桌面应用）→ 用绝对虚拟光标 sendMotionRefocus 移动窗口内光标。
		public boolean relativeLocked = false;
		
		public HashSet<Integer> pressedButtons = new HashSet<Integer>();
		
		public PointerCapture(WLCSurface surface, double x, double y) {
			this.surface = surface;
			this.x = x;
			this.y = y;
		}
		
	}
	
	/** 共享窗口"游戏模式"指针捕获：J 绑定共享窗口后鼠标事件全部转发该窗口（不依赖 hover） */
	public static class SharedPointerCapture {
		
		public final long windowHandle;
		public SharedWindowDisplay display;
		
		// 窗口内虚拟光标位置（像素，相对窗口左上角，含 xoff/yoff）
		public double x;
		public double y;
		
		public HashSet<Integer> pressedButtons = new HashSet<Integer>();
		
		public SharedPointerCapture(long windowHandle, SharedWindowDisplay display, double x, double y) {
			this.windowHandle = windowHandle;
			this.display = display;
			this.x = x;
			this.y = y;
		}
		
	}
	
}

