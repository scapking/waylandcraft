package dev.evvie.waylandcraft.bridge;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.apache.commons.lang3.ArrayUtils;
import org.jetbrains.annotations.Nullable;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.glfw.GLFWNativeEGL;
import org.lwjgl.glfw.GLFWNativeWayland;

import dev.evvie.waylandcraft.WaylandCraftCommon;
import dev.evvie.waylandcraft.bridge.WLCAbstractWindow.SurfaceGeometry;
import dev.evvie.waylandcraft.desktop.RawDesktopEntry;
import dev.evvie.waylandcraft.render.BufferTexture.DmabufTexture;
import dev.evvie.waylandcraft.render.WindowFramebuffer;
import dev.evvie.waylandcraft.utils.CursorShape;
import net.minecraft.util.profiling.Profiler;
import net.minecraft.util.profiling.ProfilerFiller;

public class WaylandCraftBridge {
	
	private long instance;
	private ArrayList<WLCToplevel> toplevels = new ArrayList<WLCToplevel>();
	private ArrayList<WLCPopup> popups = new ArrayList<WLCPopup>();
	private ArrayList<WLCSurface> surfaces = new ArrayList<WLCSurface>();
	private ArrayList<DmabufTexture> dmabufs = new ArrayList<DmabufTexture>();
	private ArrayList<WindowFramebuffer> framebuffers = new ArrayList<WindowFramebuffer>();
	
	public IconSurface dndIcon = null;
	
	private LinkedList<WLCToplevel> focusOrder = new LinkedList<WLCToplevel>();
	
	private ArrayList<WLCToplevel> newToplevels = new ArrayList<WLCToplevel>();
	
	private @Nullable Integer lastMoveRequestSerial = null;
	private @Nullable ResizeRequest lastResizeRequest = null;
	
	/** False when the native library could not be loaded (e.g. Android launchers
	 * with a bionic runtime). The mod then disables itself instead of crashing. */
	private static boolean nativeAvailable = false;
	public static boolean isNativeAvailable() { return nativeAvailable; }
	
	static {
		boolean loaded = false;
		InputStream inputStream;
		// ⑤ 类初始化绝不抛：即使未来又引入平台性依赖问题，也只降级为
		// "native 不可用"（各入口已有 nativeAvailable/nativeDisabled 处理），
		// 不允许把宿主（尤其无 LWJGL 的 dedicated server）直接点炸。
		try {
			inputStream = openNativeLibraryFromJar();
		} catch(Throwable t) {
			WaylandCraftCommon.LOGGER.warn("Native library probe failed (class init guarded): {}", t.toString());
			inputStream = null;
		}
		if(inputStream != null) {
			try {
				byte[] data = inputStream.readAllBytes();
				inputStream.close();
				
				File temp = File.createTempFile("waylandcraft-", "-libwaylandcraft.so");
				temp.deleteOnExit();
				
				FileOutputStream outputStream = new FileOutputStream(temp);
				outputStream.write(data);
				outputStream.close();
				
				loadNativeLibrary(temp);
				loaded = true;
				
				WaylandCraftCommon.LOGGER.info("Loaded native library from jar");
				try {
					WaylandCraftCommon.LOGGER.info("WaylandCraft native version: {}", nativeVersionNative());
				} catch (UnsatisfiedLinkError | Exception e) {
					WaylandCraftCommon.LOGGER.warn("WaylandCraft nativeVersionNative unavailable: {}", e.toString());
				}
			} catch (IOException e) {
				e.printStackTrace();
			} catch (UnsatisfiedLinkError e) {
				WaylandCraftCommon.LOGGER.error("Native library is unavailable on this platform: {}", e.getMessage());
			}
		}
		
		if(!loaded) {
			WaylandCraftCommon.LOGGER.info("Native library could not be loaded from jar. Attempting to load from system");
			try {
				loadNativeLibrary(null);
				loaded = true;
			} catch (UnsatisfiedLinkError e) {
				WaylandCraftCommon.LOGGER.error("Native library is unavailable on this platform: {}", e.getMessage());
			}
		}
		
		nativeAvailable = loaded;
		
		if(loaded) {
			// 解压内嵌的 xwayland-satellite 二进制（如 jar 里带的话），
			// 让 X11 应用无需用户手动安装 satellite 也能拿到 DISPLAY。
			extractSatelliteBinary();
		}
	}
	
	/**
	 * 从 jar 资源里解压内嵌的 xwayland-satellite 可执行文件到临时目录并 chmod +x，
	 * 然后通过 JNI 把路径交给 native 层。找不到内嵌二进制（如非 x86_64/arm64 平台）
	 * 时静默跳过，native 层会 fallback 到系统 PATH。
	 */
	private static void extractSatelliteBinary() {
		try {
			String resource = satelliteResourcePath();
			if(resource == null) {
				WaylandCraftCommon.LOGGER.info("No bundled xwayland-satellite for this platform; will fall back to system PATH");
				return;
			}
			
			InputStream inputStream = loadResource(resource);
			if(inputStream == null) {
				WaylandCraftCommon.LOGGER.warn("Bundled xwayland-satellite resource '{}' not found; will fall back to system PATH", resource);
				return;
			}
			
			byte[] data = inputStream.readAllBytes();
			inputStream.close();
			
			File temp = File.createTempFile("waylandcraft-", "-xwayland-satellite");
			temp.deleteOnExit();
			
			FileOutputStream outputStream = new FileOutputStream(temp);
			outputStream.write(data);
			outputStream.close();
			
			if(!temp.setExecutable(true, true)) {
				WaylandCraftCommon.LOGGER.warn("Failed to chmod +x bundled xwayland-satellite at {}", temp.getAbsolutePath());
			}
			
			setSatelliteBinary(temp.getAbsolutePath());
			WaylandCraftCommon.LOGGER.info("Bundled xwayland-satellite extracted to {}", temp.getAbsolutePath());
		} catch (IOException e) {
			WaylandCraftCommon.LOGGER.warn("Failed to extract bundled xwayland-satellite: {}", e.toString());
		}
	}
	
	private static String satelliteResourcePath() {
		String arch = archName();
		if(arch == null) return null;
		return "/xwayland-satellite-linux-gnu-" + arch;
	}
	
	private static InputStream loadResource(String path) {
		WaylandCraftCommon.LOGGER.info("Looking for '" + path + "'...");
		return WaylandCraftBridge.class.getResourceAsStream(path);
	}
	
	/** Detect the Android runtime (bionic libc). The JVM reports os.name "Linux",
	 * so we probe for the canonical Android marker file instead. */
	private static boolean isAndroid() {
		try {
			return new File("/system/build.prop").exists();
		} catch (Throwable t) {
			return false;
		}
	}

	/** Detect Windows. */
	private static boolean isWindows() {
		String os = System.getProperty("os.name", "");
		return os.toLowerCase().contains("win");
	}

	/** Detect macOS. */
	private static boolean isMac() {
		String os = System.getProperty("os.name", "");
		String lower = os.toLowerCase();
		return lower.contains("mac") || lower.contains("darwin");
	}

	/**
	 * Detect iOS (PojavLauncher / Amethyst runtime). The JVM there reports
	 * os.name "Linux", so we probe for canonical iOS marker files as well.
	 */
	private static boolean isIOS() {
		String os = System.getProperty("os.name", "");
		if(os.toLowerCase().contains("ios")) return true;
		try {
			return new File("/System/Library/CoreServices/SystemVersion.plist").exists()
					|| new File("/var/mobile").exists();
		} catch (Throwable t) {
			return false;
		}
	}

	/**
	 * Native lib name platform component, e.g. "linux-gnu" or "android".
	 * Returns null on platforms with no native capture support (Windows/macOS/iOS):
	 * the mod then runs in viewer-only mode — local window capture is unavailable,
	 * but shared windows can still be received and rendered.
	 */
	/** ⑤ 修服务器崩溃：org.lwjgl.system.Platform 在纯 Java 的 server jar 里不存在，
	 * 但类初始化（static 块 → openNativeLibraryFromJar）引用它 → 服务端 main 入口
	 * NoClassDefFoundError 直接起不来。LWJGL 的 Platform 也只是解析 os.arch 属性，
	 * 这里用等价语义的 JVM 属性判定替代，消除类初始化对 LWJGL 的依赖。 */
	private static @Nullable String archName() {
		String osArch = System.getProperty("os.arch", "").toLowerCase();
		if(osArch.equals("amd64") || osArch.equals("x86_64") || osArch.equals("i386") || osArch.equals("i686")) return "x86_64";
		if(osArch.equals("aarch64") || osArch.equals("arm64")) return "arm64";
		return null;
	}
	
	private static String nativePlatform() {
		if(isWindows() || isMac() || isIOS()) return null;
		return isAndroid() ? "android" : "linux-gnu";
	}
	
	private static InputStream openNativeLibraryFromJar() {
		InputStream stream = null;
		
		/* Attempt to load the architecture-specific release library first.
		 * A jar may contain multiple builds (libwaylandcraft-linux-gnu-x86_64.so /
		 * libwaylandcraft-linux-gnu-arm64.so / libwaylandcraft-android-*.so); the
		 * unqualified /libwaylandcraft.so is only the build host's library and must
		 * NOT be preferred, otherwise an arm64 device will try to load an x86_64
		 * build. On Android (bionic) we prefer the android build; on desktop the
		 * linux-gnu build. */
		String arch = archName();
		
		if(arch != null) {
			String platform = nativePlatform();
			if(platform != null) {
				String full = platform + "-" + arch;
				stream = loadResource("/libwaylandcraft-" + full + ".so");
				if(stream != null) return stream;
				
				// Fall back to the other platform's build (e.g. an android jar running
				// in an emulator that reports linux-gnu, or a linux jar on android).
				String otherPlatform = (isAndroid() ? "linux-gnu" : "android") + "-" + arch;
				stream = loadResource("/libwaylandcraft-" + otherPlatform + ".so");
				if(stream != null) return stream;
			} else {
				WaylandCraftCommon.LOGGER.info("WaylandCraft local window capture is not supported on this OS; running in viewer-only mode");
			}
		}
		
		/* Attempt to load manually built native library (fallback) */
		stream = loadResource("/libwaylandcraft.so");
		if(stream != null) return stream;
		
		return null;
	}
	
	/**
	 * Load the native library, retrying with bundled dependency .so files
	 * (libxkbcommon/libpipewire/...) if the first attempt fails with
	 * UnsatisfiedLinkError. This is needed on stripped runtimes such as Android
	 * launchers where glibc exists but libxkbcommon.so.0 / libpipewire-0.3.so.0
	 * are absent. Desktop systems resolve their deps from the OS on the first
	 * try and never touch the bundled deps. Pass null for libFile to load from
	 * the system library path (System.loadLibrary fallback).
	 */
	private static void loadNativeLibrary(File libFile) {
		try {
			if(libFile != null) {
				System.load(libFile.getAbsolutePath());
			} else {
				System.loadLibrary("waylandcraft");
			}
		} catch (UnsatisfiedLinkError e) {
			WaylandCraftCommon.LOGGER.warn("Native library load failed ({}); retrying after preloading bundled dependencies...", e.getMessage());
			if(loadBundledNativeDeps()) {
				if(libFile != null) {
					System.load(libFile.getAbsolutePath());
				} else {
					System.loadLibrary("waylandcraft");
				}
				return;
			}
			throw e;
		}
	}
	
	/**
	 * Extract and load the bundled native dependencies listed in the manifest
	 * /native-deps/&lt;linux-gnu-arch&gt;/deps.list (written by CI's collect_deps.py).
	 * The libs are loaded in a dependency-safe retry loop: a lib whose own deps
	 * aren't loaded yet simply fails and is retried on the next pass. Returns
	 * true only if every bundled dep loaded. The manifest is read via
	 * getResourceAsStream because the class's code source location is not
	 * reliably available inside Fabric's KnotClassLoader.
	 */
	private static boolean loadBundledNativeDeps() {
		String arch = archName();
		if(arch == null) return false;
		// On Android (bionic) prefer the android bundle (built against bionic libc);
		// fall back to the linux-gnu bundle for jars that only ship glibc deps.
		String resourceDir = "/native-deps/" + nativePlatform() + "-" + arch + "/";
		InputStream manifestStream = loadResource(resourceDir + "deps.list");
		if(manifestStream == null && isAndroid()) {
			resourceDir = "/native-deps/linux-gnu-" + arch + "/";
			manifestStream = loadResource(resourceDir + "deps.list");
		}
		
		List<String> names = new ArrayList<String>();
		try {
			if(manifestStream == null) {
				WaylandCraftCommon.LOGGER.info("No bundled native dependency manifest under {}", resourceDir);
				return false;
			}
			BufferedReader reader = new BufferedReader(new InputStreamReader(manifestStream));
			String line;
			while((line = reader.readLine()) != null) {
				line = line.trim();
				if(!line.isEmpty()) names.add(line);
			}
			manifestStream.close();
		} catch (IOException e) {
			WaylandCraftCommon.LOGGER.warn("Failed to read bundled native dependency manifest: {}", e.toString());
			return false;
		}
		if(names.isEmpty()) {
			WaylandCraftCommon.LOGGER.info("Bundled native dependency manifest is empty");
			return false;
		}
		
		List<File> files = new ArrayList<File>();
		for(String name : names) {
			try {
				InputStream inputStream = loadResource(resourceDir + name);
				if(inputStream == null) {
					WaylandCraftCommon.LOGGER.warn("Bundled native dep resource '{}' not found", resourceDir + name);
					continue;
				}
				byte[] data = inputStream.readAllBytes();
				inputStream.close();
				
				File temp = File.createTempFile("waylandcraft-", "-" + name);
				temp.deleteOnExit();
				
				FileOutputStream outputStream = new FileOutputStream(temp);
				outputStream.write(data);
				outputStream.close();
				
				files.add(temp);
			} catch (IOException e) {
				WaylandCraftCommon.LOGGER.warn("Failed to extract bundled native dep '{}': {}", name, e.toString());
			}
		}
		
		if(files.isEmpty()) return false;
		
		List<File> remaining = new ArrayList<File>(files);
		Map<String, String> errors = new HashMap<String, String>();
		for(int pass = 0; pass <= remaining.size(); pass++) {
			boolean progress = false;
			Iterator<File> it = remaining.iterator();
			while(it.hasNext()) {
				File f = it.next();
				try {
					System.load(f.getAbsolutePath());
					WaylandCraftCommon.LOGGER.info("Loaded bundled native dependency {}", f.getName());
					it.remove();
					progress = true;
				} catch (UnsatisfiedLinkError e) {
					// dependency not loaded yet; retry on the next pass
					errors.put(f.getName(), e.getMessage());
				}
			}
			if(remaining.isEmpty()) return true;
			if(!progress) break;
		}
		for(File f : remaining) {
			WaylandCraftCommon.LOGGER.warn("Could not load bundled native dependency {}: {}", f.getAbsolutePath(), errors.getOrDefault(f.getName(), "unknown error"));
		}
		return false;
	}
	
	private WaylandCraftBridge(long instance) {
		this.instance = instance;
	}
	
	public static WaylandCraftBridge start() {
		if(!nativeAvailable) {
			throw new UnsatisfiedLinkError("waylandcraft native library is not available on this platform");
		}
		
		long eglDisplay = GLFWNativeEGL.glfwGetEGLDisplay();
		if(eglDisplay == 0) {
			throw new RuntimeException("Failed to get EGL display!");
		}

		// Wayland 后端下拿到 wl_display 指针，供 native 做系统输入法穿透；
		// X11/XWayland 后端返回 0，穿透自动禁用（graceful fallback）。
		// v1.5.3 平台判门：非 Wayland 平台上 glfwGetWaylandDisplay() 本身会触发
		// GLFW API 错误 65550（PlatformError）刷 ERROR 噪声。先查 glfwGetPlatform()
		// （javap 已验证 lwjgl-glfw 3.4.1：glfwGetPlatform() 与 GLFW_PLATFORM_WAYLAND
		// =393219 均存在），非 Wayland 直接按 0 处理，不再调用平台专属 getter。
		long waylandDisplay = GLFW.glfwGetPlatform() == GLFW.GLFW_PLATFORM_WAYLAND
			? GLFWNativeWayland.glfwGetWaylandDisplay()
			: 0;
		WaylandCraftCommon.LOGGER.info("[waylandcraft][system_ime] Java side: eglDisplay=0x{} waylandDisplay=0x{} (0 == X11/XWayland backend)", Long.toHexString(eglDisplay), Long.toHexString(waylandDisplay));

		long handle = init(GLFW.Functions.GetProcAddress, eglDisplay, waylandDisplay);
		return new WaylandCraftBridge(handle);
	}
	
	protected WLCToplevel getOrCreateToplevel(long topLevelHandle) {
		for(WLCToplevel toplevel : toplevels) {
			if(toplevel.getHandle() == topLevelHandle) {
				healDeadRootSurface(toplevel, toplevelSurface(this.instance, topLevelHandle));
				return toplevel;
			}
		}
		WLCToplevel toplevel = new WLCToplevel(topLevelHandle);

		long surfaceHandle = toplevelSurface(this.instance, topLevelHandle);
		WLCSurface surface = getOrCreateSurface(surfaceHandle);
		toplevel.surface = surface;

		toplevels.add(toplevel);
		return toplevel;
	}

	/**
	 * v1.4.4 自愈（用户实测"窗口第一帧后永久冻结、mapped:0、无图标"根因层）：
	 * updateSurfaceTree 一次瞬时异常会让 root 未标 visited，被同 tick 尾部的
	 * deleteUnvisitedSurfaces 销毁（handle 置 0）。旧逻辑对已存在窗口的
	 * 死 root **永不重建**——此后 sendFrame/buffer 消费/图标捕获永远不再触及
	 * 这个窗口，且全程零日志。这里检测 root 失活就重新向 native 取 root
	 * surface 重建（framebuffer 一并作废重建，wasMapped 由下轮自然回翻，
	 * 窗口重新走 newToplevels 注册链）。
	 */
	private void healDeadRootSurface(WLCAbstractWindow window, long freshRootHandle) {
		WLCSurface root = window.getSurfaceTree();
		if(root != null && root.isAlive()) return;
		if(freshRootHandle == 0) return; // native 侧窗口已亡：等 deleteNonExisting* 正常回收
		WLCSurface fresh = getOrCreateSurface(freshRootHandle);
		if(fresh == root && root != null && !root.isAlive()) {
			// getOrCreateSurface 复用同一失活对象时强制换新，避免 0 句柄僵尸
			fresh = new WLCSurface(freshRootHandle);
			surfaces.add(fresh);
		}
		window.surface = fresh;
		window.lastChild = null;
		if(window.framebuffer != null) {
			framebuffers.remove(window.framebuffer);
			window.framebuffer = null;
		}
		WaylandCraftCommon.LOGGER.info("[waylandcraft] healed dead root surface of window 0x{} (rebuilt from native handle 0x{})",
			Long.toHexString(window.getHandle()), Long.toHexString(freshRootHandle));
	}
	
	public WLCToplevel[] getNewToplevels() {
		WLCToplevel[] toplevels = newToplevels.toArray(WLCToplevel[]::new);
		newToplevels.clear();
		
		return toplevels;
	}
	
	protected WLCPopup getOrCreatePopup(long handle) {
		for(WLCPopup popup : popups) {
			if(popup.getHandle() == handle) {
				// v1.4.4：与 toplevel 同纪律的死 root 自愈
				healDeadRootSurface(popup, popupSurface(this.instance, handle));
				return popup;
			}
		}
		WLCPopup popup = new WLCPopup(handle);
		
		long surfaceHandle = popupSurface(this.instance, handle);
		WLCSurface surface = getOrCreateSurface(surfaceHandle);
		popup.surface = surface;
		
		popup.parentHandle = popupParent(this.instance, handle);
		
		popups.add(popup);
		return popup;
	}
	
	protected WLCSurface getOrCreateSurface(long handle) {
		for(WLCSurface surface : surfaces) {
			if(surface.getHandle() == handle) return surface;
		}
		WLCSurface surface = new WLCSurface(handle);
		surfaces.add(surface);
		return surface;
	}
	
	protected DmabufTexture getDmabuf(long handle) {
		for(DmabufTexture dmabuf : dmabufs) {
			if(dmabuf.handle == handle) return dmabuf;
		}
		return null;
	}
	
	protected void addDmabuf(DmabufTexture dmabuf) {
		dmabufs.add(dmabuf);
	}
	
	private void deleteNonExistingToplevels(long[] remainingHandles) {
		ArrayList<WLCToplevel> toplevels_new = new ArrayList<WLCToplevel>();
		for(WLCToplevel toplevel : this.toplevels) {
			if(ArrayUtils.contains(remainingHandles, toplevel.getHandle())) {
				toplevels_new.add(toplevel);
			}
			else {
				freeToplevel(this.instance, toplevel.takeHandle());
			}
		}
		this.toplevels = toplevels_new;
	}
	
	private void deleteNonExistingPopups(long[] remainingHandles) {
		ArrayList<WLCPopup> popups_new = new ArrayList<WLCPopup>();
		for(WLCPopup popup : this.popups) {
			if(ArrayUtils.contains(remainingHandles, popup.getHandle())) {
				popups_new.add(popup);
			}
			else {
				freePopup(this.instance, popup.takeHandle());
			}
		}
		this.popups = popups_new;
	}
	
	private void updateDmabufs() {
		long[] remainingHandles = dmabufs(instance);
		ArrayList<DmabufTexture> dmabufs_new = new ArrayList<DmabufTexture>();
		for(DmabufTexture dmabuf : this.dmabufs) {
			// If the dmabuf texture is not attached to a real wl_buffer anymore, free the EGL resources
			boolean retained = ArrayUtils.contains(remainingHandles, dmabuf.handle);
			if(!retained) dmabuf.freeEGL();
			
			// Remove it from the list and free the texture if no longer attached to any surface
			boolean used = false;
			for(WLCSurface surface : surfaces) {
				if(surface.getBuffer() == dmabuf) {
					used = true;
					break;
				}
			}
			if(retained || used) {
				dmabufs_new.add(dmabuf);
			}
			else {
				dmabuf.doReleaseTexure();
			}
		}
		this.dmabufs = dmabufs_new;
	}
	
	private void deleteUnvisitedSurfaces() {
		// v1.4.4 Fix C（root 免误杀）：树遍历一次瞬时异常≠窗口死亡——所有
		// 仍在册窗口（deleteNonExisting* 之后存活的）的当前 root 在删除扫描
		// 前重新标 visited，杜绝"异常→root 销毁→sendFrame/release 永久饥饿"
		// 的死亡链起点。真死的窗口先被 deleteNonExisting* 摘出列表，其
		// surface 不再受保护，照常回收，无泄漏面变化。
		for(WLCAbstractWindow window : toplevels) {
			WLCSurface root = window.getSurfaceTree();
			if(root != null && root.isAlive()) root.visited = true;
		}
		for(WLCAbstractWindow window : popups) {
			WLCSurface root = window.getSurfaceTree();
			if(root != null && root.isAlive()) root.visited = true;
		}
		ArrayList<WLCSurface> surfaces_new = new ArrayList<WLCSurface>();
		for(WLCSurface surface : this.surfaces) {
			if(surface.visited) {
				surfaces_new.add(surface);
			}
			else {
				surface.destroy();
				freeSurface(this.instance, surface.takeHandle());
			}
		}
		this.surfaces = surfaces_new;
	}
	
	private void findPopupParent(WLCPopup popup) {
		// Popups cannot change their parent, so if one is found, it's the one
		if(popup.parent != null) return;
		
		for(WLCToplevel toplevel : toplevels) {
			if(toplevel.getHandle() == popup.parentHandle) {
				popup.parent = toplevel;
				return;
			}
		}
		
		for(WLCPopup popup2 : popups) {
			if(popup2.getHandle() == popup.parentHandle) {
				popup.parent = popup2;
				return;
			}
		}
	}
	
	public void update() {
		ProfilerFiller profiler = Profiler.get();
		profiler.push("wayland");
		
		// Update wayland clients
		profiler.push("update");
		update(this.instance);
		profiler.pop();
		
		// Find all available toplevels and delete ones that no longer exist
		long[] toplevelHandles = toplevels(instance);
		deleteNonExistingToplevels(toplevelHandles);
		
		// Find all available popups and delete ones that no longer exist
		long[] popupHandles = popups(instance);
		deleteNonExistingPopups(popupHandles);
		
		long[] minimizeRequests = minimizeReq(instance);
		long[] maximizeRequests = maximizeReq(instance);
		long[] unmaximizeRequests = unmaximizeReq(instance);
		long[] fullscreenRequests = fullscreenReq(instance);
		long[] unfullscreenRequests = unfullscreenReq(instance);
		long[] fullscreened = fullscreened(instance);
		
		int[] moveRequest = moveRequest(instance);
		if(moveRequest != null) {
			lastMoveRequestSerial = moveRequest[0];
		}
		
		int[] resizeRequest = resizeRequest(instance);
		if(resizeRequest != null) {
			lastResizeRequest = new ResizeRequest(resizeRequest[0], resizeRequest[1]);
		}
		
		// Reset surface visited state
		for(WLCSurface surface : surfaces) {
			surface.visited = false;
		}
		
		profiler.push("surfaces");
		// Create new toplevels when necessary
		// Update surface tree geometry and properties of all toplevels
		for(long handle : toplevelHandles) {
			WLCToplevel toplevel = getOrCreateToplevel(handle);
			WLCSurface root = toplevel.getSurfaceTree();
			// v0.12.4 修：双层防御。Rust 侧 `update_surface_tree` 已把"surface not alive"
			// 降级为返回 null，但 wayland 异步模型下 surface 在两次 native 调用间
			// 仍可能暴毙（用户关窗口）。这里再加 try/catch：失败仅跳过本 toplevel，
			// **不**让 RuntimeException 一路冒到 MC tick 致命崩溃（之前 v0.10 早期
			// 真实炸过——日志里"FATAL updateSufaceTree: surface is not alive"）。
			try {
				toplevel.lastChild = updateSurfaceTree(this.instance, root);
				toplevel.treeErrorWarned = false; // 恢复健康后允许再次报警
			} catch (RuntimeException e) {
				// v1.4.4 Fix D：System.err 不进 latest.log——"第一因"从此不可见
				// 正是这次排障耗掉四轮实测的代价。改为 LOGGER 每窗口一次性 warn。
				if(!toplevel.treeErrorWarned) {
					toplevel.treeErrorWarned = true;
					WaylandCraftCommon.LOGGER.warn("[waylandcraft] updateSurfaceTree(toplevel 0x{}) failed: {}（跳过此 toplevel，下帧自愈重试）",
						Long.toHexString(toplevel.getHandle()), e.toString());
				}
				toplevel.lastChild = null;
				continue;
			}

			updateGeometry(toplevel);
			toplevel.title = toplevelTitle(toplevel.getHandle());
			toplevel.appID = toplevelAppID(toplevel.getHandle());
			toplevel.pid = toplevelPid(this.instance, toplevel.getHandle());
			// v1.6.4 任务2：xdg_toplevel.parent（transient-for）→ 父 toplevel 句柄（0=无/未知）
			toplevel.parentHandle = toplevelParent(this.instance, toplevel.getHandle());

			if(ArrayUtils.contains(minimizeRequests, handle)) toplevel.requests.minimize = true;
			if(ArrayUtils.contains(maximizeRequests, handle)) toplevel.requests.maximize= true;
			if(ArrayUtils.contains(unmaximizeRequests, handle)) toplevel.requests.unmaximize = true;
			if(ArrayUtils.contains(fullscreenRequests, handle)) toplevel.requests.fullscreen = true;
			if(ArrayUtils.contains(unfullscreenRequests, handle)) toplevel.requests.unfullscreen = true;

			toplevel.fullscreen = ArrayUtils.contains(fullscreened, handle);
		}

		// Create new popups when necessary
		// Update surface tree geometry, parent relationships and offsets of all popups
		for(long handle : popupHandles) {
			WLCPopup popup = getOrCreatePopup(handle);
			findPopupParent(popup);

			int[] offset = popupOffset(handle);
			popup.offsetX = offset[0];
			popup.offsetY = offset[1];

			WLCSurface root = popup.getSurfaceTree();
			// 同上防御：popup surface 暴毙是合法 wayland 事件
			try {
				popup.lastChild = updateSurfaceTree(this.instance, root);
				popup.treeErrorWarned = false;
			} catch (RuntimeException e) {
				if(!popup.treeErrorWarned) {
					popup.treeErrorWarned = true;
					WaylandCraftCommon.LOGGER.warn("[waylandcraft] updateSurfaceTree(popup 0x{}) failed: {}（跳过此 popup，下帧自愈重试）",
						Long.toHexString(popup.getHandle()), e.toString());
				}
				popup.lastChild = null;
				continue;
			}
			updateGeometry(popup);
		}
		
		long dndIconHandle = dndIcon(instance);
		if(dndIconHandle != 0) {
			WLCSurface dndIconSurface = getOrCreateSurface(dndIconHandle);
			if(dndIcon != null && dndIcon.surface != dndIconSurface) dndIcon = null;
			if(dndIcon == null) dndIcon = new IconSurface(dndIconSurface);
			
			try {
				updateSurfaceData(instance, dndIcon.surface);
			} catch (RuntimeException e) {
				System.err.println("[waylandcraft] updateSurfaceData(dndIcon) failed: " + e.getMessage());
			}
			dndIcon.surface.visited = true;
		}
		else {
			dndIcon = null;
		}
		
		// All surface trees have now been walked. Now delete all unvisited surfaces
		deleteUnvisitedSurfaces();
		profiler.pop();
		
		// Resolve surface parent handles to actual surfaces
		for(WLCSurface surface : surfaces) {
			if(surface.parentHandle != 0) {
				surface.parent = getOrCreateSurface(surface.parentHandle);
			}
			else {
				surface.parent = null;
			}
		}
		
		List<WLCAbstractWindow> allWindows = Stream.of(toplevels, popups).flatMap((l) -> l.stream()).collect(Collectors.toList());
		
		// Update all surface buffers
		for(WLCAbstractWindow window : allWindows) {
			WLCSurface root = window.getSurfaceTree();
			for(WLCSurface surface = root; surface != null; surface = surface.getNextChild()) {
				try {
					updateSurfaceData(instance, surface);
					surface.dataErrorWarned = false;
				} catch (RuntimeException e) {
					// v1.4.4 Fix D：进 latest.log，每 surface 一次（恢复健康后重置）
					if(!surface.dataErrorWarned) {
						surface.dataErrorWarned = true;
						WaylandCraftCommon.LOGGER.warn("[waylandcraft] updateSurfaceData(surface 0x{}) failed: {}",
							Long.toHexString(surface.getHandle()), e.toString());
					}
				}
				calculateSubpos(surface);
			}
		}
		
		for(WLCToplevel toplevel : toplevels) {
			boolean mapped = toplevel.isMapped();
			if(mapped && !toplevel.wasMapped) {
				newToplevels.add(toplevel);
			}
			toplevel.wasMapped = mapped;
		}
		
		profiler.push("framebuffer");
		updateFramebuffers();
		profiler.pop();
		
		updateDmabufs();
		
		updateFocusOrder();
		
		// Do client frame callbacks
		for(WLCSurface surface : surfaces) {
			sendFrame(surface.getHandle());
		}
		
		profiler.pop();
	}
	
	private void updateFramebuffers() {
		List<WLCAbstractWindow> allWindows = Stream.of(toplevels, popups).flatMap((l) -> l.stream()).collect(Collectors.toList());
		
		// Render windows
		for(WLCAbstractWindow window : allWindows) {
			if(window.framebuffer == null) {
				window.framebuffer = new WindowFramebuffer(window.getSurfaceTree());
				framebuffers.add(window.framebuffer);
			}
			window.framebuffer.render();
		}
		
		// Render dnd icon
		if(dndIcon != null) {
			if(dndIcon.framebuffer == null) {
				dndIcon.framebuffer = new WindowFramebuffer(dndIcon.surface);
				framebuffers.add(dndIcon.framebuffer);
			}
			dndIcon.framebuffer.render();
		}
		
		// Cleanup unused framebuffers
		ArrayList<WindowFramebuffer> usedFramebuffers = new ArrayList<WindowFramebuffer>();
		for(WindowFramebuffer framebuffer : framebuffers) {
			if(framebuffer.surfaceTree.isAlive()) {
				usedFramebuffers.add(framebuffer);
			}
			else {
				framebuffer.destroy();
			}
		}
		framebuffers.retainAll(usedFramebuffers);
		
		WindowFramebuffer.endFrame();
	}
	
	private void updateGeometry(WLCAbstractWindow window) {
		int[] data = surfaceXDGGeometry(window.surface.getHandle());
		SurfaceGeometry geometry;
		
		if(data == null) {
			geometry = new SurfaceGeometry(0, 0, window.surface.width(), window.surface.height());
		}
		else {
			geometry = new SurfaceGeometry(data[0], data[1], data[2], data[3]);
		}
		
		window.geometry = geometry;
	}
	
	private void calculateSubpos(WLCSurface surface) {
		if(surface.parent != null) {
			calculateSubpos(surface.parent);
			surface.xSubpos = surface.parent.xSubpos + surface.xoff;
			surface.ySubpos = surface.parent.ySubpos + surface.yoff;
		}
		else {
			surface.xSubpos = 0;
			surface.ySubpos = 0;
		}
	}
	
	/**
	 * v1.6.2（审计 P0#2）：句柄/合成器相关查询入口的**线程亲和留痕**——每方法
	 * 至多一条 WARN（去重集合），不抛异常（热路径纪律），verbose 档逐次一行 info。
	 *
	 * 合同：toplevels/popups 是普通 ArrayList（并发访问 = CME/撕裂读），且
	 * toplevelPid/getSatelliteDisplay 等触碰 native jptr_to_instance! 的合成器裸
	 * 指针——渲染线程可在任意帧 free 同句柄（窗口销毁/surface 树重建），跨线程
	 * 调用即 UAF 窗口（v1.6.1 崩溃审计主嫌家族）。全部合法调用点均在客户端线程
	 * （tick/render/GLFW 回调/命令主线程）。无 MC 客户端实例的环境（单测/纯 JVM
	 * 诊断）无法判定 → 整体静默跳过；异常吞掉——留痕绝不影响功能。
	 */
	private final java.util.Set<String> offThreadWarned = java.util.concurrent.ConcurrentHashMap.newKeySet();

	private void warnIfOffClientThread(String method) {
		try {
			net.minecraft.client.Minecraft mc = net.minecraft.client.Minecraft.getInstance();
			if(mc == null || mc.isSameThread()) return;
			if(offThreadWarned.add(method)) {
				WaylandCraftCommon.LOGGER.warn("[waylandcraft][thread] bridge.{}() ran off the client thread (thread={}) — "
								+ "compositor-handle queries must stay on the render thread (further off-thread calls of this method muted)",
						method, Thread.currentThread().getName());
			}
			if(dev.evvie.waylandcraft.utils.WcLogging.verbose()) {
				WaylandCraftCommon.LOGGER.info("[waylandcraft][thread] bridge.{}() thread={}",
						method, Thread.currentThread().getName());
			}
		} catch(Throwable ignored) {
			// 非客户端环境（类不存在/未初始化）：静默
		}
	}

	public WLCToplevel[] getToplevels() {
		warnIfOffClientThread("getToplevels");
		return toplevels.toArray(new WLCToplevel[toplevels.size()]);
	}
	
	public WLCToplevel[] getMappedToplevels() {
		warnIfOffClientThread("getMappedToplevels");
		return toplevels.stream().filter((t) -> t.isMapped()).toArray(WLCToplevel[]::new);
	}
	
	public WLCToplevel getToplevel(long handle) {
		warnIfOffClientThread("getToplevel");
		return toplevels.stream().filter((w) -> w.getHandle() == handle).findAny().orElse(null);
	}
	
	/**
	 * 注册捕获的虚拟 Toplevel
	 */
	public void registerCapturedToplevel(WLCToplevel toplevel) {
		toplevels.add(toplevel);
		newToplevels.add(toplevel);
	}
	
	/**
	 * 注销捕获的虚拟 Toplevel
	 */
	public void unregisterCapturedToplevel(WLCToplevel toplevel) {
		toplevels.remove(toplevel);
		newToplevels.remove(toplevel);
		focusOrder.remove(toplevel);
	}
	
	/**
	 * 获取桌面窗口列表（通过 /proc）
	 * 返回格式：["pid:cmdline", ...]
	 */
	public String[] getDesktopWindows() {
		warnIfOffClientThread("getDesktopWindows");
		return getDesktopWindows(this.instance);
	}

	public WLCPopup[] getPopups() {
		warnIfOffClientThread("getPopups");
		return popups.toArray(new WLCPopup[popups.size()]);
	}

	public WLCPopup[] getMappedPopups() {
		warnIfOffClientThread("getMappedPopups");
		return popups.stream().filter((t) -> t.isMapped()).toArray(WLCPopup[]::new);
	}
	
	public String getSocket() {
		return socket(this.instance);
	}
	
	/** 获取 xwayland-satellite 的 X display（如 ":2"）；未启动 satellite 时返回空串。
	 *  v1.6.2（审计 P0#2）：合成器实例指针 JNI——客户端线程独占（留痕见 warnIfOffClientThread）。 */
	public String getSatelliteDisplay() {
		warnIfOffClientThread("getSatelliteDisplay");
		return getSatelliteDisplay(this.instance);
	}

	/** 收集全子系统 JSON 状态报告（v0.13.4 status.log 系统）；javaThread 为当前 Java 线程名 */
	public String getStatusReport(String javaThread) {
		return getStatusReportNative(this.instance, javaThread);
	}

	/** 获取原生 wayland 窗口所属客户端进程 PID（SO_PEERCRED）；0 = 未知/X11 窗口。
	 *  v1.6.2（审计 P0#2）：native jptr_to_instance! 无校验，跨线程 = UAF——
	 *  音频链路已改主线程快照（AudioCaptureManager.snapshotWindow），此处留痕兜底。 */
	public int toplevelPid(long topLevelHandle) {
		warnIfOffClientThread("toplevelPid");
		return toplevelPid(this.instance, topLevelHandle);
	}
	
	/** v1.6.4 任务2：xdg_toplevel 的父 toplevel 句柄；0=无父/父不在已知 toplevel 表。
	 *  与 toplevelPid 同款线程留痕（触碰 native 合成器句柄表，须在客户端线程调用）。 */
	public long toplevelParent(long topLevelHandle) {
		warnIfOffClientThread("toplevelParent");
		return toplevelParent(this.instance, topLevelHandle);
	}

	public boolean inputRegionContains(WLCSurface surface, double x, double y) {
		return checkInputRegion(surface.getHandle(), x, y);
	}
	
	public void sendMotion(double x, double y) {
		pointerMotion(instance, x, y);
	}
	
	public void sendMotionRefocus(WLCSurface surface, double x, double y) {
		pointerMotionFocus(instance, surface.getHandle(), x, y);
	}
	
	public void sendRelativeMotion(double dx, double dy) {
		pointerRelMotion(instance, dx, dy);
	}
	
	public void sendMotionOutside() {
		pointerLeave(instance);
	}
	
	public boolean maybeLockPointer(WLCSurface surface) {
		return maybePointerLock(instance, surface.getHandle());
	}
	
	public void unlockPointer() {
		pointerUnlock(instance);
	}
	
	public int sendButton(int button, int state) {
		return pointerButton(instance, button, state);
	}
	
	public void sendScroll(int axis, double value) {
		pointerAxis(instance, axis, value);
	}
	
	public CursorShape getCursorShape() {
		return CursorShape.fromId(cursorShape(instance));
	}
	
	public void focusSurface(@Nullable WLCToplevel toplevel) {
		long handle = 0;
		if(toplevel != null) {
			handle = toplevel.getHandle();
		}
		
		keyboardFocus(instance, handle);
		
		// Make toplevel most recently focused
		if(toplevel != null) {
			focusOrder.remove(toplevel);
			focusOrder.addLast(toplevel);
		}
	}
	
	public void activateKeyboard() {
		keyboardActivate(instance);
	}
	
	public void deactivateKeyboard() {
		keyboardDeactivate(instance);
	}
	
	private void updateFocusOrder() {
		focusOrder.removeIf((t) -> !toplevels.contains(t));
		for(WLCToplevel toplevel : toplevels) {
			if(!focusOrder.contains(toplevel)) focusOrder.addLast(toplevel);
		}
	}
	
	// Find the most recently focused toplevel that exists
	public WLCToplevel getMostRecentFocus() {
		updateFocusOrder();
		return focusOrder.peekLast();
	}
	
	// Find the most recently focused toplevel that exists
	public Stream<WLCToplevel> getMostToLeastRecentFocus() {
		updateFocusOrder();
		return focusOrder.reversed().stream();
	}
	
	public void pressKey(int scancode) {
		keyboardInput(instance, scancode, 1);
	}
	
	public void releaseKey(int scancode) {
		keyboardInput(instance, scancode, 0);
	}
	
	/** 重复按键（长按）透传：Rust keyboardInput 三态 action=2（REPEAT），
	 * 由 xkb 状态机在 repeat 后输出对应字符/修饰位。REPEAT 不更新 xkb_state，
	 * 只把事件发进窗口（修复长按失效根因）。 */
	public void repeatKey(int scancode) {
		keyboardInput(instance, scancode, 2);
	}
	
	public void internalKeyUpdate(int scancode, boolean pressed) {
		keyboardUpdate(instance, scancode, pressed);
	}
	
	/** v1.4.6：把平台 Caps Lock 真值（glfwGetKey CAPS_LOCK）同步进 seat 的 xkb
	 * locked 位并给已聚焦键盘重发 modifiers（大小写反转修复）。 */
	public void syncCapsLock(boolean capsOn) {
		syncCapsLock(instance, capsOn);
	}
	
	/** 让 Rust 侧 [kb-debug] 日志同时写入指定文件（默认只进 stderr）。
	 * bridge 初始化后立即调用，路径用 .minecraft/waylandcraft-kb.log，
	 * 用户上传该文件即可定位 Rust 侧键盘链路。 */
	public void setKbLogFile(String path) {
		setKbLogFileNative(path);
	}
	
	/** 让 Rust 侧 [audio] 全链路日志同时写入指定文件（默认只进 stderr）。
	 * bridge 初始化后立即调用，路径用 .minecraft/waylandcraft-audio.log。
	 * 覆盖：PID→拓扑枚举→节点匹配→stream 建连→pw-link→process 回调。 */
	public void setAudioLogFile(String path) {
		setAudioLogFileNative(path);
	}
	
	/** 让 Rust 侧 [system_ime] 全链路日志同时写入指定文件（默认只进 stderr）。
	 * bridge 初始化后立即调用，路径用 .minecraft/waylandcraft-ime.log。
	 * 覆盖：probe→connect→registry/globals→enter/leave→enable 状态机→
	 * commit/preedit→错误。任何一步失败都能从该文件瞬间定位。 */
	public void setImeLogFile(String path) {
		setImeLogFileNative(path);
	}
	
	/** 静态版：必须在 WaylandCraftBridge.start()（native 初始化）之前调用，
	 * 这样 SystemIme 的 BUILD/PHASE 初始化日志也能写入日志文件。 */
	public static void setImeLogFileStatic(String path) {
		setImeLogFileNative(path);
	}

	/** 跑完整输入法故障链诊断（Rust 端 v0.11.0+ 已实现，Java 端 v0.12.4 接入）。
	 *
	 * 返回 JSON 字符串（含 [PASS]/[FAIL] + 根因 + 修复建议）。返回 null 表示
	 * bridge 未初始化或 instance 无效；返回空串表示诊断跑完无问题。
	 *
	 * 关键：仅声明 native 方法不够——必须也提供 wrapper 给 Java 代码调用，
	 * 否则 `wl ime diagnostic` 命令接入不到。
	 */
	public String runImeDiagnostic() {
		if(!nativeAvailable || instance == 0) return null;
		try {
			return runImeDiagnosticNative(instance);
		} catch (UnsatisfiedLinkError | RuntimeException e) {
			WaylandCraftCommon.LOGGER.warn("runImeDiagnostic unavailable: {}", e.toString());
			return null;
		}
	}

	/** Minecraft 窗口重新获得 OS 键盘焦点时调用（GLFW focus 回调驱动）。
	 * 输入法穿透层据此做一次性事件驱动的焦点重协商：
	 * 若穿透 text_input 因创建晚于宿主焦点分配而收不到 enter
	 * （KWin 已知行为），在此重建 text_input 触发宿主重新评估。
	 * 替代已删除的 15 秒定时轮询。 */
	public void notifyHostFocusGained() {
		notifyHostFocusGainedNative(instance);
	}

	/** 取候选窗快照（JSON）。Java 每帧轮询；返回空串表示无新快照。
	 * 字段：visible / cursor / page_size / orientation / candidates / labels。
	 * 数据源：ibus UpdateLookupTable / fcitx5 UpdateClientSideUI 归一化。 */
	public String takeLookupTable() {
		return takeLookupTableNative(instance);
	}

	/** 轮询嵌套 fcitx5 候选窗帧（zwp_input_popup_surface_v2 像素，Phase 1/2）。
	 * 编码（小端）：[w i32][h i32][seq u32][visible u8][argb w*h*4]；
	 * **null = 无新状态**（零拷贝，native 侧 epoch 判定）。解码入口见
	 * {@code ImeCandidateOverlay.decode}。 */
	public byte[] imePopupFrame() {
		return imePopupFrameNative(instance);
	}

	/** 中文引擎工作态（角标原料，状态透明度）：im2 端点在位 + 会话激活 +
	 * 最近一次交付批次携带非空预编辑。纯读零拷贝，每 tick 轮询安全。
	 * **协议限制**：im2 不向合成器暴露引擎名——true 的语义是「有预编辑/
	 * 候选流的中文引擎工作态」，不是「引擎 == 拼音」。 */
	public boolean imePopupWorkState() {
		return imePopupWorkStateNative(instance);
	}

	/** 世界形态候选窗锚定原料（sync14）：最近一次 ti3 光标矩形
	 * {@code [x, y, w, h]}（聚焦应用 surface 像素坐标，与候选窗帧同源）；
	 * **null = 应用尚未上报 set_cursor_rectangle**——世界渲染回退锚窗口
	 * quad 底部中央。独立只读通道，不消耗 popup epoch、与
	 * {@code ime_popup_frame} 的 13 字节头编码合同正交。 */
	public int[] imePopupAnchor() {
		return imePopupAnchorNative(instance);
	}

	/** {@code /wl ime info}：nested/种子引擎/候选窗统计/工作态/路由 多行报告。 */
	public String imeInfo() {
		return imeInfoNative(instance);
	}

	/** 候选窗区域点击回传（Phase 3）。x/y = popup surface 局部像素；
	 * button = evdev 码（BTN_LEFT=0x110）；native 侧向 popup surface 发
	 * wl_pointer enter/motion/button（进帧序列），候选命中/上屏由 fcitx5
	 * 自己的 InputPanel 完成（waylandpointer.cpp / inputwindow.cpp 取证）。 */
	public void imePopupClick(int x, int y, int button, boolean pressed) {
		imePopupClickNative(instance, x, y, button, pressed);
	}

	/** 候选窗区域滚轮回传（Phase 3）。x/y = popup 局部像素（axis 也需
	 * 聚焦坐标）；dy = GLFW 语义（正=向上）。一个 notch → wl_pointer.axis
	 * vertical 值 ±10.0（fcitx5 阈值 2560 fixed，waylandinputwindow.cpp ::axis）。 */
	public void imePopupAxis(int x, int y, double dy) {
		imePopupAxisNative(instance, x, y, dy);
	}

	/** 候选窗用户操作 → 宿主输入法。
	 * action: 0=选字(arg=当前页内下标) 1=上一页 2=下一页。
	 * fcitx5 走 SelectCandidate/PrevPage/NextPage 专用方法；ibus portal
	 * 无候选方法（忽略，候选操作走按键通路）。 */
	public void candidateNav(int action, int arg) {
		candidateNavNative(instance, action, arg);
	}

	/** 上报焦点文本框光标的屏幕坐标（桌面候选窗锚点，防漂移）。
	 * 候选窗由桌面输入法框架显示（fcitx5 kimpanel / ibus panel / GNOME 集成），
	 * 本方法只负责把锚点报准：x/y = 光标左上角，w/h = 光标尺寸。
	 * 光标移动/文本变化时调用。 */
	public void updateCursorRect(int x, int y, int w, int h) {
		updateCursorRectNative(instance, x, y, w, h);
	}
	
	/** 查询 Rust 侧音频捕获链路状态（JSON 字符串），供 /wl audio status 展示。 */
	public String audioCaptureStatus() {
		return audioCaptureStatusNative(instance);
	}
	
	/**
	 * 用户显式交互 resize（/wl resize 命令与 ResizeGrab 拖拽共用入口）。
	 * v1.6.4 任务1：
	 *  - 目标尺寸只受窗口自身 1..10000 边界约束，不受全局分辨率限制；
	 *  - 写入 toplevel 首选尺寸（全屏优先使用）；这里也是唯一写入口，
	 *    unfullscreen/maximize 恢复/模板等 resizeToplevel 路径不会覆盖它。
	 */
	public void resizeToplevelInteractive(WLCToplevel toplevel, int width, int height) {
		dev.evvie.waylandcraft.WindowSizePolicy.Resolution target =
				dev.evvie.waylandcraft.WindowSizePolicy.userResizeTarget(width, height);
		toplevel.preferredWidth = target.width();
		toplevel.preferredHeight = target.height();
		toplevelResize(toplevel.getHandle(), target.width(), target.height(), true);
	}
	
	public void resizeToplevel(WLCToplevel toplevel, int width, int height) {
		toplevelResize(toplevel.getHandle(), width, height, false);
	}
	
	public void resizeToplevelOverride(WLCToplevel toplevel, int width, int height) {
		toplevelResizeOvr(toplevel.getHandle(), width, height);
	}
	
	public void maximizeToplevel(WLCToplevel toplevel) {
		toplevelMaximize(instance, toplevel.getHandle());
	}

	/**
	 * v1.6.7：请求合成器优雅关闭 xdg_toplevel（发送 xdg_toplevel.close）。
	 * 与 force 终止进程树不同，窗口所属应用仍可保存/拒绝关闭。
	 * native 缺失（旧 .so）时静默跳过，不致命。
	 */
	public void closeToplevel(WLCToplevel toplevel) {
		if(toplevel == null || !nativeAvailable || instance == 0) return;
		warnIfOffClientThread("toplevelClose");
		try {
			toplevelClose(toplevel.getHandle());
		} catch(Throwable t) {
			WaylandCraftCommon.LOGGER.warn("[close] toplevelClose unavailable: {}", t.toString());
		}
	}
	
	/**
	 * 全屏 toplevel。v1.6.4 任务1：优先下发用户显式设定的首选尺寸（/wl resize/拖拽），
	 * 未设则传 (0,0) 由 native 走 output.size()（旧行为/全局分辨率档）。
	 */
	public void fullscreenToplevel(WLCToplevel toplevel) {
		dev.evvie.waylandcraft.WindowSizePolicy.Resolution pref =
				dev.evvie.waylandcraft.WindowSizePolicy.fullscreenPreference(
						toplevel.preferredWidth, toplevel.preferredHeight);
		int width = pref != null ? pref.width() : 0;
		int height = pref != null ? pref.height() : 0;
		toplevelFullscreen(instance, toplevel.getHandle(), width, height);
	}
	
	public Integer checkMoveRequest() {
		if(lastMoveRequestSerial == null) return null;
		int serial = lastMoveRequestSerial.intValue();
		lastMoveRequestSerial = null;
		return serial;
	}
	
	public ResizeRequest checkResizeRequest() {
		if(lastResizeRequest == null) return null;
		ResizeRequest req = lastResizeRequest;
		lastResizeRequest = null;
		return req;
	}
	
	public void resizeOutput(int width, int height) {
		outputResize(instance, width, height);
	}
	
	public void setOutputBounds(int width, int height) {
		outputSetBounds(instance, width, height);
	}

	/**
	 * v1.6.6：新窗口默认尺寸（全局分辨率显式档下发；0,0 清除回跟随 output）。
	 * native 名与 Rust bind_java_type 注册表逐字一致（setWindowDefaultSize），
	 * 旧 .so 缺符号时静默跳过（不致命）。
	 */
	public void setDefaultWindowSize(int width, int height) {
		if(!nativeAvailable || instance == 0) return;
		try {
			setWindowDefaultSize(instance, width, height);
		} catch(Throwable t) {
			WaylandCraftCommon.LOGGER.warn("[window-size] setWindowDefaultSize unavailable: {}", t.toString());
		}
	}
	
	public Size getOutputSize() {
		int[] size = outputSize(instance);
		return new Size(size[0], size[1]);
	}
	
	public Size getOutputBounds() {
		int[] size = outputBounds(instance);
		return new Size(size[0], size[1]);
	}
	
	public RawDesktopEntry loadDesktopEntry(File path) {
		return loadDesktopEntry(instance, path.getAbsolutePath());
	}
	
	public RawDesktopEntry[] loadSystemDesktopEntries() {
		return loadDesktopEntries(instance);
	}
	
	public boolean renderSVG(File file, int width, int height, long bufferPtr) {
		return renderSVG(file.getAbsolutePath(), width, height, bufferPtr);
	}
	
	public boolean execApp(String appId) {
		return execApp(instance, appId);
	}

	// ═══ fix/app-launcher-lifecycle：应用收养接口（Rust 实现见 native/src/process.rs）═══
	// 纪律与 setModVersion 同款：native 缺失（旧 .so/server jar/viewer-only）静默降级，
	// 绝不把宿主炸进崩溃——收养功能整体退化为"无记录"，行为回到修复前而不是变坏。

	/**
	 * 本会话收养（spawn）的存活应用进程。返回 "pid|pgid|cmd" 字符串数组（Rust
	 * 侧已按 /proc 现场回收死条目）。native 不可用时返回空数组。
	 */
	public String[] getAdoptedApps() {
		if(!nativeAvailable || instance == 0) return new String[0];
		try {
			String[] apps = getAdoptedAppsNative();
			return apps != null ? apps : new String[0];
		} catch(Throwable t) {
			WaylandCraftCommon.LOGGER.warn("[adopt] getAdoptedApps unavailable: {}", t.toString());
			return new String[0];
		}
	}

	/** 按收养登记精确终止一个应用进程树（force=true 跳过 SIGTERM 宽限）。未登记返回 false。 */
	public boolean killAdopted(int pid, boolean force) {
		if(!nativeAvailable || instance == 0) return false;
		try {
			return killAdoptedNative(pid, force);
		} catch(Throwable t) {
			WaylandCraftCommon.LOGGER.warn("[adopt] killAdopted unavailable: {}", t.toString());
			return false;
		}
	}

	/**
	 * 会话结束（DISCONNECT/进程退出）：终止全部本会话收养的进程树。
	 * 非阻塞——SIGTERM→限时→SIGKILL 的升级在 native 后台线程完成，
	 * 不占客户端 tick/关机路径。
	 */
	public void terminateAdoptedAll() {
		if(!nativeAvailable || instance == 0) return;
		try {
			terminateAdoptedAllNative();
		} catch(Throwable t) {
			WaylandCraftCommon.LOGGER.warn("[adopt] terminateAdoptedAll unavailable: {}", t.toString());
		}
	}

	/** 本会话标记 "<jvmPid>-<wayland-N>"——启动前陈旧实例判定的锚（见 AppLifecycleLogic）。 */
	public String getSessionMarker() {
		if(!nativeAvailable || instance == 0) return "";
		try {
			String m = sessionMarkerNative(instance);
			return m != null ? m : "";
		} catch(Throwable t) {
			return "";
		}
	}

	/** Java 侧诊断写入 status error ring（/wl status 可见）。无 native 时静默丢。 */
	public static void noteError(String level, String msg) {
		if(!nativeAvailable) return;
		try {
			noteErrorNative(level, msg);
		} catch(Throwable t) {
			// error ring 自身写失败不能再进 ring——只落 Java 日志
			WaylandCraftCommon.LOGGER.warn("[status] noteError unavailable: {}", t.toString());
		}
	}

	// upstream f23fdcb: 设置首选终端命令（用于直接启动 Terminal=true 的 desktop entry）
	public void setPreferredTerminal(String cmd) {
		setPreferredTerminal(instance, cmd);
	}
	
	/**
	 * 检测应用是否可以启动（静态检查，不真正启动进程）。
	 * 返回状态串: ok / not-found / no-exec / empty / missing:&lt;cmd&gt; / flatpak-missing:&lt;id&gt;
	 */
	public String checkApp(String appId) {
		return checkApp(instance, appId);
	}
	
	public void setKeymapDefault() {
		setKeymapDefault(instance);
	}
	
	public String exportKeymap() {
		return exportKeymap(instance);
	}
	
	public boolean setKeymapFromStr(String keymap) {
		return setKeymapFromStr(instance, keymap);
	}
	
	public Integer checkDndRequest() {
		int[] serial = checkDndRequest(instance);
		if(serial == null) return null;
		return serial[0];
	}
	
	public void dndCancel() {
		dndCancel(instance);
	}
	
	public void dndDrop() {
		dndDrop(instance);
	}
	
	public void sendDndMotion(WLCSurface surface, double x, double y) {
		long handle = surface == null ? 0 : surface.getHandle();
		dndMotion(instance, handle, x, y);
	}
	
	public static record Size(int width, int height) {}
	
	public static record ResizeRequest(int serial, int edges) {}
	
	private static native long init(long glfwGetProcAddress, long eglDisplay, long waylandDisplay);
	private static native void update(long instance);
	private static native String socket(long instance);
	private static native String getSatelliteDisplay(long instance);
	private static native String getStatusReportNative(long instance, String javaThread);
	private static native void setModVersionNative(String version);

	/** ⑥ 把 Fabric metadata 的真实 mod 版本注入 native，供 status.log / getStatusReport
	 *  使用（替代 Rust 硬编码 "1.2.13" 的版本谎报）。旧 .so 无此符号时静默跳过。 */
	public static void setModVersion(String version) {
		if(!nativeAvailable) return; // server/viewer 无 native：静默跳过
		try {
			setModVersionNative(version);
		} catch(Throwable t) {
			dev.evvie.waylandcraft.WaylandCraftCommon.LOGGER.warn("[status] setModVersion unavailable: {}", t.toString());
		}
	}

	/**
	 * 日志分级下发（settings.verboseLogging / -Dwc.verbose 合成的生效档，
	 * 见 dev.evvie.waylandcraft.utils.WcLogging）。Rust 侧 VERBOSE_LOG 全局
	 * AtomicBool——无需 instance，与 setModVersionNative 同型：
	 * nativeAvailable 防护（server jar 无 .so 静默跳过）+ catch(Throwable)
	 * （旧 .so 缺 setVerboseLoggingNative 符号 = UnsatisfiedLinkError，不致命）。
	 */
	public static void setVerboseLogging(boolean verbose) {
		if(!nativeAvailable) return; // server/viewer 无 native：静默跳过
		try {
			setVerboseLoggingNative(verbose);
		} catch(Throwable t) {
			dev.evvie.waylandcraft.WaylandCraftCommon.LOGGER.warn("[logging] setVerboseLogging unavailable: {}", t.toString());
		}
	}
	private static native void setVerboseLoggingNative(boolean verbose);

	/* ---- v0.14 嵌套输入法守护进程 ----
	 * sync5 教训：**任何新 native 调用点都必须能在无 native 时安全跳过**——
	 * server jar 无 .so，两个 wrapper 都做 nativeAvailable/instance 门 +
	 * catch(Throwable)（旧 .so 缺符号 = UnsatisfiedLinkError，不致命）。
	 */

	/**
	 * /wl ime nested [status|start|stop] → native 路由决策（Rust
	 * ime/nested_daemon.rs）。返回决策/状态文本；native 不可用返回 null
	 * （调用方降级提示，不抛异常）。
	 */
	public String imeNested(String sub) {
		if(!nativeAvailable || instance == 0) return null;
		try {
			return imeNestedCommandNative(instance, sub);
		} catch(Throwable t) {
			WaylandCraftCommon.LOGGER.warn("[ime][nested] imeNested({}) unavailable: {}", sub, t.toString());
			return null;
		}
	}
	private static native String imeNestedCommandNative(long instance, String sub);

	/**
	 * settings 下发：mode（auto|on|off）+ 隔离 HOME（gameDir/waylandcraft/
	 * ime-nested，Rust 侧建目录并作为嵌套 daemon 的 HOME/XDG_CONFIG_HOME）。
	 * 启动时应用一次，settings responder 在变更时再推。native 不可用时静默。
	 */
	public void setImeNested(String mode, String homeDir) {
		if(!nativeAvailable || instance == 0) return;
		try {
			setImeNestedNative(instance, mode, homeDir);
		} catch(Throwable t) {
			WaylandCraftCommon.LOGGER.warn("[ime][nested] setImeNested unavailable: {}", t.toString());
		}
	}
	private static native void setImeNestedNative(long instance, String mode, String homeDir);

	/**
	 * settings 下发：内置引擎来源档 imeSource（auto|fcitx5|builtin）。
	 * Rust ImeState::set_ime_source 校验，非法值记日志不改状态。
	 * native 不可用时静默（与 setImeNested 同纪律）。
	 */
	public void setImeSource(String mode) {
		if(!nativeAvailable || instance == 0) return;
		try {
			setImeSourceNative(instance, mode);
		} catch(Throwable t) {
			WaylandCraftCommon.LOGGER.warn("[ime][source] setImeSource unavailable: {}", t.toString());
		}
	}
	private static native void setImeSourceNative(long instance, String mode);

	/** /wl ime source <mode> → Rust 即时切档回执（含生效档与内置简报）。 */
	public String imeSourceCommand(String sub) {
		if(!nativeAvailable || instance == 0) return null;
		try {
			return imeSourceCommandNative(instance, sub);
		} catch(Throwable t) {
			WaylandCraftCommon.LOGGER.warn("[ime][source] imeSourceCommand({}) unavailable: {}", sub, t.toString());
			return null;
		}
	}
	private static native String imeSourceCommandNative(long instance, String sub);

	/** /wl ime eng → 引擎清单（内置拼音 + fcitx5 种子引擎，如实）。 */
	public String imeEngList() {
		if(!nativeAvailable || instance == 0) return null;
		try {
			return imeEngListNative(instance);
		} catch(Throwable t) {
			WaylandCraftCommon.LOGGER.warn("[ime][eng] imeEngList unavailable: {}", t.toString());
			return null;
		}
	}
	private static native String imeEngListNative(long instance);

	/**
	 * 内置候选面板轮询（结构化文本，与像素帧 imePopupFrame 互斥——来源档
	 * 决定谁在产数据）。空串/null = 无变化；否则快照 JSON（合同见 Rust
	 * BuiltinEngine::snapshot_json，解码入口 ImeCandidateLayout.decodeBuiltin）。
	 */
	public String imeBuiltinCandidates() {
		if(!nativeAvailable || instance == 0) return null;
		try {
			return imeBuiltinCandidatesNative(instance);
		} catch(Throwable t) {
			return null;
		}
	}
	private static native String imeBuiltinCandidatesNative(long instance);

	/** 候选面板点选（页内下标 0..8）。返回提交文本（空=无效果）。 */
	public String imeBuiltinSelect(int pageIndex) {
		if(!nativeAvailable || instance == 0) return "";
		try {
			return imeBuiltinSelectNative(instance, pageIndex);
		} catch(Throwable t) {
			return "";
		}
	}
	private static native String imeBuiltinSelectNative(long instance, int pageIndex);

	/** 候选面板翻页（±1）。返回是否实际翻动。 */
	public boolean imeBuiltinPage(int delta) {
		if(!nativeAvailable || instance == 0) return false;
		try {
			return imeBuiltinPageNative(instance, delta);
		} catch(Throwable t) {
			return false;
		}
	}
	private static native boolean imeBuiltinPageNative(long instance, int delta);

	private static native void sendFrame(long surfaceHandle);
	
	private static native void updateSurfaceData(long instance, WLCSurface surface);
	
	private static native long[] toplevels(long instance);
	private static native long toplevelSurface(long instance, long topLevelHandle);
	private static native String toplevelTitle(long topLevelHandle);
	private static native String toplevelAppID(long topLevelHandle);
	private static native int toplevelPid(long instance, long topLevelHandle);
	/** v1.6.4 任务2：xdg_toplevel.parent → 已知 toplevel 句柄（0=无/未知）。 */
	private static native long toplevelParent(long instance, long topLevelHandle);
	// Resize toplevel
	private static native void toplevelResize(long topLevelHandle, int width, int height, boolean interactive);
	// Resize toplevel override, keep maximized and fullscreen state, stop interactive resize
	private static native void toplevelResizeOvr(long topLevelHandle, int width, int height);
	
	// Collect all toplevels that have sent a minimize request and clear the list
	private static native long[] minimizeReq(long instance);
	// Collect all toplevels that have sent a maximize request and clear the list
	private static native long[] maximizeReq(long instance);
	// Collect all toplevels that have sent an unmaximize request and clear the list
	private static native long[] unmaximizeReq(long instance);
	// Collect all toplevels that have sent a fullscreen request and clear the list
	private static native long[] fullscreenReq(long instance);
	// Collect all toplevels that have sent an unfullscreen request and clear the list
	private static native long[] unfullscreenReq(long instance);
	
	// Collect up to one serial of a sent interactive move request
	private static native int[] moveRequest(long instance);
	// Collect up to one serial of a sent interactive resize request
	private static native int[] resizeRequest(long instance);
	
	// All toplevels that are currently in fullscreen
	private static native long[] fullscreened(long instance);
	
	private static native void toplevelMaximize(long instance, long topLevelHandle);
	/** v1.6.4 任务1：width/height 为全屏首选尺寸（0,0=清除首选、跟随 output.size()）。 */
	private static native void toplevelFullscreen(long instance, long topLevelHandle, int width, int height);
	/** v1.6.7：发送 xdg_toplevel.close（优雅关闭请求）。 */
	private static native void toplevelClose(long topLevelHandle);
	
	private static native long[] popups(long instance);
	private static native long popupSurface(long instance, long topLevelHandle);
	// Query the parent of a popup
	// Returned handle is a handle either to a toplevel or another popup
	private static native long popupParent(long instance, long topLevelHandle);
	// Query popup local offset coordinates
	// Returns two-element list containing x,y
	private static native int[] popupOffset(long popupHandle);
	
	// Query the xdg_surface window geometry of a toplevel or popup.
	// handle should be the handle to the root WLCSurface
	// Returns four-element array containing x,y,width,height which could be null
	private static native int[] surfaceXDGGeometry(long surfaceHandle);
	
	private static native long[] dmabufs(long instance);
	
	// Updates the surface tree given by the root surface
	// This changes the doubly linked list of the WLCSurfaces.
	// The returned surface is the last (most deeply nested) child
	private native WLCSurface updateSurfaceTree(long instance, WLCSurface root);
	
	// Check if point in surface input region
	private static native boolean checkInputRegion(long surfaceHandle, double x, double y);
	
	// Create pointer motion event
	private static native void pointerMotion(long instance, double x, double y);
	
	// Create pointer motion event
	private static native void pointerMotionFocus(long instance, long surfaceHandle, double x, double y);
	
	// Send relative pointer motion to surface with pointer focus
	private static native void pointerRelMotion(long instance, double dx, double dy);
	
	private static native boolean maybePointerLock(long instance, long surfaceHandle);
	
	private static native void pointerUnlock(long instance);
	
	// Remove pointer focus from all surfaces
	private static native void pointerLeave(long instance);
	
	// Create pointer button event. `button` has to be the linux button code, state is 1 for pressed, 0 for released
	private static native int pointerButton(long instance, int button, int state);
	
	// Create pointer axis event. `axis` is the scroll axis (0 for vertical, 1 for horizontal)
	private static native void pointerAxis(long instance, int axis, double value);
	
	// Get active cursor image
	private static native int cursorShape(long instance);
	
	// Set keyboard focus to a wayland surface. The handle may be 0 to unfocus any surfaces
	private static native void keyboardFocus(long instance, long surfaceHandle);
	
	private static native void keyboardActivate(long instance);
	private static native void keyboardDeactivate(long instance);
	
	// Keyboard input. scancode is the raw keycode. action: 0 is released, 1 is pressed, 2 is repeated.
	private static native void keyboardInput(long instance, int scancode, int action);
	
	// Update internal key state
	private static native void keyboardUpdate(long instance, int scancode, boolean pressed);
	private static native void syncCapsLock(long instance, boolean capsOn);
	
	// Set Rust-side [kb-debug] log file path (eprintln also written to this file)
	private static native void setKbLogFileNative(String path);
	
	// Set Rust-side [audio] log file path (eprintln also written to this file)
	private static native void setAudioLogFileNative(String path);
	
	// Set Rust-side [system_ime] log file path (eprintln also written to this file)
	private static native void setImeLogFileNative(String path);

	/** 跑完整输入法故障链诊断（Rust 端 v0.11.0+ 已实现，Java 端 v0.12.4 接入）。
	 *
	 * 返回 JSON 字符串（含 [PASS]/[FAIL] + 根因 + 修复建议）。
	 * Java 端在控制台 `wl ime diagnostic` 调用，结果在 Minecraft log 显示。
	 *
	 * 关键：必须声明此 native 方法——Rust 端 `bind_java_type! native_methods` 块
	 * 声明了 `name = "runImeDiagnosticNative"`。jni-rs 的 `RegisterNatives` 对
	 * native_methods 数组做**原子注册**：任何一个 callback 在 Java 端找不到对应
	 * `native` 声明 → 整体失败 → `Err(NoSuchMethod("... runImeDiagnosticNative ..."))`。
	 * 这个错误被 `bind_java_type! API::get()` 返回，导致所有 Java→Rust 通道
	 * （`get_or_create_surface`、`update` 等）首次调用即抛错，日志每帧刷屏：
	 *   [waylandcraft][bridge] updateSurfaceTrees: get_or_create_surface 失败:
	 *     NoSuchMethod("... runImeDiagnosticNative ...")
	 */
	private static native String runImeDiagnosticNative(long instance);
	/** native 构建标识（"0.1.0 (git <short-hash>)"），用于诊断确认实际加载的
	 * native 库版本 —— 若与 mod 版本对应的 git hash 不符，说明 jar 内 native
	 * 未更新或加载了系统残留旧库。 */
	private static native String nativeVersionNative();
	private static native void notifyHostFocusGainedNative(long instance);
	private static native void candidateNavNative(long instance, int action, int arg);
	
	// Take candidate-window snapshot (JSON; empty string = no update)
	private static native String takeLookupTableNative(long instance);

	// Poll nested fcitx5 popup surface pixels (Phase 1/2; null = no state change)
	private static native byte[] imePopupFrameNative(long instance);
	// Chinese-engine work state (preedit stream live) — overlay badge input, pure read.
	private static native boolean imePopupWorkStateNative(long instance);
	// World-space candidate anchor (sync14): last ti3 cursor rect [x,y,w,h] in
	// focused app-surface pixels; null = app never reported set_cursor_rectangle.
	// Independent read-only channel — does not consume the popup epoch nor touch
	// the 13-byte ime_popup_frame header encoding contract.
	private static native int[] imePopupAnchorNative(long instance);
	// /wl ime info: nested + seeded engines + popup stats + work state, multi-line.
	private static native String imeInfoNative(long instance);
	// Forward a click on the in-game candidate overlay back to the popup surface (Phase 3).
	// x/y are popup-surface-local pixels. button = evdev code, pressed = true/false.
	private static native void imePopupClickNative(long instance, int x, int y, int button, boolean pressed);
	// Forward vertical wheel over the overlay to the popup surface (Phase 3).
	// x/y are popup-surface-local pixels, dy = notches (GLFW sign).
	private static native void imePopupAxisNative(long instance, int x, int y, double dy);
	
	// Report focused text-field cursor screen rect (desktop candidate-window anchor)
	private static native void updateCursorRectNative(long instance, int x, int y, int w, int h);
	
	// Query Rust-side audio capture pipeline status (JSON string)
	private static native String audioCaptureStatusNative(long instance);
	
	private static native int[] outputSize(long instance);
	private static native int[] outputBounds(long instance);
	
	// Update virtual output dimensions
	private static native void outputResize(long instance, int width, int height);
	
	// Update virtual output maximum window bounds
	private static native void outputSetBounds(long instance, int width, int height);
	
	// v1.6.6：全局分辨率显式档 → 新窗口默认尺寸（0,0 清除，跟随 output；Rust set_default_window_size）
	private static native void setWindowDefaultSize(long instance, int width, int height);
	
	private static native void freeSurface(long instance, long surfaceHandle);
	private static native void freeToplevel(long instance, long toplevelHandle);
	private static native void freePopup(long instance, long popupHandle);
	
	private static native RawDesktopEntry loadDesktopEntry(long instance, String path);
	private static native RawDesktopEntry[] loadDesktopEntries(long instance);
	
	private static native boolean renderSVG(String path, int width, int height, long bufferPtr);
	
	private static native boolean execApp(long instance, String appId);

	// fix/app-launcher-lifecycle：应用收养（实现见 native/src/process.rs + bridge.rs）
	private static native String[] getAdoptedAppsNative();
	private static native boolean killAdoptedNative(int pid, boolean force);
	private static native void terminateAdoptedAllNative();
	private static native String sessionMarkerNative(long instance);
	private static native void noteErrorNative(String level, String msg);

	// upstream f23fdcb
	private static native void setPreferredTerminal(long instance, String cmd);

	/** 把 jar 内嵌的 xwayland-satellite 二进制路径交给 native 层（在 native 库加载后调用） */
	private static native void setSatelliteBinary(String path);
	
	private static native String checkApp(long instance, String appId);
	
	private static native void setKeymapDefault(long instance);
	private static native String exportKeymap(long instance);
	private static native boolean setKeymapFromStr(long instance, String keymap);
	
	private static native int[] checkDndRequest(long instance);
	private static native boolean checkDndActive(long instance);
	private static native void dndCancel(long instance);
	private static native void dndDrop(long instance);
	private static native void dndMotion(long instance, long surfaceHandle, double x, double y);
	private static native long dndIcon(long instance);
	
	// 获取桌面窗口列表（通过 /proc）
	private static native String[] getDesktopWindows(long instance);
	
	// Portal ScreenCast 捕获 (XDG Desktop Portal / GNOME Mutter 直连 helper)
	private static native byte[] portalCaptureStart(long instance, String spec);
	private static native byte[] portalCaptureFrame(long instance);
	/**
	 * v1.6.7：零堆分配帧直取。向 ptr 处容量 capacity 的直接缓冲写入
	 * [width i32 LE][height i32 LE][rgba...]：
	 *  - 0：无新帧；
	 *  - >0：实际写入字节数（= 8 + w*h*4）；
	 *  - <0：-(所需字节数)（缓冲不足，帧未消费，调用方扩容后重试）。
	 */
	private static native int portalCaptureFrameInto(long instance, long ptr, int capacity);
	private static native void portalCaptureStop(long instance);
	private static native String portalCaptureList(long instance);
	
	// v1.4.7 P0 修复（用户日志：大量 "get_or_create_surface 失败:
	// NoSuchMethod(...macCaptureList...)"）：1.4.0 跨平台捕获批在 Rust
	// bind_java_type 注册表登记了 macCapture*/winCapture* 共 11 个方法，
	// 但 Java 侧 native 声明一个都没加——JNI 类方法表解析被缺失条目污染，
	// 报错串位到 get_or_create_surface 等核心调用上，**surface 树创建从
	// 1.4.0 起持续失败**（这也正是鼠标命中链/自适应光标问题的上游病根，
	// 之前被 System.err 遮蔽不可见）。声明必须与注册表 name/sig 逐一对应；
	// 非对应平台的运行调用由 Java 接线层的 OS 门把守（这里只为方法表存在）。
	private static native String[] macCaptureList(long instance);
	private static native String[] macCaptureDisplays(long instance);
	private static native byte[] macCaptureStartWindow(long instance, int windowId);
	private static native byte[] macCaptureStartDisplay(long instance, int index);
	private static native byte[] macCaptureFrame(long instance, long sinceSeq);
	private static native void macCaptureStop(long instance);
	private static native String winCaptureTargets(long instance);
	private static native byte[] winCaptureStartWindow(long instance, long hwnd);
	private static native byte[] winCaptureStartMonitor(long instance, int index);
	private static native byte[] winCaptureFrame(long instance);
	private static native String winCaptureStop(long instance);
	
	/**
	 * 启动捕获会话（spec: "portal" / "monitor <connector>" / "area <x> <y> <w> <h>"）。
	 * 注意：可能阻塞等待 portal 弹窗——不要在游戏主线程直接调用，走
	 * PipeWireCaptureManager.startCaptureSpec 的守护线程。
	 * 返回 UTF-8 文本 `ok:<node>` / `err:<msg>`。
	 */
	public byte[] portalCaptureStart(String spec) {
		if(!nativeAvailable || instance == 0) return null;
		try {
			return portalCaptureStart(this.instance, spec == null ? "portal" : spec);
		} catch(Throwable t) {
			String msg = t.getMessage() != null ? t.getMessage() : t.toString();
			return ("err:" + msg).getBytes(java.nio.charset.StandardCharsets.UTF_8);
		}
	}
	/** 获取当前帧: [width(4), height(4), rgba...] */
	public byte[] portalCaptureFrame() { return portalCaptureFrame(this.instance); }

	/** portalCaptureFrameInto 不可用时的哨兵返回值（区分于 0/正字节数/负所需字节数）。 */
	public static final int CAPTURE_FRAME_INTO_UNAVAILABLE = Integer.MIN_VALUE;

	/** 是否已探测到当前 native 库不支持 portalCaptureFrameInto（旧 .so 回退路径用）。 */
	private boolean portalFrameIntoUnsupported = false;

	/**
	 * v1.6.7：零堆分配帧直取包装：写入 ptr 处直接缓冲，返回语义同
	 * {@link #CAPTURE_FRAME_INTO_UNAVAILABLE} 注释；native 不可用/旧 .so 缺符号
	 * 或调用异常时返回 {@link #CAPTURE_FRAME_INTO_UNAVAILABLE}（调用方回退旧 byte[] 路径）。
	 */
	public int portalCaptureFrameInto(long ptr, int capacity) {
		if(!nativeAvailable || instance == 0 || ptr == 0L || capacity < 8 || portalFrameIntoUnsupported) {
			return CAPTURE_FRAME_INTO_UNAVAILABLE;
		}
		try {
			return portalCaptureFrameInto(this.instance, ptr, capacity);
		} catch(Throwable t) {
			portalFrameIntoUnsupported = true;
			WaylandCraftCommon.LOGGER.warn("[capture] portalCaptureFrameInto unavailable, falling back to legacy frame copy: {}", t.toString());
			return CAPTURE_FRAME_INTO_UNAVAILABLE;
		}
	}

	/** 停止捕获 */
	public void portalCaptureStop() { portalCaptureStop(this.instance); }
	/**
	 * 枚举可选显示器（GNOME Mutter；每行 `MON <connector> <W>x<H>`）。
	 * 失败返回以 `err:` 开头的文本；native 不可用返回 null。
	 */
	public String portalCaptureList() {
		if(!nativeAvailable || instance == 0) return "err:native 不可用或 WaylandCraft 未初始化";
		try {
			String text = portalCaptureList(this.instance);
			return text == null ? "err:未发现任何可捕获的显示器" : text;
		} catch(Throwable t) {
			String msg = t.getMessage() != null ? t.getMessage() : t.toString();
			return "err:" + msg;
		}
	}
	
	// 按进程音频捕获 (PipeWire: 共享窗口的声音)
	private static native void audioCaptureStart(long instance, int pid);
	private static native byte[] audioCapturePoll(long instance);
	private static native void audioCaptureStop(long instance);
	
	/** 启动音频捕获（捕获指定 PID 进程的 PipeWire 输出） */
	public void audioCaptureStart(int pid) { audioCaptureStart(this.instance, pid); }
	/** 获取累积音频: [sampleRate(4), channels(4), pcm...] */
	public byte[] audioCapturePoll() { return audioCapturePoll(this.instance); }
	/** 停止音频捕获 */
	public void audioCaptureStop() { audioCaptureStop(this.instance); }

	// ═══ v1.5.3 A3 剪贴板共享（Rust 实现见 native/src/ddm.rs）═══
	// 与 native bind 表条目逐字对齐（v1.4.7 JNI 污染红线：注册表 name/sig
	// 与本声明必须成对，缺声明会污染整个方法表解析）。接线（轮询节奏、
	// 与宿主剪贴板互写、/wl 命令）由 Java 侧调用点完成。
	// 语义：返回自上次调用以来**嵌套应用**复制的新文本（UTF-8）；
	// null = 无新内容（含宿主注入回声，native 侧已按代际吞掉）。
	// 调用纪律与 audioCapturePoll 同款：每帧轮询安全，无 native 时 null。
	private static native String clipboardPoll(long instance);
	// 把宿主文本以 text/plain + text/plain;charset=utf8 注入当前键盘焦点
	// 窗口（应用 Ctrl+V 即可粘贴）。返回 false = 当前没有焦点窗口
	// （内容已入合成选主缓存，下次聚焦自动补发，Java 无需重试）。
	private static native boolean clipboardPasteToFocus(long instance, String text);

	/** 轮询应用新复制的剪贴板文本；无/不可用时 null */
	public String clipboardPoll() {
		if(!nativeAvailable || instance == 0) return null;
		try { return clipboardPoll(this.instance); }
		catch(Throwable t) { return null; }
	}
	/** 宿主文本注入焦点窗口；成功投递返回 true */
	public boolean clipboardPasteToFocus(String text) {
		if(!nativeAvailable || instance == 0 || text == null) return false;
		try { return clipboardPasteToFocus(this.instance, text); }
		catch(Throwable t) { return false; }
	}

	// ═══ v1.5.3 A5 keymap dump 降级链（Rust 实现见 native/src/seat.rs）═══
	// 取代 Java 侧直接 ProcessBuilder("xkbcli")（issue9：xkbcli 缺失 →
	// IOException+ERROR 栈刷屏）。native 链：xkbcli → setxkbmap -print →
	// XKB_DEFAULT_* RMLVO 编译兜底；全链失败返回 null（一次性 WARN 已落
	// kb.log/status ring，调用点不得再抛栈）。返回文本可原样喂给
	// setKeymapFromStr。
	private static native String dumpHostKeymap(long instance);

	/** 宿主 keymap（XKB 文本）；不可用时 null */
	public String dumpHostKeymap() {
		if(!nativeAvailable || instance == 0) return null;
		try { return dumpHostKeymap(this.instance); }
		catch(Throwable t) { return null; }
	}

}
