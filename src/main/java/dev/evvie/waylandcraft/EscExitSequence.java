package dev.evvie.waylandcraft;

import java.util.function.LongSupplier;

/**
 * v1.6.4/v1.6.5/v1.6.19 ESC 连续按 N 次退出键盘捕获的纯 Java 状态机（零 MC/GLFW 运行时依赖）。
 *
 * <p>用户需求：VSCode 里按 ESC 做取消/关菜单时不应立即退出捕获；改为
 * <b>连续按 N 次 ESC 才解绑</b>，并在左下角 HUD 显示当前进度（n/N）。
 * v1.6.19 起 G 模式默认 3 次（{@link #DEFAULT_PRESSES}=3；J 模式固定单次 ESC 由调用方直接处理）；
 * 范围 2..20 可配置，持久化设置键 {@code escExitPresses}，CLI {@code /wl escpress <2-20>} 即时生效。
 *
 * <p>行为契约（与 {@link WaylandCraft#onKeyPress} 的 ESC 分支一致）：
 * <ul>
 *   <li>捕获态（{@code active=true}）下 ESC 的 press/release/repeat 都被本地消费
 *       （{@code consumed=true}），由调用方照常转发给当前窗口（press/release 配对）；
 *       只有 press 计数，REPEAT 不计数。</li>
 *   <li>相邻两次 ESC press 间隔 &le; {@link #ESC_EXIT_TIMEOUT_MS}（默认 1500ms，
 *       可注入）才算连续；超过则序列重置，本次 press 从 1 重新计数。边界值 1500ms
 *       仍算连续（严格大于才重置）。</li>
 *   <li>任何其他键的 press/repeat 重置序列。</li>
 *   <li>第 N 次 ESC press 返回 {@code exitTriggered=true}（同时 {@code consumed=true}），
 *       内部计数清零并记录一笔「退出后的 ESC release 待消费」——即便调用方随后把
 *       捕获态切到 NONE（{@link #setCaptureActive(boolean)}），紧随其后的那次 ESC
 *       release/repeat 仍按已消费处理，绝不漏给游戏菜单或 hover 的共享窗口。</li>
 *   <li>进入捕获清空序列与遗留 pending；解除捕获清空序列但保留 pending（供上述
 *       退出 release 消费）。超时到期后 {@link #progress(long)} 自然返回 0。</li>
 *   <li>非捕获态（NONE）且无 pending：ESC 事件一律 {@code consumed=false}，
 *       不介入原版 ESC / 共享 hover 语义。</li>
 *   <li>{@link #setRequiredPresses(int)} 同步新次数（越界 clamp 到 2..20）并清空
 *       当前计数（捕获中已积累的进度重置，下一轮按新 total 计数）。</li>
 * </ul>
 *
 * <p>时钟通过 {@link LongSupplier} 注入（测试可控）；{@link #onKey(int, boolean, boolean, long)}
 * 也允许显式传 now，纯函数式便于单测。
 */
public final class EscExitSequence {

	/** 连续 ESC press 默认达到该次数触发退出 G 捕获（v1.6.5：8 → 4；v1.6.19：4 → 3；J 固定 1 次）。 */
	public static final int DEFAULT_PRESSES = 3;

	/** 可配置次数下限 / 上限。 */
	public static final int MIN_PRESSES = 2;
	public static final int MAX_PRESSES = 20;

	/** 旧默认常量别名（保留兼容；实际次数由实例 {@link #requiredPresses()} 决定）。 */
	public static final int REQUIRED_PRESSES = DEFAULT_PRESSES;

	/** 连续判定窗口：相邻两次 ESC press 间隔 &le; 该值视为连续。 */
	public static final long ESC_EXIT_TIMEOUT_MS = 1500L;

	/** 与 GLFW action 常量数值一致（避免纯类依赖 GLFW）：0=release, 1=press, 2=repeat。 */
	public static final int ACTION_RELEASE = 0;
	public static final int ACTION_PRESS = 1;
	public static final int ACTION_REPEAT = 2;

	/** 纯函数：把请求次数钳制到 [MIN_PRESSES, MAX_PRESSES]。 */
	public static int clampRequiredPresses(int value) {
		if(value < MIN_PRESSES) return MIN_PRESSES;
		if(value > MAX_PRESSES) return MAX_PRESSES;
		return value;
	}

	/**
	 * 一次按键事件的状态机输出。
	 *
	 * @param consumed      是否已被本状态机消费（捕获中 ESC，或退出后的待消费 ESC release/repeat）
	 * @param count         事件处理后的当前进度计数（1..N-1；0=无进度/已退出）
	 * @param exitTriggered 本次事件是否达到第 N 次并触发退出捕获
	 */
	public record Result(boolean consumed, int count, boolean exitTriggered) {
		private static Result ignored(int count) {
			return new Result(false, count, false);
		}
	}

	private final long timeoutMs;
	private final LongSupplier clock;

	private int requiredPresses;
	private boolean active;
	private int count;
	private long lastPressAtMs;
	private boolean pendingExitRelease;

	public EscExitSequence() {
		this(ESC_EXIT_TIMEOUT_MS, System::currentTimeMillis, DEFAULT_PRESSES);
	}

	public EscExitSequence(int requiredPresses) {
		this(ESC_EXIT_TIMEOUT_MS, System::currentTimeMillis, requiredPresses);
	}

	public EscExitSequence(long timeoutMs, LongSupplier clock) {
		this(timeoutMs, clock, DEFAULT_PRESSES);
	}

	public EscExitSequence(long timeoutMs, LongSupplier clock, int requiredPresses) {
		if(timeoutMs < 0) throw new IllegalArgumentException("timeoutMs < 0");
		this.timeoutMs = timeoutMs;
		this.clock = clock != null ? clock : System::currentTimeMillis;
		this.requiredPresses = clampRequiredPresses(requiredPresses);
	}

	public long timeoutMs() {
		return timeoutMs;
	}

	/** 当前生效的连续 ESC 次数（2..20）。 */
	public int requiredPresses() {
		return requiredPresses;
	}

	/**
	 * 同步连续 ESC 次数（越界 clamp 到 2..20）并清空当前序列计数
	 * （捕获中已积累的进度立即重置；active / pending 不变）。
	 */
	public void setRequiredPresses(int requiredPresses) {
		this.requiredPresses = clampRequiredPresses(requiredPresses);
		clearCount();
	}

	/** {@link #setRequiredPresses(int)} 的别名：按新 total 重置序列。 */
	public void reset(int totalRequiredPresses) {
		setRequiredPresses(totalRequiredPresses);
	}

	public boolean isCaptureActive() {
		return active;
	}

	/** 是否有「第 N 次触发退出」的 ESC press 仍在等待其配对 release 被消费。 */
	public boolean hasPendingExitRelease() {
		return pendingExitRelease;
	}

	/**
	 * 与键盘捕获模式同步（由 WaylandCraft 的进入/解除捕获路径与 onKeyPress 入口调用）。
	 *
	 * <ul>
	 *   <li>进入捕获（false→true）：清空计数与遗留 pending（全新序列）。</li>
	 *   <li>解除捕获（true→false）：清空计数，但<b>保留</b> pending——第 N 次 press
	 *       触发退出时 disableKeyboardCapture() 会把 active 置 false，紧随其后的
	 *       release 仍必须被消费，不能泄漏。</li>
	 * </ul>
	 */
	public void setCaptureActive(boolean active) {
		if(this.active == active) return;
		this.active = active;
		this.count = 0;
		this.lastPressAtMs = 0L;
		if(active) {
			this.pendingExitRelease = false;
		}
	}

	/** 使用注入时钟处理按键事件。 */
	public Result onKey(int action, boolean isEsc, boolean isOtherKey) {
		return onKey(action, isEsc, isOtherKey, clock.getAsLong());
	}

	/**
	 * 状态机步进（纯输入输出，可在单测直打）。
	 *
	 * @param action     0=release / 1=press / 2=repeat
	 * @param isEsc      是否为 GLFW_KEY_ESCAPE
	 * @param isOtherKey 是否为非 ESC 的其他键（仅 isEsc=false 时有效）
	 * @param nowMs      当前时钟毫秒
	 */
	public Result onKey(int action, boolean isEsc, boolean isOtherKey, long nowMs) {
		if(!isEsc) {
			if(active && isOtherKey && (action == ACTION_PRESS || action == ACTION_REPEAT)) {
				count = 0;
				lastPressAtMs = 0L;
			}
			return Result.ignored(progress(nowMs));
		}

		switch(action) {
			case ACTION_PRESS -> {
				if(!active) {
					// 非捕获态不介入；新 press 也说明上一轮退出 release 已丢失，
					// 清掉 pending，让本次 ESC 按原版语义打开游戏菜单/转发 hover。
					pendingExitRelease = false;
					return Result.ignored(0);
				}
				// 新 press 永远取代遗留 pending（正常情况 pending 已被配对 release 清掉）。
				pendingExitRelease = false;
				normalizeTimeout(nowMs);
				count++;
				if(count >= requiredPresses) {
					count = 0;
					lastPressAtMs = 0L;
					pendingExitRelease = true;
					return new Result(true, 0, true);
				}
				lastPressAtMs = nowMs;
				return new Result(true, count, false);
			}
			case ACTION_REPEAT -> {
				if(active) {
					normalizeTimeout(nowMs);
					return new Result(true, count, false);
				}
				if(pendingExitRelease) {
					// 第 N 次 press 后仍按住 ESC 产生的 repeat：吞掉，不漏给菜单/共享 hover。
					return new Result(true, 0, false);
				}
				return Result.ignored(0);
			}
			case ACTION_RELEASE -> {
				if(pendingExitRelease) {
					pendingExitRelease = false;
					count = 0;
					lastPressAtMs = 0L;
					return new Result(true, 0, false);
				}
				if(active) {
					normalizeTimeout(nowMs);
					return new Result(true, count, false);
				}
				return Result.ignored(0);
			}
			default -> {
				return Result.ignored(progress(nowMs));
			}
		}
	}

	/** 使用注入时钟的当前进度（1..N-1；未计数或已超时=0）。 */
	public int progress() {
		return progress(clock.getAsLong());
	}

	/**
	 * 当前进度（HUD 读取）：仅捕获态、计数 1..N-1、且距上次 press 不超过超时窗口
	 * 时返回计数；否则 0（超时自然归零）。
	 */
	public int progress(long nowMs) {
		if(!active || count <= 0 || count >= requiredPresses) return 0;
		if(nowMs - lastPressAtMs > timeoutMs) return 0;
		return count;
	}

	private void normalizeTimeout(long nowMs) {
		if(count > 0 && nowMs - lastPressAtMs > timeoutMs) {
			count = 0;
			lastPressAtMs = 0L;
		}
	}

	/** 仅清空序列计数（不动 pending / active）——测试/诊断用。 */
	public void clearCount() {
		count = 0;
		lastPressAtMs = 0L;
	}
}
