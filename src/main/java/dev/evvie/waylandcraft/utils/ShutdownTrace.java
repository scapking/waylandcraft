package dev.evvie.waylandcraft.utils;

import dev.evvie.waylandcraft.WaylandCraftCommon;

/**
 * 退出链分阶段留痕（v1.6.1，用户报障#3/#5）。
 *
 * <p>背景：真机 v1.6.0 两次"戛然而止"——S2 普通按键中间进程消失、S3 ESC 退出
 * 死在 {@code Finalizing world map session / RemoteWindowRenderer cleared}
 * 之后——两处共同点：<b>无 Java 异常、无 crash report、无 hs_err 文件</b>，
 * 即信号级杀死（与 OOM killer 最相容；VM 退出尾段的 native 崩溃也不写 hs_err）。
 * 现有日志到 teardown 中段就断了，看不到停在哪一级。</p>
 *
 * <p>约定：自有 teardown 链每一级完成时打一行
 * {@code [shutdown] stage=N <描述>}（INFO 级——这正是用来定位死亡点的，
 * 不受 verbose 门控制）。stage 编号按链段分带：</p>
 * <ul>
 * <li>1x — {@code WaylandCraft.onClientDisconnect}（mod 本地主链：落盘/清窗/解绑/收养树）；</li>
 * <li>2x — {@code SharedWindowClientHandler} DISCONNECT（观众侧：渲染器状态/暂存音频/OpenAL）；</li>
 * <li>3x — {@code WindowShareManager.handleDisconnect}（owner 侧共享 teardown）；</li>
 * <li>4x — {@code RemoteWindowRenderer}（解码池 join / 纹理 GL 释放，主线程）；</li>
 * <li>9x — JVM shutdown hook（AppLifecycle 终行，打印 deepest stage）。</li>
 * </ul>
 *
 * <p>读法：latest.log 最后一行 {@code stage=NN} 即"最后完成级"，其下一级未出现
 * = 死亡区间；{@code stage=90}（hook 进入）都没出现而进程没了 = 外部杀死
 * （OOM killer/信号），配合 dmesg/OOM 证据裁决。重复断线重连时行会重复出现，
 * 属预期（每次断线都走同一条链）。</p>
 *
 * <p>线程安全：volatile int + 底层 LOGGER（同步）。</p>
 */
public final class ShutdownTrace {

	private static volatile int lastStage = -1;

	private ShutdownTrace() {}

	/** 记录并完成一级：latest.log 一行 {@code [shutdown] stage=N what}。 */
	public static void stage(int n, String what) {
		lastStage = n;
		WaylandCraftCommon.LOGGER.info("[shutdown] stage={} {}", n, what);
	}

	/** 已记录的最深 stage（-1=本会话从未进入 teardown）。shutdown hook 终行引用。 */
	public static int last() {
		return lastStage;
	}
}
