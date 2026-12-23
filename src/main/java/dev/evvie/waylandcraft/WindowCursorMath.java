package dev.evvie.waylandcraft;

import net.minecraft.world.phys.Vec3;

/**
 * 真实桌面光标 → 相机世界射线 / NDC 投影像素换算（纯数学，可单测）。
 *
 * <p>屏幕坐标与 GLFW 一致：左上角 (0,0)，x 向右 y 向下；NDC 为 [-1,1]，
 * y 向上。相机 forward/up/left 取 Minecraft Camera 当前值，left 指向屏幕左侧，
 * 所以屏幕右偏移用 -left。
 */
public final class WindowCursorMath {

	private WindowCursorMath() {}

	public static double ndcX(double cursorX, double screenWidth) {
		if(!(screenWidth > 0)) return 0.0;
		return cursorX / screenWidth * 2.0 - 1.0;
	}

	public static double ndcY(double cursorY, double screenHeight) {
		if(!(screenHeight > 0)) return 0.0;
		return 1.0 - cursorY / screenHeight * 2.0;
	}

	/**
	 * 真实光标屏幕位置 → 世界射线方向（单位向量）。fovDeg 为竖直 FOV（度）。
	 * 参数退化时回退 forward（保证不返回零向量）。
	 */
	public static Vec3 rayDirection(Vec3 forward, Vec3 up, Vec3 left,
			double cursorX, double cursorY, double screenWidth, double screenHeight, double fovDeg) {
		Vec3 fwd = forward.lengthSqr() > 1e-12 ? forward.normalize() : new Vec3(0, 0, -1);
		double aspect = screenWidth > 0 && screenHeight > 0 ? screenWidth / screenHeight : 1.0;
		double fov = Double.isFinite(fovDeg) ? Math.max(1.0, Math.min(160.0, fovDeg)) : 70.0;
		double tan = Math.tan(Math.toRadians(fov * 0.5));
		double nx = ndcX(cursorX, screenWidth);
		double ny = ndcY(cursorY, screenHeight);
		Vec3 dir = fwd.add(left.scale(-nx * tan * aspect)).add(up.scale(ny * tan));
		return dir.lengthSqr() > 1e-12 ? dir.normalize() : fwd;
	}

	/** NDC → 屏幕像素（左上原点）。 */
	public static double[] screenFromNdc(double nx, double ny, double screenWidth, double screenHeight) {
		return new double[] {
			(nx * 0.5 + 0.5) * Math.max(0, screenWidth),
			(1.0 - (ny * 0.5 + 0.5)) * Math.max(0, screenHeight)
		};
	}

	/** 把屏幕点钳制到窗口可见范围内（留 1px 边避免正好落在边界外）。 */
	public static double[] clampToScreen(double x, double y, double screenWidth, double screenHeight) {
		double maxX = Math.max(0.0, screenWidth - 1.0);
		double maxY = Math.max(0.0, screenHeight - 1.0);
		return new double[] {
			Math.max(0.0, Math.min(maxX, x)),
			Math.max(0.0, Math.min(maxY, y))
		};
	}

	/** 世界方向 eye→target 对应的 Minecraft 玩家 yaw（度，0=+Z，90=-X）。 */
	public static double yawToLookAt(Vec3 eye, Vec3 target) {
		double dx = target.x - eye.x;
		double dz = target.z - eye.z;
		return Math.toDegrees(Math.atan2(-dx, dz));
	}

	/** 世界方向 eye→target 对应的 Minecraft 玩家 pitch（度，正=向下看）。 */
	public static double pitchToLookAt(Vec3 eye, Vec3 target) {
		double dx = target.x - eye.x;
		double dy = target.y - eye.y;
		double dz = target.z - eye.z;
		double horizontal = Math.sqrt(dx * dx + dz * dz);
		return Math.toDegrees(-Math.atan2(dy, horizontal));
	}

	/** 窗口内归一化坐标 [0,1] 钳制。 */
	public static double clamp01(double value) {
		if(!(value > 0)) return 0.0;
		return Math.min(1.0, value);
	}
}
