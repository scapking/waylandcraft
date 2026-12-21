package dev.evvie.waylandcraft.command;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.jetbrains.annotations.Nullable;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.DoubleArgumentType;
import com.mojang.brigadier.arguments.FloatArgumentType;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;

import dev.evvie.waylandcraft.ChildWindowPolicy;
import dev.evvie.waylandcraft.EscExitSequence;
import dev.evvie.waylandcraft.WaylandCraft;
import dev.evvie.waylandcraft.WindowDisplay;
import dev.evvie.waylandcraft.WindowSizePolicy;
import dev.evvie.waylandcraft.WindowTemplateManager;
import dev.evvie.waylandcraft.bridge.WaylandCraftBridge;
import dev.evvie.waylandcraft.bridge.WLCToplevel;
import dev.evvie.waylandcraft.capture.PipeWireCaptureManager;
import dev.evvie.waylandcraft.capture.VirtualCaptureWindow;
import dev.evvie.waylandcraft.desktop.DesktopEntry;
import dev.evvie.waylandcraft.grabs.WindowGrab;
import dev.evvie.waylandcraft.gui.WindowManagerScreen;
import dev.evvie.waylandcraft.localmode.LocalDirectDisplay;
import dev.evvie.waylandcraft.localmode.LocalModePolicy;
import dev.evvie.waylandcraft.localmode.LocalModePolicy.WindowDisplayMode;
import dev.evvie.waylandcraft.render.SharedWindowDisplay;
import dev.evvie.waylandcraft.render.WindowBrightness;
import dev.evvie.waylandcraft.render.WindowDeband;
import dev.evvie.waylandcraft.render.WindowSurfaceGeometry;
import dev.evvie.waylandcraft.placement.WindowPlacementMemory;
import dev.evvie.waylandcraft.network.PermissionCommandPayload;
import dev.evvie.waylandcraft.network.SharedWindowClientHandler;
import dev.evvie.waylandcraft.network.SharedWindowPermCommandPayload;
import dev.evvie.waylandcraft.settings.WaylandCraftSettings;
import dev.evvie.waylandcraft.shared.ImageCapture;
import dev.evvie.waylandcraft.shared.WindowPermission;
import dev.evvie.waylandcraft.shared.WindowShareManager;
import dev.evvie.waylandcraft.utils.X11WindowLister;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.minecraft.commands.CommandBuildContext;
import net.minecraft.network.chat.Component;
import net.minecraft.world.phys.Vec3;

public class WaylandCraftCommand {

	private static final String SHORT_PREFIX = "0x";

	// v1.6 曲面/直屏：/wl screen curve 无参默认角 / 显式曲面最小角 / 全局上限。
	// 几何侧防御钳制（NaN/越界）统一在 WindowSurfaceGeometry.clampAngle。
	static final double DEFAULT_CURVE_ANGLE = 45.0;
	static final double MIN_CURVE_ANGLE = 10.0;
	static final double MAX_CURVE_ANGLE = 120.0;

	public static void register() {
		ClientCommandRegistrationCallback.EVENT.register(WaylandCraftCommand::registerCommands);
	}

	// package-private：命令解析测试（WaylandCraftCommandScreenTest）直接建树断言语法，
	// 行为与 private 等价（仅注册点与本包测试可见）。
	static void registerCommands(CommandDispatcher<FabricClientCommandSource> dispatcher, CommandBuildContext registryAccess) {
		dispatcher.register(
			ClientCommands.literal("wl")
				.executes(WaylandCraftCommand::showHelp)
				.then(ClientCommands.literal("help")
					.executes(WaylandCraftCommand::showHelp)
					.then(ClientCommands.literal("all")
						.executes(WaylandCraftCommand::showHelpAll)
					)
				)
				.then(ClientCommands.literal("list")
					.executes(WaylandCraftCommand::listApps)
					.then(ClientCommands.literal("windows")
						.executes(WaylandCraftCommand::listWindows)
					)
					.then(ClientCommands.literal("apps")
						.executes(WaylandCraftCommand::listApps)
					)
					.then(ClientCommands.literal("desktop")
						.executes(WaylandCraftCommand::listDesktopWindows)
					)
				)
				.then(ClientCommands.literal("launch")
					.then(ClientCommands.argument("app_name", StringArgumentType.greedyString())
						.executes(WaylandCraftCommand::launchWindow)
					)
				)
				// v1.6.7 任务2：把指定窗口设为键盘绑定/核心窗口（支持 hovered/core/bound 关键词与虚拟捕获句柄）
				.then(ClientCommands.literal("target")
					.then(ClientCommands.argument("window", StringArgumentType.word())
						.then(ClientCommands.literal("bind")
							.executes(WaylandCraftCommand::targetBind)
						)
						.then(ClientCommands.literal("core")
							.executes(WaylandCraftCommand::targetCore)
						)
					)
				)
				.then(ClientCommands.literal("bind")
					.then(ClientCommands.argument("window", StringArgumentType.word())
						.executes(WaylandCraftCommand::targetBind)
					)
				)
				.then(ClientCommands.literal("core")
					.then(ClientCommands.argument("window", StringArgumentType.word())
						.executes(WaylandCraftCommand::targetCore)
					)
				)
				.then(ClientCommands.literal("give")
					.then(ClientCommands.argument("handle", StringArgumentType.word())
						.executes(WaylandCraftCommand::giveWindowItem)
					)
				)
				.then(ClientCommands.literal("take")
					.then(ClientCommands.argument("handle", StringArgumentType.word())
						.executes(WaylandCraftCommand::takeWindowItem)
					)
				)
				.then(ClientCommands.literal("capture")
					.executes(WaylandCraftCommand::captureWindow)
					.then(ClientCommands.literal("stop")
						.executes(WaylandCraftCommand::captureStop)
					)
					.then(ClientCommands.literal("list")
						.executes(WaylandCraftCommand::captureList)
					)
					.then(ClientCommands.literal("monitor")
						.then(ClientCommands.argument("connector", StringArgumentType.word())
							.executes(WaylandCraftCommand::captureMonitor)
						)
					)
					.then(ClientCommands.literal("area")
						.then(ClientCommands.argument("x", IntegerArgumentType.integer())
							.then(ClientCommands.argument("y", IntegerArgumentType.integer())
								.then(ClientCommands.argument("width", IntegerArgumentType.integer(1, 16384))
									.then(ClientCommands.argument("height", IntegerArgumentType.integer(1, 16384))
										.executes(WaylandCraftCommand::captureArea)
									)
								)
							)
						)
					)
				)
				.then(ClientCommands.literal("grab")
					.then(ClientCommands.argument("handle", StringArgumentType.word())
						.executes(WaylandCraftCommand::grabWindow)
					)
				)
				.then(ClientCommands.literal("place")
					.then(ClientCommands.argument("handle", StringArgumentType.word())
						.executes(WaylandCraftCommand::placeWindow)
						.then(ClientCommands.argument("distance", DoubleArgumentType.doubleArg(1, 6))
							.executes(WaylandCraftCommand::placeWindow)
						)
					)
				)
				.then(ClientCommands.literal("show")
					.then(ClientCommands.argument("handle", StringArgumentType.word())
						.executes(WaylandCraftCommand::showWindow)
					)
				)
				.then(ClientCommands.literal("hide")
					.then(ClientCommands.argument("handle", StringArgumentType.word())
						.executes(WaylandCraftCommand::hideWindow)
					)
				)
				.then(ClientCommands.literal("pin")
					.then(ClientCommands.argument("handle", StringArgumentType.word())
						.executes(WaylandCraftCommand::pinWindow)
					)
				)
				.then(ClientCommands.literal("unpin")
					.then(ClientCommands.argument("handle", StringArgumentType.word())
						.executes(WaylandCraftCommand::unpinWindow)
					)
				)
					.then(ClientCommands.literal("close")
						.executes(WaylandCraftCommand::closeHoveredWindow)
						.then(ClientCommands.argument("handle", StringArgumentType.word())
							.executes(WaylandCraftCommand::closeWindow)
							// force=强制终止进程树（非 force 默认优雅请求 xdg_toplevel.close）
							.then(ClientCommands.literal("force")
								.executes(WaylandCraftCommand::closeWindowForce)
							)
						)
					)
				.then(ClientCommands.literal("resize")
					.then(ClientCommands.argument("handle", StringArgumentType.word())
						.then(ClientCommands.argument("width", IntegerArgumentType.integer(1, 10000))
							.then(ClientCommands.argument("height", IntegerArgumentType.integer(1, 10000))
								.executes(WaylandCraftCommand::resizeWindow)
							)
						)
					)
				)
				// v1.6.4 任务1：全局输出/全屏分辨率（auto|WxH；/wl resize 单窗尺寸不受它限制）
				.then(ClientCommands.literal("resolution")
					.executes(WaylandCraftCommand::showGlobalResolution)
					.then(ClientCommands.literal("auto")
						.executes(WaylandCraftCommand::resetGlobalResolution)
					)
					.then(ClientCommands.argument("width", IntegerArgumentType.integer(1, 10000))
						.then(ClientCommands.argument("height", IntegerArgumentType.integer(1, 10000))
							.executes(WaylandCraftCommand::setGlobalResolution)
						)
					)
				)
				.then(ClientCommands.literal("localitems")
					.then(ClientCommands.argument("mode", StringArgumentType.word())
						.suggests((ctx, builder) -> {
							builder.suggest("auto"); builder.suggest("items"); builder.suggest("display");
							return builder.buildFuture();
						})
						.executes(WaylandCraftCommand::setLocalItems)
					)
					.executes(WaylandCraftCommand::showLocalItems)
				)
				.then(ClientCommands.literal("settings")
					.then(ClientCommands.literal("list")
						.executes(WaylandCraftCommand::listSettings)
						.then(ClientCommands.literal("all")
							.executes(WaylandCraftCommand::listSettingsAll)
						)
					)
					.then(ClientCommands.literal("set")
						.then(ClientCommands.argument("key", StringArgumentType.word())
							.then(ClientCommands.argument("value", StringArgumentType.word())
								.executes(WaylandCraftCommand::setSetting)
							)
						)
					)
				)
				// v1.6 曲面/直屏（纯客户端视图状态，观众各自生效，不进协议）
				.then(ClientCommands.literal("screen")
					.then(ClientCommands.literal("flat")
						.executes(WaylandCraftCommand::screenFlat)
					)
					.then(ClientCommands.literal("curve")
						.executes(WaylandCraftCommand::screenCurveDefault)
						.then(ClientCommands.argument("angle", DoubleArgumentType.doubleArg(MIN_CURVE_ANGLE, MAX_CURVE_ANGLE))
							.suggests((ctx, builder) -> {
								builder.suggest("10"); builder.suggest("30"); builder.suggest("45");
								builder.suggest("60"); builder.suggest("90"); builder.suggest("120");
								return builder.buildFuture();
							})
							.executes(WaylandCraftCommand::screenCurve)
						)
					)
					.then(ClientCommands.literal("angle")
						.then(ClientCommands.argument("angle", DoubleArgumentType.doubleArg(0, MAX_CURVE_ANGLE))
							.suggests((ctx, builder) -> {
								builder.suggest("0"); builder.suggest("10"); builder.suggest("45");
								builder.suggest("60"); builder.suggest("90"); builder.suggest("120");
								return builder.buildFuture();
							})
							.executes(WaylandCraftCommand::screenAngle)
						)
					)
					.then(ClientCommands.literal("status")
						.executes(WaylandCraftCommand::screenStatus)
					)
				)
				// v1.6.4 任务2：全部窗口默认亮度（持久化 windowBrightness；0.2–3.0）
				.then(ClientCommands.literal("brightness")
					.executes(WaylandCraftCommand::showWindowBrightness)
					.then(ClientCommands.literal("reset")
						.executes(WaylandCraftCommand::resetWindowBrightness)
					)
					.then(ClientCommands.argument("value", DoubleArgumentType.doubleArg(WindowBrightness.MIN, WindowBrightness.MAX))
						.suggests((ctx, builder) -> {
							builder.suggest("0.5"); builder.suggest("0.8"); builder.suggest("1");
							builder.suggest("1.2"); builder.suggest("1.5"); builder.suggest("2");
							return builder.buildFuture();
						})
						.executes(WaylandCraftCommand::setWindowBrightness)
					)
				)
				// v1.6.4 追加：窗口离屏合成去色带开关（持久化 windowDeband；默认 on）
				.then(ClientCommands.literal("deband")
					.executes(WaylandCraftCommand::showWindowDeband)
					.then(ClientCommands.literal("on")
						.executes(WaylandCraftCommand::enableWindowDeband)
					)
					.then(ClientCommands.literal("off")
						.executes(WaylandCraftCommand::disableWindowDeband)
					)
				)
				// v1.6.4 追加 / v1.6.7 overlay 默认：子窗口新开摆位（overlay|above|left|right|auto；持久化 childWindowPlacement）
				.then(ClientCommands.literal("childlayout")
					.executes(WaylandCraftCommand::showChildLayout)
					.then(ClientCommands.literal("overlay")
						.executes(ctx -> applyChildLayout(ctx, ChildWindowPolicy.Placement.OVERLAY))
					)
					.then(ClientCommands.literal("above")
						.executes(ctx -> applyChildLayout(ctx, ChildWindowPolicy.Placement.ABOVE))
					)
					.then(ClientCommands.literal("left")
						.executes(ctx -> applyChildLayout(ctx, ChildWindowPolicy.Placement.LEFT))
					)
					.then(ClientCommands.literal("right")
						.executes(ctx -> applyChildLayout(ctx, ChildWindowPolicy.Placement.RIGHT))
					)
					.then(ClientCommands.literal("auto")
						.executes(ctx -> applyChildLayout(ctx, ChildWindowPolicy.Placement.AUTO))
					)
				)
				// v1.6.5：连续 ESC 退出键盘捕获次数（默认 4，范围 2..20，持久化 escExitPresses）
				.then(ClientCommands.literal("escpress")
					.executes(WaylandCraftCommand::showEscExitPresses)
					.then(ClientCommands.argument("presses", IntegerArgumentType.integer(EscExitSequence.MIN_PRESSES, EscExitSequence.MAX_PRESSES))
						.suggests((ctx, builder) -> {
							builder.suggest("4"); builder.suggest("6"); builder.suggest("8");
							return builder.buildFuture();
						})
						.executes(WaylandCraftCommand::setEscExitPresses)
					)
				)
				// v1.6.7/v1.6.8：进入世界自动创建窗口的应用列表（持久化 settings.json，/wl 命令管理，不再用 JVM -D）
				.then(ClientCommands.literal("autolaunch")
					.executes(WaylandCraftCommand::showAutoLaunch)
					.then(ClientCommands.literal("list")
						.executes(WaylandCraftCommand::showAutoLaunch)
					)
					.then(ClientCommands.literal("run")
						.executes(WaylandCraftCommand::runAutoLaunch)
					)
					.then(ClientCommands.literal("off")
						.executes(WaylandCraftCommand::disableAutoLaunch)
					)
					.then(ClientCommands.literal("on")
						.executes(WaylandCraftCommand::enableAutoLaunch)
					)
					.then(ClientCommands.literal("clear")
						.executes(WaylandCraftCommand::clearAutoLaunch)
					)
					.then(ClientCommands.literal("set")
						.then(ClientCommands.argument("apps", StringArgumentType.greedyString())
							.executes(WaylandCraftCommand::setAutoLaunch)
						)
					)
					.then(ClientCommands.literal("add")
						.then(ClientCommands.argument("apps", StringArgumentType.greedyString())
							.executes(WaylandCraftCommand::addAutoLaunch)
						)
					)
					.then(ClientCommands.literal("remove")
						.then(ClientCommands.argument("apps", StringArgumentType.greedyString())
							.executes(WaylandCraftCommand::removeAutoLaunch)
						)
					)
					.then(ClientCommands.argument("apps", StringArgumentType.greedyString())
						.executes(WaylandCraftCommand::setAutoLaunch)
					)
				)
				.then(ClientCommands.literal("share")
					.then(ClientCommands.literal("start")
						.then(ClientCommands.argument("handle", StringArgumentType.word())
							.executes(WaylandCraftCommand::shareWindow)
							.then(ClientCommands.argument("player", StringArgumentType.word())
								.executes(WaylandCraftCommand::shareWindowToPlayer)
							)
						)
					)
					.then(ClientCommands.literal("stop")
						.then(ClientCommands.argument("handle", StringArgumentType.word())
							.executes(WaylandCraftCommand::unshareWindow)
						)
					)
					.then(ClientCommands.literal("grant")
						.then(ClientCommands.argument("handle", StringArgumentType.word())
							.then(ClientCommands.argument("player", StringArgumentType.word())
								.executes(WaylandCraftCommand::shareGrant)
								.then(ClientCommands.argument("level", StringArgumentType.word())
									.suggests((ctx, builder) -> {
										for (WindowPermission p : new WindowPermission[]{WindowPermission.VIEW, WindowPermission.INTERACT, WindowPermission.CONTROL})
											builder.suggest(p.name());
										return builder.buildFuture();
									})
									.executes(WaylandCraftCommand::shareGrant)
									.then(ClientCommands.argument("duration", StringArgumentType.word())
										.suggests((ctx, builder) -> {
											builder.suggest("10m"); builder.suggest("1h"); builder.suggest("1d");
											return builder.buildFuture();
										})
										.executes(WaylandCraftCommand::shareGrant)
									)
								)
							)
						)
					)
					.then(ClientCommands.literal("revoke")
						.then(ClientCommands.argument("handle", StringArgumentType.word())
							.then(ClientCommands.argument("player", StringArgumentType.word())
								.executes(WaylandCraftCommand::shareRevoke)
							)
						)
					)
					// ACL-2：新观众默认策略（op 在服务端门控）
					.then(ClientCommands.literal("default")
						.then(ClientCommands.argument("policy", StringArgumentType.word())
							.suggests((ctx, builder) -> {
								builder.suggest("ask"); builder.suggest("allow"); builder.suggest("deny");
								return builder.buildFuture();
							})
							.executes(WaylandCraftCommand::shareDefaultPolicy)
						)
					)
					// ACL-2：邀请应答（聊天点击按钮生成；也可手打）
					.then(ClientCommands.literal("invite")
						.then(ClientCommands.literal("accept")
							.then(ClientCommands.argument("handle", StringArgumentType.word())
								.then(ClientCommands.argument("player", StringArgumentType.word())
									.executes(WaylandCraftCommand::shareInviteAccept)
									.then(ClientCommands.argument("duration", StringArgumentType.word())
										.executes(WaylandCraftCommand::shareInviteAccept)
									)
								)
							)
						)
						.then(ClientCommands.literal("deny")
							.then(ClientCommands.argument("handle", StringArgumentType.word())
								.then(ClientCommands.argument("player", StringArgumentType.word())
									.executes(WaylandCraftCommand::shareInviteDeny)
								)
							)
						)
					)
					// ACL-5：ACL 报表（任意玩家可用；服务端按身份过滤可见行）
					.then(ClientCommands.literal("acl")
						.executes(WaylandCraftCommand::shareAcl)
						.then(ClientCommands.argument("handle", StringArgumentType.word())
							.executes(WaylandCraftCommand::shareAcl)
						)
					)
					.then(ClientCommands.literal("perms")
						.then(ClientCommands.argument("handle", StringArgumentType.word())
							.executes(WaylandCraftCommand::sharePerms)
						)
					)
					.then(ClientCommands.literal("quality")
						.then(ClientCommands.argument("handle", StringArgumentType.word())
							.then(ClientCommands.argument("scale", FloatArgumentType.floatArg(0.1f, 1.0f))
								.then(ClientCommands.argument("quality", FloatArgumentType.floatArg(0.1f, 1.0f))
									.then(ClientCommands.argument("fps", IntegerArgumentType.integer(0, 240))
										.executes(WaylandCraftCommand::setShareQuality)
									)
								)
							)
						)
					)
					.then(ClientCommands.literal("preset")
						.then(ClientCommands.argument("handle", StringArgumentType.word())
							.then(ClientCommands.argument("preset", StringArgumentType.word())
								.suggests((ctx, builder) -> {
									for (String p : new String[]{"performance", "quality", "balanced", "lowlatency"})
										builder.suggest(p);
									return builder.buildFuture();
								})
								.executes(WaylandCraftCommand::applySharePreset)
							)
						)
					)
					.then(ClientCommands.literal("config")
						.then(ClientCommands.argument("handle", StringArgumentType.word())
							.then(ClientCommands.argument("param", StringArgumentType.word())
								.suggests((ctx, builder) -> {
									for (String p : new String[]{"scale", "quality", "fps", "diff", "bitrate", "buffer", "latency", "prediction", "compression", "diffThreshold"})
										builder.suggest(p);
									return builder.buildFuture();
								})
								.then(ClientCommands.argument("value", StringArgumentType.word())
									.executes(WaylandCraftCommand::setShareConfig)
								)
							)
						)
					)
					.then(ClientCommands.literal("reset")
						.then(ClientCommands.argument("handle", StringArgumentType.word())
							.executes(WaylandCraftCommand::resetShareQuality)
						)
					)
					.then(ClientCommands.literal("info")
						.then(ClientCommands.argument("handle", StringArgumentType.word())
							.executes(WaylandCraftCommand::showShareConfig)
						)
					)
					.then(ClientCommands.literal("resolution")
						.then(ClientCommands.argument("handle", StringArgumentType.word())
							.then(ClientCommands.argument("width", IntegerArgumentType.integer(1, 3840))
								.then(ClientCommands.argument("height", IntegerArgumentType.integer(1, 2160))
									.executes(WaylandCraftCommand::setShareResolution)
								)
							)
						)
					)
					.then(ClientCommands.literal("stats")
						.then(ClientCommands.argument("handle", StringArgumentType.word())
							.executes(WaylandCraftCommand::showShareStats)
						)
					)
				)
				// X11 窗口共享（微信等 X11-only 应用）
				.then(ClientCommands.literal("x11")
					.then(ClientCommands.literal("list")
						.executes(WaylandCraftCommand::x11List)
						.then(ClientCommands.argument("display", StringArgumentType.word())
							.executes(WaylandCraftCommand::x11List)
						)
					)
					.then(ClientCommands.literal("share")
						.then(ClientCommands.argument("index", IntegerArgumentType.integer(1))
							.executes(WaylandCraftCommand::x11Share)
							.then(ClientCommands.argument("player", StringArgumentType.word())
								.executes(WaylandCraftCommand::x11Share)
							)
						)
					)
					.then(ClientCommands.literal("stop")
						.then(ClientCommands.argument("handle", StringArgumentType.word())
							.executes(WaylandCraftCommand::x11Stop)
						)
					)
				)
				// 权限管理 - 任意玩家可用
				.then(ClientCommands.literal("permission")
					.then(ClientCommands.literal("list")
						.executes(WaylandCraftCommand::permList)
					)
					.then(ClientCommands.literal("default")
						.then(ClientCommands.argument("permission", StringArgumentType.word())
							.suggests((ctx, builder) -> {
								for (WindowPermission p : WindowPermission.values()) builder.suggest(p.name());
								return builder.buildFuture();
							})
							.executes(WaylandCraftCommand::permDefault)
						)
					)
					.then(ClientCommands.literal("allow")
						.then(ClientCommands.argument("player", StringArgumentType.word())
							.then(ClientCommands.argument("permission", StringArgumentType.word())
								.suggests((ctx, builder) -> {
									for (WindowPermission p : WindowPermission.values()) builder.suggest(p.name());
									return builder.buildFuture();
								})
								.executes(WaylandCraftCommand::permAllow)
							)
						)
					)
					.then(ClientCommands.literal("deny")
						.then(ClientCommands.argument("player", StringArgumentType.word())
							.executes(WaylandCraftCommand::permDeny)
						)
					)
					.then(ClientCommands.literal("remove")
						.then(ClientCommands.argument("player", StringArgumentType.word())
							.executes(WaylandCraftCommand::permRemove)
						)
					)
				)
				// 音频全链路状态诊断
				.then(ClientCommands.literal("audio")
					.then(ClientCommands.literal("status")
						.executes(WaylandCraftCommand::audioStatus)
					)
				)
				// 输入法故障链诊断（Rust 端 v0.11.0+ 已实现，Java 端 v0.12.4 接入）：跑 Rust run_diagnostic，返回 JSON
				.then(ClientCommands.literal("ime")
					.then(ClientCommands.literal("diagnostic")
						.executes(WaylandCraftCommand::imeDiagnostic)
					)
					// IME 透明度总览（sync8 静默故障复盘）：nested 裁决/种子引擎/
					// 候选窗采集-交付统计/引擎工作态——Rust ime_info，纯读。
					.then(ClientCommands.literal("info")
						.executes(WaylandCraftCommand::imeInfo)
					)
					// 内置拼音引擎：来源档即时切换（settings 键 imeSource，
					// CLI 分支带校验；auto|fcitx5|builtin）。
					.then(ClientCommands.literal("source")
						.then(ClientCommands.argument("mode", StringArgumentType.word())
							.executes(WaylandCraftCommand::imeSourceSet)
						)
					)
					// 引擎清单（内置=拼音如实；fcitx5 档列出种子引擎）
					.then(ClientCommands.literal("eng")
						.executes(WaylandCraftCommand::imeEng)
					)
					// v0.14 嵌套 IM 守护进程三级子命令（裁决全在 Rust NestedIme）
					.then(ClientCommands.literal("nested")
						.then(ClientCommands.literal("status")
							.executes(c -> imeNested(c, "status"))
						)
						.then(ClientCommands.literal("start")
							.executes(c -> imeNested(c, "start"))
						)
						.then(ClientCommands.literal("stop")
							.executes(c -> imeNested(c, "stop"))
						)
					)
				)
				// ⑥ 全局状态摘要进聊天（此前 status 报告只写文件；排错要开游戏翻目录）
				.then(ClientCommands.literal("status")
					.executes(WaylandCraftCommand::statusSummary)
				)
				.then(ClientCommands.literal("pos")
					.then(ClientCommands.argument("handle", StringArgumentType.word())
						.executes(WaylandCraftCommand::posWindow)
					)
				)
				.then(ClientCommands.literal("move")
					.then(ClientCommands.argument("handle", StringArgumentType.word())
						.then(ClientCommands.argument("x", StringArgumentType.word())
							.then(ClientCommands.argument("y", StringArgumentType.word())
								.then(ClientCommands.argument("z", StringArgumentType.word())
									.executes(WaylandCraftCommand::moveWindow)
								)
							)
						)
					)
				)
				.then(ClientCommands.literal("rotate")
					.then(ClientCommands.argument("handle", StringArgumentType.word())
						.then(ClientCommands.argument("angle", StringArgumentType.word())
							.executes(WaylandCraftCommand::rotateWindow)
						)
					)
				)
				.then(ClientCommands.literal("template")
					.then(ClientCommands.literal("save")
						.then(ClientCommands.argument("name", StringArgumentType.word())
							.executes(WaylandCraftCommand::templateSave)
						)
					)
					.then(ClientCommands.literal("savep")
						.then(ClientCommands.argument("name", StringArgumentType.word())
							.executes(WaylandCraftCommand::templateSavePermanent)
						)
					)
					.then(ClientCommands.literal("apply")
						.then(ClientCommands.argument("name", StringArgumentType.word())
							.executes(WaylandCraftCommand::templateApply)
						)
					)
					.then(ClientCommands.literal("applyp")
						.then(ClientCommands.argument("name", StringArgumentType.word())
							.executes(WaylandCraftCommand::templateApplyPermanent)
						)
					)
					.then(ClientCommands.literal("list")
						.executes(WaylandCraftCommand::templateList)
					)
					.then(ClientCommands.literal("remove")
						.then(ClientCommands.argument("name", StringArgumentType.word())
							.executes(WaylandCraftCommand::templateRemove)
						)
					)
					.then(ClientCommands.literal("removep")
						.then(ClientCommands.argument("name", StringArgumentType.word())
							.executes(WaylandCraftCommand::templateRemovePermanent)
						)
					)
				)
				.then(ClientCommands.literal("layout")
					.then(ClientCommands.literal("init")
						.executes(WaylandCraftCommand::layoutInit)
						.then(ClientCommands.argument("x", DoubleArgumentType.doubleArg())
							.then(ClientCommands.argument("y", DoubleArgumentType.doubleArg())
								.then(ClientCommands.argument("z", DoubleArgumentType.doubleArg())
									.executes(WaylandCraftCommand::layoutInit)
									.then(ClientCommands.argument("yaw", DoubleArgumentType.doubleArg())
										.executes(WaylandCraftCommand::layoutInit)
									)
								)
							)
						)
					)
					.then(ClientCommands.literal("cube")
						.executes(WaylandCraftCommand::layoutCube)
					)
					.then(ClientCommands.literal("sphere")
						.executes(WaylandCraftCommand::layoutSphere)
					)
					.then(ClientCommands.literal("on")
						.executes(WaylandCraftCommand::layoutOn)
					)
					.then(ClientCommands.literal("off")
						.executes(WaylandCraftCommand::layoutOff)
					)
					.then(ClientCommands.literal("toggle")
						.executes(WaylandCraftCommand::layoutToggle)
					)
					.then(ClientCommands.literal("status")
						.executes(WaylandCraftCommand::layoutStatus)
					)
					.then(ClientCommands.literal("list")
						.executes(WaylandCraftCommand::layoutList)
					)
					.then(ClientCommands.literal("add")
						.then(ClientCommands.argument("handle", StringArgumentType.word())
							.executes(WaylandCraftCommand::layoutAdd)
						)
					)
					.then(ClientCommands.literal("remove")
						.then(ClientCommands.argument("handle", StringArgumentType.word())
							.executes(WaylandCraftCommand::layoutRemove)
						)
					)
					.then(ClientCommands.literal("core")
						.then(ClientCommands.argument("handle", StringArgumentType.word())
							.executes(WaylandCraftCommand::layoutCore)
						)
					)
				)
		);
	}

	// ===== 帮助 =====

	/** v1.6.5 默认精简速查（/wl 与 /wl help）：一屏常用命令，按用途分组。 */
	static List<String> quickHelpLines() {
		return List.of(
			"§6WaylandCraft 命令§r（输入 /wl <命令>；/wl help all 查看全部）",
			"§e窗口§7  list [windows|apps|desktop] · hide/show <窗> · close <窗> · place <窗> · pos/move/rotate <窗>",
			"§e画面§7  resize <窗> <宽> <高> · resolution [auto|<宽> <高>]（默认 1024x648）· screen [flat|curve [角度]]",
			"§e画面§7  brightness [0.2-3.0] · childlayout [above|left|right|auto] · deband on|off",
			"§e输入§7  launch <应用> · capture [stop] · ime info",
			"§e目标§7  target <窗> bind|core · bind <窗> · core <窗> · autolaunch [列表|on|off|add|remove|run]",
			"§e共享§7  share start|stop <窗|all> · share info <窗> · share grant <窗> <玩家> [权限] [时长]",
			"§e布局§7  layout on|off|status|cube|sphere|init · template save|apply|list",
			"§e其他§7  status · settings list|set · escpress [2-20] · help all",
			"§7说明：<窗> 填窗口别名（/wl list windows 里形如 chrome_ab12）或 0x 句柄；以游戏内提示为准。§r"
		);
	}

	/** 完整命令明细（/wl help all）：保留全部帮助行并补充 escpress。 */
	static List<String> fullHelpLines() {
		return List.of(
			"§6▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬",
			"§6 §lWaylandCraft §r§7 完整命令表§r",
			"§6▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬",
			" §e/wl list windows§7  — 列出合成器窗口§r",
			" §e/wl list apps§7     — 列出可启动应用§r",
			" §e/wl list desktop§7  — 列出可捕获的桌面窗口§r",
			" §e/wl launch <app>§7  — 启动应用§r",
			" §e/wl autolaunch [列表|set/add/remove/clear|on|off|run]§7 — 管理进入世界后自动创建窗口的应用列表（持久化 settings.json 的 autoLaunchApps/autoLaunchEnabled，默认 chrome,zcode,visual_studio_code,terminal 开启；如 §e/wl autolaunch zcode§7 设列表、§e/wl autolaunch add chrome terminal§7 追加、§e/wl autolaunch remove zcode§7 移除、off/on 开关、run 立即试跑）§r",
			" §e/wl target <窗> bind|core§7 — 把窗口设为键盘/鼠标绑定（bind，G/CAPTURE 不锁鼠标；HARD_CAPTURE 重定向指针）或核心窗口（core）；<窗> 支持句柄/别名/hovered/core/bound；别名 §e/wl bind <窗>§7 / §e/wl core <窗>§r",
			" §e/wl give <handle>§7 — 把窗口变为物品放入背包§r",
			" §e/wl take <handle>§7 — 从背包收回窗口物品§r",
			" §e/wl capture§7      — 系统弹窗选窗口并捕获（GNOME 等桌面；物品模式捕获后获得物品，右键长按放置）§r",
			" §e/wl capture list|monitor <名称>|area <x> <y> <w> <h>§7 — 列出显示器 / 直抓显示器或区域（仅 GNOME）§r",
			" §e/wl capture stop§7 — 停止当前桌面捕获并清理虚拟窗口/捕获物品§r",
			" §e/wl grab <handle>§7 — 抓取窗口，移动鼠标在世界中拖动§r",
			" §e/wl place <handle> [距离1-6]§7 — 无物品摆位到玩家面前（默认 2 格；任何模式可用、绝不触碰背包；布局开启时布局优先，place 为临时偏移）§r",
			" §e/wl show <handle|all>§7 — 在世界中显示窗口（all 一键全部）§r",
			" §e/wl hide <handle|all>§7 — 从世界中隐藏窗口显示（all 一键全部）§r",
			" §e/wl pin <handle>§7  — 钉住窗口（世界中保持显示，不受隐藏/最小化影响）§r",
			" §e/wl unpin <handle>§7— 解除钉住§r",
			" §e/wl close [handle] [force]§7— 请求关闭窗口/停止捕获（无参=悬停或键盘绑定窗；force=强制终止进程树；也可直接点击窗口右上角 X）§r",
			" §e/wl resize <handle> <w> <h>§7 — 调整窗口分辨率（并作为该窗口全屏首选尺寸；不受全局分辨率限制）§r",
			" §e/wl resolution [auto|<宽> <高>]§7 — 全局分辨率（默认 1024x648；auto=跟随 MC 窗口；显式 1–10000 持久化：作为新窗口默认尺寸，并立即应用到未单独 /wl resize 的既有窗口；/wl resize 设过尺寸的窗口全屏用自身首选尺寸、不受此限制）§r",
			" §e/wl settings list|list all|set <key> <value>§7 — 查看（list 精简/list all 详细）/修改设置§r",
			" §e/wl escpress [2-20]§7 — 连续按 ESC 退出键盘捕获的次数（默认 4，范围 2–20，立即生效并持久化；无参显示当前）§r",
			" §e/wl screen flat§7      — 直屏（默认，曲面角 0°）§r",
			" §e/wl screen curve [角度]§7 — 曲面：屏幕边缘向你包绕（影院 IMAX 式内凹弧，大屏不用转头看两侧）；无参=默认 45°，10–120° 任意角度可用；弧面已做等距补偿（自动后移矢高），边缘不再放大§r",
			" §e/wl screen angle <度数>§7 — 显式设曲面角（0–120，0=直屏），持久保存为默认角度；120° 为硬上限（≥180° 圆柱自叠，几何无意义）§r",
			" §e/wl screen status§7     — 查看当前直屏/曲面模式与角度（仅本机视图生效，观众各自命令各自生效，不影响共享对端）§r",
			" §e/wl brightness [0.2-3.0]§7 — 全部窗口默认亮度（0.2 变暗 / 1 原样 / 3 提亮；无参看当前，reset 恢复 1.0；持久化；窗口亮度不受 MC 昼夜/亮度/光影影响）§r",
			" §e/wl deband [on|off]§7 — 窗口离屏合成去色带（默认 on：低对比台阶邻域平滑 + ±0.5 LSB 静态抖动，消 8-bit 深色渐变同心环；文字/图标高对比区零改动；无参看当前；off=逐 bit 旧行为；持久化 windowDeband）§r",
			" §e/wl childlayout [above|left|right|auto]§7 — 子窗口新开摆位（above=父窗正上方(默认，Y=父半高+间距+子半高，世界方块计)；left/right=父窗左/右侧同高(含曲面矢高安全余量)；auto=子宽≥父宽×0.6 取右否则上(父窗曲面核心时优先上，启发式)；无参看当前；持久化；仅新子窗生效，拖拽可覆写）§r",
			" §e/wl localitems [auto|items|display]§7 — 显示档：auto=无 mod 服本地直显（默认）；items=可信无 mod 服客户端自维护物品（§c反作弊服可能判定刷物品§c）；display=强制直显；世界内设置按服务器记忆§r",
			" §e/wl share start|stop|quality|preset|config|reset|info|resolution|stats <handle> [...]§7 — 共享管理（start/stop 支持 all 一键全部）§r",
			" §e/wl share grant <handle> <player> [level] [时长]§7 / §erevoke <handle> <player>§7 / §eacl [handle]§7 — 按窗口授权（VIEW/INTERACT/CONTROL，限时如 10m/1h）与 ACL 报表§r",
			" §e/wl share default ask|allow|deny§7 — 新观众默认策略（op；默认 allow=公开共享自动放行）§r",
			" §e/wl permission list|default|allow|deny|remove§7 — 共享权限管理（op ≥2）§r",
			" §e/wl pos <handle>§7 — 查看窗口位置/朝向/缩放/分辨率§r",
			" §e/wl move <handle> <x> <y> <z>§7 — 设置窗口坐标（绝对如 §e100.5§7 或相对如 §e~0.5§7 / §e~§7）§r",
			" §e/wl rotate <handle> <angle>§7 — 设置窗口朝向角（度，绝对如 §e90§7 或相对如 §e~15§7；0=朝+Z, 90=朝+X）§r",
			" §e/wl template save|savep <name>§7 — 保存当前区块窗口布局（临时/永久）§r",
			" §e/wl template apply|applyp <name>§7 — 恢复/复现布局§r",
			" §e/wl template list|remove|removep§7 — 管理模板§r",
			" §e/wl layout init [<x> <y> <z> [<yaw>]]§7 — 初始化布局坐标+朝向（无参=玩家位置）§r",
			" §e/wl layout cube|sphere§7 — 切换方块/圆球模板并开启（默认关闭）§r",
			" §e/wl layout on|off|toggle|status§7 — 布局开关/状态§r",
			" §e/wl layout list|add <handle>|remove <handle>|core <handle>§7 — 查看/手动指定布局内窗口与核心窗口§r",
			" §7Ctrl+方向键: 布局开启时切换核心窗口（核心标记可移动到任意窗口）；未开启时手动平移面前窗口§r",
			"§6▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬",
			" §7<handle> 支持 0x短句柄 / 完整句柄 / 实例别名（4位随机，wl list windows 显示）/ 应用别名（如 firefox_esr）§r"
		);
	}

	/**
	 * 命令帮助（精简速查） — 常用命令按用途分组，完整表见 /wl help all
	 * /wl help
	 */
	private static int showHelp(CommandContext<FabricClientCommandSource> context) {
		FabricClientCommandSource source = context.getSource();
		for(String line : quickHelpLines()) source.sendFeedback(Component.literal(line));
		return 1;
	}

	/** 完整命令表（/wl help all） */
	private static int showHelpAll(CommandContext<FabricClientCommandSource> context) {
		FabricClientCommandSource source = context.getSource();
		for(String line : fullHelpLines()) source.sendFeedback(Component.literal(line));
		return 1;
	}

	// ===== Handle & Alias =====

	private static String shortHex(long handle) {
		return SHORT_PREFIX + Long.toHexString(handle & 0xFFFF);
	}

	/**
	 * 生成窗口别名：小写+下划线，去除空格和特殊字符
	 * "Firefox ESR" → "firefox_esr"
	 * "Google Chrome" → "google_chrome"
	 */
	private static String getWindowAlias(WLCToplevel toplevel) {
		String name = getWindowDisplayName(toplevel);
		return name.toLowerCase()
			.replaceAll("[^a-z0-9\\s]", "") // 移除特殊字符
			.trim()
			.replaceAll("\\s+", "_"); // 空格→下划线
	}

	private static long parseWindowHandle(String handleStr) {
		handleStr = handleStr.trim();
		try {
			if(handleStr.toLowerCase().startsWith("0x")) {
				return Long.parseLong(handleStr.substring(2), 16);
			}
			return Long.parseLong(handleStr);
		} catch(NumberFormatException e) {
			return -1;
		}
	}

	/**
	 * 查找窗口 - 支持 hex handle、别名、后缀匹配
	 * 别名支持序号：别名:N 表示第 N 个同别名窗口（1 起），
	 * 解决多个同名窗口（如多个 firefox）只能操作第一个的问题。
	 */
	private static WLCToplevel findToplevelByHandle(FabricClientCommandSource source, String handleStr) {
		WaylandCraft wlc = WaylandCraft.instance;
		if(wlc == null || wlc.bridge == null) {
			source.sendError(Component.literal("§c✘ WaylandCraft not initialized§r"));
			return null;
		}

		WLCToplevel[] toplevels = wlc.bridge.getToplevels();

		// 1. 尝试 hex handle 解析
		long handle = parseWindowHandle(handleStr);
		if(handle >= 0) {
			WLCToplevel t = wlc.bridge.getToplevel(handle);
			if(t != null) return t;
			// v1.6.7：合成捕获句柄不是真实 toplevel——给出明确指引而非泛化 not found
			if(wlc.isActiveVirtualCaptureHandle(handle)) {
				source.sendError(Component.literal("§c✘ 这是桌面捕获虚拟窗句柄（无真实 toplevel）："
						+ "请用捕获物品§e右键长按§c放置/§e/wl capture stop§c 停止；§e/wl close§c 与 §e/wl give§c 支持该句柄§r"));
				return null;
			}
		}

		// 1.2 实例别名（4 位随机如 k7xq，兼容旧格式 w1/w2 …，由 /wl list windows 获得，会话内唯一）
		if(handleStr.matches("w\\d+") || handleStr.matches("[a-z0-9]{4}")) {
			Long h = wlc.windowAliases.resolve(handleStr);
			if(h != null) {
				WLCToplevel t = wlc.bridge.getToplevel(h);
				if(t != null) return t;
			}
		}

		// 1.5 别名+序号：alias:N（如 firefox:2）
		int colonIdx = handleStr.lastIndexOf(':');
		if(colonIdx > 0) {
			String numPart = handleStr.substring(colonIdx + 1);
			String aliasPart = handleStr.substring(0, colonIdx).toLowerCase().replaceAll("[^a-z0-9_]", "");
			try {
				int n = Integer.parseInt(numPart);
				if(n >= 1) {
					int count = 0;
					for(WLCToplevel t : toplevels) {
						if(getWindowAlias(t).equals(aliasPart)) {
							count++;
							if(count == n) return t;
						}
					}
					if(count > 0) {
						source.sendError(Component.literal("§c✘ Window alias §e" + aliasPart + "§c has only " + count + " match(es), requested #" + n + "§r"));
						return null;
					}
				}
			} catch(NumberFormatException ignored) {
				// 不是序号语法，继续走别名匹配
			}
		}

		// 2. 后缀匹配（支持短handle如 0xABCD）
		String hex = handleStr.toLowerCase().replace("0x", "");
		for(WLCToplevel t : toplevels) {
			String fullHex = Long.toHexString(t.getHandle());
			if(fullHex.endsWith(hex)) {
				return t;
			}
		}

		// 3. 别名匹配（精确）
		String aliasInput = handleStr.toLowerCase().replaceAll("[^a-z0-9_]", "");
		for(WLCToplevel t : toplevels) {
			String alias = getWindowAlias(t);
			if(alias.equals(aliasInput)) {
				return t;
			}
		}

		// 4. 别名模糊匹配（包含）
		for(WLCToplevel t : toplevels) {
			String alias = getWindowAlias(t);
			if(alias.contains(aliasInput) || aliasInput.contains(alias)) {
				return t;
			}
		}

		source.sendError(Component.literal("§c✘ Window not found: " + handleStr + "§r"));
		return null;
	}

	private static String getWindowDisplayName(WLCToplevel toplevel) {
		WaylandCraft wlc = WaylandCraft.instance;
		if(wlc == null || wlc.xdgManager == null) {
			return toplevel.title != null ? toplevel.title : "Unknown";
		}

		DesktopEntry entry = wlc.xdgManager.forAppId(toplevel.appID);
		if(entry != null && entry.name != null) {
			return entry.name;
		}

		return toplevel.title != null ? toplevel.title : "Unknown";
	}

	private static boolean isWindowShared(long handle) {
		return SharedWindowClientHandler.getRemoteWindow(handle) != null;
	}

	// ===== 窗口命令 =====

	private static int listWindows(CommandContext<FabricClientCommandSource> context) {
		FabricClientCommandSource source = context.getSource();
		WaylandCraft wlc = WaylandCraft.instance;

		if(wlc == null || wlc.bridge == null) {
			source.sendError(Component.literal("§c✘ WaylandCraft not initialized§r"));
			return 0;
		}

		WLCToplevel[] toplevels = wlc.bridge.getToplevels();
		source.sendFeedback(Component.literal("§6▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬"));
		source.sendFeedback(Component.literal("§6 §lWaylandCraft §r§7 Windows §7(" + toplevels.length + " total)§r"));
		source.sendFeedback(Component.literal("§6▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬"));

		if(toplevels.length == 0) {
			source.sendFeedback(Component.literal(" §7No windows detected§r"));
		} else {
			// 统计别名出现次数，给同名窗口加序号（firefox:1, firefox:2 …）
			java.util.Map<String, Integer> aliasCounts = new java.util.HashMap<>();
			for(WLCToplevel toplevel : toplevels) {
				aliasCounts.merge(getWindowAlias(toplevel), 1, Integer::sum);
			}
			java.util.Map<String, Integer> aliasSeen = new java.util.HashMap<>();

			for(WLCToplevel toplevel : toplevels) {
				String hex = shortHex(toplevel.getHandle());
				String instAlias = wlc.windowAliases.getOrCreate(toplevel.getHandle());
				String appAlias = getWindowAlias(toplevel);
				String displayName = getWindowDisplayName(toplevel);
				int w = toplevel.geometry.width();
				int h = toplevel.geometry.height();
				boolean shared = isWindowShared(toplevel.getHandle());

				int n = aliasSeen.merge(appAlias, 1, Integer::sum);
				String line = " §e" + hex + "§r §b" + instAlias + "§r §a[" + appAlias + "]§r";
				if(aliasCounts.getOrDefault(appAlias, 0) > 1) {
					line += " §7#" + n + "§r";
				}
				line += " §f" + displayName + "§r §7" + w + "x" + h + "§r";
				if(shared) line += " §a✔§r";

				source.sendFeedback(Component.literal(line));
			}
		}

		source.sendFeedback(Component.literal("§6▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬"));
		source.sendFeedback(Component.literal(" §7Use §e/wl resize <handle> <w> <h>§7 to resize§r"));
		source.sendFeedback(Component.literal(" §7Use §e/wl show <handle>§7 to show in world, §e/wl share start <handle>§7 to share§r"));
		return toplevels.length;
	}

	private static int listApps(CommandContext<FabricClientCommandSource> context) {
		FabricClientCommandSource source = context.getSource();
		WaylandCraft wlc = WaylandCraft.instance;

		if(wlc == null || wlc.xdgManager == null) {
			source.sendError(Component.literal("§c✘ Desktop entries not loaded§r"));
			return 0;
		}

		List<DesktopEntry> entries = wlc.xdgManager.entries();
		List<DesktopEntry> visible = new ArrayList<>();
		for(DesktopEntry e : entries) {
			if(e.visible && e.name != null) visible.add(e);
		}

		source.sendFeedback(Component.literal("§6▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬"));
		source.sendFeedback(Component.literal("§6 §lWaylandCraft §r§7 Apps §7(" + visible.size() + " total)§r"));
		source.sendFeedback(Component.literal("§6▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬"));

		WaylandCraftBridge bridge = wlc.bridge;
		int launchable = 0;
		for(DesktopEntry entry : visible) {
			String name = entry.name;
			String desc = entry.genericName != null ? entry.genericName : "";
			String alias = slugify(name != null ? name : entry.appId);
			String status = (bridge != null) ? bridge.checkApp(entry.appId) : "no-exec";
			boolean ok = "ok".equals(status);
			if(ok) launchable++;

			String line = ok ? " §a✔ §r" : " §c✘ §r";
			line += "§b" + name + "§r";
			if(!alias.isEmpty()) line += " §7[§e" + alias + "§7]§r";
			if(!desc.isEmpty()) line += " §7- §8" + desc + "§r";
			if(!ok) line += " §c(" + status + ")§r";
			source.sendFeedback(Component.literal(line));
		}

		source.sendFeedback(Component.literal("§6▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬"));
		source.sendFeedback(Component.literal(" §7" + launchable + "/" + visible.size() + " 可启动 · Use §e/wl launch <name|alias>§7 to launch§r"));

		// fix/app-launcher-lifecycle：本会话收养的进程一目了然（断开时自动终止；
		// 孤儿实例吞交接是"launch 成功但 mapped=0"的根因，见 docs/APPS.md）
		List<dev.evvie.waylandcraft.appsession.AppLifecycleLogic.Adopted> adoptedApps =
				wlc.appLifecycle.adopted();
		if(adoptedApps.isEmpty()) {
			source.sendFeedback(Component.literal(" §7本会话收养应用进程: 0§r"));
		} else {
			StringBuilder sb = new StringBuilder(" §7本会话收养应用进程: §f" + adoptedApps.size() + " §7(");
			for(int i = 0; i < adoptedApps.size(); i++) {
				dev.evvie.waylandcraft.appsession.AppLifecycleLogic.Adopted a = adoptedApps.get(i);
				if(i > 0) sb.append(", ");
				// flatpak 的 argv0 只是运行器，来路标签优先用登记的 appId
				String label = a.appId().isEmpty()
						? dev.evvie.waylandcraft.appsession.AppLifecycleLogic.basename(a.cmd())
						: a.appId();
				sb.append(label).append("#").append(a.pid());
			}
			sb.append(")§r");
			source.sendFeedback(Component.literal(sb.toString()));
		}
		return 1;
	}

	/**
	 * 生成应用别名：小写、非字母数字转下划线、连续下划线合并、去首尾下划线。
	 * 例: "CCC HHH" -> "ccc_hhh", "Mozilla Firefox" -> "mozilla_firefox"
	 */
	static String slugify(String s) {
		// 与摆位记忆（WindowPlacementMemory.slugify）共用同一实现，别名规则唯一
		return WindowPlacementMemory.slugify(s);
	}

	/**
	 * 启动应用（纯启动语义：只负责从桌面条目启动，不给物品）
	 * /wl launch <app>
	 */
	private static int launchWindow(CommandContext<FabricClientCommandSource> context) {
		FabricClientCommandSource source = context.getSource();
		String appName = StringArgumentType.getString(context, "app_name").trim();
		WaylandCraft wlc = WaylandCraft.instance;

		if(wlc == null || wlc.bridge == null) {
			source.sendError(Component.literal("§c✘ WaylandCraft not initialized§r"));
			return 0;
		}

		if(wlc.xdgManager == null) {
			source.sendError(Component.literal("§c✘ Desktop entries not loaded§r"));
			return 0;
		}

		List<DesktopEntry> entries = wlc.xdgManager.entries();
		String appSlug = slugify(appName);
		String appLower = appName.toLowerCase();

		// 第一阶段：精确匹配（name/appId 完全相等，或 slug 完全相等）。
		// 修复：之前把"slug 相等"和"slug 包含"混在一起，导致 visual_studio_code 同时匹配
		// "Visual Studio Code"（相等）和 "Visual Studio Code - URL Handler"（包含）→ 永远歧义。
		// 现在精确匹配优先：只要存在精确命中，就不再用模糊匹配。
		List<DesktopEntry> matches = new ArrayList<>();
		for(DesktopEntry entry : entries) {
			if(entry.name != null && entry.name.toLowerCase().equals(appLower)) {
				matches.add(entry);
			} else if(entry.appId.toLowerCase().equals(appLower)) {
				matches.add(entry);
			} else if(!appSlug.isEmpty()) {
				String entrySlug = slugify(entry.name != null ? entry.name : entry.appId);
				if(entrySlug.equals(appSlug)) {
					matches.add(entry);
				}
			}
		}

		// 第二阶段：无精确命中时，才做模糊匹配（name/genericName/appId/slug 包含）
		if(matches.isEmpty()) {
			for(DesktopEntry entry : entries) {
				if(entry.name != null && entry.name.toLowerCase().contains(appLower)) {
					matches.add(entry);
				} else if(entry.genericName != null && entry.genericName.toLowerCase().contains(appLower)) {
					matches.add(entry);
				} else if(entry.appId.toLowerCase().contains(appLower)) {
					matches.add(entry);
				} else if(!appSlug.isEmpty()) {
					String entrySlug = slugify(entry.name != null ? entry.name : entry.appId);
					if(entrySlug.contains(appSlug)) {
						matches.add(entry);
					}
				}
			}
		}

		if(matches.isEmpty()) {
			source.sendError(Component.literal("§c✘ No application found: " + appName + "§r"));
			return 0;
		}

		if(matches.size() > 1) {
			source.sendFeedback(Component.literal("§eMultiple matches（用精确别名指定）:§r"));
			for(DesktopEntry entry : matches) {
				String alias = slugify(entry.name != null ? entry.name : entry.appId);
				source.sendFeedback(Component.literal("  §b- " + (entry.name != null ? entry.name : entry.appId) + "§r §7[§e" + alias + "§7]§r"));
			}
			return 0;
		}

		DesktopEntry entry = matches.get(0);
		String displayName = entry.name != null ? entry.name : entry.appId;

		// fix/app-launcher-lifecycle（缺陷根因面）：单实例应用（code/firefox/Discord/
		// 微信类）的 CLI 把启动请求经 socket 锁交接给**同名已存进程**。若那是上一个
		// 游戏会话遗留的孤儿（绑在已死合成器 socket 上），窗口永远出不来——launch 表面
		// 成功、mapped 恒 0。启动前扫同名进程：确证绑定死会话 → 清理；宿主/活会话实例
		// 绝不触碰（判定纯函数与红线见 AppLifecycleLogic.classify）。
		dev.evvie.waylandcraft.appsession.AppLifecycle.CleanupResult cleanup =
				wlc.appLifecycle.cleanupStaleBeforeLaunch(entry.exec, entry.appId);
		if(cleanup.staleCleaned() > 0) {
			source.sendFeedback(Component.literal("§e⟳ 已清理 " + cleanup.staleCleaned() + " 个"
					+ "绑定已死 Wayland 会话的残留 " + displayName + " 实例（否则单实例交接会被它们吞掉）§r"));
		}
		if(cleanup.foreignAlive() > 0) {
			source.sendFeedback(Component.literal(" §7提示：检测到宿主桌面/另一活跃会话的同名实例——"
					+ "单实例应用可能把窗口交给它（出现在桌面而非本会话）§r"));
		}

		Set<Integer> adoptedBefore = new HashSet<Integer>();
		for(dev.evvie.waylandcraft.appsession.AppLifecycleLogic.Adopted a : wlc.appLifecycle.adopted()) {
			adoptedBefore.add(a.pid());
		}
		int toplevelsBefore = wlc.bridge.getToplevels().length;

		boolean launched = launchApp(wlc, entry);
		if(launched) {
			source.sendFeedback(Component.literal("§a✔ Launched: §f" + displayName + "§r"));
			// ③ 交接失败诊断：10s 后无新 toplevel 且本次 spawn 的进程已退出 → 提示+ring
			wlc.appLifecycle.armLaunchWatch(displayName, adoptedBefore, toplevelsBefore,
					entry.exec, entry.appId);
			// 反馈按实际显示模式分流：本地直显不发放物品，旧文案在 vanilla 服上是误导
			WaylandCraft wl = WaylandCraft.instance;
			if(wl != null && wl.effectiveDisplayMode() == WindowDisplayMode.LOCAL_DIRECT) {
				source.sendFeedback(Component.literal(" §7本地直显模式：窗口出现即自动进世界（无需物品）；不在眼前时 §e/wl place <handle>§7，管理按 §eB§r"));
			} else {
				source.sendFeedback(Component.literal(" §7窗口出现后将自动获得对应物品，右键长按放置到世界中§r"));
			}
		} else {
			source.sendError(Component.literal("§c✘ Failed to launch: " + entry.appId + "§r"));
		}
		return launched ? 1 : 0;
	}

	/**
	 * 启动应用 - 使用原生execApp（Rust层正确设置WAYLAND_DISPLAY）
	 */
	private static boolean launchApp(WaylandCraft wlc, DesktopEntry entry) {
		return wlc.bridge.execApp(entry.appId);
	}

	/**
	 * 把指定窗口变为物品放入背包（原 WM 屏 Give Item 按钮）
	 * /wl give <handle>
	 */
	private static int giveWindowItem(CommandContext<FabricClientCommandSource> context) {
		FabricClientCommandSource source = context.getSource();
		String handleStr = StringArgumentType.getString(context, "handle");

		WaylandCraft wlc = WaylandCraft.instance;
		if(wlc == null || wlc.itemManager == null) {
			source.sendError(Component.literal("§c✘ WaylandCraft not initialized§r"));
			return 0;
		}

		// v1.6.7：活动虚拟捕获句柄（合成句柄）也可显式给物品
		long parsed = parseWindowHandle(handleStr);
		VirtualCaptureWindow capture = parsed >= 0 ? wlc.virtualCaptureForHandle(parsed) : null;
		if(capture != null) {
			return giveCaptureItem(source, wlc, capture);
		}

		WLCToplevel toplevel = findToplevelByHandle(source, handleStr);
		if(toplevel == null) return 0;

		// ⑩ 显示模式分流（判定收口在 LocalModePolicy，反作弊红线：客户端不写背包）。
		// 旧文案在无 mod 服无条件宣称"窗口已直接显示在世界中"——那是假成功：
		// 显示是否真的建立取决于 updateWorld 直显循环，give 无从保证（缺陷 C 症状
		// "有进程没窗口"当时被这句话掩盖）。现在只在确有显示时报显示，否则引导摆位。
		WindowDisplayMode mode = wlc.effectiveDisplayMode();
		if(mode == WindowDisplayMode.LOCAL_DIRECT) {
			boolean shown = wlc.hasDisplayFor(toplevel);
			if(shown) {
				source.sendFeedback(Component.literal("§e○ 本地直显模式：该窗口已在世界中显示: §f" + getWindowDisplayName(toplevel)
						+ "§7（不在眼前可用 §e/wl place " + wlc.windowAliases.getOrCreate(toplevel.getHandle()) + "§7 摆位）§r"));
			} else {
				source.sendFeedback(Component.literal("§e○ 本地直显模式：物品持久化不可用（服务端无 mod，反作弊服不支持物品）——"
						+ "用 §e/wl place <handle>§e 摆位、§e/wl move§e 微调，交互按 §eG§e、管理按 §eB§r"));
			}
			return 1;
		}

		if(!wlc.serverHasMod) {
			// 显式 items 档（无 mod、用户自选）：客户端本地物品——唯一被放行的本端背包写入
			boolean ok = wlc.itemManager.giveItemLocally(toplevel);
			source.sendFeedback(Component.literal((ok ? "§a✔ [items 档] 客户端物品已放入背包: §f" : "§c✘ [items 档] 背包已满，无法放入: §f")
					+ getWindowDisplayName(toplevel) + "§r"));
			if(ok) {
				source.sendFeedback(Component.literal(" §7手持右键长按放置；服务端背包回同步后会自动补回（§e/wl localitems auto§7 可恢复默认）§r"));
			}
			return ok ? 1 : 0;
		}

		wlc.itemManager.giveItem(toplevel);
		// C 自愈回查：真实 mod 服务端几 tick 内就会把物品同步回背包；探测虚高
		// （代理/反作弊服协商噪声、payload 被静默丢弃）时 5 秒无回包自动切本地直显。
		wlc.armGiveVerification(toplevel.getHandle());
		source.sendFeedback(Component.literal("§a✔ Gave window item: §f" + getWindowDisplayName(toplevel) + "§r"));
		return 1;
	}

	/**
	 * v1.6.7：/wl give <capture-handle> —— 捕获虚拟窗显式给物品/显示说明。
	 * 与真实 toplevel 同款显示模式分流（LOCAL_DIRECT 说明显示/直达；items 档本地给；
	 * 有 mod 走服务端 payload 并同步 alive 句柄）。
	 */
	private static int giveCaptureItem(FabricClientCommandSource source, WaylandCraft wlc, VirtualCaptureWindow capture) {
		long handle = capture.getHandle();
		String displayName = dev.evvie.waylandcraft.item.WindowItemManager.formatCaptureItemName(capture.getTitle());
		WindowDisplayMode mode = wlc.effectiveDisplayMode();
		if(mode == WindowDisplayMode.LOCAL_DIRECT) {
			boolean shown = wlc.hasDisplayFor(capture);
			if(!shown) shown = wlc.registerCaptureDisplay(capture, capture.getTitle()) != null;
			source.sendFeedback(Component.literal((shown ? "§e○ 本地直显模式：捕获窗已在世界中显示: §f" : "§e○ 本地直显模式：捕获窗已存在: §f")
					+ displayName + "§7（不在眼前可用 §e/wl place " + shortHex(handle) + "§7 摆位）§r"));
			return 1;
		}
		if(!wlc.serverHasMod) {
			boolean ok = wlc.itemManager.giveHandleLocally(handle);
			source.sendFeedback(Component.literal((ok ? "§a✔ [items 档] 客户端捕获物品已放入背包: §f" : "§c✘ [items 档] 背包已满，无法放入: §f")
					+ displayName + "§r"));
			if(ok) {
				source.sendFeedback(Component.literal(" §7手持右键长按放置；服务端背包回同步后会自动补回§r"));
			}
			return ok ? 1 : 0;
		}
		wlc.itemManager.syncToplevels();
		wlc.itemManager.giveHandle(handle);
		wlc.armGiveVerification(handle);
		source.sendFeedback(Component.literal("§a✔ Gave capture item: §f" + displayName + "§r"));
		return 1;
	}

	/**
	 * 抓取窗口（原 WM 屏 Grab 按钮）：进入抓取模式，移动鼠标即可在世界中拖动窗口
	 * /wl grab <handle>
	 */
	private static int grabWindow(CommandContext<FabricClientCommandSource> context) {
		FabricClientCommandSource source = context.getSource();
		String handleStr = StringArgumentType.getString(context, "handle");

		WLCToplevel toplevel = findToplevelByHandle(source, handleStr);
		if(toplevel == null) return 0;

		WaylandCraft wlc = WaylandCraft.instance;
		if(wlc == null || wlc.bridge == null || wlc.pointerGrabs == null) {
			source.sendError(Component.literal("§c✘ WaylandCraft not initialized§r"));
			return 0;
		}

		// grab 意味着"我要拖动它"：本地直显下解除隐藏标记，避免自动摆位与抓取竞争
		wlc.localHiddenHandles.remove(toplevel.getHandle());
		WindowDisplay display = wlc.getOrCreateDisplay(toplevel);
		wlc.pointerGrabs.startExclusive(new WindowGrab(display, 0));

		// 若当前在窗口管理屏中，退出屏幕进入世界抓取模式
		Minecraft mc = Minecraft.getInstance();
		if(mc.screen instanceof WindowManagerScreen) {
			mc.screen.onClose();
		}

		source.sendFeedback(Component.literal("§a✔ Grabbed: §f" + getWindowDisplayName(toplevel) + "§r"));
		source.sendFeedback(Component.literal(" §7移动鼠标拖动窗口，滚轮调整距离§r"));
		return 1;
	}

	/**
	 * 无物品摆位（缺陷 2）：把窗口重摆到玩家面前，复用 doGrabMove/anchor 路径。
	 * **所有模式均可用且绝不触碰背包**——这是本地直显（含服务端 mod 探测虚高
	 * 时的 give 静默失败面）的最小闭环兜底：launch 出来的窗口按这条命令必定可见。
	 * 距离默认 2.0 格，可调 1-6。布局开启时本命令只是临时偏移，下一次布局重排
	 * 会把窗口拉回槽位（需求 A：布局优先，place 为临时偏移）。
	 */
	private static int placeWindow(CommandContext<FabricClientCommandSource> context) {
		FabricClientCommandSource source = context.getSource();
		String handleStr = StringArgumentType.getString(context, "handle");

		WaylandCraft wlc = WaylandCraft.instance;
		if(wlc == null || wlc.bridge == null) {
			source.sendError(Component.literal("§c✘ WaylandCraft not initialized§r"));
			return 0;
		}

		WLCToplevel toplevel = findToplevelByHandle(source, handleStr);
		if(toplevel == null) return 0;

		double distance = LocalDirectDisplay.DEFAULT_PLACE_DISTANCE;
		try {
			distance = DoubleArgumentType.getDouble(context, "distance");
		} catch(IllegalArgumentException ignored) {
			// 未提供距离参数：用默认 2.0
		}
		distance = LocalDirectDisplay.clampPlaceDistance(distance);

		// place 即"我要看到它"：撤销本连接内的主动隐藏（hide 的逆操作）
		wlc.localHiddenHandles.remove(toplevel.getHandle());

		WindowDisplay display = wlc.getOrCreateDisplay(toplevel);
		display.anchorDistance = distance;
		Minecraft mc = Minecraft.getInstance();
		Camera camera = mc.gameRenderer.getMainCamera();
		display.doGrabMove(camera.position(), new Vec3(camera.forwardVector()), new Vec3(camera.upVector()), camera.yRot());

		// 摆位写入按服记忆（布局不活跃时下次重进自动回位；布局活跃时由布局接管）
		wlc.rememberPlacementFor(display, toplevel);

		String alias = getWindowAlias(toplevel);
		source.sendFeedback(Component.literal("§a✔ Placed: §f" + getWindowDisplayName(toplevel) + "§r §7面前 " + String.format(java.util.Locale.ROOT, "%.1f", distance) + " 格§r"));
		if(wlc.effectiveDisplayMode() == WindowDisplayMode.LOCAL_DIRECT) {
			source.sendFeedback(Component.literal(" §7纯客户端摆位（不依赖物品，任何服务端都安全）§r"));
		}
		return 1;
	}

	// ===== ⑩ localItems 显示档（需求 B）=====

	/**
	 * /wl localitems —— 查看当前生效档与来源（全局/按服）。
	 */
	private static int showLocalItems(CommandContext<FabricClientCommandSource> context) {
		FabricClientCommandSource source = context.getSource();
		WaylandCraft wlc = WaylandCraft.instance;
		if(wlc == null) {
			source.sendError(Component.literal("§c✘ WaylandCraft not initialized§r"));
			return 0;
		}
		String global = wlc.settings != null ? wlc.settings.getLocalItems() : "auto";
		String effective = wlc.effectiveLocalItems();
		String serverKey = wlc.currentServerKey();
		source.sendFeedback(Component.literal("§e§llocalItems: §f" + effective + " §7(全局 " + global + (serverKey.isEmpty() ? "" : " @ " + serverKey) + ")§r"));
		source.sendFeedback(Component.literal(" §eauto §7— 默认：服务端有 mod 走物品，无 mod 本地直显；§eitems §7— 无 mod 服由客户端自维护窗口物品（§c反作弊服可能判定刷物品§7，仅限可信服）；§edisplay §7— 强制本地直显§r"));
		source.sendFeedback(Component.literal(" §7在世界内设置时只对当前服务器生效（按服记忆）；标题界面设置的是全局默认§r"));
		return 1;
	}

	/**
	 * /wl localitems <auto|items|display> —— 世界内设置写入按服记忆（用户对可信服
	 * 选一次 items 后该服默认），标题界面写入全局默认。清运行期直显覆盖，显示模式
	 * 即时生效；items 档带一次性风险提示。
	 */
	private static int setLocalItems(CommandContext<FabricClientCommandSource> context) {
		FabricClientCommandSource source = context.getSource();
		String mode = StringArgumentType.getString(context, "mode");

		WaylandCraft wlc = WaylandCraft.instance;
		if(wlc == null || wlc.settingsManager == null || wlc.settings == null) {
			source.sendError(Component.literal("§c✘ WaylandCraft not initialized§r"));
			return 0;
		}

		String normalized = LocalModePolicy.normalizeLocalItems(mode);
		if(!normalized.equals(mode.toLowerCase())) {
			source.sendError(Component.literal("§c✘ 无效档位: " + mode + "（可选 auto|items|display）§r"));
			return 0;
		}

		String serverKey = wlc.currentServerKey();
		if(serverKey.isEmpty()) {
			// 不在任何世界：写全局默认
			wlc.settingsManager.setStringSetting(WaylandCraftSettings.LOCAL_ITEMS, normalized);
			source.sendFeedback(Component.literal("§a✔ localItems 全局默认已设为 §f" + normalized + "§r"));
		}
		else {
			// 世界内：只写按服记忆，不动全局默认（否则等于给所有服务器换档）。
			// 清运行期直显覆盖使档位即时生效；落盘走既有 settings.json 持久化。
			wlc.settings.localItemsByServer().put(serverKey, normalized);
			wlc.settingsManager.writeSettings();
			wlc.clearLocalDisplayOverride();
			source.sendFeedback(Component.literal("§a✔ 本服（§f" + serverKey + "§a）localItems = §f" + normalized
					+ "§a（已按服记忆，下次进本服默认；全局默认仍为 "
					+ LocalModePolicy.normalizeLocalItems(wlc.settings.getLocalItems()) + "）§r"));
		}

		WindowDisplayMode displayMode = wlc.effectiveDisplayMode();
		source.sendFeedback(Component.literal(" §7当前显示模式: §f" + (displayMode == WindowDisplayMode.LOCAL_DIRECT ? "本地直显（无物品）" : "物品模式")
				+ " §7| 服务端 mod: §f" + (wlc.serverHasMod ? "installed" : "MISSING") + "§r"));
		if(normalized.equals(LocalModePolicy.LOCAL_ITEMS_ITEMS) && !wlc.serverHasMod) {
			source.sendFeedback(Component.literal(" §c⚠ items 档在无 mod 服由客户端本地写入窗口物品——在反作弊服务器可能被判定刷物品。仅在你信任的服务器使用；恢复默认: /wl localitems auto§r"));
		}
		return 1;
	}

	/**
	 * 在世界中显示窗口（若未显示则创建显示并锚定到玩家面前）
	 * /wl show <handle>
	 */
	private static int showWindow(CommandContext<FabricClientCommandSource> context) {
		FabricClientCommandSource source = context.getSource();
		String handleStr = StringArgumentType.getString(context, "handle");

		// 一键显示全部窗口：/wl show all（或 *）
		if(handleStr.equalsIgnoreCase("all") || handleStr.equals("*")) {
			WaylandCraft wlc = WaylandCraft.instance;
			if(wlc == null || wlc.bridge == null) {
				source.sendError(Component.literal("§c✘ WaylandCraft not initialized§r"));
				return 0;
			}
			WLCToplevel[] toplevels = wlc.bridge.getToplevels();
			if(toplevels == null || toplevels.length == 0) {
				source.sendError(Component.literal("§c✘ 没有可显示的窗口（未捕获任何 Wayland 窗口）§r"));
				return 0;
			}
			Minecraft mc = Minecraft.getInstance();
			Camera camera = mc.gameRenderer.getMainCamera();
			// show all 即全部取消本地直显隐藏
			wlc.localHiddenHandles.clear();
			int shown = 0, already = 0;
			for(WLCToplevel toplevel : toplevels) {
				boolean existed = wlc.hasDisplayFor(toplevel);
				WindowDisplay display = wlc.getOrCreateDisplay(toplevel);
				if(!existed) {
					display.anchorToCamera(camera);
					display.clampVertical();
					shown++;
				} else {
					already++;
				}
			}
			source.sendFeedback(Component.literal("§a✔ 已显示 §f" + shown + "§a 个窗口" + (already > 0 ? "（§7" + already + " 个原本已显示§a）" : "") + "§r"));
			return shown > 0 ? 1 : 0;
		}

		WLCToplevel toplevel = findToplevelByHandle(source, handleStr);
		if(toplevel == null) return 0;

		WaylandCraft wlc = WaylandCraft.instance;
		if(wlc == null || wlc.bridge == null) {
			source.sendError(Component.literal("§c✘ WaylandCraft not initialized§r"));
			return 0;
		}

		// show 是 hide 的逆操作：本地直显下解除"用户主动隐藏"，否则自动摆位会跳过它
		wlc.localHiddenHandles.remove(toplevel.getHandle());
		boolean alreadyShown = wlc.hasDisplayFor(toplevel);
		WindowDisplay display = wlc.getOrCreateDisplay(toplevel);

		// 新显示时锚定到玩家面前，避免出现在世界原点
		if(!alreadyShown) {
			Minecraft mc = Minecraft.getInstance();
			Camera camera = mc.gameRenderer.getMainCamera();
			display.anchorToCamera(camera);
			display.clampVertical();
		}

		source.sendFeedback(Component.literal("§a✔ Shown in world: §f" + getWindowDisplayName(toplevel) + "§r"));
		if(!alreadyShown) {
			source.sendFeedback(Component.literal(" §7使用 §e/wl grab <handle>§7 调整位置§r"));
		}
		return 1;
	}

	/**
	 * 从世界中隐藏窗口显示（窗口仍在合成器中，窗口管理屏仍可见）
	 * 若窗口已钉住，先解除钉住再隐藏
	 * /wl hide <handle>
	 */
	private static int hideWindow(CommandContext<FabricClientCommandSource> context) {
		FabricClientCommandSource source = context.getSource();
		String handleStr = StringArgumentType.getString(context, "handle");

		// 一键隐藏全部窗口：/wl hide all（或 *）
		if(handleStr.equalsIgnoreCase("all") || handleStr.equals("*")) {
			WaylandCraft wlc = WaylandCraft.instance;
			if(wlc == null) {
				source.sendError(Component.literal("§c✘ WaylandCraft not initialized§r"));
				return 0;
			}
			int hidden = wlc.displays.size();
			if(hidden == 0) {
				source.sendError(Component.literal("§c✘ 当前没有任何在世界中显示的窗口§r"));
				return 0;
			}
			// 批量隐藏时一并解除钉住；本地直显下把全部 toplevel 记入隐藏集合，
			// 否则 updateWorld 自动摆位会在下一帧把它们"复活"（hide 失效）
			wlc.pinnedToplevel = null;
			if(wlc.bridge != null) {
				for(WLCToplevel t : wlc.bridge.getToplevels()) wlc.localHiddenHandles.add(t.getHandle());
			}
			wlc.displays.clear();
			source.sendFeedback(Component.literal("§a✔ 已隐藏全部 §f" + hidden + "§a 个窗口§7（钉住已一并解除，窗口管理屏中仍可见）§r"));
			return 1;
		}

		WLCToplevel toplevel = findToplevelByHandle(source, handleStr);
		if(toplevel == null) return 0;

		WaylandCraft wlc = WaylandCraft.instance;
		if(wlc == null) {
			source.sendError(Component.literal("§c✘ WaylandCraft not initialized§r"));
			return 0;
		}

		boolean wasPinned = wlc.pinnedToplevel == toplevel;
		if(wasPinned) {
			wlc.pinnedToplevel = null;
		}

		// 本地直显模式关键修复：自动摆位循环对"已无显示"的映射窗口会立刻重建显示。
		// 没有隐藏集合时 /wl hide 在本地模式等于无效（下一帧窗口就回来）。
		wlc.localHiddenHandles.add(toplevel.getHandle());

		boolean removed = wlc.displays.removeIf((w) -> w.window == toplevel);
		if(removed) {
			String pinNote = wasPinned ? "（已自动解除钉住）" : "";
			source.sendFeedback(Component.literal("§a✔ Hidden: §f" + getWindowDisplayName(toplevel) + "§r" + pinNote + " (窗口管理屏中仍可见)"));
		} else {
			if(wasPinned) {
				source.sendFeedback(Component.literal("§7" + getWindowDisplayName(toplevel) + " §7已解除钉住，但原本未在世界中显示§r"));
			} else {
				source.sendFeedback(Component.literal("§7" + getWindowDisplayName(toplevel) + " §7当前未在世界中显示§r"));
			}
		}
		return 1;
	}

	/**
	 * 钉住窗口：在世界中显示并保持显示（不受 hide/minimize 影响）
	 * /wl pin <handle>
	 */
	private static int pinWindow(CommandContext<FabricClientCommandSource> context) {
		FabricClientCommandSource source = context.getSource();
		String handleStr = StringArgumentType.getString(context, "handle");

		WLCToplevel toplevel = findToplevelByHandle(source, handleStr);
		if(toplevel == null) return 0;

		WaylandCraft wlc = WaylandCraft.instance;
		if(wlc == null) {
			source.sendError(Component.literal("§c✘ WaylandCraft not initialized§r"));
			return 0;
		}

		boolean alreadyPinned = wlc.pinnedToplevel == toplevel;
		if(!alreadyPinned) {
			wlc.localHiddenHandles.remove(toplevel.getHandle());
			// 未显示则先显示并锚定到玩家面前
			boolean alreadyShown = wlc.hasDisplayFor(toplevel);
			WindowDisplay display = wlc.getOrCreateDisplay(toplevel);
			if(!alreadyShown) {
				Minecraft mc = Minecraft.getInstance();
				Camera camera = mc.gameRenderer.getMainCamera();
				display.anchorToCamera(camera);
			}
			wlc.pinnedToplevel = toplevel;
		}

		source.sendFeedback(Component.literal("§a✔ Pinned: §f" + getWindowDisplayName(toplevel) + "§r §7（世界中保持显示，不受隐藏/最小化影响）§r"));
		return 1;
	}

	/**
	 * 解除钉住窗口
	 * /wl unpin <handle>
	 */
	private static int unpinWindow(CommandContext<FabricClientCommandSource> context) {
		FabricClientCommandSource source = context.getSource();
		String handleStr = StringArgumentType.getString(context, "handle");

		WLCToplevel toplevel = findToplevelByHandle(source, handleStr);
		if(toplevel == null) return 0;

		WaylandCraft wlc = WaylandCraft.instance;
		if(wlc == null) {
			source.sendError(Component.literal("§c✘ WaylandCraft not initialized§r"));
			return 0;
		}

		if(wlc.pinnedToplevel == toplevel) {
			wlc.pinnedToplevel = null;
			source.sendFeedback(Component.literal("§a✔ Unpinned: §f" + getWindowDisplayName(toplevel) + "§r"));
		} else {
			source.sendFeedback(Component.literal("§7" + getWindowDisplayName(toplevel) + " §7当前未处于钉住状态§r"));
		}
		return 1;
	}

	/** 一条设置视图（key = value；conciseSettingsLines 纯输入）。 */
	record SettingView(String key, String value) {}

	/**
	 * v1.6.5 精简设置列表纯函数（可单测）：默认仅每行 键 = 当前值，
	 * 不含长说明括号/内部档位术语；完整解释见 /wl settings list all。
	 */
	static List<String> conciseSettingsLines(List<SettingView> views) {
		List<String> lines = new ArrayList<>();
		lines.add("§6WaylandCraft §r§7设置§r");
		for(SettingView v : views) {
			lines.add(" §e" + v.key() + "§7 = §e" + v.value() + "§r");
		}
		lines.add("§7/wl settings set <键> <值> 修改；/wl settings list all 看详细说明§r");
		return lines;
	}

	private static List<SettingView> collectSettingViews(WaylandCraft wlc) {
		List<SettingView> views = new ArrayList<>();
		views.add(new SettingView("pixelsPerBlock", String.valueOf(wlc.settingsManager.getIntSetting(WaylandCraftSettings.PIXELS_PER_BLOCK))));
		views.add(new SettingView("windowAntialiasing", String.valueOf(wlc.settingsManager.getBooleanSetting(WaylandCraftSettings.WINDOW_ANTIALIASING))));
		views.add(new SettingView("focusOnHover", String.valueOf(wlc.settingsManager.getBooleanSetting(WaylandCraftSettings.FOCUS_ON_HOVER))));
		views.add(new SettingView("terminalChoice", String.valueOf(wlc.settingsManager.getStringSetting(WaylandCraftSettings.TERMINAL_CHOICE))));
		views.add(new SettingView("hideCursor", String.valueOf(wlc.settingsManager.getBooleanSetting(WaylandCraftSettings.HIDE_CURSOR))));
		views.add(new SettingView("layoutEnabled", String.valueOf(wlc.settingsManager.getBooleanSetting(WaylandCraftSettings.LAYOUT_ENABLED))));
		views.add(new SettingView("layoutTemplate", String.valueOf(wlc.settingsManager.getStringSetting(WaylandCraftSettings.LAYOUT_TEMPLATE))));
		views.add(new SettingView("layoutInitialized", String.valueOf(wlc.settingsManager.getBooleanSetting(WaylandCraftSettings.LAYOUT_INITIALIZED))));
		views.add(new SettingView("layoutInitX", String.valueOf(wlc.settingsManager.getDoubleSetting(WaylandCraftSettings.LAYOUT_INIT_X))));
		views.add(new SettingView("layoutInitY", String.valueOf(wlc.settingsManager.getDoubleSetting(WaylandCraftSettings.LAYOUT_INIT_Y))));
		views.add(new SettingView("layoutInitZ", String.valueOf(wlc.settingsManager.getDoubleSetting(WaylandCraftSettings.LAYOUT_INIT_Z))));
		views.add(new SettingView("layoutInitYaw", String.valueOf(wlc.settingsManager.getDoubleSetting(WaylandCraftSettings.LAYOUT_INIT_YAW))));
		views.add(new SettingView("layoutAutoJoin", String.valueOf(wlc.settingsManager.getBooleanSetting(WaylandCraftSettings.LAYOUT_AUTO_JOIN))));
		views.add(new SettingView("layoutRadius", String.valueOf(wlc.settingsManager.getDoubleSetting(WaylandCraftSettings.LAYOUT_RADIUS))));
		views.add(new SettingView("layoutSpacing", String.valueOf(wlc.settingsManager.getDoubleSetting(WaylandCraftSettings.LAYOUT_SPACING))));
		views.add(new SettingView("layoutStackSpacing", String.valueOf(wlc.settingsManager.getDoubleSetting(WaylandCraftSettings.LAYOUT_STACK_SPACING))));
		views.add(new SettingView("layoutCubePerFace", String.valueOf(wlc.settingsManager.getIntSetting(WaylandCraftSettings.LAYOUT_CUBE_PER_FACE))));
		views.add(new SettingView("layoutDefaultWidth", String.valueOf(wlc.settingsManager.getIntSetting(WaylandCraftSettings.LAYOUT_DEFAULT_WIDTH))));
		views.add(new SettingView("layoutDefaultHeight", String.valueOf(wlc.settingsManager.getIntSetting(WaylandCraftSettings.LAYOUT_DEFAULT_HEIGHT))));
		views.add(new SettingView("groundClearance", String.valueOf(wlc.settingsManager.getDoubleSetting(WaylandCraftSettings.GROUND_CLEARANCE))));
		views.add(new SettingView("moveStep", String.valueOf(wlc.settingsManager.getDoubleSetting(WaylandCraftSettings.MOVE_STEP))));
		views.add(new SettingView("screenCurveAngle", String.valueOf(wlc.settingsManager.getDoubleSetting(WaylandCraftSettings.SCREEN_CURVE_ANGLE))));
		views.add(new SettingView("windowBrightness", WindowBrightness.format(wlc.settings.getWindowBrightness())));
		views.add(new SettingView("windowDeband", String.valueOf(wlc.settingsManager.getBooleanSetting(WaylandCraftSettings.WINDOW_DEBAND))));
		views.add(new SettingView("globalResolution", wlc.settings.getGlobalResolution()));
		views.add(new SettingView("childWindowPlacement", wlc.settings.getChildWindowPlacement()));
		views.add(new SettingView("escExitPresses", String.valueOf(wlc.settings.getEscExitPresses())));
		views.add(new SettingView("imeNested", String.valueOf(wlc.settingsManager.getStringSetting(WaylandCraftSettings.IME_NESTED))));
		views.add(new SettingView("shaderCompat", String.valueOf(wlc.settingsManager.getStringSetting(WaylandCraftSettings.SHADER_COMPAT))));
		views.add(new SettingView("imeSource", String.valueOf(wlc.settingsManager.getStringSetting(WaylandCraftSettings.IME_SOURCE))));
		views.add(new SettingView("verboseLogging", String.valueOf(wlc.settingsManager.getBooleanSetting(WaylandCraftSettings.VERBOSE_LOGGING))));
		return views;
	}

	/**
	 * 列出全部设置（精简：每行 键 = 当前值）
	 * /wl settings list
	 */
	private static int listSettings(CommandContext<FabricClientCommandSource> context) {
		FabricClientCommandSource source = context.getSource();
		WaylandCraft wlc = WaylandCraft.instance;

		if(wlc == null || wlc.settingsManager == null || wlc.settings == null) {
			source.sendError(Component.literal("§c✘ Settings not initialized§r"));
			return 0;
		}

		for(String line : conciseSettingsLines(collectSettingViews(wlc))) {
			source.sendFeedback(Component.literal(line));
		}
		return 1;
	}

	/**
	 * 列出全部设置（详细说明版，含每项含义/取值/相关命令）
	 * /wl settings list all
	 */
	private static int listSettingsAll(CommandContext<FabricClientCommandSource> context) {
		FabricClientCommandSource source = context.getSource();
		WaylandCraft wlc = WaylandCraft.instance;

		if(wlc == null || wlc.settingsManager == null || wlc.settings == null) {
			source.sendError(Component.literal("§c✘ Settings not initialized§r"));
			return 0;
		}

		source.sendFeedback(Component.literal("§6▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬"));
		source.sendFeedback(Component.literal("§6 §lWaylandCraft §r§7 Settings（全部）§r"));
		source.sendFeedback(Component.literal("§6▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬"));
		source.sendFeedback(Component.literal(" §epixelsPerBlock§7 = §e" + wlc.settingsManager.getIntSetting(WaylandCraftSettings.PIXELS_PER_BLOCK) + "§r  §8(int, 窗口世界显示像素密度)§r"));
		source.sendFeedback(Component.literal(" §ewindowAntialiasing§7 = §e" + wlc.settingsManager.getBooleanSetting(WaylandCraftSettings.WINDOW_ANTIALIASING) + "§r  §8(bool)§r"));
		source.sendFeedback(Component.literal(" §efocusOnHover§7 = §e" + wlc.settingsManager.getBooleanSetting(WaylandCraftSettings.FOCUS_ON_HOVER) + "§r  §8(bool)§r"));
		source.sendFeedback(Component.literal(" §eterminalChoice§7 = §e" + wlc.settingsManager.getStringSetting(WaylandCraftSettings.TERMINAL_CHOICE) + "§r  §8(string, 首选终端命令如 kitty；启动 Terminal=true 应用用, upstream 26350c4/f23fdcb)§r"));
		source.sendFeedback(Component.literal(" §ehideCursor§7 = §e" + wlc.settingsManager.getBooleanSetting(WaylandCraftSettings.HIDE_CURSOR) + "§r  §8(bool, 控制窗口时隐藏虚拟鼠标，默认 H 键切换)§r"));
		source.sendFeedback(Component.literal(" §elayoutEnabled§7 = §e" + wlc.settingsManager.getBooleanSetting(WaylandCraftSettings.LAYOUT_ENABLED) + "§r  §8(bool, 自动布局开关，默认开启；未 init 时自动用玩家位置初始化)§r"));
		source.sendFeedback(Component.literal(" §elayoutTemplate§7 = §e" + wlc.settingsManager.getStringSetting(WaylandCraftSettings.LAYOUT_TEMPLATE) + "§r  §8(string, cube=方块 / sphere=圆球)§r"));
		source.sendFeedback(Component.literal(" §elayoutInitialized§7 = §e" + wlc.settingsManager.getBooleanSetting(WaylandCraftSettings.LAYOUT_INITIALIZED) + "§r  §8(bool, 已通过 /wl layout init 初始化)§r"));
		source.sendFeedback(Component.literal(" §elayoutInitX/Y/Z/Yaw§7 §8(double, 布局中心坐标与朝向)§r"));
		source.sendFeedback(Component.literal(" §elayoutAutoJoin§7 = §e" + wlc.settingsManager.getBooleanSetting(WaylandCraftSettings.LAYOUT_AUTO_JOIN) + "§r  §8(bool, 新窗口自动加入布局)§r"));
		source.sendFeedback(Component.literal(" §elayoutRadius§7 = §e" + wlc.settingsManager.getDoubleSetting(WaylandCraftSettings.LAYOUT_RADIUS) + "§r  §8(double, 布局半径格)§r"));
		source.sendFeedback(Component.literal(" §elayoutSpacing§7 = §e" + wlc.settingsManager.getDoubleSetting(WaylandCraftSettings.LAYOUT_SPACING) + "§r  §8(double, 同层窗口左右间距格)§r"));
		source.sendFeedback(Component.literal(" §elayoutStackSpacing§7 = §e" + wlc.settingsManager.getDoubleSetting(WaylandCraftSettings.LAYOUT_STACK_SPACING) + "§r  §8(double, 层间垂直间距格)§r"));
		source.sendFeedback(Component.literal(" §elayoutCubePerFace§7 = §e" + wlc.settingsManager.getIntSetting(WaylandCraftSettings.LAYOUT_CUBE_PER_FACE) + "§r  §8(int, 方块模板每面窗口数)§r"));
		source.sendFeedback(Component.literal(" §elayoutDefaultWidth/Height§7 = §e" + wlc.settingsManager.getIntSetting(WaylandCraftSettings.LAYOUT_DEFAULT_WIDTH) + "×" + wlc.settingsManager.getIntSetting(WaylandCraftSettings.LAYOUT_DEFAULT_HEIGHT) + "§r  §8(int, 新窗口自动分辨率)§r"));
		source.sendFeedback(Component.literal(" §egroundClearance§7 = §e" + wlc.settingsManager.getDoubleSetting(WaylandCraftSettings.GROUND_CLEARANCE) + "§r  §8(double, 窗口底部距地面最小净空格)§r"));
		source.sendFeedback(Component.literal(" §emoveStep§7 = §e" + wlc.settingsManager.getDoubleSetting(WaylandCraftSettings.MOVE_STEP) + "§r  §8(double, 手动 Ctrl+方向键平移步长格)§r"));
		source.sendFeedback(Component.literal(" §escreenCurveAngle§7 = §e" + wlc.settingsManager.getDoubleSetting(WaylandCraftSettings.SCREEN_CURVE_ANGLE) + "°§r  §8(double 0–120, 曲面角：0=直屏(默认)，>0 边缘向观看者包绕(IMAX 内凹)，任意角度可用；弧面自动等距补偿（后移矢高），边缘不再放大；120° 为几何硬上限；纯客户端视图状态，/wl screen flat|curve|angle|status)§r"));
		source.sendFeedback(Component.literal(" §ewindowBrightness§7 = §e" + WindowBrightness.format(wlc.settings.getWindowBrightness()) + "§r  §8(double 0.2–3.0, 全部窗口默认亮度：<1 变暗 / 1 原样 / >1 提亮(过曝为预期)；本地+观众侧共享窗口即时生效；不受 MC 昼夜/亮度/光影影响；/wl brightness [值|reset])§r"));
		source.sendFeedback(Component.literal(" §ewindowDeband§7 = §e" + wlc.settingsManager.getBooleanSetting(WaylandCraftSettings.WINDOW_DEBAND) + "§r  §8(bool, 默认 true；离屏合成去色带：低对比台阶邻域平滑+±0.5 LSB 静态抖动消 8-bit 深色渐变同心环；文字/图标高对比区零改动；false=逐 bit 旧行为；/wl deband [on|off])§r"));
		source.sendFeedback(Component.literal(" §eglobalResolution§7 = §e" + wlc.settings.getGlobalResolution() + "§r  §8(string auto|WxH 1–10000, 默认 1024x648；全局分辨率：auto=跟随 MC 窗口；显式档作为新窗口默认尺寸，并立即应用到未单独 resize 的既有窗口；/wl resolution [auto|<宽> <高>]；/wl resize 单窗尺寸不受它限制)§r"));
		source.sendFeedback(Component.literal(" §echildWindowPlacement§7 = §e" + wlc.settings.getChildWindowPlacement() + "§r  §8(string overlay|above|left|right|auto, 子窗口新开摆位：overlay=居中叠在父窗正面(默认，A 躺在 B 上面)；above=父窗正上方；left/right=左/右侧同高(含曲面矢高余量)；auto=子宽≥父宽×0.6 取右否则上(父窗曲面核心优先上，启发式)；仅新子窗生效，/wl childlayout [overlay|above|left|right|auto])§r"));
		source.sendFeedback(Component.literal(" §eescExitPresses§7 = §e" + wlc.settings.getEscExitPresses() + "§r  §8(int 2–20, 默认 4；连续按 ESC 退出键盘捕获的次数；/wl escpress [2-20] 立即生效并持久化；捕获中修改会重置进度；/wl settings set escExitPresses <n> 同键)§r"));
		source.sendFeedback(Component.literal(" §eautoLaunchEnabled§7 = §e" + wlc.settings.getAutoLaunchEnabled() + "§r  §8(bool, 默认 true；进入世界自动创建窗口总开关；/wl autolaunch off|on)§r"));
		source.sendFeedback(Component.literal(" §eautoLaunchApps§7 = §e" + (wlc.settings.getAutoLaunchApps().isEmpty() ? "空" : wlc.settings.getAutoLaunchApps()) + "§r  §8(string 逗号分隔 token, 默认 chrome,zcode,visual_studio_code,terminal；/wl autolaunch [set|add|remove|clear] ...)§r"));
		// v0.14 嵌套输入法守护进程
		source.sendFeedback(Component.literal(" §eimeNested§7 = §e" + wlc.settingsManager.getStringSetting(WaylandCraftSettings.IME_NESTED) + "§r  §8(auto|on|off, 嵌套 WAYLAND_DISPLAY 上拉起独立 fcitx5/ibus；/wl ime nested status 看裁决)§r"));
		source.sendFeedback(Component.literal(" §eshaderCompat§7 = §e" + wlc.settingsManager.getStringSetting(WaylandCraftSettings.SHADER_COMPAT) + "§r  §8(auto|off, 光影激活时窗口纹理预补偿抗发灰压暗；当前光影: " + (dev.evvie.waylandcraft.render.IrisCompat.shaderPackName() != null ? dev.evvie.waylandcraft.render.IrisCompat.shaderPackName() : "无") + ")§r"));
		source.sendFeedback(Component.literal(" §eimeSource§7 = §e" + wlc.settingsManager.getStringSetting(WaylandCraftSettings.IME_SOURCE) + "§r  §8(auto|fcitx5|builtin, 内置拼音引擎来源档；/wl ime source <mode> 即时切档)§r"));
		source.sendFeedback(Component.literal(" §everboseLogging§7 = §e" + wlc.settingsManager.getBooleanSetting(WaylandCraftSettings.VERBOSE_LOGGING)
				+ "§r  §8(bool, 详细日志开关；默认=开发环境开。发布档只留启动摘要/WARN-ERROR/IME 里程碑/共享 start-stop；-Dwc.verbose 可覆盖。分级表 docs/LOGGING.md)§r"));
		source.sendFeedback(Component.literal("§6▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬"));
		source.sendFeedback(Component.literal(" §7Use §e/wl settings set <key> <value>§7 to set§r"));
		return 1;
	}

	/**
	 * 设置单个设置项（替代设置屏）
	 * /wl settings set <key> <value>
	 */
	private static int setSetting(CommandContext<FabricClientCommandSource> context) {
		FabricClientCommandSource source = context.getSource();
		String key = StringArgumentType.getString(context, "key");
		String value = StringArgumentType.getString(context, "value");

		WaylandCraft wlc = WaylandCraft.instance;
		if(wlc == null || wlc.settingsManager == null) {
			source.sendError(Component.literal("§c✘ Settings not initialized§r"));
			return 0;
		}

		try {
			switch(key) {
				case "pixelsPerBlock" -> {
					wlc.settingsManager.setIntSetting(WaylandCraftSettings.PIXELS_PER_BLOCK, Integer.parseInt(value));
					source.sendFeedback(Component.literal("§a✔ §epixelsPerBlock§r = §e" + value + "§r"));
					return 1;
				}
				case "windowAntialiasing" -> {
					wlc.settingsManager.setBooleanSetting(WaylandCraftSettings.WINDOW_ANTIALIASING, Boolean.parseBoolean(value));
					source.sendFeedback(Component.literal("§a✔ §ewindowAntialiasing§r = §e" + value + "§r"));
					return 1;
				}
				case "focusOnHover" -> {
					wlc.settingsManager.setBooleanSetting(WaylandCraftSettings.FOCUS_ON_HOVER, Boolean.parseBoolean(value));
					source.sendFeedback(Component.literal("§a✔ §efocusOnHover§r = §e" + value + "§r"));
					return 1;
				}
				// upstream 26350c4/f23fdcb: 首选终端（responder 会同步下发到 native）
				case "terminalChoice" -> {
					wlc.settingsManager.setStringSetting(WaylandCraftSettings.TERMINAL_CHOICE, value);
					source.sendFeedback(Component.literal("§a✔ §eterminalChoice§r = §e" + value + "§r"));
					return 1;
				}
				// v0.14 嵌套输入法守护进程开关（settings 键 imeNested；/wl 用
				// nestedIme 别名）。responder 会同步下发到 native；非法值拒绝。
				case "imeSource", "imeSrc" -> {
					String v = value == null ? "" : value.trim().toLowerCase();
					if(!v.equals("auto") && !v.equals("fcitx5") && !v.equals("builtin")) {
						source.sendError(Component.literal("§c✘ imeSource 只能是 auto|fcitx5|builtin（当前: " + value + "）§r"));
						return 0;
					}
					wlc.settingsManager.setStringSetting(WaylandCraftSettings.IME_SOURCE, v);
					source.sendFeedback(Component.literal("§a✔ §eimeSource§r = §e" + v + "§r  §8(fcitx5 在场优先 im2；判死/强制档语义见 /wl ime info)§r"));
					return 1;
				}
				// 日志分级开关：严格 true|false 校验（Boolean.parseBoolean 会把
				// 任意脏值吞成 false，不适合布尔设置面）。responder 即时下发 Rust。
				case "verboseLogging" -> {
					// 严格 true|false（忽略大小写/空白），其余拒收——解析规则与
					// -Dwc.verbose 共用 WcLogging.parseOverride（单测直打）。
					Boolean b = dev.evvie.waylandcraft.utils.WcLogging.parseOverride(value);
					if(b == null) {
						source.sendError(Component.literal("§c✘ verboseLogging 只能是 true|false（当前: " + value + "）§r"));
						return 0;
					}
					wlc.settingsManager.setBooleanSetting(WaylandCraftSettings.VERBOSE_LOGGING, b);
					String note = dev.evvie.waylandcraft.utils.WcLogging.overrideActive()
							? "（-Dwc.verbose 系统属性覆盖中，settings 已保存但生效档不变）"
							: "（即时生效，已同步 Rust）";
					source.sendFeedback(Component.literal("§a✔ §everboseLogging§r = §e" + b + "§r  §8" + note + "§r"));
					return 1;
				}
				// v1.4.7 光影兼容档：auto=检测到光影包时按包 profile 预补偿
				// 窗口纹理（抗 tonemap 压暗/发灰）；off=完全不干预。
				case "shaderCompat" -> {
					String v = value.toLowerCase();
					if(!v.equals("auto") && !v.equals("off")) {
						source.sendError(Component.literal("§c✘ shaderCompat 只能是 auto|off（当前: " + value + "）§r"));
						return 0;
					}
					wlc.settingsManager.setStringSetting(WaylandCraftSettings.SHADER_COMPAT, v);
					dev.evvie.waylandcraft.render.ShaderCompatPolicy.refresh(v);
					String pack = dev.evvie.waylandcraft.render.IrisCompat.shaderPackName();
					source.sendFeedback(Component.literal("§a✔ §eshaderCompat§r = §e" + v + "§r  §8(" +
							(v.equals("off") ? "已关闭，窗口纹理零改动"
									: dev.evvie.waylandcraft.render.IrisCompat.isShaderPackInUse()
										? "光影激活" + (pack != null ? "，当前包: " + pack : "") + "，补偿已生效"
										: "未检测到激活的光影包，暂为恒等") + ")§r"));
					return 1;
				}
				case "imeNested", "nestedIme" -> {
					String v = value.toLowerCase();
					if(!v.equals("auto") && !v.equals("on") && !v.equals("off")) {
						source.sendError(Component.literal("§c✘ imeNested 只能是 auto|on|off（当前: " + value + "）§r"));
						return 0;
					}
					wlc.settingsManager.setStringSetting(WaylandCraftSettings.IME_NESTED, v);
					source.sendFeedback(Component.literal("§a✔ §eimeNested§r = §e" + v + "§r  §8(下一帧生效；/wl ime nested status 看裁决)§r"));
					return 1;
				}
				// ⑦/⑧ 共享接收端预缓冲深度：用延迟换零卡顿。
				// ⑧ v1.4.8 语义升级：auto（-1）= 按负载 14–32s 自适应延伸（新默认）；
				// 0 = 低延迟旧行为；1..32000 = 手动档。旧校验上限 8000 已过时。
				case "sharePlayoutDelayMs" -> {
					int ms;
					if(value.equalsIgnoreCase("auto")) {
						ms = -1;
					}
					else {
						try { ms = Integer.parseInt(value); }
						catch(NumberFormatException e) {
							source.sendError(Component.literal("§c✘ sharePlayoutDelayMs 需要整数（毫秒）或 auto§r"));
							return 0;
						}
					}
					if(ms < -1 || ms > 32000) {
						source.sendError(Component.literal("§c✘ sharePlayoutDelayMs 范围 -1..32000；-1/auto=按负载自适应 14–32s，0=低延迟旧行为，>0=手动毫秒§r"));
						return 0;
					}
					wlc.settingsManager.setIntSetting(WaylandCraftSettings.SHARE_PLAYOUT_DELAY_MS, ms);
					source.sendFeedback(Component.literal("§a✔ §esharePlayoutDelay§r = §e"
						+ (ms == -1 ? "auto（14–32s 按负载自适应）" : ms + "ms") + "§r（接收端立即生效）"));
					return 1;
				}
				// ⑦ 共享窗口声音可听范围（格）
				case "audioShareRangeBlocks" -> {
					double blocks;
					try { blocks = Double.parseDouble(value); }
					catch(NumberFormatException e) {
						source.sendError(Component.literal("§c✘ audioShareRangeBlocks 需要数字（格）§r"));
						return 0;
					}
					if(blocks < 0 || blocks > 256) {
						source.sendError(Component.literal("§c✘ audioShareRangeBlocks 范围 0..256；0=全局恒响（旧行为）§r"));
						return 0;
					}
					wlc.settingsManager.setDoubleSetting(WaylandCraftSettings.AUDIO_SHARE_RANGE_BLOCKS, blocks);
					source.sendFeedback(Component.literal("§a✔ §eaudioShareRangeBlocks§r = §e" + blocks + "§r 格"));
					return 1;
				}
				// v1.6 曲面角（与 /wl screen 同一持久化入口；0..120，0=直屏）
				case "screenCurveAngle" -> {
					double deg;
					try { deg = Double.parseDouble(value); }
					catch(NumberFormatException e) {
						source.sendError(Component.literal("§c✘ screenCurveAngle 需要数字（度）§r"));
						return 0;
					}
					if(Double.isNaN(deg) || deg < 0 || deg > MAX_CURVE_ANGLE) {
						source.sendError(Component.literal("§c✘ screenCurveAngle 范围 0.." + (int) MAX_CURVE_ANGLE + "；0=直屏，" + (int) MIN_CURVE_ANGLE + ".." + (int) MAX_CURVE_ANGLE + "=曲面（当前: " + value + "）§r"));
						return 0;
					}
					wlc.settingsManager.setDoubleSetting(WaylandCraftSettings.SCREEN_CURVE_ANGLE, deg);
					source.sendFeedback(Component.literal("§a✔ §escreenCurveAngle§r = §e" + trimAngle(deg) + "°§r（" + (deg <= 0 ? "直屏" : "曲面，边缘向观看者包绕；弧面已等距补偿，边缘不放大") + "）"));
					return 1;
				}
				// v1.6.4 任务2：窗口全局默认亮度（与 /wl brightness 同一持久化入口；读入越界 clamp）
				case "windowBrightness" -> {
					double b = WindowBrightness.parse(value);
					if(Double.isNaN(b)) {
						source.sendError(Component.literal("§c✘ windowBrightness 需要数字（范围 0.2–3.0，当前: " + value + "）§r"));
						return 0;
					}
					wlc.settingsManager.setDoubleSetting(WaylandCraftSettings.WINDOW_BRIGHTNESS, b);
					source.sendFeedback(Component.literal("§a✔ §ewindowBrightness§r = §e" + WindowBrightness.format(b) + "§r  §8(0.2–3.0，越界已 clamp；全部窗口即时生效)§r"));
					return 1;
				}
				// v1.6.5：连续 ESC 退出键盘捕获次数（与 /wl escpress 同一持久化入口；越界 clamp 2..20）
				case "escExitPresses" -> {
					int raw;
					try {
						raw = Integer.parseInt(value);
					} catch(NumberFormatException e) {
						source.sendError(Component.literal("§c✘ escExitPresses 需要整数（2–20，当前: " + value + "）§r"));
						return 0;
					}
					int clamped = EscExitSequence.clampRequiredPresses(raw);
					wlc.settingsManager.setIntSetting(WaylandCraftSettings.ESC_EXIT_PRESSES, clamped);
					source.sendFeedback(Component.literal("§a✔ §eescExitPresses§r = §e" + clamped + "§r"
							+ (clamped != raw ? "  §8(已 clamp 到 2–20)§r" : "  §8(立即生效，已持久化)§r")));
					return 1;
				}
				// v1.6.8：进入世界自动创建窗口列表/开关（与 /wl autolaunch 同一持久化入口）
				case "autoLaunchApps", "autoLaunchEnabled" -> {
					if("autoLaunchEnabled".equals(key)) {
						boolean b;
						if(value.equalsIgnoreCase("true") || value.equalsIgnoreCase("on")) b = true;
						else if(value.equalsIgnoreCase("false") || value.equalsIgnoreCase("off")) b = false;
						else {
							source.sendError(Component.literal("§c✘ autoLaunchEnabled 只能是 true|false（当前: " + value + "）§r"));
							return 0;
						}
						wlc.settingsManager.setBooleanSetting(WaylandCraftSettings.AUTO_LAUNCH_ENABLED, b);
						source.sendFeedback(Component.literal("§a✔ §eautoLaunchEnabled§r = §e" + b + "§r  §8(已持久化；/wl autolaunch 查看列表)§r"));
					} else {
						String encoded = dev.evvie.waylandcraft.applaunch.AutoLaunchResolver.normalizeSetting(value);
						wlc.settingsManager.setStringSetting(WaylandCraftSettings.AUTO_LAUNCH_APPS, encoded);
						source.sendFeedback(Component.literal("§a✔ §eautoLaunchApps§r = §e"
								+ (encoded.isEmpty() ? "空" : encoded) + "§r  §8(已持久化；/wl autolaunch 查看解析结果)§r"));
					}
					return 1;
				}
				// v1.6.4 任务1：全局分辨率（与 /wl resolution 同一持久化入口）
				case "globalResolution" -> {
					String raw = value == null ? "" : value.trim();
					boolean isAuto = raw.equalsIgnoreCase(WindowSizePolicy.AUTO);
					WindowSizePolicy.Resolution r = WindowSizePolicy.parse(raw);
					if(!isAuto && r == null) {
						source.sendError(Component.literal("§c✘ globalResolution 只能是 auto 或 <宽>x<高>（1–10000，当前: " + value + "）§r"));
						return 0;
					}
					String norm = isAuto ? WindowSizePolicy.AUTO : WindowSizePolicy.format(r.width(), r.height());
					wlc.settingsManager.setStringSetting(WaylandCraftSettings.GLOBAL_RESOLUTION, norm);
					source.sendFeedback(Component.literal("§a✔ §eglobalResolution§r = §e" + norm + "§r  §8(新窗口默认尺寸 + 未 resize 既有窗口下一帧生效；/wl resize 单窗尺寸不受此限制)§r"));
					return 1;
				}
				// v1.6.4 追加：窗口离屏合成去色带开关（与 /wl deband 同一持久化入口；
				// 严格 true|false，与 verboseLogging 同样拒收 Boolean.parseBoolean 会吞掉的脏值）
				case "windowDeband" -> {
					Boolean b = WindowDeband.parse(value);
					if(b == null) {
						source.sendError(Component.literal("§c✘ windowDeband 只能是 true|false（当前: " + value + "）§r"));
						return 0;
					}
					wlc.settingsManager.setBooleanSetting(WaylandCraftSettings.WINDOW_DEBAND, b);
					source.sendFeedback(Component.literal("§a✔ §ewindowDeband§r = §e" + b + "§r  §8(" + (b ? "去色带+抖动开（低对比台阶平滑，文字/图标不改）" : "已关闭，走原采样路径（逐 bit 旧行为）") + "；下一帧窗口合成生效，已持久化)§r"));
					return 1;
				}
				// v1.6.4 追加：子窗口新开摆位（与 /wl childlayout 同一持久化入口）
				case "childWindowPlacement" -> {
					ChildWindowPolicy.Placement p = ChildWindowPolicy.Placement.fromId(value);
					if(p == null) {
						source.sendError(Component.literal("§c✘ childWindowPlacement 只能是 overlay|above|left|right|auto（当前: " + value + "）§r"));
						return 0;
					}
					wlc.settingsManager.setStringSetting(WaylandCraftSettings.CHILD_WINDOW_PLACEMENT, p.id());
					source.sendFeedback(Component.literal("§a✔ §echildWindowPlacement§r = §e" + p.id() + "§r  §8(已持久化；仅影响之后新开的 auto-child，已存在子窗不瞬移；拖拽可覆写)§r"));
					return 1;
				}
				case "hideCursor" -> {
					wlc.settingsManager.setBooleanSetting(WaylandCraftSettings.HIDE_CURSOR, Boolean.parseBoolean(value));
					source.sendFeedback(Component.literal("§a✔ §ehideCursor§r = §e" + value + "§r"));
					return 1;
				}
				case "layoutEnabled" -> {
					boolean b = Boolean.parseBoolean(value);
					wlc.settingsManager.setBooleanSetting(WaylandCraftSettings.LAYOUT_ENABLED, b);
					wlc.layoutManager.setEnabled(b);
					source.sendFeedback(Component.literal("§a✔ §elayoutEnabled§r = §e" + b + "§r"));
					return 1;
				}
				case "layoutTemplate" -> {
					String v = value.toLowerCase();
					if(!v.equals("cube") && !v.equals("sphere")) {
						source.sendError(Component.literal("§c✘ layoutTemplate 只能是 cube 或 sphere§r"));
						return 0;
					}
					wlc.settingsManager.setStringSetting(WaylandCraftSettings.LAYOUT_TEMPLATE, v);
					source.sendFeedback(Component.literal("§a✔ §elayoutTemplate§r = §e" + v + "§r"));
					return 1;
				}
				case "layoutInitialized" -> {
					wlc.settingsManager.setBooleanSetting(WaylandCraftSettings.LAYOUT_INITIALIZED, Boolean.parseBoolean(value));
					source.sendFeedback(Component.literal("§a✔ §elayoutInitialized§r = §e" + value + "§r"));
					return 1;
				}
				case "layoutInitX" -> {
					wlc.settingsManager.setDoubleSetting(WaylandCraftSettings.LAYOUT_INIT_X, Double.parseDouble(value));
					source.sendFeedback(Component.literal("§a✔ §elayoutInitX§r = §e" + value + "§r"));
					return 1;
				}
				case "layoutInitY" -> {
					wlc.settingsManager.setDoubleSetting(WaylandCraftSettings.LAYOUT_INIT_Y, Double.parseDouble(value));
					source.sendFeedback(Component.literal("§a✔ §elayoutInitY§r = §e" + value + "§r"));
					return 1;
				}
				case "layoutInitZ" -> {
					wlc.settingsManager.setDoubleSetting(WaylandCraftSettings.LAYOUT_INIT_Z, Double.parseDouble(value));
					source.sendFeedback(Component.literal("§a✔ §elayoutInitZ§r = §e" + value + "§r"));
					return 1;
				}
				case "layoutInitYaw" -> {
					wlc.settingsManager.setDoubleSetting(WaylandCraftSettings.LAYOUT_INIT_YAW, Double.parseDouble(value));
					source.sendFeedback(Component.literal("§a✔ §elayoutInitYaw§r = §e" + value + "§r"));
					return 1;
				}
				case "layoutAutoJoin" -> {
					wlc.settingsManager.setBooleanSetting(WaylandCraftSettings.LAYOUT_AUTO_JOIN, Boolean.parseBoolean(value));
					source.sendFeedback(Component.literal("§a✔ §elayoutAutoJoin§r = §e" + value + "§r"));
					return 1;
				}
				case "layoutRadius" -> {
					wlc.settingsManager.setDoubleSetting(WaylandCraftSettings.LAYOUT_RADIUS, Double.parseDouble(value));
					source.sendFeedback(Component.literal("§a✔ §elayoutRadius§r = §e" + value + "§r"));
					return 1;
				}
				case "layoutSpacing" -> {
					wlc.settingsManager.setDoubleSetting(WaylandCraftSettings.LAYOUT_SPACING, Double.parseDouble(value));
					source.sendFeedback(Component.literal("§a✔ §elayoutSpacing§r = §e" + value + "§r"));
					return 1;
				}
				case "layoutStackSpacing" -> {
					wlc.settingsManager.setDoubleSetting(WaylandCraftSettings.LAYOUT_STACK_SPACING, Double.parseDouble(value));
					source.sendFeedback(Component.literal("§a✔ §elayoutStackSpacing§r = §e" + value + "§r"));
					return 1;
				}
				case "layoutCubePerFace" -> {
					wlc.settingsManager.setIntSetting(WaylandCraftSettings.LAYOUT_CUBE_PER_FACE, Integer.parseInt(value));
					source.sendFeedback(Component.literal("§a✔ §elayoutCubePerFace§r = §e" + value + "§r"));
					return 1;
				}
				case "layoutDefaultWidth" -> {
					wlc.settingsManager.setIntSetting(WaylandCraftSettings.LAYOUT_DEFAULT_WIDTH, Integer.parseInt(value));
					source.sendFeedback(Component.literal("§a✔ §elayoutDefaultWidth§r = §e" + value + "§r"));
					return 1;
				}
				case "layoutDefaultHeight" -> {
					wlc.settingsManager.setIntSetting(WaylandCraftSettings.LAYOUT_DEFAULT_HEIGHT, Integer.parseInt(value));
					source.sendFeedback(Component.literal("§a✔ §elayoutDefaultHeight§r = §e" + value + "§r"));
					return 1;
				}
				case "groundClearance" -> {
					wlc.settingsManager.setDoubleSetting(WaylandCraftSettings.GROUND_CLEARANCE, Double.parseDouble(value));
					source.sendFeedback(Component.literal("§a✔ §egroundClearance§r = §e" + value + "§r"));
					return 1;
				}
				case "moveStep" -> {
					wlc.settingsManager.setDoubleSetting(WaylandCraftSettings.MOVE_STEP, Double.parseDouble(value));
					source.sendFeedback(Component.literal("§a✔ §emoveStep§r = §e" + value + "§r"));
					return 1;
				}
				default -> {
					source.sendError(Component.literal("§c✘ Unknown setting: §f" + key + "§r"));
					source.sendFeedback(Component.literal(" §7Available: pixelsPerBlock, windowAntialiasing, focusOnHover, hideCursor, layoutEnabled, layoutAutoJoin, layoutRadius, layoutSpacing, layoutStackSpacing, moveStep, windowBrightness, globalResolution, childWindowPlacement, windowDeband, escExitPresses, autoLaunchApps, autoLaunchEnabled§r"));
					return 0;
				}
			}
		} catch(NumberFormatException e) {
			source.sendError(Component.literal("§c✘ Invalid value: §f" + value + "§r"));
			return 0;
		}
	}

	// ===== v1.6.5：/wl escpress 连续 ESC 退出键盘捕获次数 =====

	/** /wl escpress — 显示当前次数与用法。 */
	private static int showEscExitPresses(CommandContext<FabricClientCommandSource> context) {
		FabricClientCommandSource source = context.getSource();
		WaylandCraft wlc = WaylandCraft.instance;
		if(wlc == null || wlc.settingsManager == null || wlc.settings == null) {
			source.sendError(Component.literal("§c✘ Settings not initialized§r"));
			return 0;
		}
		int current = wlc.settings.getEscExitPresses();
		source.sendFeedback(Component.literal(" §eESC 退出次数§7 = §e" + current + "§r  §7（默认 4；连续按 " + current + " 次 ESC 退出键盘捕获）§r"));
		source.sendFeedback(Component.literal(" §7用法：§e/wl escpress <2-20>§7 设置（立即生效并持久化；捕获中修改会重置当前进度）§r"));
		return 1;
	}

	/** /wl escpress &lt;2-20&gt; — 设置并持久化连续 ESC 次数，立即同步状态机。 */
	private static int setEscExitPresses(CommandContext<FabricClientCommandSource> context) {
		FabricClientCommandSource source = context.getSource();
		int presses = IntegerArgumentType.getInteger(context, "presses");
		WaylandCraft wlc = WaylandCraft.instance;
		if(wlc == null || wlc.settingsManager == null || wlc.settings == null) {
			source.sendError(Component.literal("§c✘ Settings not initialized§r"));
			return 0;
		}
		boolean capturing = wlc.keyboardCaptureMode != WaylandCraft.KeyboardCaptureMode.NONE;
		wlc.settingsManager.setIntSetting(WaylandCraftSettings.ESC_EXIT_PRESSES, presses);
		int effective = wlc.settings.getEscExitPresses();
		source.sendFeedback(Component.literal("§a✔ §eescExitPresses§r = §e" + effective + "§r  §8(连续按 ESC "
				+ effective + " 次退出捕获；已持久化，立即生效" + (capturing ? "；捕获进度已重置" : "") + ")§r"));
		return 1;
	}

	// ===== v1.6 曲面/直屏（screen）=====

	/**
	 * /wl screen flat — 直屏（角度归 0，恢复现行平面四边形渲染/命中）。
	 */
	private static int screenFlat(CommandContext<FabricClientCommandSource> context) {
		return applyScreenCurve(context, 0.0);
	}

	/**
	 * /wl screen curve — 曲面，不带参用默认角 {@link #DEFAULT_CURVE_ANGLE}（45°）。
	 */
	private static int screenCurveDefault(CommandContext<FabricClientCommandSource> context) {
		return applyScreenCurve(context, DEFAULT_CURVE_ANGLE);
	}

	/**
	 * /wl screen curve &lt;angle&gt; — 指定曲面角（argument 语法已限 10..120°，
	 * 此处再做 NaN/防御钳制，写 0 不在此路——flat 走 /wl screen flat|angle 0）。
	 */
	private static int screenCurve(CommandContext<FabricClientCommandSource> context) {
		double angle = DoubleArgumentType.getDouble(context, "angle");
		return applyScreenCurve(context, Math.max(MIN_CURVE_ANGLE, WindowSurfaceGeometry.clampAngle(angle)));
	}

	/**
	 * /wl screen angle &lt;deg&gt; — 显式设角（0..120；0 即直屏，>0 即曲面）。
	 */
	private static int screenAngle(CommandContext<FabricClientCommandSource> context) {
		double angle = DoubleArgumentType.getDouble(context, "angle");
		return applyScreenCurve(context, WindowSurfaceGeometry.clampAngle(angle));
	}

	/**
	 * /wl screen status — 回显当前模式/角度。
	 */
	private static int screenStatus(CommandContext<FabricClientCommandSource> context) {
		FabricClientCommandSource source = context.getSource();
		WaylandCraft wlc = WaylandCraft.instance;
		if(wlc == null || wlc.settingsManager == null || wlc.settings == null) {
			source.sendError(Component.literal("§c✘ Settings not initialized§r"));
			return 0;
		}
		double angle = WindowSurfaceGeometry.clampAngle(wlc.settings.getScreenCurveAngle());
		source.sendFeedback(Component.literal(" §e屏幕形态§7 = " + (angle <= 0
				? "§a直屏§7（平面四边形，默认）"
				: "§a曲面§7（IMAX 式内凹弧，边缘向观看者包绕；弧面已等距补偿——自动后移矢高 s，边缘钉回原平面位不再放大）") + "§r"));
		source.sendFeedback(Component.literal(" §e曲面角§7 = §e" + trimAngle(angle) + "°§7  §8(任意角度可用 0–" + (int) MAX_CURVE_ANGLE
				 + "°，120° 为几何硬上限（≥180° 圆柱自叠无意义）；分段 " + WindowSurfaceGeometry.segments(angle) + (angle <= 0 ? "" : "×双面 quad")
				 + (angle <= 0 ? "" : "；矢高补偿 " + String.format(java.util.Locale.ROOT, "%.3f", WindowSurfaceGeometry.sagitta(4.0, angle)) + " 格@宽4格") + ")§r"));
		// v1.6.1（报障#4）：曲面只作用"核心窗口"——回显当前归属，可核对切换。
		WindowDisplay coreLocal = wlc.curvedCoreLocal();
		SharedWindowDisplay coreShared = wlc.curvedCoreShared();
		String coreLocalDesc = coreLocal == null ? "无（全场直屏）"
				: coreLocal.window instanceof WLCToplevel ct
						? WaylandCraft.getWindowName(ct) : coreLocal.window.getClass().getSimpleName();
		String coreSharedDesc = coreShared == null ? "无" : coreShared.getWindowTitle()
				+ " §7(owner " + coreShared.getOwnerName() + "§7)";
		source.sendFeedback(Component.literal(" §e曲面归属§7 = §b" + coreLocalDesc
				+ (coreShared != null ? " §7| 观众侧共享: §b" + coreSharedDesc : "")
				+ "§r  §8(同一时刻仅一个核心窗口呈曲面：键盘捕获目标 → hover 焦点窗 → 布局序号 1（主窗）；其余窗口一律平面)§r"));
		source.sendFeedback(Component.literal(" §7曲面为纯客户端视图变换：仅核心窗口按你的角度包绕，命中坐标在弧上还原后注入（弧面等距补偿不影响注入像素口径）——"
				+ "各观众命令各自生效，不影响共享对端。设角：§e/wl screen curve [10-120]§7 / §e/wl screen angle <0-120>§7 / §e/wl screen flat§7（角度 0–120° 任意可用）§r"));
		return 1;
	}

	/** 写 settings.screenCurveAngle（持久化，/wl settings set 同键）并回显。 */
	private static int applyScreenCurve(CommandContext<FabricClientCommandSource> context, double angleDeg) {
		FabricClientCommandSource source = context.getSource();
		WaylandCraft wlc = WaylandCraft.instance;
		if(wlc == null || wlc.settingsManager == null) {
			source.sendError(Component.literal("§c✘ Settings not initialized§r"));
			return 0;
		}
		double v = WindowSurfaceGeometry.clampAngle(angleDeg);
		wlc.settingsManager.setDoubleSetting(WaylandCraftSettings.SCREEN_CURVE_ANGLE, v);
		source.sendFeedback(Component.literal("§a✔ " + (v <= 0
				? "已切回§e直屏§a（角度 0°，渲染/命中恢复平面四边形路径）"
				: "已切到§e曲面§a：角度 §e" + trimAngle(v) + "°§a，屏幕边缘向你看包绕（IMAX 式；弧面已等距补偿，边缘不再放大）")
				+ "  §8(仅本机视图生效，已持久化)§r"));
		return 1;
	}

	/** 角度回显格式：整数值去尾 .0。 */
	private static String trimAngle(double deg) {
		return deg == Math.rint(deg) ? String.valueOf((long) deg) : String.valueOf(deg);
	}

	// ===== v1.6.4 任务2：/wl brightness =====

	/** /wl brightness — 无参查看当前全局窗口亮度与用法提示。 */
	private static int showWindowBrightness(CommandContext<FabricClientCommandSource> context) {
		FabricClientCommandSource source = context.getSource();
		WaylandCraft wlc = WaylandCraft.instance;
		if(wlc == null || wlc.settingsManager == null || wlc.settings == null) {
			source.sendError(Component.literal("§c✘ Settings not initialized§r"));
			return 0;
		}
		double v = wlc.settings.getWindowBrightness();
		source.sendFeedback(Component.literal(" §e窗口亮度§7 = §e" + WindowBrightness.format(v) + "§7  §8(范围 " + WindowBrightness.format(WindowBrightness.MIN) + "–" + WindowBrightness.format(WindowBrightness.MAX)
				+ "，默认 1=原样；<1 变暗 / >1 提亮；作用全部本地窗口与观众侧共享窗口，持久化且不受 MC 昼夜/亮度/光影影响)§r"));
		source.sendFeedback(Component.literal(" §7用法：§e/wl brightness <0.2-3.0>§7 设置；§e/wl brightness reset§7 恢复 1.0；§e/wl settings list§7 可查看同键 windowBrightness§r"));
		return 1;
	}

	/** /wl brightness reset — 恢复默认 1.0（逐值恒等）。 */
	private static int resetWindowBrightness(CommandContext<FabricClientCommandSource> context) {
		return applyWindowBrightness(context, WindowBrightness.DEFAULT);
	}

	/** /wl brightness <0.2-3.0> — 写 settings.windowBrightness 并回显。 */
	private static int setWindowBrightness(CommandContext<FabricClientCommandSource> context) {
		double raw = DoubleArgumentType.getDouble(context, "value");
		return applyWindowBrightness(context, raw);
	}

	private static int applyWindowBrightness(CommandContext<FabricClientCommandSource> context, double raw) {
		FabricClientCommandSource source = context.getSource();
		WaylandCraft wlc = WaylandCraft.instance;
		if(wlc == null || wlc.settingsManager == null) {
			source.sendError(Component.literal("§c✘ Settings not initialized§r"));
			return 0;
		}
		double v = WindowBrightness.clamp(raw);
		wlc.settingsManager.setDoubleSetting(WaylandCraftSettings.WINDOW_BRIGHTNESS, v);
		String effect = v < 1.0 ? "变暗" : (v > 1.0 ? "提亮（超 1 区域过曝为预期）" : "原样（恒等）");
		source.sendFeedback(Component.literal("§a✔ §e窗口亮度§r = §e" + WindowBrightness.format(v) + "§r（" + effect
				+ "）  §8(全部本地窗口+观众侧共享窗口即时生效，已持久化；与 MC 昼夜/亮度设置无关)§r"));
		return 1;
	}

	// ===== v1.6.4 追加：/wl deband 窗口离屏合成去色带 =====

	/** /wl deband — 无参查看当前去色带开关与用法提示。 */
	private static int showWindowDeband(CommandContext<FabricClientCommandSource> context) {
		FabricClientCommandSource source = context.getSource();
		WaylandCraft wlc = WaylandCraft.instance;
		if(wlc == null || wlc.settingsManager == null || wlc.settings == null) {
			source.sendError(Component.literal("§c✘ Settings not initialized§r"));
			return 0;
		}
		boolean on = wlc.settings.getWindowDeband();
		source.sendFeedback(Component.literal(" §e窗口去色带§7 = §e" + WindowDeband.format(on) + "§7  §8(默认 on；最终显示分辨率对低对比台阶邻域平滑 + 屏幕像素 ±0.5 LSB 静态抖动，消除 8-bit 深色渐变色带/摩尔纹；文字/图标高对比区零改动；off=逐 bit 旧行为；持久化 windowDeband)§r"));
		source.sendFeedback(Component.literal(" §7用法：§e/wl deband on|off§7 设置；§e/wl settings set windowDeband true|false§7 同键；§e/wl settings list§7 查看§r"));
		return 1;
	}

	/** /wl deband on — 开启去色带（默认即开；写 settings.windowDeband=true）。 */
	private static int enableWindowDeband(CommandContext<FabricClientCommandSource> context) {
		return applyWindowDeband(context, true);
	}

	/** /wl deband off — 关闭去色带（走原单次采样路径，逐 bit 旧行为）。 */
	private static int disableWindowDeband(CommandContext<FabricClientCommandSource> context) {
		return applyWindowDeband(context, false);
	}

	private static int applyWindowDeband(CommandContext<FabricClientCommandSource> context, boolean enabled) {
		FabricClientCommandSource source = context.getSource();
		WaylandCraft wlc = WaylandCraft.instance;
		if(wlc == null || wlc.settingsManager == null) {
			source.sendError(Component.literal("§c✘ Settings not initialized§r"));
			return 0;
		}
		wlc.settingsManager.setBooleanSetting(WaylandCraftSettings.WINDOW_DEBAND, enabled);
		source.sendFeedback(Component.literal("§a✔ §e窗口去色带§r = §e" + WindowDeband.format(enabled) + "§r（"
				+ (enabled ? "最终显示分辨率低对比台阶平滑 + 屏幕像素 ±0.5 LSB 静态抖动；文字/图标高对比区不改" : "已关闭，走原采样路径（逐 bit 旧行为）")
				+ "）  §8(下一帧窗口合成生效，已持久化)§r"));
		return 1;
	}

	// ===== v1.6.4 追加：/wl childlayout 子窗口新开摆位 =====

	/** /wl childlayout — 无参查看当前子窗口摆位与用法提示。 */
	private static int showChildLayout(CommandContext<FabricClientCommandSource> context) {
		FabricClientCommandSource source = context.getSource();
		WaylandCraft wlc = WaylandCraft.instance;
		if(wlc == null || wlc.settingsManager == null || wlc.settings == null) {
			source.sendError(Component.literal("§c✘ Settings not initialized§r"));
			return 0;
		}
		String current = wlc.settings.getChildWindowPlacement();
		source.sendFeedback(Component.literal(" §e子窗口摆位§7 = §e" + current + "§7（" + describeChildLayout(current) + "）§r"));
		source.sendFeedback(Component.literal(" §7用法：§e/wl childlayout overlay|above|left|right|auto§7 设置并持久化；"
				+ "§8overlay=子窗居中叠在父窗正面、沿法线略前移(默认，A 躺在 B 上面)；above=父窗正上方(同 x/z，Y=父半高+间距+子半高，世界方块计)；left/right=父窗左/右侧同高(含曲面矢高安全余量)；"
				+ "auto=子窗宽≥父窗宽×0.6 取右否则上(父窗曲面核心时优先上；启发式，可用 /wl childlayout 或拖拽覆写)；"
				+ "仅影响之后新开的 auto-child，已存在子窗不瞬移；拖拽子窗可覆写相对偏移§r"));
		return 1;
	}

	/** /wl childlayout overlay|above|left|right|auto — 写 settings.childWindowPlacement 并回显。 */
	private static int applyChildLayout(CommandContext<FabricClientCommandSource> context, ChildWindowPolicy.Placement mode) {
		FabricClientCommandSource source = context.getSource();
		WaylandCraft wlc = WaylandCraft.instance;
		if(wlc == null || wlc.settingsManager == null) {
			source.sendError(Component.literal("§c✘ Settings not initialized§r"));
			return 0;
		}
		String id = mode.id();
		wlc.settingsManager.setStringSetting(WaylandCraftSettings.CHILD_WINDOW_PLACEMENT, id);
		source.sendFeedback(Component.literal("§a✔ §e子窗口摆位§r = §e" + id + "§r（" + describeChildLayout(id)
				+ "）  §8(已持久化；仅影响之后新开的 auto-child，已存在子窗不瞬移；拖拽可覆写；/wl settings list 同键 childWindowPlacement)§r"));
		return 1;
	}

	/** 摆位模式中文说明（与 /wl childlayout 回显共用）。 */
	private static String describeChildLayout(String id) {
		return switch(id) {
			case ChildWindowPolicy.PLACEMENT_OVERLAY -> "叠放：子窗与父窗中心重合、沿父窗法线朝观众略前移（A 躺在 B 上面，无共面闪烁；默认）";
			case ChildWindowPolicy.PLACEMENT_LEFT -> "左侧：父窗中心左方（同高度；含父窗曲面矢高安全余量；子窗 Y 仍做地面钳制）";
			case ChildWindowPolicy.PLACEMENT_RIGHT -> "右侧：父窗中心右方（同高度；含父窗曲面矢高安全余量；子窗 Y 仍做地面钳制）";
			case ChildWindowPolicy.PLACEMENT_AUTO -> "自动：子窗宽 ≥ 父窗宽×0.6 → 右侧（配套大窗如 DevTools/并排编辑器），否则上方；父窗当前为曲面核心时优先上方（启发式，可用 /wl childlayout 或拖拽覆写）";
			default -> "上方：父窗正上方（同 x/z，Y = 父半高 + 间距 + 子半高，世界方块计；弧面顶点不影响抬升）";
		};
	}

	// ===== 桌面窗口捕获 =====

	/**
	 * 列出可捕获的桌面窗口（通过 JNA X11）
	 */
	private static int listDesktopWindows(CommandContext<FabricClientCommandSource> context) {
		FabricClientCommandSource source = context.getSource();
		WaylandCraft wlc = WaylandCraft.instance;

		try {
			// 通过本地库获取桌面窗口（自动检测 wlr/GNOME//proc）
			List<X11WindowLister.WindowInfo> windowInfos = X11WindowLister.getDesktopWindows();

			source.sendFeedback(Component.literal("§6▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬"));
			source.sendFeedback(Component.literal("§6 §lWaylandCraft §r§7 Desktop Windows §7(" + windowInfos.size() + " total)§r"));
			source.sendFeedback(Component.literal("§6▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬"));

			if (windowInfos.isEmpty()) {
				source.sendFeedback(Component.literal(" §7No desktop windows detected§r"));
			} else {
			for (X11WindowLister.WindowInfo info : windowInfos) {
				// appId 可能为 null（X11 窗口没有 WM_CLASS 时），判空后再比较
				String desc = info.appId != null && !info.appId.isEmpty() && !info.appId.equals(info.title) ? " §7- §8" + info.appId + "§r" : "";
				source.sendFeedback(Component.literal(" §a[" + info.hash + "]§r §b" + info.title + "§r" + desc + " §7pid:" + info.pid + "§r"));
			}
			}

			source.sendFeedback(Component.literal("§6▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬"));
			source.sendFeedback(Component.literal(" §7Use §e/wl capture§7 to start capture§r"));
			return windowInfos.size();
		} catch (Exception e) {
			source.sendError(Component.literal("§c✘ Failed to list desktop windows: " + e.getMessage() + "§r"));
			return 0;
		}
	}

	/**
	 * 捕获桌面窗口（通过 XDG Desktop Portal ScreenCast，系统弹窗选窗口）。
	 * v1.6.5：异步启动——立即返回，绝不阻塞 Minecraft 主线程；选好后经回调
	 * 注册虚拟 toplevel 并回执。
	 */
	private static int captureWindow(CommandContext<FabricClientCommandSource> context) {
		FabricClientCommandSource source = context.getSource();
		WaylandCraft wlc = WaylandCraft.instance;

		if (wlc == null || wlc.bridge == null || wlc.captureManager == null) {
			source.sendError(Component.literal("§c✘ WaylandCraft not initialized§r"));
			return 0;
		}

		source.sendFeedback(Component.literal("§e⏳ 正在打开系统选窗弹窗…（选好后自动捕获）§r"));
		wlc.captureManager.startCaptureSpec("portal",
			session -> {
				session.registerToplevel("Portal Capture");
				sendCaptureStartedFeedback(source, wlc, "Portal Capture");
			},
			error -> source.sendError(Component.literal("§c✘ 捕获失败: " + error + "§r")));
		return 1;
	}

	/**
	 * v1.6.7：/wl capture stop —— 停止活动捕获（含等待 portal 弹窗的 pending start），
	 * 清理虚拟捕获窗显示/纹理/合成句柄（服务端下一 tick 清理对应物品）。
	 */
	private static int captureStop(CommandContext<FabricClientCommandSource> context) {
		FabricClientCommandSource source = context.getSource();
		WaylandCraft wlc = WaylandCraft.instance;
		if (wlc == null || wlc.bridge == null || wlc.captureManager == null) {
			source.sendError(Component.literal("§c✘ WaylandCraft not initialized§r"));
			return 0;
		}
		boolean active = wlc.captureManager.isCapturing() || wlc.captureManager.hasPendingStart();
		wlc.captureManager.stopCapture();
		if (active) {
			source.sendFeedback(Component.literal("§a✔ 已停止桌面捕获并清理捕获窗口/物品§r"));
			return 1;
		}
		source.sendFeedback(Component.literal("§7当前没有进行中的桌面捕获§r"));
		return 0;
	}

	/** v1.6.7：捕获启动回执——物品模式提示右键长按放置捕获物品。 */
	private static void sendCaptureStartedFeedback(FabricClientCommandSource source, WaylandCraft wlc, String title) {
		if (wlc.effectiveDisplayMode() == WindowDisplayMode.ITEM) {
			source.sendFeedback(Component.literal("§a✔ 捕获已启动（" + title
					+ "）——已发放捕获物品，§e右键长按§a放置到世界 §7(§e/wl capture stop§7 停止)§r"));
		} else {
			source.sendFeedback(Component.literal("§a✔ 捕获已启动（" + title + "）§r"));
		}
	}

	/**
	 * /wl capture list：列出可直连捕获的显示器（GNOME Mutter）。
	 */
	private static int captureList(CommandContext<FabricClientCommandSource> context) {
		FabricClientCommandSource source = context.getSource();
		WaylandCraft wlc = WaylandCraft.instance;
		if (wlc == null || wlc.bridge == null || wlc.captureManager == null) {
			source.sendError(Component.literal("§c✘ WaylandCraft not initialized§r"));
			return 0;
		}
		String text = wlc.captureManager.listMonitorsText();
		if (text == null || text.startsWith("err:")) {
			String err = text == null ? "无法枚举显示器" : text.substring(4).trim();
			source.sendError(Component.literal("§c✘ 枚举显示器失败: " + err + "§r"));
			return 0;
		}
		List<String> monitors = PipeWireCaptureManager.parseMonitorLines(text);
		if (monitors.isEmpty()) {
			source.sendFeedback(Component.literal("§7未发现可捕获显示器（直抓仅支持 GNOME/Mutter）§r"));
		} else {
			for (int i = 0; i < monitors.size(); i++) {
				String[] parts = monitors.get(i).split("\\|", 2);
				String size = parts.length > 1 ? " " + parts[1] : "";
				source.sendFeedback(Component.literal("§e[" + (i + 1) + "] §f" + parts[0] + "§7" + size + "§r"));
			}
		}
		source.sendFeedback(Component.literal(" §7/wl capture§7 弹窗选窗口 | §e/wl capture monitor <名称>§7 | §e/wl capture area <x> <y> <w> <h>§7 | §e/wl capture stop§r"));
		return Math.max(monitors.size(), 1);
	}

	/**
	 * /wl capture monitor <connector>：GNOME Mutter 直抓显示器（无弹窗）。
	 */
	private static int captureMonitor(CommandContext<FabricClientCommandSource> context) {
		FabricClientCommandSource source = context.getSource();
		WaylandCraft wlc = WaylandCraft.instance;
		if (wlc == null || wlc.bridge == null || wlc.captureManager == null) {
			source.sendError(Component.literal("§c✘ WaylandCraft not initialized§r"));
			return 0;
		}
		String connector = StringArgumentType.getString(context, "connector");
		final String spec;
		try {
			spec = PipeWireCaptureManager.specForMonitor(connector);
		} catch (IllegalArgumentException e) {
			source.sendError(Component.literal("§c✘ " + e.getMessage() + "§r"));
			return 0;
		}
		source.sendFeedback(Component.literal("§e⏳ 正在捕获显示器 " + connector + "…§r"));
		startCaptureAsync(source, wlc, spec, "Monitor " + connector);
		return 1;
	}

	/**
	 * /wl capture area <x> <y> <w> <h>：GNOME Mutter 直抓区域（无弹窗）。
	 */
	private static int captureArea(CommandContext<FabricClientCommandSource> context) {
		FabricClientCommandSource source = context.getSource();
		WaylandCraft wlc = WaylandCraft.instance;
		if (wlc == null || wlc.bridge == null || wlc.captureManager == null) {
			source.sendError(Component.literal("§c✘ WaylandCraft not initialized§r"));
			return 0;
		}
		final int x, y, w, h;
		try {
			x = IntegerArgumentType.getInteger(context, "x");
			y = IntegerArgumentType.getInteger(context, "y");
			w = IntegerArgumentType.getInteger(context, "width");
			h = IntegerArgumentType.getInteger(context, "height");
		} catch (Exception e) {
			source.sendError(Component.literal("§c✘ 区域参数非法: " + e.getMessage() + "§r"));
			return 0;
		}
		final String spec;
		try {
			spec = PipeWireCaptureManager.specForArea(x, y, w, h);
		} catch (IllegalArgumentException e) {
			source.sendError(Component.literal("§c✘ " + e.getMessage() + "§r"));
			return 0;
		}
		source.sendFeedback(Component.literal("§e⏳ 正在捕获区域 " + w + "x" + h + " @ (" + x + "," + y + ")…§r"));
		startCaptureAsync(source, wlc, spec, "Area " + w + "x" + h);
		return 1;
	}

	private static void startCaptureAsync(FabricClientCommandSource source, WaylandCraft wlc, String spec, String displayTitle) {
		wlc.captureManager.startCaptureSpec(spec,
			session -> {
				session.registerToplevel(displayTitle);
				sendCaptureStartedFeedback(source, wlc, displayTitle);
			},
			error -> source.sendError(Component.literal("§c✘ 捕获失败: " + error + "§r")));
	}

	/**
	 * 从背包收回窗口物品（give 的逆操作）
	 * /wl take <handle>
	 */
	private static int takeWindowItem(CommandContext<FabricClientCommandSource> context) {
		FabricClientCommandSource source = context.getSource();
		String handleStr = StringArgumentType.getString(context, "handle");

		WaylandCraft wlc = WaylandCraft.instance;
		if(wlc == null || wlc.bridge == null) {
			source.sendError(Component.literal("§c✘ WaylandCraft not initialized§r"));
			return 0;
		}

		// ⑩ 反作弊红线：服务端无 mod 时，仅显式 items 档（用户手动选择）才允许
		// 客户端背包操作；auto/display 档直接拒绝，绝不扫描/修改背包。
		if(!wlc.serverHasMod && wlc.effectiveDisplayMode() != WindowDisplayMode.ITEM) {
			source.sendError(Component.literal("§c✘ 本地直显模式无背包物品可收回（默认不碰背包，反作弊安全）：用 §e/wl hide§c 隐藏窗口即可"));
			return 0;
		}

		long handle = parseWindowHandle(handleStr);

		Minecraft mc = Minecraft.getInstance();
		if(mc.player == null) {
			source.sendError(Component.literal("§c✘ No player available§r"));
			return 0;
		}

		var inventory = mc.player.getInventory();
		boolean found = false;
		for(int i = 0; i < inventory.getContainerSize(); i++) {
			var stack = inventory.getItem(i);
			dev.evvie.waylandcraft.item.WindowHandle itemHandle = stack.get(dev.evvie.waylandcraft.item.WindowItem.WINDOW_HANDLE);
			if(itemHandle != null) {
				if(itemHandle.handle() == handle || Long.toHexString(itemHandle.handle()).endsWith(handleStr.toLowerCase().replace("0x", ""))) {
					inventory.removeItem(i, 1);
					found = true;
					break;
				}
			}
		}

		if(found) {
			source.sendFeedback(Component.literal("§a✔ Took back window item §e" + handleStr + "§r"));
		} else {
			source.sendError(Component.literal("§c✘ No window item in inventory: " + handleStr + "§r"));
		}
		return found ? 1 : 0;
	}

	private static int closeHoveredWindow(CommandContext<FabricClientCommandSource> context) {
		FabricClientCommandSource source = context.getSource();
		WaylandCraft wlc = WaylandCraft.instance;
		if(wlc == null || wlc.bridge == null) {
			source.sendError(Component.literal("§c✘ WaylandCraft not initialized§r"));
			return 0;
		}
		if(wlc.closeHoveredOrBoundWindow()) {
			source.sendFeedback(Component.literal("§a✔ 已请求关闭当前窗口/捕获§r"));
			return 1;
		}
		source.sendError(Component.literal("§c✘ 当前没有悬停或键盘绑定的窗口可关闭§r"));
		return 0;
	}

	private static int closeWindow(CommandContext<FabricClientCommandSource> context) {
		return closeWindowImpl(context, false);
	}

	private static int closeWindowForce(CommandContext<FabricClientCommandSource> context) {
		return closeWindowImpl(context, true);
	}

	/**
	 * v1.6.7 统一关闭语义：
	 *  - 非 force（默认）：优雅关闭——虚拟捕获句柄停止捕获并清理；真实 toplevel
	 *    经 native 发送 xdg_toplevel.close（应用可保存/拒绝）。
	 *  - force：沿用强制语义——收养进程树 SIGKILL / 未收养窗口 pkill -f 兜底。
	 *  - 无参 /wl close：关闭当前悬停或键盘绑定的窗口（WaylandCraft.closeHoveredOrBoundWindow）。
	 */
	private static int closeWindowImpl(CommandContext<FabricClientCommandSource> context, boolean force) {
		FabricClientCommandSource source = context.getSource();
		String handleStr = StringArgumentType.getString(context, "handle");

		WaylandCraft wlc = WaylandCraft.instance;
		if(wlc == null) {
			source.sendError(Component.literal("§c✘ WaylandCraft not initialized§r"));
			return 0;
		}

		// v1.6.7：活动虚拟捕获合成句柄 → 停止捕获（无应用进程可杀，force 同语义）
		long parsed = parseWindowHandle(handleStr);
		VirtualCaptureWindow capture = parsed >= 0 ? wlc.virtualCaptureForHandle(parsed) : null;
		if(capture != null) {
			if(wlc.captureManager != null) wlc.captureManager.stopCapture();
			source.sendFeedback(Component.literal("§a✔ 已停止桌面捕获: §f" + capture.getTitle()
					+ "§r §7(虚拟捕获窗口已清理，对应物品由服务端下一 tick 回收)§r"));
			return 1;
		}

		WLCToplevel toplevel = findToplevelByHandle(source, handleStr);
		if(toplevel == null) return 0;

		String displayName = getWindowDisplayName(toplevel);

		if(force) {
			// ① 收养树精确终止（本会话 launch 的应用走这条；X11 via satellite 的窗口
			//    凭据 PID 不是收养进程，AppLifecycle.adoptedForToplevel 内按 appId 兜底）
			dev.evvie.waylandcraft.appsession.AppLifecycleLogic.Adopted adopted =
					wlc.appLifecycle.adoptedForToplevel(toplevel.pid, toplevel.appID);
			if(adopted != null && wlc.bridge != null && wlc.bridge.killAdopted(adopted.pid(), true)) {
				source.sendFeedback(Component.literal("§a✔ Closed: §f" + displayName
						+ " §7(收养进程树 pid=" + adopted.pid() + " pgid=" + adopted.pgid()
						+ " · SIGKILL)§r"));
				return 1;
			}

			// ② 未收养 / PID 未知：force 显式兜底（旧 pkill -f 语义，保留但不默认）
			if(toplevel.appID == null || toplevel.appID.isEmpty()) {
				source.sendError(Component.literal("§c✘ No app ID available for force close§r"));
				return 0;
			}
			try {
				ProcessBuilder pb = new ProcessBuilder("pkill", "-f", toplevel.appID);
				pb.start();
				source.sendFeedback(Component.literal("§e⚠ Force closed §f" + displayName
						+ " §7(pkill -f " + toplevel.appID + " — 模式杀，宿主同名进程可能被波及)§r"));
				return 1;
			} catch(Exception e) {
				source.sendError(Component.literal("§c✘ Failed: " + e.getMessage() + "§r"));
				return 0;
			}
		}

		// 非 force：优雅关闭请求（xdg_toplevel.close）
		if(wlc.bridge == null) {
			source.sendError(Component.literal("§c✘ WaylandCraft not initialized§r"));
			return 0;
		}
		wlc.bridge.closeToplevel(toplevel);
		source.sendFeedback(Component.literal("§a✔ 已请求关闭: §f" + displayName
				+ "§r §7(xdg_toplevel.close；强制终止进程树用 §e/wl close " + handleStr + " force§7)§r"));
		return 1;
	}

	private static int resizeWindow(CommandContext<FabricClientCommandSource> context) {
		FabricClientCommandSource source = context.getSource();
		String handleStr = StringArgumentType.getString(context, "handle");
		int width = IntegerArgumentType.getInteger(context, "width");
		int height = IntegerArgumentType.getInteger(context, "height");

		WLCToplevel toplevel = findToplevelByHandle(source, handleStr);
		if(toplevel == null) return 0;

		WaylandCraft wlc = WaylandCraft.instance;
		if(wlc == null || wlc.bridge == null) {
			source.sendError(Component.literal("§c✘ WaylandCraft not initialized§r"));
			return 0;
		}

		// 用户显式 resize：只受 1..10000 自身边界约束，不受全局分辨率裁剪；
		// 同时写入该 toplevel 首选尺寸，应用内切全屏时优先使用它（见 WaylandCraftBridge）。
		WindowSizePolicy.Resolution target = WindowSizePolicy.userResizeTarget(width, height);
		wlc.bridge.resizeToplevelInteractive(toplevel, target.width(), target.height());
		// 分辨率变化后立即重新执行垂直钳制（底部不低于地面 0.4 格），
		// 不等下一帧 updateWorld 的 clampIfResized。
		WindowDisplay display = wlc.getDisplay(toplevel);
		if(display != null) {
			display.updateGeometry();
			display.clampVertical();
		}
		String alias = getWindowAlias(toplevel);
		source.sendFeedback(Component.literal("§a✔ Resized §f" + alias + "§r → §e" + target.width() + "x" + target.height() + "§r§7（已记为全屏首选尺寸）§r"));
		return 1;
	}

	// ===== v1.6.4 任务1：/wl resolution 全局分辨率 =====

	/** /wl resolution — 无参显示当前全局分辨率与用法。 */
	private static int showGlobalResolution(CommandContext<FabricClientCommandSource> context) {
		FabricClientCommandSource source = context.getSource();
		WaylandCraft wlc = WaylandCraft.instance;
		if(wlc == null || wlc.settingsManager == null || wlc.settings == null) {
			source.sendError(Component.literal("§c✘ Settings not initialized§r"));
			return 0;
		}
		String setting = wlc.settings.getGlobalResolution();
		WindowSizePolicy.Resolution explicit = WindowSizePolicy.parse(setting);
		String desc = explicit == null
				? "auto（跟随 Minecraft 窗口大小）"
				: explicit.width() + "x" + explicit.height() + "（新窗口默认尺寸；未单独 resize 的既有窗口立即应用；/wl resize 设过尺寸的窗口全屏用自身首选尺寸）";
		source.sendFeedback(Component.literal(" §e全局分辨率§7 = §e" + setting + "§r §7— " + desc + "；默认 §e1024x648§r"));
		source.sendFeedback(Component.literal(" §7用法：§e/wl resolution <宽> <高>§7 设固定（1–10000；新窗口默认尺寸 + 未 resize 既有窗口立即生效）；§e/wl resolution auto§7 回跟随 MC 窗口；单窗口尺寸用 §e/wl resize <handle> <宽> <高>§7（不受全局限制）§r"));
		return 1;
	}

	/** /wl resolution auto — 显式回退自动档（逐值回到跟随 MC 窗口；出厂默认已为 1024x648）。 */
	private static int resetGlobalResolution(CommandContext<FabricClientCommandSource> context) {
		FabricClientCommandSource source = context.getSource();
		WaylandCraft wlc = WaylandCraft.instance;
		if(wlc == null || wlc.settingsManager == null || wlc.settings == null) {
			source.sendError(Component.literal("§c✘ Settings not initialized§r"));
			return 0;
		}
		wlc.settingsManager.setStringSetting(WaylandCraftSettings.GLOBAL_RESOLUTION, WindowSizePolicy.AUTO);
		source.sendFeedback(Component.literal("§a✔ §e全局分辨率§r = §eauto§r（跟随 MC 窗口；已持久化，下一帧生效；不强制已有窗口；/wl resolution <宽> <高> 可设回固定）"));
		return 1;
	}

	/** /wl resolution <width> <height> — 设置全局分辨率（1..10000）。 */
	private static int setGlobalResolution(CommandContext<FabricClientCommandSource> context) {
		FabricClientCommandSource source = context.getSource();
		int width = IntegerArgumentType.getInteger(context, "width");
		int height = IntegerArgumentType.getInteger(context, "height");
		WaylandCraft wlc = WaylandCraft.instance;
		if(wlc == null || wlc.settingsManager == null || wlc.settings == null) {
			source.sendError(Component.literal("§c✘ Settings not initialized§r"));
			return 0;
		}
		String norm = WindowSizePolicy.format(width, height);
		wlc.settingsManager.setStringSetting(WaylandCraftSettings.GLOBAL_RESOLUTION, norm);
		// v1.6.6：显式全局分辨率立即应用到"未单独 /wl resize"的既有窗口（非交互
		// resize，不写 preferredWidth/Height）；已显式 resize 过的窗口保持自身尺寸。
		WindowSizePolicy.Resolution target = WindowSizePolicy.resolveDefaultWindowSize(norm);
		if(target != null && wlc.bridge != null) {
			for(WLCToplevel t : wlc.bridge.getToplevels()) {
				if(WindowSizePolicy.usesGlobalDefaultSize(t.preferredWidth, t.preferredHeight)) {
					wlc.bridge.resizeToplevel(t, target.width(), target.height());
				}
			}
		}
		source.sendFeedback(Component.literal("§a✔ §e全局分辨率§r = §e" + norm + "§r  §8(已持久化；新窗口默认使用该尺寸，未单独 /wl resize 的既有窗口立即生效；/wl resize 的单窗尺寸不受此限制)§r"));
		return 1;
	}

	// ===== 位置 & 模板 =====

	/**
	 * 查看窗口的世界坐标/朝向/缩放/分辨率
	 * /wl pos <handle>
	 */
	private static int posWindow(CommandContext<FabricClientCommandSource> context) {
		FabricClientCommandSource source = context.getSource();
		String handleStr = StringArgumentType.getString(context, "handle");

		WLCToplevel toplevel = findToplevelByHandle(source, handleStr);
		if(toplevel == null) return 0;

		WaylandCraft wlc = WaylandCraft.instance;
		if(wlc == null || wlc.bridge == null) {
			source.sendError(Component.literal("§c✘ WaylandCraft not initialized§r"));
			return 0;
		}

		String instAlias = wlc.windowAliases.getOrCreate(toplevel.getHandle());
		WindowDisplay display = wlc.getDisplay(toplevel);

		source.sendFeedback(Component.literal("§6▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬"));
		source.sendFeedback(Component.literal(" §b" + instAlias + "§r §f" + getWindowDisplayName(toplevel) + "§r §7(" + shortHex(toplevel.getHandle()) + ")§r"));
		source.sendFeedback(Component.literal("§6▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬"));

		if(display == null) {
			source.sendFeedback(Component.literal(" §7尚未在世界中显示（/wl show " + instAlias + " 或 /wl grab " + instAlias + "）§r"));
			return 1;
		}

		net.minecraft.world.phys.Vec3 pivot = display.pivot;
		net.minecraft.world.phys.Vec3 normal = display.normal();
		source.sendFeedback(Component.literal(" §ex  §7" + fmt(pivot.x) + "   §ey  §7" + fmt(pivot.y) + "   §ez  §7" + fmt(pivot.z) + "§r"));
		source.sendFeedback(Component.literal(" §e朝向 §7(" + fmt(normal.x) + ", " + fmt(normal.y) + ", " + fmt(normal.z) + ")  §e角度 §7" + fmt(display.yawDegrees()) + "°§r"));
		source.sendFeedback(Component.literal(" §e分辨率 §7" + toplevel.geometry.width() + "x" + toplevel.geometry.height() + "§r  §e缩放 §7" + fmt(display.viewScale) + "§r"));
		return 1;
	}

	private static String fmt(double v) {
		return String.format(java.util.Locale.ROOT, "%.2f", v);
	}

	/**
	 * 设置窗口世界坐标（pivot，即窗口中心）
	 * /wl move <handle> <x> <y> <z>
	 * 每个轴支持两种写法：
	 *   - 绝对坐标：100.5  →  直接设为该值
	 *   - 相对偏移：~0.5 / ~-1 / ~  →  在当前值上增减（~ 表示 +0）
	 */
	private static int moveWindow(CommandContext<FabricClientCommandSource> context) {
		FabricClientCommandSource source = context.getSource();
		String handleStr = StringArgumentType.getString(context, "handle");
		String xs = StringArgumentType.getString(context, "x");
		String ys = StringArgumentType.getString(context, "y");
		String zs = StringArgumentType.getString(context, "z");

		WLCToplevel toplevel = findToplevelByHandle(source, handleStr);
		if(toplevel == null) return 0;

		WaylandCraft wlc = WaylandCraft.instance;
		if(wlc == null || wlc.bridge == null) {
			source.sendError(Component.literal("§c✘ WaylandCraft not initialized§r"));
			return 0;
		}

		WindowDisplay display = wlc.getDisplay(toplevel);
		if(display == null) {
			// 窗口尚未在世界中显示：自动显示并放置
			display = wlc.getOrCreateDisplay(toplevel);
		}

		try {
			double curX = display.pivot.x;
			double curY = display.pivot.y;
			double curZ = display.pivot.z;

			boolean[] rel = new boolean[1];
			double vx = parseAxisValue(xs, curX, rel);
			double x = rel[0] ? curX + vx : vx;
			rel[0] = false;
			double vy = parseAxisValue(ys, curY, rel);
			double y = rel[0] ? curY + vy : vy;
			rel[0] = false;
			double vz = parseAxisValue(zs, curZ, rel);
			double z = rel[0] ? curZ + vz : vz;

			display.pivot = new net.minecraft.world.phys.Vec3(x, y, z);
		} catch(NumberFormatException e) {
			source.sendError(Component.literal("§c✘ 无效坐标§r §7(支持绝对坐标如 §e100.5§7，或相对偏移如 §e~0.5§7 / §e~-1§7 / §e~§7)§r"));
			return 0;
		}

		// 摆位按 (serverKey, 别名) 落盘：布局不活跃时重进同一服务器自动回位
		wlc.rememberPlacementFor(display, toplevel);

		String alias = getWindowAlias(toplevel);
		source.sendFeedback(Component.literal("§a✔ Moved §f" + alias + "§r → §ex " + fmt(display.pivot.x) + "§7, §ey " + fmt(display.pivot.y) + "§7, §ez " + fmt(display.pivot.z) + "§r"));
		return 1;
	}

	/**
	 * 解析单个坐标轴：绝对数字或 ~ 相对偏移
	 */
	private static double parseAxisValue(String s, double current, boolean[] isRelative) throws NumberFormatException {
		if(s.startsWith("~")) {
			isRelative[0] = true;
			String numPart = s.substring(1).trim();
			if(numPart.isEmpty()) return 0;
			return Double.parseDouble(numPart);
		}
		return Double.parseDouble(s);
	}

	/**
	 * 设置窗口朝向角（度，绕世界 Y 轴）
	 * /wl rotate <handle> <angle>
	 * angle 支持绝对（90 = 朝 +X）或相对偏移（~15 = 当前 +15°）。
	 */
	private static int rotateWindow(CommandContext<FabricClientCommandSource> context) {
		FabricClientCommandSource source = context.getSource();
		String handleStr = StringArgumentType.getString(context, "handle");
		String angleStr = StringArgumentType.getString(context, "angle");

		WLCToplevel toplevel = findToplevelByHandle(source, handleStr);
		if(toplevel == null) return 0;

		WaylandCraft wlc = WaylandCraft.instance;
		if(wlc == null || wlc.bridge == null) {
			source.sendError(Component.literal("§c✘ WaylandCraft not initialized§r"));
			return 0;
		}

		WindowDisplay display = wlc.getDisplay(toplevel);
		if(display == null) {
			display = wlc.getOrCreateDisplay(toplevel);
		}

		try {
			boolean[] rel = new boolean[1];
			double delta = parseAxisValue(angleStr, 0, rel);
			double yaw = rel[0] ? display.yawDegrees() + delta : delta;
			display.rotateToYawDegrees(yaw);
		} catch(NumberFormatException e) {
			source.sendError(Component.literal("§c✘ 无效角度§r §7(支持绝对如 §e90§7，或相对偏移如 §e~15§7 / §e~§7)§r"));
			return 0;
		}

		wlc.rememberPlacementFor(display, toplevel);

		String alias = getWindowAlias(toplevel);
		source.sendFeedback(Component.literal("§a✔ Rotated §f" + alias + "§r → §e" + fmt(display.yawDegrees()) + "°§r §7(0=朝+Z, 90=朝+X)§r"));
		return 1;
	}

	/**
	 * 保存临时模板：记录玩家所在区块（16x16）内所有已显示窗口的位置
	 * /wl template save <name>   （内存，重启失效）
	 */
	private static int templateSave(CommandContext<FabricClientCommandSource> context) {
		FabricClientCommandSource source = context.getSource();
		String name = StringArgumentType.getString(context, "name");
		WaylandCraft wlc = WaylandCraft.instance;

		if(wlc == null || wlc.bridge == null) {
			source.sendError(Component.literal("§c✘ WaylandCraft not initialized§r"));
			return 0;
		}
		if(Minecraft.getInstance().player == null) {
			source.sendError(Component.literal("§c✘ 需要进入世界§r"));
			return 0;
		}

		WindowTemplateManager.WindowTemplate tpl = wlc.templateManager.saveTemporary(name, wlc);
		if(tpl == null) return 0;
		source.sendFeedback(Component.literal("§a✔ 临时模板已保存: §b" + name + "§r §7(" + tpl.entries.size() + " 个窗口)§r"));
		source.sendFeedback(Component.literal(" §7使用 §e/wl template apply " + name + "§7 恢复位置（重启后失效）§r"));
		return 1;
	}

	/**
	 * 保存永久模板：记录 appId + 位置 + 分辨率，写入磁盘
	 * /wl template savep <name>
	 */
	private static int templateSavePermanent(CommandContext<FabricClientCommandSource> context) {
		FabricClientCommandSource source = context.getSource();
		String name = StringArgumentType.getString(context, "name");
		WaylandCraft wlc = WaylandCraft.instance;

		if(wlc == null || wlc.bridge == null) {
			source.sendError(Component.literal("§c✘ WaylandCraft not initialized§r"));
			return 0;
		}
		if(Minecraft.getInstance().player == null) {
			source.sendError(Component.literal("§c✘ 需要进入世界§r"));
			return 0;
		}

		WindowTemplateManager.WindowTemplate tpl = wlc.templateManager.savePermanent(name, wlc);
		if(tpl == null) return 0;
		source.sendFeedback(Component.literal("§a✔ 永久模板已保存: §b" + name + "§r §7(" + tpl.entries.size() + " 个窗口)§r"));
		source.sendFeedback(Component.literal(" §7使用 §e/wl template applyp " + name + "§7 启动应用并复现布局（重启后仍可用）§r"));
		return 1;
	}

	/**
	 * 应用临时模板
	 * /wl template apply <name>
	 */
	private static int templateApply(CommandContext<FabricClientCommandSource> context) {
		FabricClientCommandSource source = context.getSource();
		String name = StringArgumentType.getString(context, "name");
		WaylandCraft wlc = WaylandCraft.instance;

		if(wlc == null || wlc.bridge == null) {
			source.sendError(Component.literal("§c✘ WaylandCraft not initialized§r"));
			return 0;
		}

		if(wlc.templateManager.applyTemporary(name, wlc)) {
			source.sendFeedback(Component.literal("§a✔ 临时模板已应用: §b" + name + "§r"));
			return 1;
		}
		source.sendError(Component.literal("§c✘ 临时模板不存在或窗口已失效: " + name + "§r"));
		return 0;
	}

	/**
	 * 应用永久模板：窗口已开直接放置，未开则启动应用并等待出现
	 * /wl template applyp <name>
	 */
	private static int templateApplyPermanent(CommandContext<FabricClientCommandSource> context) {
		FabricClientCommandSource source = context.getSource();
		String name = StringArgumentType.getString(context, "name");
		WaylandCraft wlc = WaylandCraft.instance;

		if(wlc == null || wlc.bridge == null) {
			source.sendError(Component.literal("§c✘ WaylandCraft not initialized§r"));
			return 0;
		}

		if(wlc.templateManager.applyPermanent(name, wlc)) {
			source.sendFeedback(Component.literal("§a✔ 永久模板已应用: §b" + name + "§r"));
			if(wlc.templateManager.hasPending()) {
				source.sendFeedback(Component.literal(" §7正在启动应用，窗口出现后将自动放置…§r"));
			}
			return 1;
		}
		source.sendError(Component.literal("§c✘ 永久模板不存在: " + name + "§r"));
		return 0;
	}

	/**
	 * 列出所有模板
	 * /wl template list
	 */
	private static int templateList(CommandContext<FabricClientCommandSource> context) {
		FabricClientCommandSource source = context.getSource();
		WaylandCraft wlc = WaylandCraft.instance;

		if(wlc == null) {
			source.sendError(Component.literal("§c✘ WaylandCraft not initialized§r"));
			return 0;
		}

		source.sendFeedback(Component.literal("§6▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬"));
		source.sendFeedback(Component.literal("§6 §lWaylandCraft §r§7 Templates§r"));
		source.sendFeedback(Component.literal("§6▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬"));

		List<WindowTemplateManager.WindowTemplate> temps = wlc.templateManager.listTemporary();
		if(temps.isEmpty()) {
			source.sendFeedback(Component.literal(" §7临时模板: 无§r"));
		} else {
			source.sendFeedback(Component.literal(" §7临时模板（重启失效）:§r"));
			for(WindowTemplateManager.WindowTemplate t : temps) {
				source.sendFeedback(Component.literal("  §b" + t.name + "§r §7(" + t.entries.size() + " 窗口, 可用 §eapply " + t.name + "§7)§r"));
			}
		}

		List<WindowTemplateManager.WindowTemplate> perms = wlc.templateManager.listPermanent();
		if(perms.isEmpty()) {
			source.sendFeedback(Component.literal(" §7永久模板: 无§r"));
		} else {
			source.sendFeedback(Component.literal(" §7永久模板（重启可用）:§r"));
			for(WindowTemplateManager.WindowTemplate t : perms) {
				source.sendFeedback(Component.literal("  §b" + t.name + "§r §7(" + t.entries.size() + " 窗口, 可用 §eapplyp " + t.name + "§7)§r"));
			}
		}
		source.sendFeedback(Component.literal("§6▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬"));
		return temps.size() + perms.size();
	}

	/**
	 * 删除临时模板
	 * /wl template remove <name>
	 */
	private static int templateRemove(CommandContext<FabricClientCommandSource> context) {
		FabricClientCommandSource source = context.getSource();
		String name = StringArgumentType.getString(context, "name");
		WaylandCraft wlc = WaylandCraft.instance;

		if(wlc == null) {
			source.sendError(Component.literal("§c✘ WaylandCraft not initialized§r"));
			return 0;
		}

		if(wlc.templateManager.removeTemporary(name)) {
			source.sendFeedback(Component.literal("§a✔ 临时模板已删除: §b" + name + "§r"));
			return 1;
		}
		source.sendError(Component.literal("§c✘ 临时模板不存在: " + name + "§r"));
		return 0;
	}

	/**
	 * 删除永久模板
	 * /wl template removep <name>
	 */
	private static int templateRemovePermanent(CommandContext<FabricClientCommandSource> context) {
		FabricClientCommandSource source = context.getSource();
		String name = StringArgumentType.getString(context, "name");
		WaylandCraft wlc = WaylandCraft.instance;

		if(wlc == null) {
			source.sendError(Component.literal("§c✘ WaylandCraft not initialized§r"));
			return 0;
		}

		if(wlc.templateManager.removePermanent(name)) {
			source.sendFeedback(Component.literal("§a✔ 永久模板已删除: §b" + name + "§r"));
			return 1;
		}
		source.sendError(Component.literal("§c✘ 永久模板不存在: " + name + "§r"));
		return 0;
	}

	// ===== 窗口自动布局命令（方块/圆球模板，围绕初始化坐标） =====

	/**
	 * /wl layout init [<x> <y> <z> [<yaw>]] — 初始化布局坐标与朝向
	 * 不带参数 = 用玩家当前位置与朝向。yaw 单位度（0=朝+Z，顺时针）。
	 */
	private static int layoutInit(CommandContext<FabricClientCommandSource> context) {
		FabricClientCommandSource source = context.getSource();
		WaylandCraft wlc = WaylandCraft.instance;
		if(wlc == null || wlc.settingsManager == null) {
			source.sendError(Component.literal("§c✘ WaylandCraft not initialized§r"));
			return 0;
		}

		double x, y, z, yaw;
		boolean hasArgs = false;
		try {
			x = DoubleArgumentType.getDouble(context, "x");
			y = DoubleArgumentType.getDouble(context, "y");
			z = DoubleArgumentType.getDouble(context, "z");
			hasArgs = true;
			try {
				yaw = DoubleArgumentType.getDouble(context, "yaw");
			} catch(IllegalArgumentException e) {
				yaw = 0.0;
			}
		} catch(IllegalArgumentException e) {
			x = 0;
			y = 0;
			z = 0;
			yaw = 0;
		}
		if(!hasArgs) {
			// 无参数：用玩家位置 + 朝向
			var player = source.getPlayer();
			if(player == null) {
				source.sendError(Component.literal("§c✘ 未提供坐标且找不到玩家§r"));
				return 0;
			}
			var pos = player.position();
			x = pos.x;
			// 存眼睛高度（脚部 + 1.62）：窗口第一层中心对齐眼睛高度，站在中心平视正对不斜
			y = pos.y + 1.62;
			z = pos.z;
			float yawDeg = player.getYRot();
			// MC yaw: 0=朝+Z? MC 的 yaw 0 朝 +Z 南，90 朝 -X 西（逆时针）。
			// 我们的布局约定 0=朝+Z、90=朝+X（顺时针）→ yaw = -yawDeg
			yaw = -yawDeg;
		}

		wlc.settingsManager.setDoubleSetting(WaylandCraftSettings.LAYOUT_INIT_X, x);
		wlc.settingsManager.setDoubleSetting(WaylandCraftSettings.LAYOUT_INIT_Y, y);
		wlc.settingsManager.setDoubleSetting(WaylandCraftSettings.LAYOUT_INIT_Z, z);
		wlc.settingsManager.setDoubleSetting(WaylandCraftSettings.LAYOUT_INIT_YAW, yaw);
		wlc.settingsManager.setBooleanSetting(WaylandCraftSettings.LAYOUT_INITIALIZED, true);

		source.sendFeedback(Component.literal("§a✔ 布局坐标已初始化§r"));
		source.sendFeedback(Component.literal(" §7中心: §e" + trim(x) + " " + trim(y) + " " + trim(z) + "§r §7朝向: §e" + trim(yaw) + "°§r"));
		source.sendFeedback(Component.literal(" §7窗口将围绕该坐标排布（方块/圆球），不再跟随玩家§r"));
		return 1;
	}

	private static String trim(double v) {
		return String.format("%.2f", v);
	}

	private static int layoutCube(CommandContext<FabricClientCommandSource> context) {
		return setLayoutTemplate(context, "cube");
	}

	private static int layoutSphere(CommandContext<FabricClientCommandSource> context) {
		return setLayoutTemplate(context, "sphere");
	}

	private static int setLayoutTemplate(CommandContext<FabricClientCommandSource> context, String template) {
		FabricClientCommandSource source = context.getSource();
		WaylandCraft wlc = WaylandCraft.instance;
		if(wlc == null || wlc.settingsManager == null) {
			source.sendError(Component.literal("§c✘ WaylandCraft not initialized§r"));
			return 0;
		}

		wlc.settingsManager.setStringSetting(WaylandCraftSettings.LAYOUT_TEMPLATE, template);
		if(!wlc.layoutManager.isEnabled()) {
			wlc.layoutManager.setEnabled(true);
			wlc.settingsManager.setBooleanSetting(WaylandCraftSettings.LAYOUT_ENABLED, true);
		}
		if(!wlc.layoutManager.isInitialized()) {
			source.sendFeedback(Component.literal("§a✔ 已切换为 §e" + template + "§a 模板并开启布局§r"));
			source.sendFeedback(Component.literal(" §7但尚未初始化坐标，请先 §e/wl layout init§7（或用 /wl layout init 默认当前玩家位置）§r"));
		} else {
			source.sendFeedback(Component.literal("§a✔ 已切换为 §e" + template + "§a 模板并开启布局§r"));
		}
		return 1;
	}

	private static int layoutOn(CommandContext<FabricClientCommandSource> context) {
		return setLayoutEnabled(context, true);
	}

	private static int layoutOff(CommandContext<FabricClientCommandSource> context) {
		return setLayoutEnabled(context, false);
	}

	private static int layoutToggle(CommandContext<FabricClientCommandSource> context) {
		WaylandCraft wlc = WaylandCraft.instance;
		if(wlc == null || wlc.settingsManager == null) {
			context.getSource().sendError(Component.literal("§c✘ WaylandCraft not initialized§r"));
			return 0;
		}
		return setLayoutEnabled(context, !wlc.layoutManager.isEnabled());
	}

	private static int setLayoutEnabled(CommandContext<FabricClientCommandSource> context, boolean enabled) {
		FabricClientCommandSource source = context.getSource();
		WaylandCraft wlc = WaylandCraft.instance;
		if(wlc == null || wlc.settingsManager == null) {
			source.sendError(Component.literal("§c✘ WaylandCraft not initialized§r"));
			return 0;
		}

		if(enabled && !wlc.layoutManager.isInitialized()) {
			source.sendError(Component.literal("§c✘ 布局未初始化，请先 §e/wl layout init§r"));
			return 0;
		}

		wlc.layoutManager.setEnabled(enabled);
		wlc.settingsManager.setBooleanSetting(WaylandCraftSettings.LAYOUT_ENABLED, enabled);
		if(enabled) {
			source.sendFeedback(Component.literal("§a✔ 自动布局已开启§r"));
			source.sendFeedback(Component.literal(" §7模板: §e" + wlc.settings.getLayoutTemplate() + "§r §7· 半径: §e" + wlc.settings.getLayoutRadius() + "§7 格§r"));
		} else {
			source.sendFeedback(Component.literal("§c✔ 自动布局已关闭§r"));
		}
		return 1;
	}

	private static int layoutStatus(CommandContext<FabricClientCommandSource> context) {
		FabricClientCommandSource source = context.getSource();
		WaylandCraft wlc = WaylandCraft.instance;
		if(wlc == null) {
			source.sendError(Component.literal("§c✘ WaylandCraft not initialized§r"));
			return 0;
		}

		source.sendFeedback(Component.literal("§6▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬"));
		source.sendFeedback(Component.literal("§6 §lWaylandCraft §r§7 自动布局状态§r"));
		source.sendFeedback(Component.literal("§6▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬"));
		source.sendFeedback(Component.literal(" 布局: §e" + (wlc.layoutManager.isEnabled() ? "§a开启" : "§c关闭") + "§r"));
		source.sendFeedback(Component.literal(" 模板: §e" + wlc.settings.getLayoutTemplate() + "§r  §8(cube=方块 / sphere=圆球)§r"));
		boolean inited = wlc.layoutManager.isInitialized();
		source.sendFeedback(Component.literal(" 初始化: §e" + (inited ? "§a是" : "§c否") + "§r"));
		if(inited) {
			source.sendFeedback(Component.literal(" 中心: §e" + trim(wlc.settings.getLayoutInitX()) + " " + trim(wlc.settings.getLayoutInitY()) + " " + trim(wlc.settings.getLayoutInitZ()) + "§r §7朝向 §e" + trim(wlc.settings.getLayoutInitYaw()) + "°§r"));
		}
		source.sendFeedback(Component.literal(" 自动加入: §e" + wlc.settings.getLayoutAutoJoin() + "§r  §8(新窗口自动进入布局)§r"));
		source.sendFeedback(Component.literal(" 半径: §e" + wlc.settings.getLayoutRadius() + "§7 格 · 间距: §e" + wlc.settings.getLayoutSpacing() + "§7 格 · 层距: §e" + wlc.settings.getLayoutStackSpacing() + "§7 格§r"));
		if("cube".equals(wlc.settings.getLayoutTemplate())) {
			source.sendFeedback(Component.literal(" 每面窗口: §e" + wlc.settings.getLayoutCubePerFace() + "§r  §8(4 面共 " + (wlc.settings.getLayoutCubePerFace() * 4) + " 个/层)§r"));
		}
		source.sendFeedback(Component.literal(" 默认分辨率: §e" + wlc.settings.getLayoutDefaultWidth() + "×" + wlc.settings.getLayoutDefaultHeight() + "§r"));
		source.sendFeedback(Component.literal(" 参与窗口: §e" + wlc.layoutManager.participatingDisplays().size() + "§r"));
		WindowDisplay core = wlc.findCoreDisplay();
		String coreName = "无";
		if(core != null && core.window instanceof WLCToplevel coreTl) {
			coreName = getWindowDisplayName(coreTl);
		}
		else if(core != null && core.window instanceof VirtualCaptureWindow coreVirtual) {
			coreName = coreVirtual.getTitle();
		}
		source.sendFeedback(Component.literal(" 核心窗口: §e" + coreName + "§r  §8(Ctrl+方向键: 切换核心窗口，任意窗口都可成为核心)§r"));
		source.sendFeedback(Component.literal("§6▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬"));
		return 1;
	}

	private static int layoutList(CommandContext<FabricClientCommandSource> context) {
		FabricClientCommandSource source = context.getSource();
		WaylandCraft wlc = WaylandCraft.instance;
		if(wlc == null) {
			source.sendError(Component.literal("§c✘ WaylandCraft not initialized§r"));
			return 0;
		}

		source.sendFeedback(Component.literal("§6▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬"));
		source.sendFeedback(Component.literal("§6 §lWaylandCraft §r§7 布局内窗口§r"));
		source.sendFeedback(Component.literal("§6▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬"));
		int count = 0;
		for(WindowDisplay d : wlc.layoutManager.participatingDisplays()) {
			long handle = d.window.getHandle();
			String name;
			if(d.window instanceof WLCToplevel t) {
				name = getWindowDisplayName(t);
			}
			else if(d.window instanceof VirtualCaptureWindow v) {
				name = v.getTitle();
			}
			else {
				continue;
			}
			count++;
			boolean core = handle == wlc.layoutManager.getCoreHandle();
			source.sendFeedback(Component.literal((core ? " §a➤ " : " §7- ") + "§f" + name + "§r §e" + shortHex(handle) + "§r" + (core ? " §8[核心]§r" : "")));
		}
		if(count == 0) {
			source.sendFeedback(Component.literal(" §7无参与窗口§r"));
		}
		source.sendFeedback(Component.literal("§6▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬"));
		return count;
	}

	private static int layoutAdd(CommandContext<FabricClientCommandSource> context) {
		FabricClientCommandSource source = context.getSource();
		WaylandCraft wlc = WaylandCraft.instance;
		if(wlc == null) {
			source.sendError(Component.literal("§c✘ WaylandCraft not initialized§r"));
			return 0;
		}

		String handleStr = StringArgumentType.getString(context, "handle");
		WLCToplevel toplevel = findToplevelByHandle(source, handleStr);
		if(toplevel == null) return 0;

		wlc.layoutManager.addHandle(toplevel.getHandle());
		source.sendFeedback(Component.literal("§a✔ §f" + getWindowDisplayName(toplevel) + "§a 已加入自动布局§r"));
		return 1;
	}

	private static int layoutRemove(CommandContext<FabricClientCommandSource> context) {
		FabricClientCommandSource source = context.getSource();
		WaylandCraft wlc = WaylandCraft.instance;
		if(wlc == null) {
			source.sendError(Component.literal("§c✘ WaylandCraft not initialized§r"));
			return 0;
		}

		String handleStr = StringArgumentType.getString(context, "handle");
		WLCToplevel toplevel = findToplevelByHandle(source, handleStr);
		if(toplevel == null) return 0;

		wlc.layoutManager.removeHandle(toplevel.getHandle());
		source.sendFeedback(Component.literal("§a✔ §f" + getWindowDisplayName(toplevel) + "§a 已移出自动布局§r"));
		return 1;
	}

	private static int layoutCore(CommandContext<FabricClientCommandSource> context) {
		FabricClientCommandSource source = context.getSource();
		WaylandCraft wlc = WaylandCraft.instance;
		if(wlc == null) {
			source.sendError(Component.literal("§c✘ WaylandCraft not initialized§r"));
			return 0;
		}

		String handleStr = StringArgumentType.getString(context, "handle");
		WLCToplevel toplevel = findToplevelByHandle(source, handleStr);
		if(toplevel == null) return 0;

		wlc.layoutManager.setCoreHandle(toplevel.getHandle());
		source.sendFeedback(Component.literal("§a✔ 核心窗口已设为 §f" + getWindowDisplayName(toplevel) + "§r"));
		return 1;
	}

	// ═══ v1.6.7 任务2：/wl target <window> bind|core（及 /wl bind /wl core 别名）═══

	/** 目标解析结果（真实 toplevel 或虚拟捕获窗显示）。 */
	private record TargetDisplay(@Nullable WindowDisplay display, @Nullable WLCToplevel toplevel,
			@Nullable VirtualCaptureWindow capture, long handle, String name) {}

	/** 纯函数（可单测）：目标关键词规范化（hovered/core/bound，大小写不敏感）；其它返回 null。 */
	static @Nullable String targetKeyword(String token) {
		if(token == null) return null;
		String norm = token.trim().toLowerCase(java.util.Locale.ROOT);
		if(norm.equals("hovered") || norm.equals("core") || norm.equals("bound")) return norm;
		return null;
	}

	/** 解析 /wl target 的窗口目标：hovered/core/bound 关键词 + 句柄/实例别名/应用别名/虚拟捕获句柄。 */
	private static @Nullable TargetDisplay resolveTargetDisplay(FabricClientCommandSource source, String token, boolean forBind) {
		WaylandCraft wlc = WaylandCraft.instance;
		if(wlc == null) {
			source.sendError(Component.literal("§c✘ WaylandCraft not initialized§r"));
			return null;
		}
		String keyword = targetKeyword(token);
		if("hovered".equals(keyword)) {
			if(wlc.hoveredDisplay != null && wlc.hoveredDisplay.dist >= 0 && wlc.hoveredDisplay.target != null) {
				return fromDisplay(wlc.hoveredDisplay.target);
			}
			source.sendError(Component.literal("§c✘ 当前没有悬停窗口（把准星对准一个窗口再试）§r"));
			return null;
		}
		if("core".equals(keyword)) {
			WindowDisplay core = wlc.findCoreDisplay();
			if(core != null) return fromDisplay(core);
			if(wlc.layoutManager != null && wlc.layoutManager.getCoreHandle() != 0) {
				WindowDisplay d = wlc.findDisplayByHandle(wlc.layoutManager.getCoreHandle());
				if(d != null) return fromDisplay(d);
			}
			source.sendError(Component.literal("§c✘ 当前没有核心窗口（可用 /wl target <窗口> core 设置）§r"));
			return null;
		}
		if("bound".equals(keyword)) {
			WindowDisplay bound = wlc.boundDisplayTarget();
			if(bound != null) return fromDisplay(bound);
			source.sendError(Component.literal("§c✘ 当前没有键盘/鼠标绑定窗口（先 G/J 绑定或 /wl target <窗口> bind）§r"));
			return null;
		}
		long parsed = parseWindowHandle(token);
		if(parsed >= 0) {
			WindowDisplay display = wlc.findDisplayByHandle(parsed);
			if(display != null) return fromDisplay(display);
			VirtualCaptureWindow capture = wlc.virtualCaptureForHandle(parsed);
			if(capture != null) {
				if(forBind) {
					source.sendError(Component.literal("§c✘ 虚拟捕获窗无真实可注入 surface，不能绑定键盘/鼠标（只读窗口；可用 /wl close 关闭）§r"));
					return null;
				}
				source.sendError(Component.literal("§c✘ 虚拟捕获窗尚未放入世界：请先右键长按捕获物品放置，再设为核窗口§r"));
				return null;
			}
			if(wlc.bridge != null) {
				WLCToplevel toplevel = wlc.bridge.getToplevel(parsed);
				if(toplevel != null) {
					WindowDisplay d = wlc.getDisplay(toplevel);
					if(forBind && d == null) {
						source.sendError(Component.literal("§c✘ 该窗口当前未在世界中显示，先 §e/wl show " + token + "§c 再绑定§r"));
						return null;
					}
					return new TargetDisplay(d, toplevel, null, toplevel.getHandle(), getWindowDisplayName(toplevel));
				}
			}
		}
		WLCToplevel toplevel = findToplevelByHandle(source, token);
		if(toplevel == null) return null;
		WindowDisplay display = wlc.getDisplay(toplevel);
		if(forBind && display == null) {
			source.sendError(Component.literal("§c✘ 该窗口当前未在世界中显示，先 §e/wl show " + token + "§c 再绑定§r"));
			return null;
		}
		return new TargetDisplay(display, toplevel, null, toplevel.getHandle(), getWindowDisplayName(toplevel));
	}

	private static TargetDisplay fromDisplay(WindowDisplay d) {
		if(d.window instanceof WLCToplevel t) {
			return new TargetDisplay(d, t, null, t.getHandle(), getWindowDisplayName(t));
		}
		if(d.window instanceof VirtualCaptureWindow v) {
			return new TargetDisplay(d, null, v, v.getHandle(), v.getTitle());
		}
		return new TargetDisplay(d, null, null, d.window != null ? d.window.getHandle() : 0,
				d.window != null ? d.window.getClass().getSimpleName() : "?");
	}

	private static int targetBind(CommandContext<FabricClientCommandSource> context) {
		FabricClientCommandSource source = context.getSource();
		WaylandCraft wlc = WaylandCraft.instance;
		if(wlc == null || wlc.bridge == null) {
			source.sendError(Component.literal("§c✘ WaylandCraft not initialized§r"));
			return 0;
		}
		String token = StringArgumentType.getString(context, "window");
		TargetDisplay target = resolveTargetDisplay(source, token, true);
		if(target == null) return 0;
		if(target.capture() != null || target.toplevel() == null || target.display() == null) {
			source.sendError(Component.literal("§c✘ 虚拟捕获窗/无真实 surface 的窗口不能绑定键盘/鼠标（只读窗口；可用 /wl close 关闭）§r"));
			return 0;
		}
		boolean wasCapturing = wlc.keyboardCaptureMode != WaylandCraft.KeyboardCaptureMode.NONE;
		if(!wlc.bindKeyboardToDisplay(target.display())) {
			source.sendError(Component.literal("§c✘ Failed to bind window: " + target.name() + "§r"));
			return 0;
		}
		String mode = wlc.keyboardCaptureMode == WaylandCraft.KeyboardCaptureMode.HARD_CAPTURE
				? "键盘+鼠标（J/HARD_CAPTURE）" : "纯键盘（G/CAPTURE，鼠标自由）";
		source.sendFeedback(Component.literal("§a✔ 已绑定到 §f" + target.name() + "§r §7[" + shortHex(target.handle()) + " · "
				+ mode + (wasCapturing ? " · 已重定向焦点/指针" : " · 已激活键盘捕获") + "]§r"));
		return 1;
	}

	private static int targetCore(CommandContext<FabricClientCommandSource> context) {
		FabricClientCommandSource source = context.getSource();
		WaylandCraft wlc = WaylandCraft.instance;
		if(wlc == null || wlc.layoutManager == null) {
			source.sendError(Component.literal("§c✘ WaylandCraft not initialized§r"));
			return 0;
		}
		String token = StringArgumentType.getString(context, "window");
		TargetDisplay target = resolveTargetDisplay(source, token, false);
		if(target == null) return 0;
		if(target.display() != null) {
			if(!wlc.setCoreWindowDisplay(target.display())) {
				source.sendError(Component.literal("§c✘ 无法设为核心窗口: " + target.name() + "§r"));
				return 0;
			}
		} else {
			wlc.layoutManager.setCoreHandle(target.handle());
		}
		boolean layoutActive = wlc.layoutManager.isEnabled() && wlc.layoutManager.isInitialized();
		source.sendFeedback(Component.literal("§a✔ 核心窗口已设为 §f" + target.name() + "§r §7[" + shortHex(target.handle()) + "]§r"
				+ (layoutActive ? "" : " §7（布局未开启/未初始化：核心标记已记录，布局开启后生效）§r")));
		return 1;
	}

	// ═══ v1.6.7/v1.6.8：/wl autolaunch 自动创建窗口列表管理 ═══

	private static int showAutoLaunch(CommandContext<FabricClientCommandSource> context) {
		FabricClientCommandSource source = context.getSource();
		WaylandCraft wlc = WaylandCraft.instance;
		if(wlc == null) {
			source.sendError(Component.literal("§c✘ WaylandCraft not initialized§r"));
			return 0;
		}
		for(String line : wlc.autoLaunchManager.statusLines(wlc)) {
			source.sendFeedback(Component.literal(line));
		}
		return 1;
	}

	private static int runAutoLaunch(CommandContext<FabricClientCommandSource> context) {
		FabricClientCommandSource source = context.getSource();
		WaylandCraft wlc = WaylandCraft.instance;
		if(wlc == null || wlc.bridge == null) {
			source.sendError(Component.literal("§c✘ WaylandCraft not initialized§r"));
			return 0;
		}
		if(wlc.xdgManager == null) {
			source.sendError(Component.literal("§c✘ Desktop entries not loaded§r"));
			return 0;
		}
		int count = wlc.autoLaunchManager.triggerNow(wlc);
		if(count < 0) {
			source.sendError(Component.literal("§c✘ 桌面条目尚未加载完成，请稍后再试§r"));
			return 0;
		}
		if(count == 0) {
			source.sendFeedback(Component.literal("§e[auto-launch] 列表为空或应用均未找到（用 /wl autolaunch 查看列表与解析）§r"));
			return 0;
		}
		source.sendFeedback(Component.literal("§e[auto-launch] 已开始依次启动 §f" + count + " §e个应用（约 1.2s 间隔）§r"));
		return 1;
	}

	/** /wl autolaunch <应用...>（或 set <应用...>）：替换列表并开启自动启动。 */
	private static int setAutoLaunch(CommandContext<FabricClientCommandSource> context) {
		FabricClientCommandSource source = context.getSource();
		WaylandCraft wlc = WaylandCraft.instance;
		if(wlc == null || wlc.settingsManager == null || wlc.settings == null) {
			source.sendError(Component.literal("§c✘ Settings not initialized§r"));
			return 0;
		}
		String input = StringArgumentType.getString(context, "apps");
		String encoded = dev.evvie.waylandcraft.applaunch.AutoLaunchResolver.normalizeSetting(input);
		wlc.settingsManager.setStringSetting(WaylandCraftSettings.AUTO_LAUNCH_APPS, encoded);
		wlc.settingsManager.setBooleanSetting(WaylandCraftSettings.AUTO_LAUNCH_ENABLED, true);
		sendAutoLaunchListFeedback(source, wlc, "§a✔ 自动创建窗口列表已设置并开启");
		return 1;
	}

	/** /wl autolaunch add <应用...>：追加 token（去重、上限 16）并开启。 */
	private static int addAutoLaunch(CommandContext<FabricClientCommandSource> context) {
		FabricClientCommandSource source = context.getSource();
		WaylandCraft wlc = WaylandCraft.instance;
		if(wlc == null || wlc.settingsManager == null || wlc.settings == null) {
			source.sendError(Component.literal("§c✘ Settings not initialized§r"));
			return 0;
		}
		String additions = StringArgumentType.getString(context, "apps");
		String merged = dev.evvie.waylandcraft.applaunch.AutoLaunchResolver.addTokens(
				wlc.settings.getAutoLaunchApps(), additions);
		wlc.settingsManager.setStringSetting(WaylandCraftSettings.AUTO_LAUNCH_APPS, merged);
		wlc.settingsManager.setBooleanSetting(WaylandCraftSettings.AUTO_LAUNCH_ENABLED, true);
		sendAutoLaunchListFeedback(source, wlc, "§a✔ 已追加到自动创建窗口列表并开启");
		return 1;
	}

	/** /wl autolaunch remove <应用...>：移除 token（保留开关状态）。 */
	private static int removeAutoLaunch(CommandContext<FabricClientCommandSource> context) {
		FabricClientCommandSource source = context.getSource();
		WaylandCraft wlc = WaylandCraft.instance;
		if(wlc == null || wlc.settingsManager == null || wlc.settings == null) {
			source.sendError(Component.literal("§c✘ Settings not initialized§r"));
			return 0;
		}
		String removals = StringArgumentType.getString(context, "apps");
		String remaining = dev.evvie.waylandcraft.applaunch.AutoLaunchResolver.removeTokens(
				wlc.settings.getAutoLaunchApps(), removals);
		wlc.settingsManager.setStringSetting(WaylandCraftSettings.AUTO_LAUNCH_APPS, remaining);
		sendAutoLaunchListFeedback(source, wlc, "§a✔ 已从自动创建窗口列表移除");
		return 1;
	}

	/** /wl autolaunch clear：清空列表（开关保持不变）。 */
	private static int clearAutoLaunch(CommandContext<FabricClientCommandSource> context) {
		FabricClientCommandSource source = context.getSource();
		WaylandCraft wlc = WaylandCraft.instance;
		if(wlc == null || wlc.settingsManager == null || wlc.settings == null) {
			source.sendError(Component.literal("§c✘ Settings not initialized§r"));
			return 0;
		}
		wlc.settingsManager.setStringSetting(WaylandCraftSettings.AUTO_LAUNCH_APPS, "");
		sendAutoLaunchListFeedback(source, wlc, "§a✔ 自动创建窗口列表已清空");
		return 1;
	}

	/** /wl autolaunch off：关闭进入世界自动创建窗口（保留列表）。 */
	private static int disableAutoLaunch(CommandContext<FabricClientCommandSource> context) {
		FabricClientCommandSource source = context.getSource();
		WaylandCraft wlc = WaylandCraft.instance;
		if(wlc == null || wlc.settingsManager == null || wlc.settings == null) {
			source.sendError(Component.literal("§c✘ Settings not initialized§r"));
			return 0;
		}
		wlc.settingsManager.setBooleanSetting(WaylandCraftSettings.AUTO_LAUNCH_ENABLED, false);
		source.sendFeedback(Component.literal("§a✔ 已关闭进入世界自动创建窗口§r §7(列表保留: §e"
				+ (wlc.settings.getAutoLaunchApps().isEmpty() ? "空" : wlc.settings.getAutoLaunchApps())
				+ "§7；/wl autolaunch on 重新开启)§r"));
		return 1;
	}

	/** /wl autolaunch on：开启进入世界自动创建窗口（按当前列表）。 */
	private static int enableAutoLaunch(CommandContext<FabricClientCommandSource> context) {
		FabricClientCommandSource source = context.getSource();
		WaylandCraft wlc = WaylandCraft.instance;
		if(wlc == null || wlc.settingsManager == null || wlc.settings == null) {
			source.sendError(Component.literal("§c✘ Settings not initialized§r"));
			return 0;
		}
		wlc.settingsManager.setBooleanSetting(WaylandCraftSettings.AUTO_LAUNCH_ENABLED, true);
		sendAutoLaunchListFeedback(source, wlc, "§a✔ 已开启进入世界自动创建窗口");
		return 1;
	}

	private static void sendAutoLaunchListFeedback(FabricClientCommandSource source, WaylandCraft wlc, String prefix) {
		String list = wlc.settings.getAutoLaunchApps();
		source.sendFeedback(Component.literal(prefix + "§r  §7列表: §f"
				+ (list.isEmpty() ? "空" : list)
				+ "§7  §8(持久化 settings.json；进入世界约 2.5s 后依次创建；/wl autolaunch run 立即测试；off 关闭)§r"));
		// 若桌面条目已加载，顺带提示当前无法解析的 token
		if(wlc.xdgManager != null && wlc.xdgManager.isLoadComplete() && !list.isEmpty()) {
			List<String> missing = new ArrayList<>();
			for(String token : dev.evvie.waylandcraft.applaunch.AutoLaunchResolver.parseTokens(list)) {
				if(dev.evvie.waylandcraft.applaunch.AutoLaunchResolver.resolveToken(token, wlc.xdgManager.entries()) == null) {
					missing.add(token);
				}
			}
			if(!missing.isEmpty()) {
				source.sendFeedback(Component.literal(" §e⚠ 尚未找到的条目（启动时跳过）: §f" + String.join(", ", missing) + "§r"));
			}
		}
	}

	private static int shareWindow(CommandContext<FabricClientCommandSource> context) {
		return shareWindowInternal(context, null);
	}

	private static int shareWindowToPlayer(CommandContext<FabricClientCommandSource> context) {
		String player = StringArgumentType.getString(context, "player");
		return shareWindowInternal(context, player);
	}

	/**
	 * 共享窗口核心逻辑。
	 * @param targetPlayer 定向共享目标（null = 公开共享给所有人）
	 */
	private static int shareWindowInternal(CommandContext<FabricClientCommandSource> context, String targetPlayer) {
		FabricClientCommandSource source = context.getSource();
		String handleStr = StringArgumentType.getString(context, "handle");

		// 一键共享全部窗口：/wl share start all（或 *）
		if(handleStr.equalsIgnoreCase("all") || handleStr.equals("*")) {
			WaylandCraft wlc = WaylandCraft.instance;
			if(wlc == null || wlc.bridge == null) {
				source.sendError(Component.literal("§c✘ WaylandCraft not initialized§r"));
				return 0;
			}
			WLCToplevel[] toplevels = wlc.bridge.getToplevels();
			if(toplevels == null || toplevels.length == 0) {
				source.sendError(Component.literal("§c✘ 没有可共享的窗口（未捕获任何 Wayland 窗口）§r"));
				return 0;
			}
			int shared = 0, skipped = 0;
			for(WLCToplevel toplevel : toplevels) {
				String displayName = getWindowDisplayName(toplevel);
				boolean ok;
				if(wlc.windowShareManager != null) {
					ok = wlc.windowShareManager.startSharing(toplevel.getHandle(), displayName, targetPlayer);
				} else {
					SharedWindowClientHandler.requestWindowRegister(toplevel.getHandle(), displayName, targetPlayer);
					ok = true;
				}
				if(ok) shared++; else skipped++;
			}
			String mode = targetPlayer != null ? "（定向 §f" + targetPlayer + "§a）" : "";
			source.sendFeedback(Component.literal("§a✔ 已共享 §f" + shared + "§a 个窗口" + mode + (skipped > 0 ? "（§7跳过 " + skipped + " 个已共享/失败§a）" : "") + "§r"));
			return shared > 0 ? 1 : 0;
		}

		WLCToplevel toplevel = findToplevelByHandle(source, handleStr);
		if(toplevel == null) return 0;

		String displayName = getWindowDisplayName(toplevel);
		WaylandCraft wlc = WaylandCraft.instance;
		if(wlc != null && wlc.windowShareManager != null) {
			wlc.windowShareManager.startSharing(toplevel.getHandle(), displayName, targetPlayer);
		} else {
			SharedWindowClientHandler.requestWindowRegister(toplevel.getHandle(), displayName, targetPlayer);
		}
		String mode = targetPlayer != null ? "§a → §f" + targetPlayer : "§a → §fall";
		source.sendFeedback(Component.literal("§a✔ Shared: §f" + displayName + "§r §e" + shortHex(toplevel.getHandle()) + "§r" + mode + "§r"));
		return 1;
	}

	private static int shareGrant(CommandContext<FabricClientCommandSource> context) {
		FabricClientCommandSource source = context.getSource();
		String handleStr = StringArgumentType.getString(context, "handle");
		String player = StringArgumentType.getString(context, "player");
		WLCToplevel toplevel = findToplevelByHandle(source, handleStr);
		if(toplevel == null) return 0;

		// ACL-1：可选等级（默认 VIEW）与时长（默认永久；10m/1h/30s/2d/裸秒）
		WindowPermission level = WindowPermission.VIEW;
		String levelStr = tryGetString(context, "level");
		if(levelStr != null) {
			level = parsePerm(levelStr.toUpperCase(), source);
			if(level == null) return 0;
			if(level == WindowPermission.NONE) {
				source.sendError(Component.literal("§c✘ grant 等级须为 VIEW/INTERACT/CONTROL（撤销请用 /wl share revoke）§r"));
				return 0;
			}
		}
		long durationSec = 0;
		String durationStr = tryGetString(context, "duration");
		if(durationStr != null) {
			long parsed = dev.evvie.waylandcraft.shared.ShareAcl.parseDurationSeconds(durationStr);
			if(parsed < 0) {
				source.sendError(Component.literal("§c✘ 时长格式非法: " + durationStr + "（示例 30s / 10m / 1h / 2d，≤30d）§r"));
				return 0;
			}
			durationSec = parsed;
		}

		SharedWindowClientHandler.sendWindowPermCommand(toplevel.getHandle(),
			SharedWindowPermCommandPayload.ACTION_GRANT, player, level, durationSec);
		String levelName = level.name();
		String durNote = durationSec > 0 ? "§7（限时 " + durationStr + "§7）" : "";
		source.sendFeedback(Component.literal("§a✔ 已请求授权 §f" + player + " §f" + levelName + " §f" + getWindowDisplayName(toplevel) + durNote + "§r"));
		return 1;
	}

	private static int shareRevoke(CommandContext<FabricClientCommandSource> context) {
		FabricClientCommandSource source = context.getSource();
		String handleStr = StringArgumentType.getString(context, "handle");
		String player = StringArgumentType.getString(context, "player");
		WLCToplevel toplevel = findToplevelByHandle(source, handleStr);
		if(toplevel == null) return 0;
		SharedWindowClientHandler.sendWindowPermCommand(toplevel.getHandle(), SharedWindowPermCommandPayload.ACTION_REVOKE, player);
		source.sendFeedback(Component.literal("§a✔ 已请求撤销 §f" + player + "§a 对 §f" + getWindowDisplayName(toplevel) + "§a 的查看权限§r"));
		return 1;
	}

	// ===== ACL 加固命令组（feat/share-permission-hardening）=====

	/** 可选参数探测（brigadier 未提供 hasArgument 的轻量替代：捕获异常） */
	private static String tryGetString(CommandContext<FabricClientCommandSource> context, String name) {
		try {
			return StringArgumentType.getString(context, name);
		} catch(IllegalArgumentException e) {
			return null;
		}
	}

	/**
	 * handle 字符串 → long。先查本地 toplevel（owner 视角），再退化为裸 hex 解析
	 * （观众查他人窗口 ACL 时本地没有该 toplevel）。
	 */
	private static Long resolveHandleOrRaw(FabricClientCommandSource source, String handleStr) {
		WLCToplevel toplevel = null;
		try {
			toplevel = findToplevelByHandleQuiet(source, handleStr);
		} catch(RuntimeException ignored) {
		}
		if(toplevel != null) return toplevel.getHandle();
		try {
			return Long.decode(handleStr);
		} catch(NumberFormatException e) {
			source.sendError(Component.literal("§c✘ 无法解析句柄: " + handleStr + "（示例 0x1a2b3c 或十进制）§r"));
			return null;
		}
	}

	private static WLCToplevel findToplevelByHandleQuiet(FabricClientCommandSource source, String handleStr) {
		// findToplevelByHandle 会向 source 报错；这里静默版用于"本地没有也允许"的场景
		WaylandCraft wlc = WaylandCraft.instance;
		if(wlc == null || wlc.bridge == null) return null;
		Long handle = null;
		try {
			handle = Long.decode(handleStr);
		} catch(NumberFormatException ignored) {
		}
		if(handle == null) return null;
		WLCToplevel[] toplevels = wlc.bridge.getToplevels();
		if(toplevels == null) return null;
		for(WLCToplevel t : toplevels) {
			if(t.getHandle() == handle) return t;
		}
		return null;
	}

	/** ACL-2：/wl share default <ask|allow|deny> → 全局权限命令 action=5（op 门在服务端） */
	private static int shareDefaultPolicy(CommandContext<FabricClientCommandSource> context) {
		FabricClientCommandSource source = context.getSource();
		String policy = StringArgumentType.getString(context, "policy").toLowerCase();
		if(!policy.equals("ask") && !policy.equals("allow") && !policy.equals("deny")) {
			source.sendError(Component.literal("§c✘ 策略须为 ask|allow|deny§r"));
			return 0;
		}
		ClientPlayNetworking.send(new PermissionCommandPayload(
			PermissionCommandPayload.ACTION_SET_NEW_VIEWER_POLICY, policy, (byte) 0));
		return 1;
	}

	/** ACL-2：/wl share invite accept <handle> <player> [时长]（缺时长=始终允许） */
	private static int shareInviteAccept(CommandContext<FabricClientCommandSource> context) {
		FabricClientCommandSource source = context.getSource();
		Long handle = resolveHandleOrRaw(source, StringArgumentType.getString(context, "handle"));
		if(handle == null) return 0;
		String player = StringArgumentType.getString(context, "player");
		String durationStr = tryGetString(context, "duration");
		long durationSec = 0;
		byte decision = dev.evvie.waylandcraft.shared.ShareAcl.INVITE_ALLOW_ALWAYS;
		if(durationStr != null) {
			durationSec = dev.evvie.waylandcraft.shared.ShareAcl.parseDurationSeconds(durationStr);
			if(durationSec < 0) {
				source.sendError(Component.literal("§c✘ 时长格式非法: " + durationStr + "§r"));
				return 0;
			}
			decision = dev.evvie.waylandcraft.shared.ShareAcl.INVITE_ALLOW_TIMED;
		}
		if(!SharedWindowClientHandler.sendInviteResponse(handle, player, decision, durationSec)) {
			source.sendError(Component.literal("§c✘ 未找到该邀请（已过期待处理列表）：/wl share grant 可手动授权§r"));
			return 0;
		}
		source.sendFeedback(Component.literal("§a✔ 已接受 §f" + player + " §a的窗口邀请§r"));
		return 1;
	}

	/** ACL-2：/wl share invite deny <handle> <player> */
	private static int shareInviteDeny(CommandContext<FabricClientCommandSource> context) {
		FabricClientCommandSource source = context.getSource();
		Long handle = resolveHandleOrRaw(source, StringArgumentType.getString(context, "handle"));
		if(handle == null) return 0;
		String player = StringArgumentType.getString(context, "player");
		if(!SharedWindowClientHandler.sendInviteResponse(handle, player,
				dev.evvie.waylandcraft.shared.ShareAcl.INVITE_DENY, 0)) {
			source.sendError(Component.literal("§c✘ 未找到该邀请（已过期待处理列表）§r"));
			return 0;
		}
		source.sendFeedback(Component.literal("§a✔ 已拒绝 §f" + player + " §a的窗口邀请（墓碑：默认策略不会再放行）§r"));
		return 1;
	}

	/** ACL-5：/wl share acl [handle]——服务端按身份过滤可见行 */
	private static int shareAcl(CommandContext<FabricClientCommandSource> context) {
		FabricClientCommandSource source = context.getSource();
		long handle = 0;
		String handleStr = tryGetString(context, "handle");
		if(handleStr != null && !handleStr.equalsIgnoreCase("all") && !handleStr.equals("*")) {
			Long h = resolveHandleOrRaw(source, handleStr);
			if(h == null) return 0;
			handle = h;
		}
		SharedWindowClientHandler.sendWindowPermCommand(handle, SharedWindowPermCommandPayload.ACTION_ACL, "");
		return 1;
	}

	private static int sharePerms(CommandContext<FabricClientCommandSource> context) {
		FabricClientCommandSource source = context.getSource();
		String handleStr = StringArgumentType.getString(context, "handle");
		WLCToplevel toplevel = findToplevelByHandle(source, handleStr);
		if(toplevel == null) return 0;
		SharedWindowClientHandler.sendWindowPermCommand(toplevel.getHandle(), SharedWindowPermCommandPayload.ACTION_LIST, "");
		return 1;
	}

	private static int unshareWindow(CommandContext<FabricClientCommandSource> context) {
		FabricClientCommandSource source = context.getSource();
		String handleStr = StringArgumentType.getString(context, "handle");

		// 一键停止全部共享：/wl share stop all（或 *）
		if(handleStr.equalsIgnoreCase("all") || handleStr.equals("*")) {
			WaylandCraft wlc = WaylandCraft.instance;
			if(wlc == null || wlc.windowShareManager == null) {
				source.sendError(Component.literal("§c✘ WaylandCraft not initialized（服务器端不支持批量停止）§r"));
				return 0;
			}
			Map<Long, WindowShareManager.ShareState> states = wlc.windowShareManager.getAllShareStates();
			if(states.isEmpty()) {
				source.sendError(Component.literal("§c✘ 当前没有任何共享中的窗口§r"));
				return 0;
			}
			// getAllShareStates 返回不可变副本，遍历时安全移除
			for(long handle : states.keySet()) {
				wlc.windowShareManager.stopSharing(handle);
			}
			source.sendFeedback(Component.literal("§a✔ 已停止全部 §f" + states.size() + "§a 个窗口的共享§r"));
			return 1;
		}

		WLCToplevel toplevel = findToplevelByHandle(source, handleStr);
		if(toplevel == null) return 0;

		WaylandCraft wlc = WaylandCraft.instance;
		if(wlc != null && wlc.windowShareManager != null) {
			wlc.windowShareManager.stopSharing(toplevel.getHandle());
		} else {
			SharedWindowClientHandler.requestWindowUnregister(toplevel.getHandle());
		}
		source.sendFeedback(Component.literal("§a✔ Unshared: §f" + getWindowDisplayName(toplevel) + "§r"));
		return 1;
	}

	private static int setShareQuality(CommandContext<FabricClientCommandSource> context) {
		FabricClientCommandSource source = context.getSource();
		WaylandCraft wlc = WaylandCraft.instance;
		if(wlc == null || wlc.windowShareManager == null) {
			source.sendError(Component.literal("§c✘ WaylandCraft not initialized§r"));
			return 0;
		}

		String handleStr = StringArgumentType.getString(context, "handle");
		WLCToplevel toplevel = findToplevelByHandle(source, handleStr);
		if(toplevel == null) return 0;

		long handle = toplevel.getHandle();
		float scale = FloatArgumentType.getFloat(context, "scale");
		float quality = FloatArgumentType.getFloat(context, "quality");
		int fps = IntegerArgumentType.getInteger(context, "fps");

		ImageCapture.CaptureConfig config = new ImageCapture.CaptureConfig(scale, quality, fps);
		wlc.windowShareManager.setPerWindowConfig(handle, config);

		source.sendFeedback(Component.literal("§a✔ Quality set for §f" + getWindowDisplayName(toplevel) + "§r"));
		source.sendFeedback(Component.literal(" §7Scale: §e" + scale + "§7 Quality: §e" + quality + "§7 FPS: §e" + (fps == 0 ? "unlimited" : String.valueOf(fps)) + "§r"));
		return 1;
	}

	private static int resetShareQuality(CommandContext<FabricClientCommandSource> context) {
		FabricClientCommandSource source = context.getSource();
		WaylandCraft wlc = WaylandCraft.instance;
		if(wlc == null || wlc.windowShareManager == null) {
			source.sendError(Component.literal("§c✘ WaylandCraft not initialized§r"));
			return 0;
		}

		String handleStr = StringArgumentType.getString(context, "handle");
		WLCToplevel toplevel = findToplevelByHandle(source, handleStr);
		if(toplevel == null) return 0;

		long handle = toplevel.getHandle();
		wlc.windowShareManager.clearPerWindowConfig(handle);

		source.sendFeedback(Component.literal("§a✔ Share config reset for §f" + getWindowDisplayName(toplevel) + "§r (using global config)"));
		return 1;
	}

	private static int setShareConfig(CommandContext<FabricClientCommandSource> context) {
		FabricClientCommandSource source = context.getSource();
		WaylandCraft wlc = WaylandCraft.instance;
		if(wlc == null || wlc.windowShareManager == null) {
			source.sendError(Component.literal("§c✘ WaylandCraft not initialized§r"));
			return 0;
		}

		String handleStr = StringArgumentType.getString(context, "handle");
		WLCToplevel toplevel = findToplevelByHandle(source, handleStr);
		if(toplevel == null) return 0;

		String param = StringArgumentType.getString(context, "param").toLowerCase();
		String value = StringArgumentType.getString(context, "value").toLowerCase();

		// 获取当前配置（如果没有则创建默认）
		WindowShareManager.ShareState state = wlc.windowShareManager.getShareState(toplevel.getHandle());
		ImageCapture.CaptureConfig config = state != null && state.perWindowConfig != null 
			? state.perWindowConfig 
			: ImageCapture.CaptureConfig.balanced();

		try {
			switch(param) {
				case "scale" -> config.scale = Float.parseFloat(value);
				case "quality" -> config.quality = Float.parseFloat(value);
				case "fps" -> {
					int fps = Integer.parseInt(value);
					if(fps < 0 || fps > 240) {
						source.sendError(Component.literal("§c✘ FPS must be 0 (unlimited) or 1-240§r"));
						return 0;
					}
					config.maxFps = fps;
				}
				case "diff" -> config.diffUpdate = Boolean.parseBoolean(value);
				case "bitrate" -> config.maxBitrate = Integer.parseInt(value);
				case "buffer" -> config.frameBuffer = Integer.parseInt(value);
				case "latency" -> config.latencyComp = Integer.parseInt(value);
				case "prediction" -> config.prediction = Boolean.parseBoolean(value);
				case "compression" -> config.compression = value;
				case "diffThreshold" -> config.diffThreshold = Float.parseFloat(value);
				default -> {
					source.sendError(Component.literal("§c✘ Unknown parameter: §f" + param + "§r"));
					source.sendFeedback(Component.literal(" §7Available: scale, quality, fps, diff, bitrate, buffer, latency, prediction, compression, diffThreshold§r"));
					return 0;
				}
			}
			wlc.windowShareManager.setPerWindowConfig(toplevel.getHandle(), config);
			source.sendFeedback(Component.literal("§a✔ §f" + param + "§r = §e" + value + "§r for §f" + getWindowDisplayName(toplevel) + "§r"));
		} catch(NumberFormatException e) {
			source.sendError(Component.literal("§c✘ Invalid value: §f" + value + "§r"));
			return 0;
		}
		return 1;
	}

	private static int applySharePreset(CommandContext<FabricClientCommandSource> context) {
		FabricClientCommandSource source = context.getSource();
		WaylandCraft wlc = WaylandCraft.instance;
		if(wlc == null || wlc.windowShareManager == null) {
			source.sendError(Component.literal("§c✘ WaylandCraft not initialized§r"));
			return 0;
		}

		String handleStr = StringArgumentType.getString(context, "handle");
		WLCToplevel toplevel = findToplevelByHandle(source, handleStr);
		if(toplevel == null) return 0;

		String preset = StringArgumentType.getString(context, "preset").toLowerCase();
		ImageCapture.CaptureConfig config;

		switch(preset) {
			case "performance" -> config = ImageCapture.CaptureConfig.highPerformance();
			case "quality" -> config = ImageCapture.CaptureConfig.highQuality();
			case "balanced" -> config = ImageCapture.CaptureConfig.balanced();
			case "lowlatency" -> config = ImageCapture.CaptureConfig.lowLatency();
			default -> {
				source.sendError(Component.literal("§c✘ Unknown preset: §f" + preset + "§r"));
				source.sendFeedback(Component.literal(" §7Available: performance, quality, balanced, lowlatency§r"));
				return 0;
			}
		}

		wlc.windowShareManager.setPerWindowConfig(toplevel.getHandle(), config);
		source.sendFeedback(Component.literal("§a✔ Applied preset §e" + preset + "§r to §f" + getWindowDisplayName(toplevel) + "§r"));
		source.sendFeedback(Component.literal(" §7" + config.getSummary() + "§r"));
		return 1;
	}

	private static int showShareConfig(CommandContext<FabricClientCommandSource> context) {
		FabricClientCommandSource source = context.getSource();
		WaylandCraft wlc = WaylandCraft.instance;
		if(wlc == null || wlc.windowShareManager == null) {
			source.sendError(Component.literal("§c✘ WaylandCraft not initialized§r"));
			return 0;
		}

		String handleStr = StringArgumentType.getString(context, "handle");
		WLCToplevel toplevel = findToplevelByHandle(source, handleStr);
		if(toplevel == null) return 0;

		WindowShareManager.ShareState state = wlc.windowShareManager.getShareState(toplevel.getHandle());
		ImageCapture.CaptureConfig config = state != null && state.perWindowConfig != null 
			? state.perWindowConfig 
			: null;

		source.sendFeedback(Component.literal("§6▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬"));
		source.sendFeedback(Component.literal("§6 §lWaylandCraft §r§7 Share Config: §f" + getWindowDisplayName(toplevel) + "§r"));
		source.sendFeedback(Component.literal("§6▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬"));

		if(config != null) {
			source.sendFeedback(Component.literal(" §7Scale: §e" + config.scale + "§r"));
			source.sendFeedback(Component.literal(" §7Quality: §e" + config.quality + "§r"));
			source.sendFeedback(Component.literal(" §7FPS: §e" + (config.maxFps == 0 ? "unlimited" : String.valueOf(config.maxFps)) + "§r"));
			source.sendFeedback(Component.literal(" §7Diff Update: §e" + config.diffUpdate + "§r"));
			source.sendFeedback(Component.literal(" §7Bitrate: §e" + (config.maxBitrate > 0 ? config.maxBitrate + "kbps" : "unlimited") + "§r"));
			source.sendFeedback(Component.literal(" §7Buffer: §e" + config.frameBuffer + " frames§r"));
			source.sendFeedback(Component.literal(" §7Latency Comp: §e" + config.latencyComp + "ms§r"));
			source.sendFeedback(Component.literal(" §7Prediction: §e" + config.prediction + "§r"));
			source.sendFeedback(Component.literal(" §7Compression: §e" + config.compression + "§r"));
			source.sendFeedback(Component.literal(" §7Diff Threshold: §e" + String.format("%.3f", config.diffThreshold) + "§r"));
		} else {
			source.sendFeedback(Component.literal(" §7Using global config§r"));
		}

		source.sendFeedback(Component.literal("§6▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬"));
		source.sendFeedback(Component.literal(" §7Presets: §eperformance§7, §equality§7, §ebalanced§7, §elowlatency§r"));
		source.sendFeedback(Component.literal(" §7Use §e/wl share config <handle> <param> <value>§7 to set§r"));
		source.sendFeedback(Component.literal(" §7Use §e/wl share reset <handle>§7 to restore global defaults§r"));
		return 1;
	}

	/**
	 * 设置共享窗口的捕获目标分辨率
	 * /wl share resolution <handle> <width> <height>
	 */
	private static int setShareResolution(CommandContext<FabricClientCommandSource> context) {
		FabricClientCommandSource source = context.getSource();
		WaylandCraft wlc = WaylandCraft.instance;
		if(wlc == null || wlc.windowShareManager == null) {
			source.sendError(Component.literal("§c✘ WaylandCraft not initialized§r"));
			return 0;
		}

		String handleStr = StringArgumentType.getString(context, "handle");
		WLCToplevel toplevel = findToplevelByHandle(source, handleStr);
		if(toplevel == null) return 0;

		int targetW = IntegerArgumentType.getInteger(context, "width");
		int targetH = IntegerArgumentType.getInteger(context, "height");

		int srcW = toplevel.geometry.width();
		int srcH = toplevel.geometry.height();
		if(srcW <= 0 || srcH <= 0) {
			source.sendError(Component.literal("§c✘ Window has no geometry§r"));
			return 0;
		}

		float scale = Math.min(1.0f, Math.min((float)targetW / srcW, (float)targetH / srcH));
		scale = Math.max(0.1f, scale);

		ImageCapture.CaptureConfig config = new ImageCapture.CaptureConfig(scale, 0.7f, 20);
		wlc.windowShareManager.setPerWindowConfig(toplevel.getHandle(), config);

		int actualW = (int)(srcW * scale);
		int actualH = (int)(srcH * scale);

		source.sendFeedback(Component.literal("§a✔ Resolution set to §e" + actualW + "x" + actualH + "§a (scale=" + String.format("%.2f", scale) + ")§r"));
		return 1;
	}

	/**
	 * 显示共享窗口统计信息
	 * /wl share stats <handle>
	 */
	private static int showShareStats(CommandContext<FabricClientCommandSource> context) {
		FabricClientCommandSource source = context.getSource();
		WaylandCraft wlc = WaylandCraft.instance;
		if(wlc == null || wlc.windowShareManager == null) {
			source.sendError(Component.literal("§c✘ WaylandCraft not initialized§r"));
			return 0;
		}

		String handleStr = StringArgumentType.getString(context, "handle");
		WLCToplevel toplevel = findToplevelByHandle(source, handleStr);
		if(toplevel == null) return 0;

		WindowShareManager.ShareState state = wlc.windowShareManager.getShareState(toplevel.getHandle());
		if(state == null) {
			source.sendError(Component.literal("§c✘ Window §e" + handleStr + "§c is not being shared§r"));
			return 0;
		}

		long uptime = (System.currentTimeMillis() - state.startTime) / 1000;
		float avgFps = uptime > 0 ? (float)state.frameCount / uptime : 0;
		String avgSize = state.frameCount > 0 ? (state.totalBytes / state.frameCount / 1024) + "KB" : "N/A";

		source.sendFeedback(Component.literal("§6▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬"));
		source.sendFeedback(Component.literal("§6 §lWaylandCraft §r§7 Share Stats: §f" + getWindowDisplayName(toplevel) + "§r"));
		source.sendFeedback(Component.literal("§6▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬"));
		source.sendFeedback(Component.literal(" §7Frames: §e" + state.frameCount + "§7 (skipped: §e" + state.skippedFrames + "§7, rate-limited: §e" + state.rateLimitedFrames + "§7)§r"));
		source.sendFeedback(Component.literal(" §7Total: §e" + (state.totalBytes / 1024) + "KB§7 in §e" + uptime + "s§r"));
		source.sendFeedback(Component.literal(" §7Avg Frame: §e" + avgSize + "§7, Avg FPS: §e" + String.format("%.1f", avgFps) + "§r"));
		source.sendFeedback(Component.literal(" §7Current FPS: §e" + state.currentFps + "§7, Bitrate: §e" + state.currentBitrate + "kbps§r"));
		source.sendFeedback(Component.literal(" §7Adaptive FPS Factor: §e" + String.format("%.2f", wlc.windowShareManager.getAdaptiveFpsFactor()) + "§r"));
		source.sendFeedback(Component.literal(" §7Bandwidth Util: §e" + String.format("%.1f%%", wlc.windowShareManager.getBitrateUtilization() * 100) + "§r"));
		source.sendFeedback(Component.literal("§6▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬"));
		return 1;
	}

	// ===== X11 窗口共享命令（微信等 X11-only 应用） =====

	/** 默认使用 satellite X display（微信跑在上面）；获取不到时用 null（进程默认 DISPLAY） */
	private static String getSatelliteDisplayOrDefault() {
		WaylandCraft wlc = WaylandCraft.instance;
		if(wlc != null && wlc.bridge != null) {
			try {
				String d = wlc.bridge.getSatelliteDisplay();
				if(d != null && !d.isEmpty()) return d;
			} catch(Throwable ignored) {}
		}
		return null;
	}

	private static String getX11DisplayArg(CommandContext<FabricClientCommandSource> context, String fallback) {
		try {
			String d = StringArgumentType.getString(context, "display");
			if(d != null && !d.isEmpty()) return d;
		} catch(IllegalArgumentException ignored) {}
		return fallback;
	}

	/**
	 * /wl x11 list [display]
	 * 列出 X11 显示上的顶层窗口（satellite display 默认）
	 */
	private static int x11List(CommandContext<FabricClientCommandSource> context) {
		FabricClientCommandSource source = context.getSource();
		String display = getX11DisplayArg(context, getSatelliteDisplayOrDefault());

		java.util.List<dev.evvie.waylandcraft.utils.X11WindowLister.WindowInfo> windows =
			dev.evvie.waylandcraft.utils.X11WindowLister.getDesktopWindows(display);

		source.sendFeedback(Component.literal("§6▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬"));
		source.sendFeedback(Component.literal("§6 §lX11 Windows §r§7(display: §e" + (display != null ? display : "default") + "§7)§r"));
		source.sendFeedback(Component.literal("§6▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬"));

		if(windows.isEmpty()) {
			source.sendFeedback(Component.literal(" §7No X11 windows found (is satellite running?)§r"));
			source.sendFeedback(Component.literal(" §7Use §e/wl x11 list <display>§7 to check another display§r"));
			return 0;
		}

		int i = 1;
		for(dev.evvie.waylandcraft.utils.X11WindowLister.WindowInfo w : windows) {
			source.sendFeedback(Component.literal(" §e" + i + "§7. §f" + w.title + "§r §7[§e0x" + w.hash + "§7] pid=§e" + w.pid + "§7 app=§e" + (w.appId != null ? w.appId : "?") + "§r"));
			i++;
		}
		source.sendFeedback(Component.literal(" §7Use §e/wl x11 share <index>§7 to share§r"));
		source.sendFeedback(Component.literal("§6▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬"));
		return 1;
	}

	/**
	 * /wl x11 share <index> [display]
	 * 共享列表中的第 index 个 X11 窗口
	 */
	private static int x11Share(CommandContext<FabricClientCommandSource> context) {
		FabricClientCommandSource source = context.getSource();
		WaylandCraft wlc = WaylandCraft.instance;
		if(wlc == null || wlc.windowShareManager == null) {
			source.sendError(Component.literal("§c✘ WaylandCraft not initialized§r"));
			return 0;
		}

		int index = IntegerArgumentType.getInteger(context, "index");
		String display = getX11DisplayArg(context, getSatelliteDisplayOrDefault());
		String targetPlayer = null;
		try {
			String p = StringArgumentType.getString(context, "player");
			if(p != null && !p.isBlank()) targetPlayer = p;
		} catch(IllegalArgumentException ignored) {}

		java.util.List<dev.evvie.waylandcraft.utils.X11WindowLister.WindowInfo> windows =
			dev.evvie.waylandcraft.utils.X11WindowLister.getDesktopWindows(display);
		if(index < 1 || index > windows.size()) {
			source.sendError(Component.literal("§c✘ Index out of range (1-" + windows.size() + ")§r"));
			return 0;
		}

		dev.evvie.waylandcraft.utils.X11WindowLister.WindowInfo info = windows.get(index - 1);
		long xid;
		try {
			xid = Long.parseUnsignedLong(info.hash, 16);
		} catch(NumberFormatException e) {
			source.sendError(Component.literal("§c✘ Invalid window id: " + info.hash + "§r"));
			return 0;
		}

		boolean ok = wlc.windowShareManager.startX11Sharing(xid, info.title, display, info.appId, info.pid, targetPlayer);
		if(ok) {
			String mode = targetPlayer != null ? "§a → §f" + targetPlayer : "§a → §fall";
			source.sendFeedback(Component.literal("§a✔ Sharing X11 window §f" + info.title + "§a (§e0x" + info.hash + "§a)" + mode + "§r"));
			source.sendFeedback(Component.literal(" §7Remote players can see it in world (origin). Audio follows window PID §e" + info.pid + "§7 if available§r"));
		} else {
			source.sendError(Component.literal("§c✘ Failed to share X11 window (already shared or inaccessible?)§r"));
		}
		return ok ? 1 : 0;
	}

	/**
	 * /wl x11 stop <handle>
	 * 停止共享 X11 窗口
	 */
	private static int x11Stop(CommandContext<FabricClientCommandSource> context) {
		FabricClientCommandSource source = context.getSource();
		WaylandCraft wlc = WaylandCraft.instance;
		if(wlc == null || wlc.windowShareManager == null) {
			source.sendError(Component.literal("§c✘ WaylandCraft not initialized§r"));
			return 0;
		}

		String handleStr = StringArgumentType.getString(context, "handle");
		long xid = parseWindowHandle(handleStr);
		if(xid < 0) {
			source.sendError(Component.literal("§c✘ Invalid handle: " + handleStr + "§r"));
			return 0;
		}

		WindowShareManager.ShareState state = wlc.windowShareManager.getShareState(xid);
		if(state == null || state.source != WindowShareManager.ShareState.Source.X11) {
			source.sendError(Component.literal("§c✘ 0x" + Long.toHexString(xid) + " is not an actively shared X11 window§r"));
			return 0;
		}

		wlc.windowShareManager.stopSharing(xid);
		source.sendFeedback(Component.literal("§a✔ Stopped sharing X11 window §f" + state.windowTitle + "§r"));
		return 1;
	}

	// ===== 权限命令 =====

	private static int permList(CommandContext<FabricClientCommandSource> context) {
		ClientPlayNetworking.send(new PermissionCommandPayload(
			PermissionCommandPayload.ACTION_LIST, "", (byte) 0));
		return 1;
	}

	private static int permDefault(CommandContext<FabricClientCommandSource> context) {
		String permStr = StringArgumentType.getString(context, "permission").toUpperCase();
		WindowPermission perm = parsePerm(permStr, context.getSource());
		if(perm == null) return 0;
		ClientPlayNetworking.send(new PermissionCommandPayload(
			PermissionCommandPayload.ACTION_SET_DEFAULT, "", (byte) perm.ordinal()));
		return 1;
	}

	private static int permAllow(CommandContext<FabricClientCommandSource> context) {
		String playerName = StringArgumentType.getString(context, "player");
		String permStr = StringArgumentType.getString(context, "permission").toUpperCase();
		WindowPermission perm = parsePerm(permStr, context.getSource());
		if(perm == null) return 0;
		ClientPlayNetworking.send(new PermissionCommandPayload(
			PermissionCommandPayload.ACTION_ALLOW, playerName, (byte) perm.ordinal()));
		return 1;
	}

	private static int permDeny(CommandContext<FabricClientCommandSource> context) {
		String playerName = StringArgumentType.getString(context, "player");
		ClientPlayNetworking.send(new PermissionCommandPayload(
			PermissionCommandPayload.ACTION_DENY, playerName, (byte) 0));
		return 1;
	}

	private static int permRemove(CommandContext<FabricClientCommandSource> context) {
		String playerName = StringArgumentType.getString(context, "player");
		ClientPlayNetworking.send(new PermissionCommandPayload(
			PermissionCommandPayload.ACTION_REMOVE, playerName, (byte) 0));
		return 1;
	}

	private static WindowPermission parsePerm(String permStr, FabricClientCommandSource source) {
		try {
			return WindowPermission.valueOf(permStr);
		} catch(IllegalArgumentException e) {
			source.sendError(Component.literal("§c✘ Invalid permission: " + permStr + " (NONE/VIEW/INTERACT/CONTROL)§r"));
			return null;
		}
	}

	// ===== ⑥ 全局状态摘要（/wl status）=====
	//
	// Rust StatusReport（status.log 的同一份数据）行式打进聊天 + Java 侧
	// 独有状态（serverHasMod、接收端 playout 缓冲、音频回放流）。
	// 排错入口从"翻 4 个文件"收敛为一条命令。
	private static int statusSummary(CommandContext<FabricClientCommandSource> context) {
		FabricClientCommandSource source = context.getSource();
		WaylandCraft wlc = WaylandCraft.instance;
		if(wlc == null) {
			source.sendError(Component.literal("§c✘ WaylandCraft not initialized§r"));
			return 0;
		}

		// Java 侧头行
		source.sendFeedback(Component.literal("§e§l— WaylandCraft status —§r"));
		source.sendFeedback(Component.literal("§7serverMod: §f" + (wlc.serverHasMod ? "installed" : "MISSING (local direct-display)")
			+ " §7| bridge: §f" + (wlc.bridge != null ? "up" : (wlc.isNativeDisabled() ? "disabled" : "down")) + "§r"));

		// ⑩ 显示链路诊断（缺陷 C 排错入口）：toplevel/mapped/display 三个计数一眼
		// 定位断点——native 有窗口但 Java 列表空=事件同步断；mapped=0 但 display>0=
		// attach 信号丢（已兜底）；mode 与 serverMod 不一致=探测/档位/覆盖在起作用。
		// adopted：本会话 spawn 且存活的进程树数——launch 后 adopted>0 而 toplevel=0
		// 即"交接给了会话外陈旧实例"的典型形态（fix/app-launcher-lifecycle）。
		WindowDisplayMode statusMode = wlc.effectiveDisplayMode();
		int statusToplevels = wlc.bridge != null ? wlc.bridge.getToplevels().length : 0;
		int statusMapped = wlc.bridge != null ? wlc.bridge.getMappedToplevels().length : 0;
		source.sendFeedback(Component.literal("§7mode: §f" + (statusMode == WindowDisplayMode.LOCAL_DIRECT ? "local-direct" : "item")
			+ " §7| localItems: §f" + wlc.effectiveLocalItems()
			+ " §7| toplevels: §f" + statusToplevels
			+ " §7mapped: §f" + statusMapped
			+ " §7displays: §f" + wlc.displays.size()
			+ " §7| adopted: §f" + wlc.appLifecycle.adoptedCount() + "§r"));

		// v1.4.2 观测面：verbose 档逐窗口诊断行。1.4.1 实测病灶是
		// "toplevels>0 但 mapped=0"（客户端建了窗口对象却从不提交第一帧），
		// 计数行无法区分是哪个窗口/哪一环。逐行给 handle+alive+mapped+pid+title：
		//   alive=1 mapped=0 → 握手断（配合同档注入的 WAYLAND_DEBUG 报文定位等待点）
		//   alive=0 → 客户端已断开（bridge 未回收的残条目）
		//   pid=0 → X11/satellite 窗口（非直连 wayland 客户端）
		if(dev.evvie.waylandcraft.utils.WcLogging.verbose() && wlc.bridge != null) {
			WLCToplevel[] allToplevels = wlc.bridge.getToplevels();
			int diagCap = Math.min(allToplevels.length, 12);
			for(int i = 0; i < diagCap; i++) {
				WLCToplevel t = allToplevels[i];
				boolean alive = t.isAlive();
				boolean mapped = alive && t.getSurfaceTree() != null && t.isMapped();
				source.sendFeedback(Component.literal("§7win §f0x" + Long.toHexString(t.getHandle())
					+ " §7alive: §f" + alive
					+ " §7mapped: §f" + mapped
					+ " §7pid: §f" + t.pid
					+ " §7title: §f" + (t.title == null ? "?" : t.title) + "§r"));
			}
			if(allToplevels.length > diagCap) {
				source.sendFeedback(Component.literal("§7… +" + (allToplevels.length - diagCap) + " more§r"));
			}
		}

		// ⑦ viewer 侧 playout 缓冲概览（无观众窗口时跳过）
		if(wlc.remoteWindowRenderer != null) {
			for(long h : dev.evvie.waylandcraft.network.SharedWindowClientHandler.getKnownWindowHandles()) {
				long bytes = wlc.remoteWindowRenderer.getBufferedBytes(h);
				int frames = wlc.remoteWindowRenderer.getBufferedFrames(h);
				if(bytes > 0 || frames > 0) {
					source.sendFeedback(Component.literal("§7buffer 0x" + Long.toHexString(h) + ": §f" + frames + " frames / " + (bytes / 1024) + " KB"));
				}
			}
		}

		// Rust 全子系统报告
		if(wlc.bridge == null) {
			source.sendFeedback(Component.literal("§7(native down — Rust report unavailable)§r"));
			return 1;
		}
		try {
			String raw = wlc.bridge.getStatusReport(Thread.currentThread().getName());
			if(raw == null || raw.isEmpty()) {
				source.sendFeedback(Component.literal("§c✘ empty status report§r"));
				return 0;
			}
			int brace = raw.indexOf('{');
			String json = brace >= 0 ? raw.substring(brace) : raw;
			com.google.gson.JsonObject root = com.google.gson.JsonParser.parseString(json).getAsJsonObject();
			source.sendFeedback(Component.literal("§7version: §f" + str(root, "version") + " §7native: §f" + str(root, "native_version") + " §7uptime: §f" + str(root, "uptime_s") + "s"));
			if(root.has("subsystems")) {
				for(Map.Entry<String, com.google.gson.JsonElement> e : root.getAsJsonObject("subsystems").entrySet()) {
					com.google.gson.JsonObject s = e.getValue().getAsJsonObject();
					String st = str(s, "state");
					String col = st.equalsIgnoreCase("ok") || st.equalsIgnoreCase("ready") ? "§a" : (st.equalsIgnoreCase("dead") || st.equalsIgnoreCase("error") || st.equalsIgnoreCase("fatal") ? "§c" : "§e");
					source.sendFeedback(Component.literal("§7" + e.getKey() + ": §r" + col + st + " §f" + str(s, "details")));
				}
			}
			if(root.has("errors")) {
				com.google.gson.JsonArray errs = root.getAsJsonArray("errors");
				if(errs.size() > 0) {
					source.sendFeedback(Component.literal("§c✘ errors(" + errs.size() + "): §f" + errs.toString()));
				}
			}
		} catch(Throwable t) {
			source.sendFeedback(Component.literal("§c✘ status report parse failed: §f" + t));
			return 0;
		}
		return 1;
	}

	private static String str(com.google.gson.JsonObject o, String key) {
		return o != null && o.has(key) ? o.get(key).getAsString() : "?";
	}

	// ===== 音频全链路状态 =====

	private static int audioStatus(CommandContext<FabricClientCommandSource> context) {
		FabricClientCommandSource source = context.getSource();
		WaylandCraft wlc = WaylandCraft.instance;
		if(wlc == null) {
			source.sendError(Component.literal("§c✘ WaylandCraft not initialized§r"));
			return 0;
		}

		source.sendFeedback(Component.literal("§6▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬"));
		source.sendFeedback(Component.literal("§6 §lAudio Pipeline Status §7(来源→捕获→接口→转发→播放)§r"));
		source.sendFeedback(Component.literal("§6▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬"));

		// 发送端
		if(wlc.audioCaptureManager != null) {
			for(String line : wlc.audioCaptureManager.getStatusSummary().split("\\n")) {
				source.sendFeedback(Component.literal(" §7" + line + "§r"));
			}
		} else {
			source.sendFeedback(Component.literal(" §7发送端: 未初始化§r"));
		}

		// 接收端
		if(wlc.audioPlaybackManager != null) {
			for(String line : wlc.audioPlaybackManager.getStatusSummary().split("\\n")) {
				source.sendFeedback(Component.literal(" §7" + line + "§r"));
			}
		} else {
			source.sendFeedback(Component.literal(" §7接收端: 未初始化§r"));
		}

		source.sendFeedback(Component.literal("§6▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬"));
		source.sendFeedback(Component.literal(" §7Rust 侧全链路日志文件: §ewaylandcraft-audio.log§r"));
		return 1;
	}

	// ===== 输入法故障链诊断（Rust 端 v0.11.0+ 已实现，Java 端 v0.12.4 接入）=====

	private static int imeDiagnostic(CommandContext<FabricClientCommandSource> context) {
		FabricClientCommandSource source = context.getSource();
		WaylandCraft wlc = WaylandCraft.instance;
		if(wlc == null) {
			source.sendError(Component.literal("§c✘ WaylandCraft not initialized§r"));
			return 0;
		}
		if(wlc.bridge == null) {
			source.sendError(Component.literal("§c✘ native bridge not available (Android/unsupported platform)§r"));
			return 0;
		}

		source.sendFeedback(Component.literal("§6▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬"));
		source.sendFeedback(Component.literal("§6 §lIME Diagnostic §7(Rust run_diagnostic JSON)§r"));
		source.sendFeedback(Component.literal("§6▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬▬"));

		String json = wlc.bridge.runImeDiagnostic();
		if(json == null) {
			source.sendFeedback(Component.literal(" §crunImeDiagnostic returned null (native unavailable or instance==0)§r"));
			return 0;
		}
		if(json.isEmpty()) {
			source.sendFeedback(Component.literal(" §a[OK] 全部 [PASS] — IME 链路无故障§r"));
		} else {
			for(String line : json.split("\\n")) {
				source.sendFeedback(Component.literal(" §7" + line + "§r"));
			}
		}
		source.sendFeedback(Component.literal(" §7Rust 侧全链路日志文件: §ewaylandcraft-ime.log§r"));
		return 1;
	}

	// ===== v0.14 嵌套输入法守护进程 /wl ime nested [status|start|stop] =====

	/**
	 * 路由到 Rust NestedIme（ime/nested_daemon.rs）：status 回报
	 * mode/phase/kind/pid/im2/grab/vk 一行；start/stop 手动复位/停手。
	 * native 不可用（bridge null / imeNested 返回 null）如实报错，不假成功。
	 */
	private static int imeNested(CommandContext<FabricClientCommandSource> context, String sub) {
		FabricClientCommandSource source = context.getSource();
		WaylandCraft wlc = WaylandCraft.instance;
		if(wlc == null || wlc.bridge == null) {
			source.sendError(Component.literal("§c✘ native bridge 不可用（平台不支持 / native 未加载）§r"));
			return 0;
		}
		String reply = wlc.bridge.imeNested(sub);
		if(reply == null) {
			source.sendError(Component.literal("§c✘ imeNested(" + sub + ") 无响应（旧 .so 缺符号或 instance==0）§r"));
			return 0;
		}
		source.sendFeedback(Component.literal("§6▬▬▬ nested IM §7(" + sub + ")§6 ▬▬▬"));
		for(String line : reply.split("\\n")) {
			source.sendFeedback(Component.literal(" §7" + line + "§r"));
		}
		return 1;
	}

	// ===== /wl ime info —— IME 透明度总览（Rust ime_info，纯读） =====

	/**
	 * 一次给出：nested daemon 裁决、种子引擎列表、会话/路由原料、
	 * 候选窗采集/交付统计（frames/deliveries/epoch/delivered/可见性五门）、
	 * 引擎工作态。sync8 复盘："候选窗不显示"零日志可查——这行命令 +
	 * latest.log 的 [ime][overlay] 五元组就是标准排查入口。
	 */
	private static int imeInfo(CommandContext<FabricClientCommandSource> context) {
		FabricClientCommandSource source = context.getSource();
		WaylandCraft wlc = WaylandCraft.instance;
		if(wlc == null || wlc.bridge == null) {
			source.sendError(Component.literal("§c✘ native bridge 不可用（平台不支持 / native 未加载）§r"));
			return 0;
		}
		String reply;
		try {
			reply = wlc.bridge.imeInfo();
		} catch(UnsatisfiedLinkError | RuntimeException t) {
			source.sendError(Component.literal("§c✘ imeInfo 不可用（旧 .so 缺符号）: §f" + t));
			return 0;
		}
		if(reply == null || reply.isEmpty()) {
			source.sendError(Component.literal("§c✘ imeInfo 空响应（instance==0 / native 未初始化）§r"));
			return 0;
		}
		source.sendFeedback(Component.literal("§6▬▬▬ IME info §6▬▬▬"));
		for(String line : reply.split("\\n")) {
			if(line.isEmpty()) continue;
			source.sendFeedback(Component.literal(" §7" + line + "§r"));
		}
		// sync14 世界形态（Java 半程）：锚定模式 gui/world/none + 目标窗口 +
		// 候选 rect + 原始 ti3 光标矩形。native 行给"帧到哪了"，本行给"显示在哪"。
		source.sendFeedback(Component.literal(" §7"
				+ dev.evvie.waylandcraft.ime.ImeCandidateWorld.describe() + "§r"));
		// 内置候选面板（结构化文本通道）Java 半程：形态/预编辑/候选/页码。
		source.sendFeedback(Component.literal(" §7"
				+ dev.evvie.waylandcraft.ime.ImeBuiltinPanel.describe() + "§r"));
		return 1;
	}

	// ===== /wl ime source <auto|fcitx5|builtin> —— 内置/fcitx5 来源选择 =====

	/**
	 * CLI 分支带校验：仅接受三档；写 settings（持久化 + responder 即时下发
	 * native）并回显 Rust 生效裁决（source/effective/内置简报）。持久化经
	 * settingsManager，重启后仍生效。
	 */
	private static int imeSourceSet(CommandContext<FabricClientCommandSource> context) {
		FabricClientCommandSource source = context.getSource();
		WaylandCraft wlc = WaylandCraft.instance;
		if(wlc == null || wlc.bridge == null) {
			source.sendError(Component.literal("§c✘ native bridge 不可用（平台不支持 / native 未加载）§r"));
			return 0;
		}
		String mode = StringArgumentType.getString(context, "mode").trim().toLowerCase();
		if(!mode.equals("auto") && !mode.equals("fcitx5") && !mode.equals("builtin")) {
			source.sendError(Component.literal("§c✘ imeSource 只能是 auto|fcitx5|builtin（当前: " + mode + "）§r"));
			return 0;
		}
		wlc.settingsManager.setStringSetting(WaylandCraftSettings.IME_SOURCE, mode);
		String reply = wlc.bridge.imeSourceCommand(mode);
		if(reply == null) {
			source.sendError(Component.literal("§c✘ imeSourceCommand 无响应（旧 .so 缺符号）§r"));
			return 0;
		}
		source.sendFeedback(Component.literal("§6▬▬▬ IME source §6▬▬▬"));
		for(String line : reply.split("\n")) {
			if(!line.isEmpty()) source.sendFeedback(Component.literal(" §7" + line + "§r"));
		}
		return 1;
	}

	// ===== /wl ime eng —— 引擎清单 =====

	private static int imeEng(CommandContext<FabricClientCommandSource> context) {
		FabricClientCommandSource source = context.getSource();
		WaylandCraft wlc = WaylandCraft.instance;
		if(wlc == null || wlc.bridge == null) {
			source.sendError(Component.literal("§c✘ native bridge 不可用（平台不支持 / native 未加载）§r"));
			return 0;
		}
		String reply = wlc.bridge.imeEngList();
		if(reply == null) {
			source.sendError(Component.literal("§c✘ imeEngList 无响应（旧 .so 缺符号或 instance==0）§r"));
			return 0;
		}
		source.sendFeedback(Component.literal("§6▬▬▬ IME engines §6▬▬▬"));
		for(String line : reply.split("\n")) {
			if(!line.isEmpty()) source.sendFeedback(Component.literal(" §7" + line + "§r"));
		}
		return 1;
	}
}
