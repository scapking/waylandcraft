package dev.evvie.waylandcraft;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.LongPredicate;

import org.jetbrains.annotations.Nullable;

import net.minecraft.world.phys.Vec3;

/**
 * v1.6.7 任务1：新窗口自动接管策略（纯逻辑，无 MC/bridge/GL 依赖，可单测）。
 *
 * <p>用户期望：所有新桌面窗口自动进入 Minecraft；有键盘/鼠标绑定时新窗口出现在
 * 当前绑定窗口位置并自动接管绑定（旧绑定入栈），用户按 Ctrl+方向键让新窗口
 * "离开"或新窗口关闭时旧绑定/核心自动恢复；没有绑定时新窗口接管核心窗口。
 *
 * <p>本类只维护显式接管栈与纯摆位公式，不直接触碰 native/渲染：
 * <ul>
 *   <li>{@link Entry}：{@code handle} 接管窗口句柄，{@code kind} BIND（键盘/鼠标
 *       绑定接管，布局槽位排除）或 CORE（核心窗口接管），{@code previousHandle}
 *       接管前的绑定/核心目标句柄（0=无）；</li>
 *   <li>{@link #push}/{@link #releaseTop}/{@link #onClosed}/{@link #reconcile}：
 *       嵌套压栈、释放栈顶、窗口关闭弹栈与失效条目清理（关闭时若 previous 已死
 *       沿栈链继续回退，仍无存活目标回 0 由调用方退回 hover/最近焦点）；</li>
 *   <li>{@link #chooseNewWindowPlacement}/{@link #placeAboveTarget}：新窗口
 *       摆位优先级与垂直上方堆叠位置纯函数。</li>
 * </ul>
 */
public final class WindowTakeoverPolicy {

	/** 接管类型：BIND=键盘/鼠标绑定接管（需排除布局自动槽位）；CORE=核心窗口接管。 */
	public enum Kind { BIND, CORE }

	/** 新窗口初始摆位优先级结果。 */
	public enum PlacementKind {
		/** 父窗已有显示：沿用 auto-child 摆位（above 垂直上方堆叠，0.40 格间距）。 */
		AUTO_CHILD,
		/** 本地键盘绑定激活且有存活绑定显示：垂直摆放在绑定窗口上方（0.40 格间距，枚举名沿用旧称）。 */
		BOUND_OVERLAY,
		/** 无绑定但存在核心显示：垂直摆放在核心窗口上方（0.40 格间距，枚举名沿用旧称）。 */
		CORE_OVERLAY,
		/** 无绑定无核心：默认摆位（布局中心/玩家面前）并成为核心。 */
		DEFAULT
	}

	/** 接管栈条目（不可变值对象）。 */
	public record Entry(long handle, Kind kind, long previousHandle) {}

	/** v1.6.10：新窗口直接替换的目标类型。 */
	public enum NewWindowTarget { BOUND, PARENT, CORE, NONE }

	/**
	 * v1.6.10 纯函数：新窗口（含子窗）直接替换目标选择。
	 * 键盘捕获且有存活绑定 → BOUND；否则子窗有父窗显示 → PARENT（主窗口）；
	 * 否则有核心 → CORE；都无 → NONE（首个窗口，默认摆位后成为核心）。
	 */
	public static NewWindowTarget chooseNewWindowTarget(boolean keyboardCaptureActive, boolean boundAlive,
			boolean autoChild, boolean parentHasDisplay, boolean coreExists) {
		if(keyboardCaptureActive && boundAlive) return NewWindowTarget.BOUND;
		if(autoChild && parentHasDisplay) return NewWindowTarget.PARENT;
		if(coreExists) return NewWindowTarget.CORE;
		return NewWindowTarget.NONE;
	}

	/**
	 * 弹栈结果。
	 * @param released     被移除/释放的条目
	 * @param restoreHandle 需要恢复的目标句柄；0=无存活目标（调用方退回 hover/最近焦点或清核心）
	 * @param wasTop       移除的是否为栈顶（非栈顶仅链式修补，不触发恢复动作）
	 * @param activeTop    移除后的新栈顶（空栈为 null）
	 */
	public record ReleaseResult(Entry released, long restoreHandle, boolean wasTop, @Nullable Entry activeTop) {}

	private final List<Entry> entries = new ArrayList<>();

	// ═══ 栈查询 ═══

	public List<Entry> entries() {
		return List.copyOf(entries);
	}

	public boolean isEmpty() {
		return entries.isEmpty();
	}

	public int size() {
		return entries.size();
	}

	public @Nullable Entry top() {
		return entries.isEmpty() ? null : entries.get(entries.size() - 1);
	}

	public @Nullable Entry topOfKind(Kind kind) {
		if(kind == null) return null;
		for(int i = entries.size() - 1; i >= 0; i--) {
			if(entries.get(i).kind() == kind) return entries.get(i);
		}
		return null;
	}

	/** 当前有效的 BIND 接管目标句柄（仅当栈顶本身是 BIND 条目；否则 0）。 */
	public long topBindTakeoverHandle() {
		Entry t = top();
		return t != null && t.kind() == Kind.BIND ? t.handle() : 0;
	}

	/** 当前有效的 CORE 接管目标句柄（仅当栈顶本身是 CORE 条目；否则 0）。 */
	public long topCoreTakeoverHandle() {
		Entry t = top();
		return t != null && t.kind() == Kind.CORE ? t.handle() : 0;
	}

	/** 该句柄是否处于 BIND 接管中（布局自动槽位排除判定用）。 */
	public boolean isBindTakeover(long handle) {
		if(handle == 0) return false;
		for(Entry e : entries) {
			if(e.kind() == Kind.BIND && e.handle() == handle) return true;
		}
		return false;
	}

	/** 该句柄是否处于任意类型的接管中。 */
	public boolean isTakeover(long handle) {
		if(handle == 0) return false;
		for(Entry e : entries) {
			if(e.handle() == handle) return true;
		}
		return false;
	}

	/**
	 * v1.6.10：该句柄是否为"直接替换型"接管（有 previous 目标，占用其位置，由布局
	 * 排除自动槽位）。首个窗口等 previous=0 的接管不算替换，仍按普通布局窗口排布。
	 */
	public boolean isReplacement(long handle) {
		if(handle == 0) return false;
		for(Entry e : entries) {
			if(e.handle() == handle && e.previousHandle() != 0) return true;
		}
		return false;
	}

	/**
	 * v1.6.10：该句柄是否被接管链暂时"移开"（作为某条目的 previous 目标）。
	 * 这些窗口在接管期间不渲染/不参与命中（由新窗口直接占据其位置）；关闭/释放
	 * 接管后自动恢复显示。嵌套链 A←B←C 中 A/B 均 parked，仅 C 可见。
	 */
	public boolean isParked(long handle) {
		if(handle == 0) return false;
		for(Entry e : entries) {
			if(e.previousHandle() == handle) return true;
		}
		return false;
	}

	public boolean hasActiveKind(Kind kind) {
		return topOfKind(kind) != null;
	}

	// ═══ 栈变更 ═══

	/**
	 * 压入一个接管条目。同一句柄已在栈中时先移除旧条目（防重复；正常新窗口不会出现），
	 * 并把旧条目的 previousHandle 链补到上方条目。
	 */
	public void push(long handle, Kind kind, long previousHandle) {
		if(handle == 0 || kind == null) return;
		int existing = indexOfHandle(handle);
		if(existing >= 0) {
			removeAt(existing, h -> true, false);
		}
		long prev = previousHandle == handle ? 0 : previousHandle;
		entries.add(new Entry(handle, kind, prev));
	}

	/**
	 * 释放栈顶（用户 Ctrl+方向键让最新接管窗口"离开"）：弹出并解析应恢复的
	 * previous 目标（穿过已死条目链；无存活则 restoreHandle=0）。
	 */
	public @Nullable ReleaseResult releaseTop(LongPredicate alive) {
		if(entries.isEmpty()) return null;
		return removeAt(entries.size() - 1, alive != null ? alive : h -> true, true);
	}

	/**
	 * 指定接管窗口关闭/消失/失效：弹出匹配条目并返回恢复动作。
	 * 非栈顶条目只做链式修补（activeTop 的 previousHandle 改指向被移除条目的 previous）；
	 * 栈顶条目返回 restoreHandle。
	 */
	public @Nullable ReleaseResult onClosed(long handle, LongPredicate alive) {
		if(handle == 0) return null;
		int idx = indexOfHandle(handle);
		if(idx < 0) return null;
		boolean wasTop = idx == entries.size() - 1;
		return removeAt(idx, alive != null ? alive : h -> true, wasTop);
	}

	/**
	 * 清理所有句柄已不存活的条目（每帧调用；从上往下，关闭链恢复只由最终栈顶
	 * 移除产生一次恢复动作）。返回本次产生的移除记录。
	 */
	public List<ReleaseResult> reconcile(LongPredicate alive) {
		List<ReleaseResult> out = new ArrayList<>();
		if(alive == null) return out;
		boolean changed;
		do {
			changed = false;
			for(int i = entries.size() - 1; i >= 0; i--) {
				if(!alive.test(entries.get(i).handle())) {
					boolean wasTop = i == entries.size() - 1;
					out.add(removeAt(i, alive, wasTop));
					changed = true;
					break;
				}
			}
		} while(changed);
		return out;
	}

	/**
	 * 移除指定句柄的接管条目（可限定类型；不触发恢复动作，仅修补 previous 链）。
	 * 显式 /wl bind / core 指定目标时用于“直接把该窗口设为绑定/核心”。
	 */
	public @Nullable Entry remove(long handle, @Nullable Kind kind) {
		if(handle == 0) return null;
		for(int i = entries.size() - 1; i >= 0; i--) {
			Entry e = entries.get(i);
			if(e.handle() == handle && (kind == null || e.kind() == kind)) {
				return removeAt(i, h -> true, false).released();
			}
		}
		return null;
	}

	/** 清除某一类型的全部接管条目（如退出键盘捕获时清 BIND 栈）；返回被移除条目（栈顶在前）。 */
	public List<Entry> clearKind(Kind kind) {
		List<Entry> removed = new ArrayList<>();
		if(kind == null) return removed;
		for(int i = entries.size() - 1; i >= 0; i--) {
			if(entries.get(i).kind() == kind) {
				removed.add(removeAt(i, h -> true, false).released());
			}
		}
		return removed;
	}

	/** 清空全部接管条目（断线/重连清理）；返回被移除条目（栈顶在前）。 */
	public List<Entry> clearAll() {
		List<Entry> removed = new ArrayList<>();
		for(int i = entries.size() - 1; i >= 0; i--) {
			removed.add(entries.remove(i));
		}
		return removed;
	}

	private int indexOfHandle(long handle) {
		for(int i = entries.size() - 1; i >= 0; i--) {
			if(entries.get(i).handle() == handle) return i;
		}
		return -1;
	}

	/**
	 * 移除索引条目并修补上方条目的 previous 链。
	 * @param wasTop 调用方判定移除的是否为栈顶（reconcile 在移除前计算；releaseTop/onClosed 直接算）
	 */
	private ReleaseResult removeAt(int idx, LongPredicate alive, boolean wasTop) {
		Entry removed = entries.remove(idx);
		// 紧邻上方条目若以被移除句柄为 previous：把链改接到 removed.previousHandle。
		if(idx < entries.size()) {
			Entry above = entries.get(idx);
			if(above.previousHandle() == removed.handle()) {
				entries.set(idx, new Entry(above.handle(), above.kind(), removed.previousHandle()));
			}
		}
		long restore = wasTop ? resolveRestore(removed, alive) : 0;
		return new ReleaseResult(removed, restore, wasTop, top());
	}

	/**
	 * 栈顶移除后的恢复目标解析：
	 * 1. 沿 removed.previousHandle 前进——存活则直接返回；若该句柄仍是栈内条目但已不存活，
	 *    移除该死条目并继续沿其 previousHandle 回退（支持多层同时关闭）；
	 * 2. 回退链断裂仍无存活目标：取剩余栈内同类型且存活的最上层条目；
	 * 3. 仍无 → 0（调用方退回正常 hover/最近焦点，或让布局自动重选核心）。
	 */
	private long resolveRestore(Entry removed, LongPredicate alive) {
		long cur = removed.previousHandle();
		while(cur != 0) {
			if(alive.test(cur)) return cur;
			int idx = indexOfHandle(cur);
			if(idx < 0) break;
			Entry dead = entries.remove(idx);
			if(idx < entries.size()) {
				Entry above = entries.get(idx);
				if(above.previousHandle() == dead.handle()) {
					entries.set(idx, new Entry(above.handle(), above.kind(), dead.previousHandle()));
				}
			}
			cur = dead.previousHandle();
		}
		for(int i = entries.size() - 1; i >= 0; i--) {
			Entry e = entries.get(i);
			if(e.kind() == removed.kind() && alive.test(e.handle())) return e.handle();
		}
		return 0;
	}

	// ═══ 新窗口摆位纯函数 ═══

	/**
	 * 新窗口摆位优先级：
	 * a) 有父窗显示（auto-child）→ AUTO_CHILD；
	 * b) 本地键盘绑定激活且绑定显示存活 → BOUND_OVERLAY（摆到绑定窗口上方）；
	 * c) 存在核心显示 → CORE_OVERLAY（摆到核心窗口上方）；
	 * d) 其余 → DEFAULT。
	 */
	public static PlacementKind chooseNewWindowPlacement(boolean parentHasDisplay,
			boolean keyboardBindingWithLiveTarget, boolean coreDisplayExists) {
		if(parentHasDisplay) return PlacementKind.AUTO_CHILD;
		if(keyboardBindingWithLiveTarget) return PlacementKind.BOUND_OVERLAY;
		if(coreDisplayExists) return PlacementKind.CORE_OVERLAY;
		return PlacementKind.DEFAULT;
	}

	/**
	 * 摆放在目标窗口正上方（v1.6.9）：同 x/z（调用方负责复制目标 yaw），
	 * Y = targetPivot.y + targetHeightBlocks / 2 + gap + newHeightBlocks / 2。
	 * 与目标窗物理分离，不存在共面 z-fighting；不再沿法线前移（旧叠放会导致
	 * 新窗口与下方窗口中心完全重合，用户反馈上下位置重合重叠）。
	 * gap 传 {@link ChildWindowPolicy#PLACE_GAP}（0.40 格）。
	 */
	public static Vec3 placeAboveTarget(@Nullable Vec3 targetPivot, double targetHeightBlocks,
			double newHeightBlocks, double gap) {
		if(targetPivot == null) return Vec3.ZERO;
		double lift = targetHeightBlocks / 2.0 + gap + newHeightBlocks / 2.0;
		return targetPivot.add(0.0, lift, 0.0);
	}

	/** 是否为本连接首次见到的新 mapped 句柄（seen 为 null/空集合按未见处理；handle=0 恒 false）。 */
	public static boolean isUnseenMappedHandle(long handle, @Nullable Set<Long> seen) {
		if(handle == 0) return false;
		return seen == null || !seen.contains(handle);
	}
}
