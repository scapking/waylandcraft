package dev.evvie.waylandcraft.applaunch;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import org.jetbrains.annotations.Nullable;

import dev.evvie.waylandcraft.WaylandCraft;
import dev.evvie.waylandcraft.WaylandCraftCommon;
import dev.evvie.waylandcraft.applaunch.AutoLaunchResolver.Resolution;
import dev.evvie.waylandcraft.appsession.AppLifecycleLogic.Adopted;
import dev.evvie.waylandcraft.desktop.DesktopEntry;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;

/**
 * v1.6.7 任务3：进入世界后按配置自动依次启动应用（每个客户端进程只自动执行一次）。
 *
 * <p>触发条件：客户端在世界中（player/level 存在）、bridge 非 null（非 viewer-only）、
 * xdgManager 桌面条目加载完成；首次进入世界后延迟约 2.5s 开始，依次每隔约 1.2s
 * 启动一个解析成功的应用（复用 /wl launch 路径：陈旧实例清理 + execApp +
 * armLaunchWatch + 聊天反馈 {@code §e[auto-launch] ...}）。断线重连不重复自动启动。
 * 缺失应用仅在首次解析时日志/聊天提示一次。
 */
public final class AutoLaunchManager {

	static final long INITIAL_DELAY_MS = 2500;
	static final long BETWEEN_LAUNCHES_MS = 1200;

	private enum Phase { IDLE, WAITING_READY, LAUNCHING, DONE }

	private record LaunchItem(DesktopEntry entry, String token) {}

	private Phase phase = Phase.IDLE;
	/** 本进程已实际处理过自动启动（开始过序列/确认无配置），重连不再自动触发。 */
	private boolean completed = false;
	private long enteredWorldAtMs = -1;
	private long nextLaunchAtMs = 0;
	private final List<LaunchItem> pending = new ArrayList<>();
	private int nextIndex = 0;
	private String lastSummary = "未触发";

	/** 进入世界（WaylandCraft.onClientJoin）：未完成过则重新计时；已完成不重跑。 */
	public void onWorldJoin() {
		if(completed) return;
		phase = Phase.IDLE;
		enteredWorldAtMs = -1;
		pending.clear();
		nextIndex = 0;
	}

	/** 断开连接：停止本轮待发队列（已进入序列的进程仍视为已完成，重连不重跑）。 */
	public void onWorldDisconnect() {
		if(phase == Phase.LAUNCHING) {
			pending.clear();
			nextIndex = 0;
			phase = Phase.DONE;
		} else if(phase == Phase.WAITING_READY) {
			phase = Phase.IDLE;
			enteredWorldAtMs = -1;
		}
	}

	/** 客户端 tick（WaylandCraft.onClientTick 调用）。 */
	public void tick(@Nullable WaylandCraft wlc) {
		if(wlc == null) return;
		Minecraft mc = Minecraft.getInstance();
		if(mc == null || mc.player == null || mc.level == null) return; // 标题界面不运行
		if(wlc.bridge == null) return; // viewer-only / native 不可用
		long now = System.currentTimeMillis();

		if(phase == Phase.IDLE) {
			if(completed) return;
			// 从首次处于世界中（player/level 存在、bridge 可用）开始计时，~2.5s 后检查配置
			phase = Phase.WAITING_READY;
			enteredWorldAtMs = now;
			if(WcLoggingVerbose()) {
				WaylandCraftCommon.LOGGER.info("[auto-launch] 等待 {}ms 后检查自动启动配置", INITIAL_DELAY_MS);
			}
			return;
		}
		if(phase == Phase.WAITING_READY) {
			if(now - enteredWorldAtMs < INITIAL_DELAY_MS) return;
			// 配置解析需要桌面条目；若加载较慢则等到加载完成再触发（不重置计时）
			if(wlc.xdgManager == null || !wlc.xdgManager.isLoadComplete()) return;
			beginSequence(wlc, false);
			return;
		}
		if(phase == Phase.LAUNCHING) {
			if(now < nextLaunchAtMs) return;
			launchNext(wlc, now);
		}
	}

	/**
	 * /wl autolaunch run：立即按当前配置重新开始一次序列。
	 * @return 待启动应用数量；-1=未初始化/桌面条目未加载完成
	 */
	public int triggerNow(@Nullable WaylandCraft wlc) {
		if(wlc == null || wlc.bridge == null || wlc.xdgManager == null || !wlc.xdgManager.isLoadComplete()) {
			return -1;
		}
		return beginSequence(wlc, true);
	}

	private int beginSequence(WaylandCraft wlc, boolean manual) {
		List<String> tokens = AutoLaunchResolver.configuredTokens();
		List<DesktopEntry> entries = wlc.xdgManager != null ? wlc.xdgManager.entries() : List.of();
		List<Resolution> resolutions = AutoLaunchResolver.resolveAll(tokens, entries);
		pending.clear();
		nextIndex = 0;
		List<String> missing = new ArrayList<>();
		LinkedHashSet<String> seenAppIds = new LinkedHashSet<>();
		for(Resolution r : resolutions) {
			DesktopEntry e = r.entry();
			if(e == null) {
				missing.add(r.token());
				continue;
			}
			String key = e.appId == null ? "" : e.appId.toLowerCase(Locale.ROOT);
			if(seenAppIds.add(key)) pending.add(new LaunchItem(e, r.token()));
		}
		completed = true; // 无论配置为空/缺失/启动完成，本进程自动触发只处理一次
		lastSummary = "tokens=" + tokens.size() + " resolved=" + pending.size() + " missing=" + missing.size();

		if(!missing.isEmpty()) {
			String miss = String.join(", ", missing);
			// 缺失应用只记录一次（sequence 每进程仅自动执行一次；manual run 也会重新报告当前缺失）
			WaylandCraftCommon.LOGGER.info("[auto-launch] 未找到的应用（已跳过）: {}", miss);
			chat(wlc, "§e[auto-launch] 未找到: " + miss + "§r");
		}
		if(pending.isEmpty()) {
			phase = Phase.DONE;
			if(!tokens.isEmpty() || manual) {
				chat(wlc, "§e[auto-launch] 没有可启动的配置应用（tokens=" + tokens.size() + "）§r");
			}
			if(WcLoggingVerbose()) {
				WaylandCraftCommon.LOGGER.info("[auto-launch] 完成：无可启动应用（tokens={}）", tokens);
			}
			return 0;
		}
		phase = Phase.LAUNCHING;
		nextLaunchAtMs = System.currentTimeMillis();
		StringBuilder names = new StringBuilder();
		for(LaunchItem item : pending) {
			if(names.length() > 0) names.append(", ");
			names.append(item.entry().name != null ? item.entry().name : item.entry().appId);
		}
		chat(wlc, "§e[auto-launch] 开始依次启动 " + pending.size() + " 个应用: " + names + "§r");
		if(WcLoggingVerbose()) {
			WaylandCraftCommon.LOGGER.info("[auto-launch] 开始序列 manual={} 应用=[{}]", manual, names);
		}
		return pending.size();
	}

	private void launchNext(WaylandCraft wlc, long now) {
		if(nextIndex >= pending.size()) {
			phase = Phase.DONE;
			return;
		}
		LaunchItem item = pending.get(nextIndex++);
		launchOne(wlc, item);
		nextLaunchAtMs = now + BETWEEN_LAUNCHES_MS;
		if(nextIndex >= pending.size()) {
			phase = Phase.DONE;
			if(WcLoggingVerbose()) {
				WaylandCraftCommon.LOGGER.info("[auto-launch] 序列结束（{} 个）", pending.size());
			}
		}
	}

	private void launchOne(WaylandCraft wlc, LaunchItem item) {
		DesktopEntry entry = item.entry();
		String displayName = entry.name != null ? entry.name : entry.appId;
		if(wlc.bridge == null) return;
		try {
			// 与 /wl launch 同一路径：清理绑定死会话的陈旧实例 → execApp → 交接失败观察
			if(wlc.appLifecycle != null) {
				wlc.appLifecycle.cleanupStaleBeforeLaunch(entry.exec, entry.appId);
			}
			Set<Integer> adoptedBefore = new HashSet<>();
			if(wlc.appLifecycle != null) {
				for(Adopted a : wlc.appLifecycle.adopted()) adoptedBefore.add(a.pid());
			}
			WLCToplevelCount count = toplevelCount(wlc);
			boolean launched = wlc.bridge.execApp(entry.appId);
			if(launched) {
				if(wlc.appLifecycle != null) {
					wlc.appLifecycle.armLaunchWatch(displayName, adoptedBefore, count.count(), entry.exec, entry.appId);
				}
				chat(wlc, "§e[auto-launch] 已启动: " + displayName + "§r");
				if(WcLoggingVerbose()) {
					WaylandCraftCommon.LOGGER.info("[auto-launch] launched token={} appId={} name={}",
							item.token(), entry.appId, displayName);
				}
			} else {
				chat(wlc, "§e[auto-launch] 启动失败: " + displayName + "§r");
				WaylandCraftCommon.LOGGER.warn("[auto-launch] execApp failed token={} appId={}", item.token(), entry.appId);
			}
		} catch(Throwable t) {
			WaylandCraftCommon.LOGGER.warn("[auto-launch] 启动 {} 失败: {}", entry.appId, t.toString());
			chat(wlc, "§e[auto-launch] 启动失败: " + displayName + "§r");
		}
	}

	private record WLCToplevelCount(int count) {}

	private static WLCToplevelCount toplevelCount(WaylandCraft wlc) {
		try {
			var toplevels = wlc.bridge.getToplevels();
			return new WLCToplevelCount(toplevels != null ? toplevels.length : 0);
		} catch(Throwable t) {
			return new WLCToplevelCount(0);
		}
	}

	/** /wl autolaunch 状态行（配置源/token/解析结果/当前阶段）。 */
	public List<String> statusLines(@Nullable WaylandCraft wlc) {
		List<String> lines = new ArrayList<>();
		String raw = AutoLaunchResolver.readRawConfig();
		List<String> tokens = AutoLaunchResolver.parseTokens(raw);
		boolean loaded = wlc != null && wlc.xdgManager != null && wlc.xdgManager.isLoadComplete();
		List<DesktopEntry> entries = loaded ? wlc.xdgManager.entries() : List.of();
		lines.add("§e[auto-launch] §7配置源: §f" + (raw == null || raw.isBlank() ? "未设置" : raw)
				+ "§r §8(优先级 -D" + AutoLaunchResolver.PROPERTY + " > env " + AutoLaunchResolver.ENV
				+ " > " + AutoLaunchResolver.ARG_PREFIX + "=<list>)§r");
		lines.add(" §eTokens§7 (" + tokens.size() + "): §f" + (tokens.isEmpty() ? "无" : String.join(", ", tokens)));
		if(!loaded) {
			lines.add(" §7桌面条目尚未加载完成，解析结果暂不可用§r");
		} else if(tokens.isEmpty()) {
			lines.add(" §7未配置自动启动应用（示例：chrome,zcode,visual_studio_code,terminal）§r");
		} else {
			for(Resolution r : AutoLaunchResolver.resolveAll(tokens, entries)) {
				DesktopEntry e = r.entry();
				if(e != null) {
					lines.add(" §a✔ §f" + r.token() + "§r → §f" + (e.name != null ? e.name : e.appId)
							+ "§r §7[" + e.appId + "]§r");
				} else {
					lines.add(" §c✘ §f" + r.token() + "§r → §c未找到§r");
				}
			}
		}
		String phaseLabel = switch(phase) {
			case IDLE -> completed ? "已完成（不重跑）" : "尚未触发（进入世界后延迟 2.5s 检查）";
			case WAITING_READY -> "等待延迟到期";
			case LAUNCHING -> "启动中 (" + nextIndex + "/" + pending.size() + ")";
			case DONE -> "已完成";
		};
		lines.add(" §7状态: §f" + phaseLabel + "§r §8(" + lastSummary + ")§r");
		return lines;
	}

	private static boolean WcLoggingVerbose() {
		return dev.evvie.waylandcraft.utils.WcLogging.verbose();
	}

	private static void chat(WaylandCraft wlc, String text) {
		try {
			Minecraft mc = Minecraft.getInstance();
			if(mc != null) mc.getChatListener().handleSystemMessage(Component.literal(text), false);
		} catch(Throwable ignored) {
			// 聊天不可用（测试/无玩家）不影响启动逻辑
		}
	}
}
