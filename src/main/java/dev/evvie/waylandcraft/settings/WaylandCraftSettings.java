package dev.evvie.waylandcraft.settings;

import java.lang.reflect.Field;

import org.jetbrains.annotations.Nullable;

import dev.evvie.waylandcraft.WaylandCraftCommon;

/* Settings for waylandcraft
 * 
 * All of the fields here that do not have the "transient" modifier are written to the settings.json!
 * Because of that and because these fields are also accessed using reflection, just don't change their names,
 * unless you also update all the references and are okay with user settings breaking across updates.
 */
public class WaylandCraftSettings {
	
	/* The settings fields shouldn't have a modifier so that they're package-private.
	 * This avoids code directly setting the values.
	 */
	
	int pixelsPerBlock = 500;
	/* 上游实测 RGSS 抗锯齿收益大且基本无副作用，默认开启 [upstream 7bf3242]。
	 * fork 保留 /wl settings 开关（Iris 光影回退路径下本就不生效），不删除设置项本身。 */
	boolean windowAntialiasing = true;
	boolean focusOnHover = false;
	/** 首选终端程序命令名（如 "kitty"），用于直接启动 Terminal=true 的 desktop entry（upstream 26350c4） */
	String terminalChoice = "";

	/* ---- 控制距离 / 游戏优化 / 布局 ---- */
	/** 控制窗口时隐藏虚拟鼠标光标（默认不自动隐藏，按键切换） */
	boolean hideCursor = false;
	/** 布局默认开启（回到 v0.2.37 行为；未初始化坐标时自动用玩家位置初始化） */
	boolean layoutEnabled = true;
	/** 新窗口自动加入布局（false 时只排 /wl layout add 手动指定的窗口） */
	boolean layoutAutoJoin = true;
	/** 布局模板：cube（方块）或 sphere（圆球） */
	String layoutTemplate = "cube";
	/** 是否已通过 /wl layout init 初始化坐标（未初始化布局不可用） */
	boolean layoutInitialized = false;
	/** 初始化坐标（布局中心） */
	double layoutInitX = 0.0;
	double layoutInitY = 0.0;
	double layoutInitZ = 0.0;
	/** 初始化朝向（度，0=朝+Z，顺时针） */
	double layoutInitYaw = 0.0;
	/** 布局半径（格，窗口中心距初始化中心的水平距离） */
	double layoutRadius = 6.0;
	/** 同层窗口最小间距（格，左右） */
	double layoutSpacing = 0.4;
	/** 层间垂直间距（格，上下） */
	double layoutStackSpacing = 0.4;
	/** 方块模板每面窗口数（默认一面 2 个，四面 8 个） */
	int layoutCubePerFace = 2;
	/** 新加入布局的窗口自动调整到的分辨率 */
	int layoutDefaultWidth = 1080;
	int layoutDefaultHeight = 540;
	/** 窗口底部距地面最小净空（格） */
	double groundClearance = 0.4;
	/** Ctrl+方向键在布局中切换核心窗口（0上 1下 2左 3右 由按键决定，见代码） */
	double moveStep = 0.5;
	
	/* ---- ⑦/⑧ 多人共享 playout / 音频范围 ---- */
	/**
	 * 接收端预缓冲深度（ms）。⑧ v1.4.8 语义：
	 * -1 = auto（新默认）：按负载在 14000..32000 自适应延伸（SharePlayoutController，
	 *      用户裁定"4–8s 太短，延迟换流畅"）；
	 *  0 = 低延迟（旧行为，最新帧直传）；
	 * >0 = 手动档（1..32000）。旧默认 4000 在 readSettings 迁移为 -1。
	 */
	int sharePlayoutDelayMs = -1;
	/** 共享窗口声音的可听范围（格）：窗口位置超过该距离衰减到 0；0=全局恒响（旧行为） */
	double audioShareRangeBlocks = 32.0;

	/* ---- v0.14 嵌套输入法守护进程（imeNested）---- */
	/**
	 * 嵌套 IM 路线开关：auto=有 fcitx5/ibus-daemon 才在我们的 WAYLAND_DISPLAY
	 * 上拉起独立 IME 实例（引擎状态归嵌套会话，绕开宿主 focus 隔离天花板）；
	 * on=强制（失败如实进 Failed 并回退 host_bridge/raw）；off=彻底禁用（回到
	 * v0.13 行为）。隔离 HOME=gameDir/waylandcraft/ime-nested，绝不 --replace
	 * 宿主实例。仅客户端有效；服务端无 native，静默忽略。
	 */
	String imeNested = "auto";

	/* ---- 内置输入法引擎（imeSource）---- */
	/**
	 * 输入法数据来源：auto=fcitx5 嵌套 daemon 在场/可用时走 im2 路线（逐字节
	 * 维持既有行为），仅当 daemon 未安装/连续失败时回退内置拼音引擎；
	 * fcitx5=强制嵌套 daemon（禁内置）；builtin=强制内置拼音引擎
	 * （零外部进程、零 IPC，装 mod 即用中文）。内置候选经结构化文本通道
	 * 交付 Java 侧原版字体渲染（与 fcitx5 像素帧候选窗互斥）。
	 */
	String imeSource = "auto";

	/* ---- ⑩ 本地直显模式：显示档 / 按服摆位记忆 / 教学去重 ---- */
	/**
	 * 窗口显示档全局默认：auto|items|display（语义与风险边界见
	 * dev.evvie.waylandcraft.localmode.LocalModePolicy；items 档在无反作弊的
	 * 无 mod 服由客户端自维护窗口物品——反作弊服开启可能被判定刷物品，
	 * 只在用户显式选择时生效，默认 auto 绝不自动启用）。
	 */
	String localItems = "auto";

	/* ---- v1.4.7 光影兼容 ---- */
	/**
	 * 窗口光影预补偿档：auto|off。auto=检测到光影包启用时按包名 profile
	 * 对窗口纹理做轻度亮度/饱和/对比/gamma 预补偿（对抗 composite tonemap
	 * 的发灰压暗）；off=完全不干预。见 render.ShaderCompatPolicy。
	 */
	String shaderCompat = "auto";

	/* ---- v1.6 曲面/直屏（screenCurveAngle）---- */
	/**
	 * 曲面角（度）：本字段默认 0=直屏（v1.6 引入至今未变）；{@code /wl screen
	 * curve} 不带参数时用 45°（WindowSurfaceGeometry.DEFAULT_CURVE_ANGLE_DEG，
	 * 仅命令缺省，不改本字段默认）。窗口（本地与共享）以弧角=本值的竖直圆柱
	 * 弧内凹呈现——边缘向观看者包绕（影院 IMAX 式），大屏内容不需转头即可
	 * 覆盖周边视角；0–120° 任意角度可用（120° 为几何硬上限：≥180° 圆柱自叠、
	 * 无屏幕意义）。v1.6.3 起弧面做<b>等距补偿</b>：整弧沿窗口法线向远离观看者
	 * 方向自动后移一个矢高 s=R(1−cos θ/2)，边缘钉回原平面深度——边缘不再比
	 * 中心更近、不再透视放大（根治"曲面显示怪异"），弧上各点对轴上位等距。
	 * 纯客户端视图状态：不进网络协议、不影响共享对端与注入坐标（观众各自
	 * /wl screen 各自生效）。几何/命中还原见 render.WindowSurfaceGeometry；
	 * 范围校验与持久化入口见 /wl screen。
	 */
	double screenCurveAngle = 0.0;
	/**
	 * 按服务器记忆显示档：serverKey → auto|items|display。
	 * 用户在可信服选一次 items 后该服默认（/wl localitems 在世界内设置时写入）。
	 */
	java.util.Map<String, String> localItemsByServer = new java.util.HashMap<String, String>();
	/** 本地直显摆位记忆：storageKey(serverKey, 窗口别名) → "x,y,z,yaw,dist"（编码见 WindowPlacementMemory）。 */
	java.util.Map<String, String> localWindowPlacements = new java.util.HashMap<String, String>();
	/** 本地模式教学已展示的 serverKey 集合（每服一次，不再刷屏）。 */
	java.util.List<String> localModeTutorialShown = new java.util.ArrayList<String>();

	/* ---- 日志分级（verboseLogging）---- */
	/**
	 * 详细日志开关：true=全量（逐键/逐事件/周期采样行都写）；false=发布档
	 * （只留启动摘要、WARN/ERROR、error ring、IME 里程碑、共享 start/stop
	 * 结果，细节行在写入点短路）。默认 = FabricLoader.isDevelopmentEnvironment()
	 * （gradle runClient 开发环境开，发布 jar 关）；-Dwc.verbose 系统属性
	 * 可覆盖。变更经 responder 同步 Rust（setVerboseLogging JNI）。
	 * 分级表见 docs/LOGGING.md。
	 */
	boolean verboseLogging = dev.evvie.waylandcraft.utils.WcLogging.defaultVerbose();

	/* This is where the field names go to avoid typos */
	public static final String PIXELS_PER_BLOCK = "pixelsPerBlock";
	public static final String WINDOW_ANTIALIASING = "windowAntialiasing";
	public static final String FOCUS_ON_HOVER = "focusOnHover";
	public static final String TERMINAL_CHOICE = "terminalChoice";
	public static final String HIDE_CURSOR = "hideCursor";
	public static final String LAYOUT_ENABLED = "layoutEnabled";
	public static final String LAYOUT_AUTO_JOIN = "layoutAutoJoin";
	public static final String LAYOUT_TEMPLATE = "layoutTemplate";
	public static final String LAYOUT_INITIALIZED = "layoutInitialized";
	public static final String LAYOUT_INIT_X = "layoutInitX";
	public static final String LAYOUT_INIT_Y = "layoutInitY";
	public static final String LAYOUT_INIT_Z = "layoutInitZ";
	public static final String LAYOUT_INIT_YAW = "layoutInitYaw";
	public static final String LAYOUT_RADIUS = "layoutRadius";
	public static final String LAYOUT_SPACING = "layoutSpacing";
	public static final String LAYOUT_STACK_SPACING = "layoutStackSpacing";
	public static final String LAYOUT_CUBE_PER_FACE = "layoutCubePerFace";
	public static final String LAYOUT_DEFAULT_WIDTH = "layoutDefaultWidth";
	public static final String LAYOUT_DEFAULT_HEIGHT = "layoutDefaultHeight";
	public static final String GROUND_CLEARANCE = "groundClearance";
	public static final String MOVE_STEP = "moveStep";
	public static final String SHARE_PLAYOUT_DELAY_MS = "sharePlayoutDelayMs";
	public static final String AUDIO_SHARE_RANGE_BLOCKS = "audioShareRangeBlocks";
	public static final String IME_NESTED = "imeNested";
	public static final String IME_SOURCE = "imeSource";
	public static final String VERBOSE_LOGGING = "verboseLogging";
	public static final String LOCAL_ITEMS = "localItems";
	public static final String SHADER_COMPAT = "shaderCompat";
	public static final String SCREEN_CURVE_ANGLE = "screenCurveAngle";
	
	/* This is where the getters go */
	
	public int getPixelsPerBlock() {
		return pixelsPerBlock;
	}
	
	public boolean getAntialiasing() {
		return windowAntialiasing;
	}
	
	public boolean getFocusOnHover() {
		return focusOnHover;
	}

	public String getTerminalChoice() {
		return terminalChoice;
	}
	
	public boolean getHideCursor() {
		return hideCursor;
	}
	
	public boolean getLayoutEnabled() {
		return layoutEnabled;
	}
	
	public boolean getLayoutAutoJoin() {
		return layoutAutoJoin;
	}
	
	public String getLayoutTemplate() {
		return layoutTemplate;
	}
	
	public boolean getLayoutInitialized() {
		return layoutInitialized;
	}
	
	public double getLayoutInitX() {
		return layoutInitX;
	}
	
	public double getLayoutInitY() {
		return layoutInitY;
	}
	
	public double getLayoutInitZ() {
		return layoutInitZ;
	}
	
	public double getLayoutInitYaw() {
		return layoutInitYaw;
	}
	
	public double getLayoutRadius() {
		return layoutRadius;
	}
	
	public double getLayoutSpacing() {
		return layoutSpacing;
	}
	
	public double getLayoutStackSpacing() {
		return layoutStackSpacing;
	}
	
	public int getLayoutCubePerFace() {
		return layoutCubePerFace;
	}
	
	public int getLayoutDefaultWidth() {
		return layoutDefaultWidth;
	}
	
	public int getLayoutDefaultHeight() {
		return layoutDefaultHeight;
	}
	
	public double getGroundClearance() {
		return groundClearance;
	}
	
	public double getMoveStep() {
		return moveStep;
	}
	
	public int getSharePlayoutDelayMs() {
		return sharePlayoutDelayMs;
	}
	
	public double getAudioShareRangeBlocks() {
		return audioShareRangeBlocks;
	}

	public String getImeNested() {
		return imeNested;
	}

	public String getImeSource() {
		return imeSource;
	}

	public boolean getVerboseLogging() {
		return verboseLogging;
	}

	public String getLocalItems() {
		return localItems;
	}

	public String getShaderCompat() {
		return shaderCompat;
	}

	public double getScreenCurveAngle() {
		return screenCurveAngle;
	}

	// 以下三个容器字段由 WindowPlacementMemory 纯函数读写（编码/键派生规则见该类），
	// 返回的是活动视图——上层修改后必须调 settingsManager.writeSettings() 落盘。
	public java.util.Map<String, String> localItemsByServer() {
		return localItemsByServer;
	}

	public java.util.Map<String, String> localWindowPlacements() {
		return localWindowPlacements;
	}

	public java.util.List<String> localModeTutorialShown() {
		return localModeTutorialShown;
	}
	
	/* Methods to modifiy settings by name */
	
	protected void setIntSetting(String name, int value) {
		try {
			Field field = WaylandCraftSettings.class.getDeclaredField(name);
			field.setInt(this, value);
		} catch (NoSuchFieldException | IllegalArgumentException | IllegalAccessException e) {
			WaylandCraftCommon.LOGGER.error("Invalid setting accessed: '" + name + "' as int!");
			e.printStackTrace();
		}
	}
	
	protected void setBooleanSetting(String name, boolean value) {
		try {
			Field field = WaylandCraftSettings.class.getDeclaredField(name);
			field.setBoolean(this, value);
		} catch (NoSuchFieldException | IllegalArgumentException | IllegalAccessException e) {
			WaylandCraftCommon.LOGGER.error("Invalid setting accessed: '" + name + "' as boolean!");
			e.printStackTrace();
		}
	}
	
	protected void setDoubleSetting(String name, double value) {
		try {
			Field field = WaylandCraftSettings.class.getDeclaredField(name);
			field.setDouble(this, value);
		} catch (NoSuchFieldException | IllegalArgumentException | IllegalAccessException e) {
			WaylandCraftCommon.LOGGER.error("Invalid setting accessed: '" + name + "' as double!");
			e.printStackTrace();
		}
	}
	
	// upstream 7f1de7b: 不区分类型地读取设置当前值（供 responder 注册时回放）
	protected @Nullable Object getSettingAnyType(String name) {
		try {
			Field field = WaylandCraftSettings.class.getDeclaredField(name);
			return field.get(this);
		} catch (NoSuchFieldException | IllegalArgumentException | IllegalAccessException e) {
			WaylandCraftCommon.LOGGER.error("Invalid setting accessed: '" + name + "'!");
			e.printStackTrace();
		}
		return null;
	}

	protected void setStringSetting(String name, String value) {
		try {
			Field field = WaylandCraftSettings.class.getDeclaredField(name);
			field.set(this, value);
		} catch (NoSuchFieldException | IllegalArgumentException | IllegalAccessException e) {
			WaylandCraftCommon.LOGGER.error("Invalid setting accessed: '" + name + "' as string!");
			e.printStackTrace();
		}
	}
	
	// Get int setting. Returns null only when setting was not found.
	protected @Nullable Integer getIntSetting(String name) {
		try {
			Field field = WaylandCraftSettings.class.getDeclaredField(name);
			return field.getInt(this);
		} catch (NoSuchFieldException | IllegalArgumentException | IllegalAccessException e) {
			WaylandCraftCommon.LOGGER.error("Invalid setting accessed: '" + name + "' as int!");
			e.printStackTrace();
		}
		return null;
	}
	
	// Get boolean setting. Returns null only when setting was not found.
	protected @Nullable Boolean getBooleanSetting(String name) {
		try {
			Field field = WaylandCraftSettings.class.getDeclaredField(name);
			return field.getBoolean(this);
		} catch (NoSuchFieldException | IllegalArgumentException | IllegalAccessException e) {
			WaylandCraftCommon.LOGGER.error("Invalid setting accessed: '" + name + "' as boolean!");
			e.printStackTrace();
		}
		return null;
	}
	
	// Get double setting. Returns null only when setting was not found.
	protected @Nullable Double getDoubleSetting(String name) {
		try {
			Field field = WaylandCraftSettings.class.getDeclaredField(name);
			return field.getDouble(this);
		} catch (NoSuchFieldException | IllegalArgumentException | IllegalAccessException e) {
			WaylandCraftCommon.LOGGER.error("Invalid setting accessed: '" + name + "' as double!");
			e.printStackTrace();
		}
		return null;
	}
	
	// Get string setting. Returns null only when setting was not found.
	protected @Nullable String getStringSetting(String name) {
		try {
			Field field = WaylandCraftSettings.class.getDeclaredField(name);
			return (String) field.get(this);
		} catch (NoSuchFieldException | IllegalArgumentException | IllegalAccessException e) {
			WaylandCraftCommon.LOGGER.error("Invalid setting accessed: '" + name + "' as string!");
			e.printStackTrace();
		}
		return null;
	}
	
}
