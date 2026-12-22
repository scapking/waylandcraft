package dev.evvie.waylandcraft;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import dev.evvie.waylandcraft.WindowTakeoverPolicy.Entry;
import dev.evvie.waylandcraft.WindowTakeoverPolicy.Kind;
import dev.evvie.waylandcraft.WindowTakeoverPolicy.PlacementKind;
import dev.evvie.waylandcraft.WindowTakeoverPolicy.ReleaseResult;
import net.minecraft.world.phys.Vec3;

/**
 * v1.6.7 任务1 纯函数测试：接管栈 push/pop/restore、嵌套、关闭弹栈、
 * 恢复链跳过已死条目、无绑定核心接管、Ctrl+方向键释放栈顶、布局排除判定、
 * 新窗口摆位优先级与垂直上方堆叠位置。
 */
class WindowTakeoverPolicyTest {

	private static WindowTakeoverPolicy stack() {
		return new WindowTakeoverPolicy();
	}

	@Test
	@DisplayName("BIND 嵌套：push/pop 逐个恢复前绑定，栈空后无接管")
	void bindNestedPushPopRestore() {
		WindowTakeoverPolicy s = stack();
		s.push(0x10, Kind.BIND, 0x01);
		s.push(0x20, Kind.BIND, 0x10);
		assertEquals(2, s.size());
		assertTrue(s.isBindTakeover(0x20));
		assertTrue(s.isBindTakeover(0x10));
		assertEquals(0x20, s.topBindTakeoverHandle());

		ReleaseResult r1 = s.releaseTop(h -> true);
		assertNotNull(r1);
		assertEquals(0x20, r1.released().handle());
		assertEquals(Kind.BIND, r1.released().kind());
		assertEquals(0x10, r1.restoreHandle());
		assertTrue(r1.wasTop());
		assertEquals(0x10, r1.activeTop().handle());

		ReleaseResult r2 = s.releaseTop(h -> true);
		assertNotNull(r2);
		assertEquals(0x10, r2.released().handle());
		assertEquals(0x01, r2.restoreHandle());
		assertTrue(s.isEmpty());
		assertNull(s.top());
		assertNull(s.releaseTop(h -> true));
	}

	@Test
	@DisplayName("关闭弹栈：关闭栈顶恢复 previous；previous 已死沿链跳过到更早存活目标")
	void closeRestoresPreviousAndSkipsDead() {
		WindowTakeoverPolicy s = stack();
		s.push(0x10, Kind.BIND, 0x01);
		s.push(0x20, Kind.BIND, 0x10);
		// 关闭 0x20，0x10 存活 → 恢复 0x10（0x10 条目仍保留）
		ReleaseResult r = s.onClosed(0x20, h -> h == 0x10 || h == 0x01);
		assertNotNull(r);
		assertTrue(r.wasTop());
		assertEquals(0x10, r.restoreHandle());
		assertEquals(1, s.size());

		// 再关闭 0x10：previous 0x01 仍存活 → 恢复 0x01
		ReleaseResult r2 = s.onClosed(0x10, h -> h == 0x01);
		assertNotNull(r2);
		assertEquals(0x01, r2.restoreHandle());
		assertTrue(s.isEmpty());

		// 嵌套三层，顶层关闭时 previous 已死（中间条目也死）→ 沿链回退到 0x01
		WindowTakeoverPolicy s2 = stack();
		s2.push(0x10, Kind.BIND, 0x01);
		s2.push(0x20, Kind.BIND, 0x10);
		s2.push(0x30, Kind.BIND, 0x20);
		ReleaseResult r3 = s2.onClosed(0x30, h -> h == 0x01);
		assertNotNull(r3);
		assertEquals(0x01, r3.restoreHandle());
		assertTrue(s2.isEmpty(), "死链上的 0x20/0x10 条目应一并移除");
	}

	@Test
	@DisplayName("关闭无存活 previous 且无存活接管条目 → restoreHandle=0（调用方回退 hover/最近焦点）")
	void closeWithNoAliveRestoreFallsBackToZero() {
		WindowTakeoverPolicy s = stack();
		s.push(0x20, Kind.BIND, 0x01);
		ReleaseResult r = s.onClosed(0x20, h -> false);
		assertNotNull(r);
		assertEquals(0, r.restoreHandle());
		assertTrue(s.isEmpty());
	}

	@Test
	@DisplayName("关闭中间接管条目：链式修补（上方条目的 previous 指向被移除条目的 previous）")
	void closeMiddleRebasesChain() {
		WindowTakeoverPolicy s = stack();
		s.push(0x10, Kind.BIND, 0x01);
		s.push(0x20, Kind.BIND, 0x10);
		s.push(0x30, Kind.BIND, 0x20);
		ReleaseResult mid = s.onClosed(0x20, h -> true);
		assertNotNull(mid);
		assertFalse(mid.wasTop());
		assertEquals(0, mid.restoreHandle(), "非栈顶关闭不触发恢复动作");
		assertEquals(2, s.size());
		assertEquals(0x30, s.top().handle());
		assertEquals(0x10, s.top().previousHandle(), "0x30.previous 应改指 0x10");
		// 顶层关闭后恢复 0x10
		ReleaseResult top = s.onClosed(0x30, h -> true);
		assertEquals(0x10, top.restoreHandle());
		assertEquals(1, s.size());
	}

	@Test
	@DisplayName("CORE 无绑定接管：push CORE(prev=核心/0)，关闭恢复旧核心或 0")
	void coreFallbackAndNestedRestore() {
		WindowTakeoverPolicy s = stack();
		s.push(0x20, Kind.CORE, 0);
		assertEquals(0x20, s.topCoreTakeoverHandle());
		assertEquals(0, s.topBindTakeoverHandle());
		assertFalse(s.isBindTakeover(0x20), "CORE 接管不排除布局槽位");
		ReleaseResult r = s.onClosed(0x20, h -> true);
		assertEquals(Kind.CORE, r.released().kind());
		assertEquals(0, r.restoreHandle());
		assertTrue(s.isEmpty());

		// 有旧核心的嵌套
		s.push(0x20, Kind.CORE, 0x10);
		s.push(0x30, Kind.CORE, 0x20);
		assertEquals(0x30, s.topCoreTakeoverHandle());
		ReleaseResult nested = s.onClosed(0x30, h -> h == 0x20 || h == 0x10);
		assertEquals(0x20, nested.restoreHandle());
		assertEquals(1, s.size());
		assertEquals(0x10, s.onClosed(0x20, h -> h == 0x10).restoreHandle());
	}

	@Test
	@DisplayName("无绑定核心回退：栈中同时有 CORE 与 BIND 时，顶层 BIND 关闭恢复 previous 并保留 CORE 栈")
	void mixedCoreAndBindStack() {
		WindowTakeoverPolicy s = stack();
		s.push(0x20, Kind.CORE, 0x10);
		s.push(0x30, Kind.BIND, 0x20);
		assertTrue(s.isBindTakeover(0x30));
		assertFalse(s.isBindTakeover(0x20));
		ReleaseResult r = s.onClosed(0x30, h -> h == 0x20 || h == 0x10);
		assertEquals(0x20, r.restoreHandle());
		assertEquals(1, s.size());
		assertEquals(Kind.CORE, s.top().kind());
		assertEquals(0x20, s.topCoreTakeoverHandle());
	}

	@Test
	@DisplayName("reconcile：清理所有不存活条目；顶层与死链一次清理并产出恢复动作")
	void reconcileRemovesDeadEntries() {
		WindowTakeoverPolicy s = stack();
		s.push(0x10, Kind.BIND, 0x01);
		s.push(0x20, Kind.BIND, 0x10);
		s.push(0x30, Kind.BIND, 0x20);
		List<ReleaseResult> results = s.reconcile(h -> h == 0x01);
		assertTrue(s.isEmpty());
		assertTrue(results.stream().anyMatch(r -> r.wasTop() && r.restoreHandle() == 0x01));
		// 无死条目时 reconcile 不产生变更
		s.push(0x40, Kind.BIND, 0x02);
		assertTrue(s.reconcile(h -> true).isEmpty());
		assertEquals(1, s.size());
	}

	@Test
	@DisplayName("clearKind：退出捕获清 BIND 保留 CORE；remove 按类型移除目标条目")
	void clearKindAndRemove() {
		WindowTakeoverPolicy s = stack();
		s.push(0x20, Kind.CORE, 0x10);
		s.push(0x30, Kind.BIND, 0x20);
		s.push(0x40, Kind.BIND, 0x30);
		List<Entry> removed = s.clearKind(Kind.BIND);
		assertEquals(2, removed.size());
		assertEquals(1, s.size());
		assertEquals(0x20, s.top().handle());
		assertEquals(Kind.CORE, s.top().kind());

		WindowTakeoverPolicy s2 = stack();
		s2.push(0x20, Kind.CORE, 0x10);
		s2.push(0x30, Kind.BIND, 0x20);
		// remove 仅移除匹配类型；用错类型不误删
		assertNull(s2.remove(0x30, Kind.CORE));
		assertEquals(2, s2.size());
		Entry e = s2.remove(0x20, Kind.CORE);
		assertNotNull(e);
		assertEquals(Kind.CORE, e.kind());
		assertEquals(1, s2.size());
		assertEquals(0x30, s2.top().handle());
		assertTrue(s2.clearAll().size() == 1);
		assertTrue(s2.isEmpty());
	}

	@Test
	@DisplayName("Ctrl+方向键释放栈顶：releaseTop 恢复前绑定/核心且返回被释放窗口句柄")
	void releaseTopForCtrlArrow() {
		WindowTakeoverPolicy s = stack();
		s.push(0x20, Kind.CORE, 0x10);
		ReleaseResult coreRel = s.releaseTop(h -> h == 0x10 || h == 0x20);
		assertEquals(Kind.CORE, coreRel.released().kind());
		assertEquals(0x20, coreRel.released().handle());
		assertEquals(0x10, coreRel.restoreHandle());
		assertTrue(s.isEmpty());

		WindowTakeoverPolicy s2 = stack();
		s2.push(0x10, Kind.BIND, 0x01);
		s2.push(0x20, Kind.BIND, 0x10);
		ReleaseResult bindRel = s2.releaseTop(h -> true);
		assertEquals(0x20, bindRel.released().handle());
		assertEquals(0x10, bindRel.restoreHandle());
		assertEquals(1, s2.size());
		assertEquals(0x10, s2.topBindTakeoverHandle());
	}

	@Test
	@DisplayName("v1.6.10 直接替换/移开：previous 目标 parked；嵌套链仅栈顶可见；previous=0 非替换")
	void replacementAndParking() {
		WindowTakeoverPolicy s = stack();
		// 首个窗口接管（previous=0）不是替换型
		s.push(0x10, Kind.CORE, 0);
		assertFalse(s.isReplacement(0x10));
		assertFalse(s.isParked(0x10));
		// 新窗口替换核心 0x10：0x10 被移开，新窗口是替换型
		s.push(0x20, Kind.CORE, 0x10);
		assertTrue(s.isReplacement(0x20));
		assertTrue(s.isParked(0x10));
		assertFalse(s.isParked(0x20));
		// 嵌套子窗替换 0x20：0x10/0x20 均移开，仅 0x30 可见
		s.push(0x30, Kind.BIND, 0x20);
		assertTrue(s.isReplacement(0x30));
		assertTrue(s.isParked(0x10));
		assertTrue(s.isParked(0x20));
		assertFalse(s.isParked(0x30));
		// 关闭中间 0x20：链修补 0x30.previous=0x10；0x20 不再 parked，0x10 仍 parked
		s.onClosed(0x20, h -> h == 0x10 || h == 0x30);
		assertFalse(s.isParked(0x20));
		assertTrue(s.isParked(0x10));
		assertTrue(s.isReplacement(0x30));
		// 关闭栈顶 0x30：无 parked，0x10 恢复并保留其原始条目（previous=0）
		s.onClosed(0x30, h -> h == 0x10);
		assertFalse(s.isParked(0x10));
		assertEquals(1, s.size());
		assertEquals(0x10, s.top().handle());
		assertFalse(s.isReplacement(0x10));
		// 无 previous 的 BIND 接管同样不算替换/不隐藏任何窗口
		WindowTakeoverPolicy s2 = stack();
		s2.push(0x40, Kind.BIND, 0);
		assertFalse(s2.isReplacement(0x40));
		assertFalse(s2.isParked(0x40));
	}

	@Test
	@DisplayName("布局排除判定：仅 BIND 接管句柄被排除；CORE/普通句柄不排除")
	void layoutExclusionOnlyForBind() {
		WindowTakeoverPolicy s = stack();
		s.push(0x20, Kind.CORE, 0x10);
		s.push(0x30, Kind.BIND, 0x20);
		assertTrue(s.isBindTakeover(0x30));
		assertFalse(s.isBindTakeover(0x20));
		assertFalse(s.isBindTakeover(0x99));
		assertTrue(s.isTakeover(0x30));
		assertTrue(s.isTakeover(0x20));
		assertFalse(s.isTakeover(0x99));
	}

	@Test
	@DisplayName("v1.6.10 新窗口替换目标：绑定 > 子窗父窗 > 核心 > 无；子窗在有绑定时仍替换绑定")
	void newWindowTargetSelection() {
		assertEquals(WindowTakeoverPolicy.NewWindowTarget.BOUND,
				WindowTakeoverPolicy.chooseNewWindowTarget(true, true, true, true, true));
		assertEquals(WindowTakeoverPolicy.NewWindowTarget.BOUND,
				WindowTakeoverPolicy.chooseNewWindowTarget(true, true, false, false, true));
		// 捕获活跃但无存活绑定：子窗替换父窗，非子窗替换核心
		assertEquals(WindowTakeoverPolicy.NewWindowTarget.PARENT,
				WindowTakeoverPolicy.chooseNewWindowTarget(true, false, true, true, true));
		assertEquals(WindowTakeoverPolicy.NewWindowTarget.CORE,
				WindowTakeoverPolicy.chooseNewWindowTarget(true, false, false, false, true));
		// 非捕获：子窗替换父窗（主窗口），普通新窗替换核心
		assertEquals(WindowTakeoverPolicy.NewWindowTarget.PARENT,
				WindowTakeoverPolicy.chooseNewWindowTarget(false, false, true, true, true));
		assertEquals(WindowTakeoverPolicy.NewWindowTarget.CORE,
				WindowTakeoverPolicy.chooseNewWindowTarget(false, false, false, true, true));
		// 无核心无绑定：子窗仍优先父窗，否则首个窗口无目标
		assertEquals(WindowTakeoverPolicy.NewWindowTarget.PARENT,
				WindowTakeoverPolicy.chooseNewWindowTarget(false, false, true, true, false));
		assertEquals(WindowTakeoverPolicy.NewWindowTarget.NONE,
				WindowTakeoverPolicy.chooseNewWindowTarget(false, false, false, false, false));
		assertEquals(WindowTakeoverPolicy.NewWindowTarget.NONE,
				WindowTakeoverPolicy.chooseNewWindowTarget(false, false, true, false, false));
		assertEquals(WindowTakeoverPolicy.NewWindowTarget.NONE,
				WindowTakeoverPolicy.chooseNewWindowTarget(true, false, true, false, false));
	}

	@Test
	@DisplayName("新窗口摆位优先级：父窗显示 > 绑定存活 > 核心存在 > 默认")
	void placementPriority() {
		assertEquals(PlacementKind.AUTO_CHILD,
				WindowTakeoverPolicy.chooseNewWindowPlacement(true, true, true));
		assertEquals(PlacementKind.BOUND_OVERLAY,
				WindowTakeoverPolicy.chooseNewWindowPlacement(false, true, true));
		assertEquals(PlacementKind.CORE_OVERLAY,
				WindowTakeoverPolicy.chooseNewWindowPlacement(false, false, true));
		assertEquals(PlacementKind.DEFAULT,
				WindowTakeoverPolicy.chooseNewWindowPlacement(false, false, false));
	}

	@Test
	@DisplayName("上方堆叠位置：同 x/z，Y = 目标半高 + gap + 新窗半高（gap=PLACE_GAP=0.40）")
	void abovePlacement() {
		Vec3 pivot = new Vec3(1, 2, 3);
		double targetH = 2.0;
		double newH = 1.0;
		Vec3 placed = WindowTakeoverPolicy.placeAboveTarget(pivot, targetH, newH, ChildWindowPolicy.PLACE_GAP);
		assertEquals(1.0, placed.x, 1e-12, "同目标 x（不沿法线偏移）");
		assertEquals(2.0 + 1.0 + ChildWindowPolicy.PLACE_GAP + 0.5, placed.y, 1e-12);
		assertEquals(3.0, placed.z, 1e-12, "同目标 z（不沿法线前移）");
		// 显式 gap 支持任意间距（含 0）；不依赖目标法线
		Vec3 touching = WindowTakeoverPolicy.placeAboveTarget(pivot, 2.0, 1.0, 0.0);
		assertEquals(2.0 + 1.0 + 0.5, touching.y, 1e-12);
		// null pivot 防御
		assertEquals(Vec3.ZERO, WindowTakeoverPolicy.placeAboveTarget(null, targetH, newH, ChildWindowPolicy.PLACE_GAP));
	}

	@Test
	@DisplayName("新 mapped 句柄判定：已见/0 不算新；空 seen 算新")
	void unseenHandleTracking() {
		Set<Long> seen = new HashSet<>();
		seen.add(0x20L);
		assertFalse(WindowTakeoverPolicy.isUnseenMappedHandle(0, seen));
		assertFalse(WindowTakeoverPolicy.isUnseenMappedHandle(0x20, seen));
		assertTrue(WindowTakeoverPolicy.isUnseenMappedHandle(0x30, seen));
		assertTrue(WindowTakeoverPolicy.isUnseenMappedHandle(0x30, null));
		assertTrue(WindowTakeoverPolicy.isUnseenMappedHandle(0x30, Set.of()));
	}
}
