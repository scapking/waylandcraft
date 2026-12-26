package dev.evvie.waylandcraft.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.mojang.blaze3d.platform.FramerateLimitTracker;

import dev.evvie.waylandcraft.WaylandCraft;
import net.minecraft.client.Minecraft;

/**
 * v1.6.21 性能优化：只有在世界内确有本地/共享窗口（需要持续渲染/采集）时
 * 才绕过原版动态降帧（AFK/最小化/菜单 10–60fps）；无窗口/菜单/后台交还
 * 原版节流，避免空转 GPU/CPU。世界内窗口存在时仍保持设置帧率上限不降。
 */
@Mixin(FramerateLimitTracker.class)
public class FramerateLimitTrackerMixin {
	
	@Shadow
	private int framerateLimit;

	@WrapMethod(method = "getFramerateLimit")
	public int respectThrottleWhenIdle(Operation<Integer> original) {
		WaylandCraft wlc = WaylandCraft.instance;
		Minecraft mc = Minecraft.getInstance();
		boolean hasVisibleWindow = wlc != null && mc != null && mc.level != null
			&& (!wlc.displays.isEmpty() || !wlc.sharedDisplays.isEmpty());
		if(!hasVisibleWindow) {
			return original.call();
		}
		return framerateLimit;
	}
	
}
