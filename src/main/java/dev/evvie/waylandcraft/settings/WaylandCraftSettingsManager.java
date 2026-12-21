package dev.evvie.waylandcraft.settings;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.IOException;
import java.util.ArrayList;

import com.google.gson.Gson;

import dev.evvie.waylandcraft.EscExitSequence;
import dev.evvie.waylandcraft.WaylandCraft;
import dev.evvie.waylandcraft.WaylandCraftCommon;
import dev.evvie.waylandcraft.bridge.WaylandCraftBridge;
import net.minecraft.client.Minecraft;

public class WaylandCraftSettingsManager {
	
	private final WaylandCraft wlc;
	private final Gson gson = new Gson();
	
	private File settingsDir;
	private File keymapFile;
	private File settingsFile;

	// upstream 7f1de7b: 设置变更响应器
	private ArrayList<SettingResponder> responders = new ArrayList<SettingResponder>();

	public WaylandCraftSettingsManager(WaylandCraft wlc) {
		this.wlc = wlc;
		
		try {
			init();
		} catch(IOException e) {
			e.printStackTrace();
			throw new RuntimeException("Failed to read settings storage!");
		}
	}
	
	private void init() throws IOException {
		/* Ensure settings directory */
		settingsDir = new File(Minecraft.getInstance().gameDirectory, "waylandcraft");
		if(!settingsDir.exists()) {
			settingsDir.mkdir();
		}
		else if(!settingsDir.isDirectory()) {
			throw new IOException("Waylandcraft settings directory exists but is not a directory");
		}
		
		if(wlc.bridge != null) handleKeymap();
		
		/* Ensure settings file */
		boolean createSettings = false;
		settingsFile = new File(settingsDir, "settings.json");
		if(!settingsFile.exists()) {
			settingsFile.createNewFile();
			createSettings = true;
		}
		else if(!settingsFile.isFile()) {
			throw new IOException("Waylandcraft settings.json exists but is not a file");
		}
		
		if(createSettings) {
			// Create default settings（v1.6.7：新装即新默认 overlay，标记已迁移，
			// 避免用户首次启动后显式选 above 在下次启动被一次性迁移改回 overlay）
			wlc.settings = new WaylandCraftSettings();
			wlc.settings.childWindowPlacementOverlayMigrated = true;
		}
		else {
			readSettings();
		}
		syncEscExitPresses();

		// upstream 7f1de7b: Ensure the current settings format is written to disk
		// (i.e. when the settings change across versions)
		writeSettings();
	}
	
	private void handleKeymap() {
		/* Read keymap override */
		keymapFile = new File(settingsDir, "keymap.txt");
		
		String keymap = tryReadKeymapFromFile();
		if(keymap == null) {
			keymap = tryReadKeymapFromSystem();
		}
		
		if(keymap != null) {
			if(!wlc.bridge.setKeymapFromStr(keymap)) {
				// v1.5.3 A5：keymap 装载失败非致命（native 保留默认 keymap 继续工作），
				// ERROR → WARN 且不带栈，避免启动日志噪声。
				WaylandCraftCommon.LOGGER.warn("Failed to load keymap, keeping default keymap");
			}
		}
	}

	/**
	 * v1.5.3 A5（issue9）：废弃 Java 侧直接 ProcessBuilder("xkbcli")——xkbcli 缺失时
	 * IOException + ERROR 栈刷屏。整体改走 native 降级链（xkbcli → setxkbmap -print →
	 * XKB_DEFAULT_* RMLVO 编译兜底，见 native/src/seat.rs）：bridge 为 null 或返回
	 * null 时静默沿用现状默认 keymap，不再打日志（native 侧已落一次性 WARN 到 kb.log）。
	 */
	private String tryReadKeymapFromSystem() {
		WaylandCraftBridge bridge = wlc.bridge;
		if(bridge == null) return null;
		return bridge.dumpHostKeymap();
	}
	
	private String tryReadKeymapFromFile() {
		if(!(keymapFile.exists() && keymapFile.isFile())) return null;
		
		try {
			FileInputStream stream = new FileInputStream(keymapFile);
			byte[] data = stream.readAllBytes();
			String keymap = new String(data);
			stream.close();
			return keymap;
		} catch(IOException e) {
			WaylandCraftCommon.LOGGER.info("Error reading keymap file!", e);
			return null;
		}
	}
	
	public void readSettings() {
		try(FileReader reader = new FileReader(settingsFile)) {
			WaylandCraftSettings loaded = gson.fromJson(reader, WaylandCraftSettings.class);
			// ⑧ v1.4.8 迁移：固定 4000（旧"预缓冲 4s"默认值）→ -1 auto（按负载 14–32s 自适应）。
			// 4000 恰为旧默认，用户显式钉死这一精确值的可能性可忽略；其余显式值原样保留
			// （0=低延迟、>0=手动档语义不变）。loaded==null（空/损坏文件）不覆盖现有实例。
			if(loaded != null && loaded.sharePlayoutDelayMs == 4000) {
				loaded.sharePlayoutDelayMs = -1;
			}
			if(loaded != null) {
				// v1.6.4 任务2：读入越界 clamp（旧档/手改 settings.json 防御）。
				loaded.windowBrightness = dev.evvie.waylandcraft.render.WindowBrightness.clamp(loaded.windowBrightness);
				// v1.6.4 任务1：全局分辨率规范化（auto / 逐维 clamp / 非法回退 auto）。
				// v1.6.5：字段初始化默认改为 "1024x648"；旧档缺键 Gson 用默认 1024x648，
				// 显式 "auto" 仍保留为跟随 MC 窗口的回退档。
				loaded.globalResolution = dev.evvie.waylandcraft.WindowSizePolicy.normalize(loaded.globalResolution);
				// v1.6.4 追加：子窗口摆位规范化（overlay|above|left|right|auto；非法/空白回退 overlay）。
				// v1.6.7 一次性迁移：旧版默认 "above"（或缺失/非法）→ 新默认 "overlay"
				// （子窗居中叠在父窗正面）；用户显式 left/right/auto 保留。迁移标记
				// 落盘后，用户在命令里显式选 above 不再被覆盖。
				if(!loaded.childWindowPlacementOverlayMigrated) {
					String raw = loaded.childWindowPlacement;
					boolean oldDefault = raw == null || raw.trim().isEmpty()
							|| raw.trim().equalsIgnoreCase(dev.evvie.waylandcraft.ChildWindowPolicy.PLACEMENT_ABOVE);
					loaded.childWindowPlacement = oldDefault
							? dev.evvie.waylandcraft.ChildWindowPolicy.PLACEMENT_OVERLAY
							: dev.evvie.waylandcraft.ChildWindowPolicy.normalizePlacement(raw);
					loaded.childWindowPlacementOverlayMigrated = true;
				}
				else {
					loaded.childWindowPlacement = dev.evvie.waylandcraft.ChildWindowPolicy.normalizePlacement(loaded.childWindowPlacement);
				}
				// v1.6.8：自动启动列表规范化（旧档缺键时 Gson 已用字段默认
				// "chrome,zcode,visual_studio_code,terminal"；启用默认 true）。
				loaded.autoLaunchApps = dev.evvie.waylandcraft.applaunch.AutoLaunchResolver.normalizeSetting(loaded.autoLaunchApps);
				// v1.6.4 追加：windowDeband 为新增 boolean 键，旧 settings.json 缺键时
				// Gson 保留字段初始化默认 true（无需迁移；writeSettings 会补写该键）。
				// v1.6.5：escExitPresses 旧档缺键默认 4；读入越界 clamp 到 2..20。
				loaded.escExitPresses = EscExitSequence.clampRequiredPresses(loaded.escExitPresses);
				wlc.settings = loaded;
				syncEscExitPresses();
			}
		} catch(IOException e) {
			e.printStackTrace();
		}
	}
	
	public void writeSettings() {
		String json = gson.toJson(wlc.settings, WaylandCraftSettings.class);
		try(FileWriter writer = new FileWriter(settingsFile)) {
			writer.write(json);
		} catch (IOException e) {
			e.printStackTrace();
		}
	}
	
	// upstream 7f1de7b: 注册设置响应器；注册时立即用当前值回放一次
	public void registerResponder(String setting, ISettingResponder responder) {
		if(responders.stream().anyMatch((r) -> r.impl == responder)) return;

		responders.add(new SettingResponder(setting, responder));
		responder.onChangeSetting(wlc.settings.getSettingAnyType(setting));
	}

	// upstream 7f1de7b: 注销设置响应器
	public void unregisterResponder(ISettingResponder responder) {
		responders.removeIf((r) -> r.impl == responder);
	}

	private void updateResponders(String setting, Object value) {
		for(SettingResponder r : responders) {
			r.maybeFire(setting, value);
		}
	}

	/** 把持久化的 escExitPresses 同步到当前 ESC 状态机（越界 clamp + 清空旧进度）。 */
	private void syncEscExitPresses() {
		if(wlc.escExit != null && wlc.settings != null) {
			wlc.escExit.setRequiredPresses(wlc.settings.getEscExitPresses());
		}
	}

	// Set an int setting and write it to file
	public void setIntSetting(String name, int value) {
		if(WaylandCraftSettings.ESC_EXIT_PRESSES.equals(name)) {
			value = EscExitSequence.clampRequiredPresses(value);
			wlc.settings.setIntSetting(name, value);
			syncEscExitPresses();
		}
		else {
			wlc.settings.setIntSetting(name, value);
		}
		updateResponders(name, (Integer) value);
		writeSettings();
	}

	// Set a boolean setting and write it to file
	public void setBooleanSetting(String name, boolean value) {
		wlc.settings.setBooleanSetting(name, value);
		updateResponders(name, (Boolean) value);
		writeSettings();
	}

	// Set a double setting and write it to file
	public void setDoubleSetting(String name, double value) {
		wlc.settings.setDoubleSetting(name, value);
		updateResponders(name, (Double) value);
		writeSettings();
	}

	// Set a string setting and write it to file
	// （上游 7f1de7b 的 setTextSetting：fork 的 string 设置即等价实现）
	public void setStringSetting(String name, String value) {
		wlc.settings.setStringSetting(name, value);
		updateResponders(name, value);
		writeSettings();
	}
	
	// Get an int setting
	public int getIntSetting(String name) {
		return wlc.settings.getIntSetting(name);
	}
	
	// Set a boolean setting
	public boolean getBooleanSetting(String name) {
		return wlc.settings.getBooleanSetting(name);
	}
	
	// Get a double setting
	public double getDoubleSetting(String name) {
		return wlc.settings.getDoubleSetting(name);
	}
	
	// Get a string setting
	public String getStringSetting(String name) {
		return wlc.settings.getStringSetting(name);
	}

	// upstream 7f1de7b: 响应器记录（设置名 -> 回调）
	private static class SettingResponder {

		public final String settingName;
		public final ISettingResponder impl;

		public SettingResponder(String settingName, ISettingResponder impl) {
			this.settingName = settingName;
			this.impl = impl;
		}

		protected void maybeFire(String setting, Object value) {
			if(setting.equals(this.settingName)) {
				impl.onChangeSetting(value);
			}
		}

	}

}
