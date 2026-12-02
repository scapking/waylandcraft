package dev.evvie.waylandcraft;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import dev.evvie.waylandcraft.render.WindowSurfaceGeometry;

/**
 * v1.6.2（性能审计 P1）：曲面归属**帧代际缓存**的失效逻辑 + 选择次序语义证明。
 *
 * 背景：curvedCoreLocal() 每次调用拷贝+排序全 displays 列表，被每窗 render/intersect
 * 每帧多处调用（O(N²)·常数 × 帧）。改为帧代际缓存后，必须锁死两件事：
 * 1) 失效判定（curvedCoreCacheExpired 纯函数）：同代际命中、bump（新帧/列表变更）
 *    重算——render 与 intersect 同帧读同一缓存引用（报障①修复的一致性前提）；
 * 2) 选择次序逐值不变（keyboardCapture → hover → layoutOrder 首）：缓存只是结果
 *    搬运，判定复用 WindowSurfaceGeometry.selectCurvedCore（次序用例在此重锁，
 *    防止后续改动把缓存接线顺手改了语义）。
 */
class WaylandCraftCurvedCoreCacheTest {

	// ===== 代际失效判定（接线层）=====

	@Test
	@DisplayName("同代际 → 缓存命中（不重算）")
	void sameGenerationHitsCache() {
		assertFalse(WaylandCraft.curvedCoreCacheExpired(7, 7));
		assertFalse(WaylandCraft.curvedCoreCacheExpired(0, 0));
	}

	@Test
	@DisplayName("bump（updateWorld 帧首 / onClientDisconnect 列表清空）→ 过期重算")
	void bumpedGenerationInvalidates() {
		assertTrue(WaylandCraft.curvedCoreCacheExpired(7, 8));
		// 初值 -1 vs 首帧代际 1：必冷启动
		assertTrue(WaylandCraft.curvedCoreCacheExpired(-1, 0));
		// 时钟/代际回拨保护语义不适用（代际单调 ++），但反向不同值同样判过期（保守重算）
		assertTrue(WaylandCraft.curvedCoreCacheExpired(9, 8));
	}

	@Test
	@DisplayName("帧循环模拟：每帧一次 bump → 首读重算、帧内复读命中（同引用）")
	void oneRecomputePerFrame() {
		// 接线语义的最小复刻（字段为 private，这里以纯函数 + 引用恒等验证协议）：
		long tickGen = 1;
		long cachedGen = -1;
		Object cached = null;
		Object real = new Object(); // 代表本帧计算结果（身份哨兵）

		// 帧 1 首读：过期 → 重算
		assertTrue(WaylandCraft.curvedCoreCacheExpired(cachedGen, tickGen));
		cachedGen = tickGen;
		cached = real;
		// 帧 1 内后续 40 次读（render/intersect/候选命中 ×N 窗）：全命中同一引用
		for(int i = 0; i < 40; i++) {
			assertFalse(WaylandCraft.curvedCoreCacheExpired(cachedGen, tickGen));
			assertSame(real, cached);
		}
		// 帧 2 bump：过期 → 允许重算
		tickGen++;
		assertTrue(WaylandCraft.curvedCoreCacheExpired(cachedGen, tickGen));
	}

	// ===== 选择次序语义（缓存搬运不改语义）=====

	/** 次序测试载体：用 String 当窗口标识（selectCurvedCore 泛型，零 MC 依赖）。 */
	@Test
	@DisplayName("次序：keyboardCapture 目标恒优先（正对应 v1.6.1 曲面归属规则——打字窗即曲面窗）")
	void captureWinsFirst() {
		String capture = "typing";
		String hover = "hovered";
		List<String> layout = new ArrayList<>(List.of("primary", "secondary"));
		assertSame(capture, WindowSurfaceGeometry.selectCurvedCore(capture, hover, layout));
		// 捕获未绑定（null）→ hover 优先于布局主窗
		assertSame(hover, WindowSurfaceGeometry.selectCurvedCore(null, hover, layout));
	}

	@Test
	@DisplayName("次序：无捕获无 hover → layoutOrder 首个非 null（主窗）；前导 null 跳过")
	void layoutOrderFallback() {
		List<String> withNullHead = new ArrayList<>(List.of("primary", "secondary"));
		withNullHead.set(0, null);
		assertEquals("secondary", WindowSurfaceGeometry.selectCurvedCore(null, null, withNullHead));
		assertNull(WindowSurfaceGeometry.selectCurvedCore(null, null, new ArrayList<>()));
		assertNull(WindowSurfaceGeometry.selectCurvedCore(null, null, null));
	}
}
