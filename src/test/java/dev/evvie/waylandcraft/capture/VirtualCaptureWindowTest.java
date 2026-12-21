package dev.evvie.waylandcraft.capture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import dev.evvie.waylandcraft.WindowDisplay;
import dev.evvie.waylandcraft.WindowDisplay.DisplayHitResult;
import net.minecraft.world.phys.Vec3;

/**
 * v1.6.6：Portal 捕获虚拟窗口语义测试（纯 Java，无 native/MC 初始化）：
 * 合成句柄/存活/geometry/无 surface 树只读命中 + WindowDisplay 虚拟分支。
 */
class VirtualCaptureWindowTest {

	@Test
	@DisplayName("合成句柄：与 nodeId 异或固定偏移、非 0；geometry 初始 0 后随帧更新")
	void syntheticHandleAndGeometry() {
		long h1 = VirtualCaptureWindow.syntheticHandle(97);
		assertEquals(97L ^ 0x7000000000000000L, h1);
		assertTrue(h1 != 0L);
		assertTrue(VirtualCaptureWindow.syntheticHandle(98) != h1);
		assertTrue(VirtualCaptureWindow.syntheticHandle(0) != 0L, "句柄 0 保留给无效窗口");

		VirtualCaptureWindow v = new VirtualCaptureWindow(97, "Portal Capture", null);
		assertEquals(h1, v.getHandle());
		assertEquals(h1, v.textureHandle);
		assertEquals("Portal Capture", v.getTitle());
		assertTrue(v.isAlive());
		assertNull(v.getSurfaceTree());
		assertNull(v.getSurfaceTreeLast());
		assertFalse(v.isMapped(), "虚拟捕获窗永远不是 mapped 的真实表面");
		assertNotNull(v.geometry);
		assertEquals(0, v.width());
		assertEquals(0, v.height());
		assertFalse(v.hasTexture());
		assertNull(v.textureLocation());

		v.setSize(1366, 768);
		assertEquals(0, v.geometry.x());
		assertEquals(0, v.geometry.y());
		assertEquals(1366, v.geometry.width());
		assertEquals(768, v.geometry.height());
		assertEquals(1366, v.width());
		assertEquals(768, v.height());

		v.markDead();
		assertFalse(v.isAlive());
	}

	@Test
	@DisplayName("WindowDisplay 虚拟分支：初始无纹理 isValid=false、几何更新、只读命中/非 miss")
	void windowDisplayVirtualHit() {
		VirtualCaptureWindow v = new VirtualCaptureWindow(97, "Monitor eDP-1", null);
		v.setSize(1000, 500);
		WindowDisplay d = new WindowDisplay(v);
		assertTrue(d.isVirtualCapture());
		assertSame(v, d.virtualWindow());
		assertFalse(d.isValid(), "无纹理时 isValid=false（alive&&hasTexture）");
		assertEquals(2.0, d.widthBlocks(), 1e-6); // 1000 px × 1/500 ppb = 2.0 格
		assertEquals(1.0, d.heightBlocks(), 1e-6);

		// 默认姿态：pivot=(0,0,0)、normal=+Z、down=-Y、ppb=500 → 窗口 x∈[-1,1], y∈[-0.5,0.5], z=0
		DisplayHitResult hit = d.intersect(new Vec3(0, 0, 10), new Vec3(0, 0, -1));
		assertNotNull(hit, "正面中心射线必须命中虚拟窗");
		assertFalse(hit.isMiss(), "虚拟窗无 surface 但 geometry 界内命中不是 miss");
		assertNull(hit.surface);
		assertNull(hit.surfaceLocalRelative);
		assertNotNull(hit.surfaceLocalOrigin);
		assertEquals(500.0, hit.geometryLocal.x(), 1e-6);
		assertEquals(250.0, hit.geometryLocal.y(), 1e-6);
		assertEquals(10.0, hit.dist, 1e-6);
		assertSame(d, hit.target);

		// 窗外（平面可交但超出 geometry 矩形）→ null，不挡住后方 MC 方块
		assertNull(d.intersect(new Vec3(10, 0, 10), new Vec3(0, 0, -1)));
		// 背面命中 dist 为负（与普通窗口一致，由 hover 的 dist≥0 过滤）
		DisplayHitResult back = d.intersect(new Vec3(0, 0, -10), new Vec3(0, 0, 1));
		assertNotNull(back);
		assertTrue(back.dist < 0);

		// 停止后（标记死亡）不再命中
		v.markDead();
		assertNull(d.intersect(new Vec3(0, 0, 10), new Vec3(0, 0, -1)));
		assertFalse(d.isValid());
	}
}
