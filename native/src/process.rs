use std::ffi::OsString;
use std::os::unix::process::CommandExt;
use std::path::{Path, PathBuf};
use std::process::{Command, Stdio};
use std::io::Write;
use std::sync::{LazyLock, Mutex};
use std::time::{Duration, Instant};

// ═══ 私有 D-Bus 会话隔离（A4 v1.5.2 + v1.6.4 终端兼容 + v1.6.7 portal 隔离）═══
//
// v1.5.2 issue2：gnome-terminal 这类 **GApplication/D-Bus 激活**应用的 CLI
// 进程只是信使：启动后经宿主会话总线找到**已在跑的 server**（宿主桌面会话
// 拉起的），新窗口开在宿主桌面上，我们的 WAYLAND_DISPLAY 注入对这条交接
// 毫无作用（用户实证：/wl launch gnome-terminal → 终端出现在桌面而非游戏内）。
// 修复：spawn 计划里把直接 exec 的 argv 包一层
// `/usr/bin/dbus-run-session --config-file=<受限 session.conf> -- /bin/bash -c '<client>; <保活循环>'`
// ——子进程树看到的全是**私有总线**，找不到旧 server，只能自己拉一个新的；
// 新 server 连我们的 WAYLAND_DISPLAY。
//
// v1.6.4 批 3（终端兼容）：仅隔离总线仍不够。gnome-terminal-server 在私有
// 总线上启动期会尝试激活 org.freedesktop.portal.Desktop → portal 再去激活
// org.freedesktop.secrets（gnome-keyring-daemon）撞上宿主已有实例（不占名）
// → StartServiceByName 卡满 25s 超时 → gnome-terminal 客户端报
// `Error constructing proxy ... StartServiceByName 超时` 退出 → 无窗口。
// 因此改用**受限 session 配置**：把 `<standard_session_servicedirs />` 替换为
// 白名单服务目录（软链系统 *.service，排除 org.freedesktop.portal.*、
// org.freedesktop.impl.portal.*、org.freedesktop.secrets*、org.gnome.keyring*）。
// 私有总线内 portal/secrets 激活立即 ServiceUnknown 快速失败，而
// org.gnome.Terminal 等应用自身服务仍可激活。
//
// v1.6.5（保活）：客户端交办退出后保留私有总线直到被激活的 server（如
// gnome-terminal-server / org.gnome.Terminal）也退出，否则总线被拆、server
// 失联、窗口从未 map（见 KEEPALIVE_LOOP）。
//
// v1.6.7（用户反馈：ZCode/Electron 附件选择器以宿主桌面文件管理器窗口弹出，
// 而非在 Minecraft 内）：根因是所有直接 exec 应用都继承宿主
// DBUS_SESSION_BUS_ADDRESS，Chromium/Electron/GTK 走宿主
// org.freedesktop.portal.Desktop 的 FileChooser，xdg-desktop-portal-gnome 把
// 对话框开在宿主桌面。现在**所有非沙箱直接 exec 应用**（app_type == "app"）
// 统一包进受限私有 session bus：portal 激活快速失败 → toolkit 回退进程内
// 文件选择器（窗口在我们 WAYLAND_DISPLAY 上，回到 Minecraft）；另在通用
// 环境注入 GTK_USE_PORTAL=0 兜底。flatpak/snap 是沙箱运行器，有自己的总线
// 语义，保持原路径不包。
//
// SERVICE_ACTIVATED_EXECS 名单保留：仍用于日志标注已知的 D-Bus 服务激活
// 应用（便于诊断），但不再决定是否包裹——v1.6.7 起所有非沙箱直接 exec 应用
// 都会被包裹（系统缺 dbus-run-session 或 argv 已是 dbus-run-session 时除外）。
//
// 副作用披露（设计内）：私有总线内应用互不可见、portal 不可用（文件选择器/
// 对话框走进程内降级，窗口在合成器内）——对"在玩家窗口里用的应用"是正确取舍。
pub const SERVICE_ACTIVATED_EXECS: &[&str] = &[
    "gnome-terminal",
    "org.gnome.Terminal",
    // GNOME Console（GtkApplication 单实例，D-Bus 名 org.gnome.Console）
    "kgx",
    "gnome-console",
    // Tilix（GtkApplication 单实例交接）
    "tilix",
    // Terminator（默认走 D-Bus server 接管新窗口，--no-dbus 可关）
    "terminator",
    // MATE Terminal（mate-terminal-server / org.mate.Terminal D-Bus 激活）
    "mate-terminal",
    // Xfce Terminal（GTK3 起默认 D-Bus server 单实例，--disable-server 才关）
    "xfce4-terminal",
    "konsole",
    "org.kde.konsole",
    "kate",
    "org.kde.kate",
    "gtklp",
];
//
// v1.6.7：不在名单里的普通直接 exec 应用（ZCode/Chrome/Firefox 等）现在
// 同样无条件包进私有总线（portal 隔离）；名单仅保留作诊断标注与历史兼容。

static DBUS_RUN_SESSION: LazyLock<bool> =
    LazyLock::new(|| Path::new("/usr/bin/dbus-run-session").exists());

/// argv[0]（basename，大小写不敏感）是否已知 D-Bus 服务激活型启动命令。
/// `org.gnome.*` 前缀整体命中（GApplication ID 直接当 Exec 的形态）。
pub fn is_service_activated_exec(cmd: &str) -> bool {
    let base = cmd.rsplit('/').next().unwrap_or(cmd).to_lowercase();
    if base.starts_with("org.gnome.") {
        return true;
    }
    SERVICE_ACTIVATED_EXECS.iter().any(|k| k.to_lowercase() == base)
}

/// 纯函数：portal/keyring 相关 .service 文件名是否应从受限私有总线排除。
/// 这些服务在私有总线里没有可用语义（无配套桌面会话），其中 portal 激活链
/// 更会拖死 gnome-terminal-server（gnome-keyring 撞宿主实例不占名 → 25s 超时）。
pub fn is_excluded_dbus_service_file(file_name: &str) -> bool {
    file_name.starts_with("org.freedesktop.portal.")
        || file_name.starts_with("org.freedesktop.impl.portal.")
        || file_name.starts_with("org.freedesktop.secrets")
        || file_name.starts_with("org.gnome.keyring")
}

/// 纯函数：候选服务文件名是否应软链进受限服务目录（只收 .service 且不在排除名单）。
pub fn should_link_dbus_service_file(file_name: &str) -> bool {
    file_name.ends_with(".service") && !is_excluded_dbus_service_file(file_name)
}

fn xml_escape_text(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    for c in s.chars() {
        match c {
            '&' => out.push_str("&amp;"),
            '<' => out.push_str("&lt;"),
            '>' => out.push_str("&gt;"),
            '"' => out.push_str("&quot;"),
            '\'' => out.push_str("&apos;"),
            other => out.push(other),
        }
    }
    out
}

/// 纯函数：把 session.conf 里的 `<standard_session_servicedirs />`（兼容无空格 /
/// 多空格 / 换行 / 制表符等变体）替换为单一
/// `<servicedir>{services_dir}</servicedir>`。找不到该标签（非标准配置）返回
/// None——调用方回退旧行为（无 config-file 的 dbus-run-session），不冒险乱改。
pub fn restricted_session_conf_from(base: &str, services_dir: &str) -> Option<String> {
    const TAG: &str = "<standard_session_servicedirs";
    let replacement = format!(
        "<servicedir>{}</servicedir>",
        xml_escape_text(services_dir)
    );
    let mut out = String::with_capacity(base.len() + replacement.len());
    let mut rest = base;
    let mut replaced = false;
    while let Some(pos) = rest.find(TAG) {
        let after = &rest[pos + TAG.len()..];
        let Some(gt_rel) = after.find('>') else {
            // 残缺标签：整段保留，按"没找到标准标签"处理
            break;
        };
        let inner = after[..gt_rel].trim();
        if inner.is_empty() || inner == "/" {
            out.push_str(&rest[..pos]);
            out.push_str(&replacement);
            rest = &after[gt_rel + 1..];
            replaced = true;
        } else {
            // 同名但带其他属性/内容的未知标签：原样保留继续向后找
            out.push_str(&rest[..pos + TAG.len()]);
            rest = &rest[pos + TAG.len()..];
        }
    }
    out.push_str(rest);
    if replaced { Some(out) } else { None }
}

/// 内置最小 session.conf 模板：仅在系统 `/usr/share/dbus-1/session.conf`
/// 缺失/不可读时兜底（保留私有 session bus 关键语义：EXTERNAL 认证 +
/// 默认 allow 策略；服务目录仍会被替换为受限白名单目录）。
const BUILTIN_SESSION_CONF_TEMPLATE: &str = r#"<!DOCTYPE busconfig PUBLIC "-//freedesktop//DTD D-Bus Bus Configuration 1.0//EN"
 "http://www.freedesktop.org/standards/dbus/1.0/busconfig.dtd">
<busconfig>
  <type>session</type>
  <keep_umask/>
  <listen>unix:tmpdir=/tmp</listen>
  <auth>EXTERNAL</auth>
  <standard_session_servicedirs />
  <policy context="default">
    <allow send_destination="*" eavesdrop="true"/>
    <allow eavesdrop="true"/>
    <allow own="*"/>
  </policy>
</busconfig>
"#;

/// 纯函数：生成受限 session 配置文本。
/// - `Some(system_conf)`：只做 standard_session_servicedirs 替换；标签不存在
///   → None（调用方回退旧行为，保持健壮）。
/// - `None`（系统配置缺失/不可读）：使用内置最小模板兜底。
pub fn build_restricted_session_conf(
    system_conf: Option<&str>,
    services_dir: &str,
) -> Option<String> {
    match system_conf {
        Some(base) => restricted_session_conf_from(base, services_dir),
        None => restricted_session_conf_from(BUILTIN_SESSION_CONF_TEMPLATE, services_dir),
    }
}

/// 受限私有总线的候选服务源目录（用户目录优先，与 standard servicedirs
/// 语义一致；不检查存在性，由调用方忽略不存在的目录）。
fn system_dbus_service_dirs() -> Vec<PathBuf> {
    let mut dirs: Vec<PathBuf> = Vec::new();
    if let Some(xdg) = std::env::var_os("XDG_DATA_HOME") {
        if !xdg.is_empty() {
            dirs.push(PathBuf::from(xdg).join("dbus-1/services"));
        }
    }
    if let Some(home) = std::env::var_os("HOME") {
        let p = PathBuf::from(home).join(".local/share/dbus-1/services");
        if !dirs.contains(&p) {
            dirs.push(p);
        }
    }
    for system in ["/usr/local/share/dbus-1/services", "/usr/share/dbus-1/services"] {
        let p = PathBuf::from(system);
        if !dirs.contains(&p) {
            dirs.push(p);
        }
    }
    dirs
}

/// 生成（或复用同 pid 目录的）受限 session 配置与服务白名单目录。
/// 任何 I/O 失败都返回 None → 调用方安全回退旧行为，绝不 panic。
fn restricted_dbus_conf_path() -> Option<PathBuf> {
    let base = std::env::temp_dir().join(format!("waylandcraft-dbus-{}", std::process::id()));
    let services_dir = base.join("services");
    let conf_path = base.join("session.conf");
    std::fs::create_dir_all(&base).ok()?;
    // 幂等复用同 pid 目录：清掉历史链接（可能来自旧版本或已变更的排除名单）
    // 后按当前白名单重建，避免残留 portal/keyring 链接被误激活。
    if services_dir.exists() {
        let _ = std::fs::remove_dir_all(&services_dir);
    }
    std::fs::create_dir_all(&services_dir).ok()?;
    let mut linked = 0usize;
    for dir in system_dbus_service_dirs() {
        let Ok(entries) = std::fs::read_dir(&dir) else { continue };
        for entry in entries.flatten() {
            let name = entry.file_name();
            let Some(name_str) = name.to_str() else { continue };
            if !should_link_dbus_service_file(name_str) {
                continue;
            }
            let dst = services_dir.join(name_str);
            if dst.symlink_metadata().is_ok() {
                continue; // 高优先级服务目录已提供同名服务
            }
            if std::os::unix::fs::symlink(entry.path(), &dst).is_ok() {
                linked += 1;
            }
        }
    }
    let system_conf = std::fs::read_to_string("/usr/share/dbus-1/session.conf").ok();
    let services_dir_text = services_dir.to_string_lossy();
    let conf_text =
        build_restricted_session_conf(system_conf.as_deref(), services_dir_text.as_ref())?;
    std::fs::write(&conf_path, conf_text).ok()?;
    log(&format!(
        "[spawn] restricted dbus session config: {} (services_dir={}, linked_services={})",
        conf_path.display(),
        services_dir.display(),
        linked
    ));
    Some(conf_path)
}

/// 生产缓存：同一进程只生成一次受限配置（同 pid 目录幂等复用）。
static RESTRICTED_DBUS_CONF: LazyLock<Option<PathBuf>> =
    LazyLock::new(restricted_dbus_conf_path);

/// 私有总线保活循环（v1.6.5 终端兼容）：客户端（如 gnome-terminal 信使进程）
/// 交办后立刻退出，`dbus-run-session` 会跟着拆掉私有总线，导致被激活的
/// server（gnome-terminal-server）失联、窗口从未 map。这里在客户端退出后
/// 轮询私有总线的 `ListNames`：只要还存在应用层服务名（过滤掉 D-Bus 基础名/
/// unique name/a11y/vfs/portal/impl/secrets/keyring 等设施名）就每秒继续等，
/// 直到被激活的 server 也退出（用户关掉窗口）才返回，让 dbus-run-session 结束。
/// gdbus 不存在（`command -v gdbus` 失败）或 ListNames 调用失败/无输出时直接
/// 退出循环，回退旧短命行为，避免死循环。
const KEEPALIVE_LOOP: &str = r#"while command -v gdbus >/dev/null 2>&1; do names=$(gdbus call --session --dest org.freedesktop.DBus --object-path /org/freedesktop/DBus --method org.freedesktop.DBus.ListNames 2>/dev/null) || break; printf '%s\n' "$names" | grep -oE "'[^']+'" | tr -d "'" | grep -vE '^(org\.freedesktop\.DBus(\..*)?|:.*|org\.a11y.*|org\.gtk\.vfs\..*|org\.freedesktop\.portal\..*|org\.freedesktop\.impl\..*|org\.freedesktop\.secrets|org\.gnome\.keyring.*)$' | grep -q . || break; sleep 1; done"#;

/// 纯函数（可单测）：生成交给 `dbus-run-session ... /bin/bash -c` 的保活脚本
/// `<shell 安全引用的客户端命令>; <KEEPALIVE_LOOP>`。客户端各参数经
/// `shell_quote` 单引号转义（空格/单引号/`$`/反引号/分号等注入字符均不破）。
pub fn build_keepalive_script(argv: &[String]) -> String {
    let client_cmd = if argv.is_empty() {
        "true".to_string()
    } else {
        argv.iter()
            .map(|a| shell_quote(a))
            .collect::<Vec<_>>()
            .join(" ")
    };
    format!("{}; {}", client_cmd, KEEPALIVE_LOOP)
}

/// 纯函数（可单测）：按是否拿到受限配置路径构建最终 argv。
/// - 有配置：`/usr/bin/dbus-run-session --config-file=<conf> -- /bin/bash -c <保活脚本>`
/// - 无配置（生成失败/系统配置无标准标签）：回退旧形态（无 config-file，仍带保活脚本）
///   `/usr/bin/dbus-run-session -- /bin/bash -c <保活脚本>`
/// 注：`--config-file=FILE` 已在 dbus-run-session 1.16.2 --help 实测；该选项
/// 自 dbus 1.8 起存在，极老发行版若缺失会直接报错退出（可接受风险）。
pub fn build_wrapped_service_argv(argv: &[String], config_file: Option<&Path>) -> Vec<String> {
    let mut out = vec!["/usr/bin/dbus-run-session".to_string()];
    if let Some(conf) = config_file {
        out.push(format!("--config-file={}", conf.display()));
    }
    out.push("--".to_string());
    out.push("/bin/bash".to_string());
    out.push("-c".to_string());
    out.push(build_keepalive_script(argv));
    out
}

/// 纯函数：该启动命令是否应包进受限私有 D-Bus 会话。
/// v1.6.7 起所有非沙箱直接 exec 应用（app_type == "app"）都包：
/// portal/secrets 激活在私有总线快速失败，文件选择器/对话框回退进程内窗口。
/// flatpak/snap 沙箱运行器有自己的总线语义，不包。
pub fn should_wrap_in_private_dbus(cmd: &str) -> bool {
    detect_app_type(cmd) == "app"
}

/// dbus-run-session 可用且目标是直接 exec 应用 → 包一层（带受限 session
/// 配置）；flatpak/snap / 已包裹（幂等）/ 二进制不存在 → 原样返回。
/// 输入输出都是完整 argv（argv[0]=程序，其余=参数）。
pub fn wrap_portal_isolated_exec(argv: &[String], dbus_run_available: bool) -> Vec<String> {
    let Some(cmd) = argv.first() else {
        return Vec::new();
    };
    if !dbus_run_available {
        return argv.to_vec();
    }
    let a0 = cmd.rsplit('/').next().unwrap_or(cmd);
    if a0 == "dbus-run-session" {
        return argv.to_vec(); // 幂等：已包裹不重复包
    }
    if !should_wrap_in_private_dbus(cmd) {
        return argv.to_vec(); // flatpak/snap 沙箱保持自身总线语义
    }
    let cached: &Option<PathBuf> = &RESTRICTED_DBUS_CONF;
    build_wrapped_service_argv(argv, cached.as_deref())
}

/// 兼容旧调用名（v1.5.2–v1.6.6）：v1.6.7 起语义等同
/// `wrap_portal_isolated_exec`（不再按服务激活名单筛选）。
#[allow(dead_code)]
pub fn wrap_service_activation_exec(argv: &[String], dbus_run_available: bool) -> Vec<String> {
    wrap_portal_isolated_exec(argv, dbus_run_available)
}

// ═══ A4 诊断：launch → 窗口缺席看门狗 ═══
//
// 启动后客户端可能 exec 即退/交接失败/沙箱启动异常，症状是"launch 报成功
// 但窗口永远不出现"。收养登记表已经握着 pid，合成器每帧能看到 toplevel 的
// 客户端 pid——把两者对上就能给出"N 秒无窗 → 一条 WARN"的可操作提示
// （复用既有收养信号，不新建通道）。v1.6.7 起按是否已包进私有 dbus 会话
// 区分直接 exec 应用与 flatpak/snap 沙箱/缺 dbus-run-session 的降级路径。
const LAUNCH_WINDOW_BUDGET_SECS: u64 = 8;

/// 待观察的启动项：(收养 pid, appId, 登记时刻, 是否已包进
/// dbus-run-session 私有总线)。
static LAUNCH_PENDING: LazyLock<Mutex<Vec<(i32, String, Instant, bool)>>> =
    LazyLock::new(|| Mutex::new(Vec::new()));

/// record_adopted 顺带登记；launch_watch 消费。
fn note_launch_watch(pid: i32, app_id: &str, wrapped_in_dbus_session: bool) {
    if let Ok(mut q) = LAUNCH_PENDING.lock() {
        // 同 app 重复启动只保留最新观察点（旧项的窗口判定对新项同样成立）
        q.retain(|(_, a, _, _)| a != app_id);
        q.push((pid, app_id.to_string(), Instant::now(), wrapped_in_dbus_session));
    }
}

/// 纯函数（可单测）：8s 无窗 WARN 文案。
/// - 已包裹（本次 launch 已包进受限私有总线 dbus-run-session）：指向应用日志
///   与反馈路径（v1.6.7 起绝大多数直接 exec 应用都走此路径）；
/// - 未包裹（flatpak/snap 沙箱自有总线语义，或系统缺少 dbus-run-session）：
///   提示查对应日志与沙箱/启动报错。
pub fn launch_watch_warning(
    app_id: &str,
    pid: i32,
    alive: bool,
    wrapped_in_dbus_session: bool,
    budget_secs: u64,
) -> String {
    let state = if alive { "进程仍在" } else { "进程已退出" };
    if wrapped_in_dbus_session {
        // 非沙箱路径经 /bin/bash 包装，应用 stdout/stderr 落 waylandcraft-app-bash.log
        format!(
            "[launch] {app_id}（pid {pid}，{state}）{budget_secs}s 内没有窗口出现——已在私有总线（dbus-run-session，portal 已快速失败）内启动；若仍无窗口请查 /tmp/waylandcraft-app-bash.log 与应用日志，或把应用名反馈以便核查"
        )
    } else {
        format!(
            "[launch] {app_id}（pid {pid}，{state}）{budget_secs}s 内没有窗口出现——未包进私有 dbus（flatpak/snap 沙箱自有总线语义，或系统缺少 dbus-run-session）；若仍无窗口请查 /tmp/waylandcraft-app-*.log 与沙箱/启动日志"
        )
    }
}

/// lib.rs 的 update() 每秒驱动一次：live_pids = 当前所有 toplevel 客户端
/// pid（SO_PEERCRED，与音频 A1 同一来源）。
/// - 启动进程（或其祖先后代）的窗口出现 → 收养成功，撤防；
/// - 超预算仍无窗 → 一次性 WARN（launch 日志 + status error ring），
///   按是否已包裹私有总线给出对应诊断提示。
pub fn launch_watch(live_pids: &[u32]) {
    let Ok(mut q) = LAUNCH_PENDING.lock() else {
        return;
    };
    let now = Instant::now();
    q.retain(|(pid, app_id, since, wrapped)| {
        let pidu = (*pid).max(0) as u32;
        let windowed = live_pids.iter().any(|lp| {
            *lp == pidu || crate::utils::pid_tree_related(*lp, pidu, crate::utils::read_proc_ppid)
        });
        if windowed {
            return false;
        }
        if now.duration_since(*since) >= Duration::from_secs(LAUNCH_WINDOW_BUDGET_SECS) {
            let msg = launch_watch_warning(
                app_id,
                *pid,
                proc_alive(*pid),
                *wrapped,
                LAUNCH_WINDOW_BUDGET_SECS,
            );
            log(&msg);
            crate::status::note_error("warn", &msg);
            return false; // 只报一次
        }
        true
    });
}

fn log(msg: &str) {
    if let Ok(mut f) = std::fs::OpenOptions::new()
        .create(true).append(true)
        .open("/tmp/waylandcraft-launch.log")
    {
        let _ = writeln!(f, "{}", msg);
    }
}

// ═══ 会话收养登记表（fix/app-launcher-lifecycle）═══
//
// 根因：单实例应用（code/firefox/Discord）在**上一个游戏会话**里被 spawn 过，
// 那个会话的合成器 socket 随 JVM 退出而死，但应用进程存活（double-fork 后由
// init 收养，mod 从未知道它的 PID）。新会话 `/wl launch` 同一应用时，CLI 进程
// 把启动请求"交接"给这个绑死在陈旧 socket 上的旧实例后自行退出——旧实例窗口
// 永远出不来，表现为 mapped=0、进程在、无 toplevel。
//
// 修复三件套：
// 1. spawn 通过 pipe 把孙进程（exec 后即应用主进程）PID 写回父进程，连同
//    其进程组（setsid 的子进程 PID）记入本登记表——"收养"。
// 2. 每个被 spawn 的进程注入 WAYLANDCRAFT_SESSION 标记（<jvmPid>-<wayland-N>），
//    Java 侧据此区分"本会话实例 / 陈旧会话孤儿 / 宿主进程"（判定纯函数见
//    AppLifecycleLogic，绝不误杀宿主同名进程）。
// 3. 断开/退出与 /wl close 按登记表精确终止进程树：SIGTERM→限时宽限→SIGKILL。

#[derive(Clone, Debug)]
pub struct AdoptedApp {
    /// 孙进程 PID（exec 替换后即应用主进程）
    pub pid: i32,
    /// 进程组/会话 id = 中间子进程（setsid 的会话首进程）PID。
    /// 内核保证：只要进程组还有存活成员，该 PID 不会被复用，
    /// 因此 kill(-pgid) 始终命中本应用进程树，不会误伤复用同 PID 的新进程。
    pub pgid: i32,
    /// 启动命令 argv0（展示与排错用）
    pub cmd: String,
    /// desktop entry 的 appId（flatpak 应用 argv0 是运行器，只有这个能认来路；
    /// /wl close 对 X11-via-satellite 窗口的归属兜底也靠它）
    pub app_id: String,
}

static ADOPTED: LazyLock<Mutex<Vec<AdoptedApp>>> = LazyLock::new(|| Mutex::new(Vec::new()));

/// 会话标记（pid→env→归属会话判定的核心原料，与 Java 侧共享同一公式）。
pub fn session_marker_for(wayland_display: &str) -> String {
    format!("{}-{}", std::process::id(), wayland_display)
}

fn proc_alive(pid: i32) -> bool {
    pid > 0 && std::path::Path::new(&format!("/proc/{}", pid)).exists()
}

/// 进程组是否仍有存活成员（signal 0 探测：ESRCH → 组已消亡）。
fn group_alive(pgid: i32) -> bool {
    if pgid <= 1 {
        return false;
    }
    unsafe { libc::kill(-pgid, 0) == 0 }
}

/// 列出收养进程（顺带回收主进程已退出的条目——树随主进程消亡是常态，
/// 残留组内孤儿由 close/terminate 的组杀兜底，不在这里追杀）。
pub fn list_adopted() -> Vec<AdoptedApp> {
    let Ok(mut reg) = ADOPTED.lock() else {
        return Vec::new();
    };
    reg.retain(|a| proc_alive(a.pid));
    reg.iter().cloned().collect()
}

fn record_adopted(
    pid: i32,
    pgid: i32,
    cmd: &str,
    app_id: &str,
    wrapped_in_dbus_session: bool,
) {
    let Ok(mut reg) = ADOPTED.lock() else { return };
    reg.push(AdoptedApp { pid, pgid, cmd: cmd.to_string(), app_id: app_id.to_string() });
    log(&format!("[adopt] tracked pid={} pgid={} cmd={} app_id={}", pid, pgid, cmd, app_id));
    // A4 诊断：顺带登记 launch→窗口缺席观察（lib.rs update 每秒驱动）
    note_launch_watch(pid, app_id, wrapped_in_dbus_session);
}

fn kill_pid(pid: i32, sig: i32) {
    if pid > 1 {
        unsafe { libc::kill(pid, sig); }
    }
}

fn kill_group(pgid: i32, sig: i32) {
    // 双保险：pgid<=1 绝不发（-1 = 全进程表）；也绝不误杀游戏自身进程组。
    if pgid > 1 && pgid != unsafe { libc::getpgid(0) } {
        unsafe { libc::kill(-pgid, sig); }
    }
}

/// SIGTERM→宽限（4s 轮询）→SIGKILL 的升级过程。**只在调用线程上跑**：
/// force 路径必须同步完成——shutdown hook 里 JVM 一退后台线程陪葬，
/// spawn 出去再 kill 等于没 kill。优雅路径由 terminate 入口自行派线程。
fn escalate_kill(pid: i32, pgid: i32, force: bool) {
    if force {
        kill_group(pgid, libc::SIGKILL);
        kill_pid(pid, libc::SIGKILL);
    } else {
        kill_group(pgid, libc::SIGTERM);
        kill_pid(pid, libc::SIGTERM);
        for _ in 0..40 {
            std::thread::sleep(std::time::Duration::from_millis(100));
            if !proc_alive(pid) && !group_alive(pgid) {
                break;
            }
        }
        if proc_alive(pid) || group_alive(pgid) {
            log(&format!("[adopt] pid={} pgid={} ignored SIGTERM, escalating SIGKILL", pid, pgid));
            kill_group(pgid, libc::SIGKILL);
            kill_pid(pid, libc::SIGKILL);
        }
    }
    if let Ok(mut reg) = ADOPTED.lock() {
        reg.retain(|a| a.pid != pid);
    }
}

/// 按收养登记精确终止单个应用进程树。pid 不在登记表 → false（调用方决定兜底）。
/// force=true 同步 SIGKILL（关机路径依赖此确定性）；false 同步走 TERM→宽限→KILL，
/// 由调用方决定是否放后台线程（bridge killAdopted 为命令线程不陪跑 4s，派线程执行）。
pub fn kill_adopted(pid: i32, force: bool) -> bool {
    let entry = list_adopted().into_iter().find(|a| a.pid == pid);
    let Some(entry) = entry else {
        return false;
    };
    if force {
        escalate_kill(entry.pid, entry.pgid, true);
    } else {
        std::thread::spawn(move || escalate_kill(entry.pid, entry.pgid, false));
    }
    true
}

/// 游戏断开/退出：请求终止**全部**本会话收养的进程树（SIGTERM→限时→SIGKILL）。
/// 立即返回（每棵树的升级在独立后台线程），不阻塞客户端 tick 线程。
/// 注意：JVM 真正退出时这些线程陪葬——关机钩子路径由 Java 侧轮询登记表现场，
/// 对超时未亡者调 kill_adopted(force=true) **同步** SIGKILL（见 AppLifecycle）。
pub fn terminate_all_adopted() {
    let entries = list_adopted();
    if entries.is_empty() {
        return;
    }
    log(&format!("[adopt] session ending: terminating {} adopted app(s)", entries.len()));
    for e in entries {
        std::thread::spawn(move || escalate_kill(e.pid, e.pgid, false));
    }
}

/// 打开一个 per-app 日志文件，用于捕获子进程的 stdout/stderr。
/// 之前用 Stdio::null() 把子进程输出全丢了，应用为什么连不上合成器
/// 完全看不到。现在 QQ/Chrome/flatpak 的 stderr 都会透传到这里。
fn app_log_file(cmd: &str) -> std::fs::File {
    let safe = cmd.rsplit('/').next().unwrap_or(cmd);
    let path = format!("/tmp/waylandcraft-app-{}.log", safe);
    std::fs::OpenOptions::new()
        .create(true).append(true).open(&path)
        .or_else(|_| std::fs::File::open("/dev/null"))
        .unwrap_or_else(|_| panic!("cannot open {} nor /dev/null", path))
}

/// 检测应用类型。
///
/// 通用化设计（v0.8.5）：**只识别"沙箱运行器"，不识别具体应用**。
/// - 只有隔离环境的运行器（flatpak / snap）需要特殊处理：它们把宿主 socket 藏进沙箱，
///   必须显式暴露 wayland/x11/audio socket，否则应用连不到我们的 compositor。
/// - 其余一切（原生二进制、AppImage、Nix、deb、portable、wine、electron、gtk、qt、
///   浏览器、以及未来任何新打包格式）都是"直接 exec 的进程"——它们继承宿主环境，
///   统一走通用环境注入（见 build_universal_env_list）：注入"wayland 优先 + x11 自动
///   fallback"的 toolkit 变量，让**应用自己探测**后端，不需要我们认识它。
///
/// 所以"新的环境 app 怎么检测"的答案是：**后端协议不检测**（通用注入让应用自探测），
/// 唯一可能新增的识别是"新的隔离沙箱运行器"——出现时只需在这里加一行识别它的命令，
/// 其余逻辑（全量暴露 socket）完全复用。
fn detect_app_type(cmd: &str) -> &'static str {
    let cmd_lower = cmd.to_lowercase();
    if cmd_lower.ends_with("/flatpak") || cmd_lower == "flatpak"
        || cmd_lower.ends_with("/flatpak-spawn") || cmd_lower == "flatpak-spawn" {
        return "flatpak";
    }
    if cmd_lower.ends_with("/snap") || cmd_lower == "snap"
        || cmd_lower.ends_with("/snap-confine") || cmd_lower.contains("/snap/bin/") {
        return "snap";
    }
    "app"
}

/// 通用环境注入：对**所有**非沙箱应用注入同一份环境，让应用自己选后端。
///
/// 为什么可以全量注入而不用按应用分类：
/// 每个 toolkit 只读自己的变量，互不干扰；且每个 toolkit 官方都支持
/// "wayland 优先、失败自动 fallback x11"：
/// - GTK:        GDK_BACKEND=wayland,x11    —— 逗号列表按序尝试，wayland 连不上自动 x11
/// - Qt:         QT_QPA_PLATFORM=wayland;xcb —— 分号列表是 Qt 官方 fallback 机制
/// - Firefox:    MOZ_ENABLE_WAYLAND=1       —— 连不上自动退 X11
/// - Chromium:   OZONE_PLATFORM_HINT=auto   —— 有 wayland 用 wayland，否则 x11
/// - Electron:   ELECTRON_OZONE_PLATFORM_HINT=auto —— 同 Chromium
/// - 其他 native: 只看 DISPLAY（已指向 xwayland-satellite）→ X11 回 Minecraft
///
/// 这样 AppImage / Nix / deb / portable / wine / 未来任何新格式都不用识别：
/// 只要它是直接 exec 的进程，这套环境就让它 wayland 可用时走 wayland（原生渲染），
/// 不可用时自动退 x11（satellite 渲染），全部回 Minecraft。
///
/// C 方案（v0.9.39+）：显式传递 `DBUS_SESSION_BUS_ADDRESS` —— 这是
/// 嵌套应用（如 firefox、gnome-terminal）通过 GdkIMContext 找宿主 IME daemon
/// 的关键变量。如果不传，应用会尝试默认 `$XDG_RUNTIME_DIR/bus`，但**嵌套
/// 合成器里 `$XDG_RUNTIME_DIR` 是我们写的**（不是宿主），可能导致 bus
/// 路径错误。显式传宿主的 bus 地址确保嵌套应用直接连宿主 IME daemon。
///
/// v1.6.7：非沙箱直接 exec 应用会被 `wrap_portal_isolated_exec` 包进
/// `dbus-run-session` 私有总线，外层 bash 导出的宿主 `DBUS_SESSION_BUS_ADDRESS`
/// 会被 dbus-run-session 为子进程覆盖（既有包裹终端路径已验证），因此这里
/// 继续导出不会破坏隔离；它仅对未包裹路径（flatpak/snap 或系统缺
/// dbus-run-session）及外层 bash 自身生效。
fn build_universal_env_list(wayland_display: &str, display: &str, session_marker: &str) -> Vec<(String, String)> {
    let mut env = vec![
        ("WAYLAND_DISPLAY".to_string(), wayland_display.to_string()),
        ("DISPLAY".to_string(), display.to_string()),
        // 会话类型告知：我们就是 wayland 会话（compositor 真实存在）
        ("XDG_SESSION_TYPE".to_string(), "wayland".to_string()),
        ("GDK_BACKEND".to_string(), "wayland,x11".to_string()),
        // v1.6.7：禁用 GTK 的 portal 文件选择器——即便私有 bus 的 portal 激活
        // 已快速失败，这里再兜底强制 GTK/Chromium 走进程内对话框（窗口在
        // 我们的 WAYLAND_DISPLAY 上，回到 Minecraft 而非宿主桌面）。
        ("GTK_USE_PORTAL".to_string(), "0".to_string()),
        ("QT_QPA_PLATFORM".to_string(), "wayland;xcb".to_string()),
        ("MOZ_ENABLE_WAYLAND".to_string(), "1".to_string()),
        ("OZONE_PLATFORM_HINT".to_string(), "auto".to_string()),
        ("ELECTRON_OZONE_PLATFORM_HINT".to_string(), "auto".to_string()),
        // v1.6.9：固定深色主题环境变量（只作用于子应用，不改宿主桌面/gsettings）。
        // v1.6.7 起非沙箱直接 exec 应用被包进私有受限 D-Bus，GTK/libadwaita 无法再
        // 通过宿主 portal/GSettings 读取 color-scheme=prefer-dark，文件选择器/
        // 对话框与 Chromium/Electron 的 GTK UI 会回退亮色（用户反馈"桌面深色、
        // 应用窗口/对话框亮色"）。这里强制 GTK 深色变体与 libadwaita 深色方案，
        // 让子应用在隔离总线下仍与深色桌面观感一致。
        ("GTK_THEME".to_string(), "Adwaita:dark".to_string()),
        ("ADW_DEBUG_COLOR_SCHEME".to_string(), "prefer-dark".to_string()),
        ("GTK_APPLICATION_PREFER_DARK_THEME".to_string(), "1".to_string()),
    ];
    // 会话标记：本 mod spawn 的每个进程都带上 "<jvmPid>-<wayland-N>"。
    // 旧会话孤儿（jvmPid 已死）与新会话（N 可能因 socket 文件删除+重建而重名）
    // 由此可严格区分——启动前的陈旧实例检测与 /wl close 精确化都以此为锚。
    if !session_marker.is_empty() {
        env.push(("WAYLANDCRAFT_SESSION".to_string(), session_marker.to_string()));
    }
    // v1.4.2 观测注入：verbose 档给子进程加 WAYLAND_DEBUG=1——客户端侧协议报文
    // 进应用 stderr，汇入 /tmp/waylandcraft-app-bash.log。1.4.x 病灶形态
    // "toplevel 已创建但永不 map（isMapped 恒 false）"只有报文能证明客户端
    // 在等哪个事件（initial configure / wl_display roundtrip / pong…）。
    // 报文量极大（每客户端每秒数百行），严格限 verbose，发布档零注入。
    if crate::bridge::verbose_logging() {
        env.push(("WAYLAND_DEBUG".to_string(), "1".to_string()));
    }
    // C 方案：嵌套应用需要宿主 dbus 路径找 IME daemon（ibus / fcitx5）
    // 如果有就传（最常见 unix:path=/run/user/1000/bus）
    if let Ok(bus) = std::env::var("DBUS_SESSION_BUS_ADDRESS") {
        env.push(("DBUS_SESSION_BUS_ADDRESS".to_string(), bus));
    }
    env
}

/// 为 flatpak 注入 --env= / --socket= / --filesystem= 参数
///
/// 通用化设计（v0.8.5）：**不读 manifest、不猜协议、不按应用分类**。
/// 对每个 flatpak 应用无差别做同一件事：把 wayland / x11 / pulseaudio 三个 socket
/// 全部暴露进沙箱 + DISPLAY/WAYLAND_DISPLAY 指向我们的 compositor/satellite。
/// 然后**完全不注入任何后端变量**（QT_QPA_PLATFORM / GDK_BACKEND /
/// MOZ_ENABLE_WAYLAND / OZONE 一律不动）：
/// - manifest 自带后端变量（如微信 QT_QPA_PLATFORM=xcb）→ 尊重，沙箱内它自己会用它；
/// - 没带的 → 应用用默认（GTK 检测到 WAYLAND_DISPLAY → wayland；Qt → xcb 连 :N；
///   Electron → auto），反正两个 socket 都在，怎么选都回 Minecraft。
///
/// 这样任何 flatpak 应用（现在的、未来的、新装上的）都无需识别，行为一致：
/// 支持 wayland 的走我们的 compositor（原生渲染），只支持 x11 的走 satellite（抓帧），
/// 音频走 pulseaudio socket（pipewire-pulse 兼容）→ 宿主按 PID 捕获。
fn inject_flatpak_env(args: &mut Vec<String>, wayland_display: &str, display: &str, session_marker: &str) {
    // 找到 app_id 的位置（run 之后第一个非选项参数）
    let mut insert_pos = None;
    let mut found_run = false;
    for (i, arg) in args.iter().enumerate() {
        if arg == "run" {
            found_run = true;
            continue;
        }
        if found_run && !arg.starts_with('-') {
            insert_pos = Some(i);
            break;
        }
    }
    let insert_pos = insert_pos.unwrap_or(args.len());

    // flatpak run 的选项必须放在 run 之后、app_id 之前
    let mut opts = vec![
        // 暴露宿主 wayland socket（flatpak 读宿主 WAYLAND_DISPLAY=wayland-1 → bind wayland-1 进沙箱）
        // 注意：不要再手动加 --filesystem=<runtime>/wayland-1，它会和 flatpak 自身的
        // wayland 导出机制冲突（"is not a symlink to ../../flatpak/wayland-1 as expected"），
        // 导致沙箱内 wayland-1 时而连不上（QQ 曾 "Failed to connect to Wayland display"）。
        "--socket=wayland".to_string(),
        format!("--env=WAYLAND_DISPLAY={}", wayland_display),
        // X11 完整暴露：--socket=x11 bind 整个 /tmp/.X11-unix 进沙箱，
        // x11-only 应用（微信等）环境完整不崩溃（v0.7.1 教训：只 bind 单个文件会早期崩溃）。
        // 支持 wayland 的应用即使也走 x11 也照样能连 satellite——反正 DISPLAY 指向它。
        "--socket=x11".to_string(),
        // 音频：flatpak 合法 socket 只有 pulseaudio（无 pipewire 选项）。
        // 显式给上，即使 manifest 没声明（如部分微信/QQ 版本）沙箱内也有音频能力；
        // flatpak bind 宿主 pulse socket（pipewire-pulse 兼容），宿主无音频服务时跳过不影响启动。
        "--socket=pulseaudio".to_string(),
        // v1.6.9：与 build_universal_env_list 同等深色主题注入（沙箱内看不到宿主
        // portal/GSettings 的 prefer-dark；只影响应用外观，不改宿主桌面）。
        "--env=GTK_THEME=Adwaita:dark".to_string(),
        "--env=ADW_DEBUG_COLOR_SCHEME=prefer-dark".to_string(),
        "--env=GTK_APPLICATION_PREFER_DARK_THEME=1".to_string(),
    ];

    // 会话标记进沙箱：flatpak 沙箱内应用同样带 WAYLANDCRAFT_SESSION，
    // 陈旧检测/收养归属对 flatpak 应用同样成立（否则 flatpak 版微信/QQ 漏网）。
    if !session_marker.is_empty() {
        opts.push(format!("--env=WAYLANDCRAFT_SESSION={}", session_marker));
    }

    // v1.4.2 观测注入（与 build_universal_env_list 同门）：verbose 档下进沙箱
    // 的协议报文同样落 /tmp/waylandcraft-app-flatpak.log。不属于"后端选择"
    // 变量，不违背上方"不注入 QT_QPA_PLATFORM 等"的既有纪律。
    if crate::bridge::verbose_logging() {
        opts.push("--env=WAYLAND_DEBUG=1".to_string());
    }

    // DISPLAY 永远指向 xwayland-satellite（窗口回 Minecraft 的保证）；
    // 同时 bind satellite 的单个 X socket 文件，双保险。
    if !display.is_empty() {
        let dpy = display.trim_start_matches(':');
        if !dpy.is_empty() {
            opts.push(format!("--filesystem=/tmp/.X11-unix/X{}", dpy));
            opts.push(format!("--env=DISPLAY={}", display));
        }
    }

    for (offset, opt) in opts.iter().enumerate() {
        log(&format!("[flatpak] injecting: {}", opt));
        args.insert(insert_pos + offset, opt.clone());
    }
}

// ═══ v1.6.14 单实例应用隔离（宿主已有同名窗口时仍能在 MC 内创建独立窗口）═══
//
// Chromium/Electron 单实例应用通过用户配置目录里的 SingletonLock/SingletonSocket
// 或私有 D-Bus 查找已有实例；宿主桌面已经开着 Chrome/ZCode/VS Code 时，新进程把
// 启动请求交给宿主旧实例后退出，我们的 WAYLAND_DISPLAY 上没有新 toplevel。
// 私有 D-Bus 已隔离 D-Bus 交接，但文件锁仍共享：为这类应用准备独立 profile 目录，
// 注入 --user-data-dir + 独立 XDG_* 目录（flatpak 额外授权 --filesystem），从而
// 与宿主实例完全隔离、不杀宿主进程也不共享单实例锁。

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum SingleInstanceFamily {
    Chromium,
    Electron,
}

/// 识别 Chromium/Electron 系单实例应用（按 desktop appId / 可执行路径 token）。
pub fn single_instance_family(app_id: &str, cmd: &str, args: &[String]) -> Option<SingleInstanceFamily> {
    let app = app_id.to_lowercase();
    let cmd_l = cmd.to_lowercase();
    let base = cmd_l.rsplit('/').next().unwrap_or(cmd_l.as_str()).to_string();
    let mut hay = format!("{} {}", app, cmd_l);
    for a in args.iter().take(4) {
        hay.push(' ');
        hay.push_str(&a.to_lowercase());
    }
    // Chromium 系浏览器（Chrome/Chromium/Brave/Vivaldi/Edge/Opera…）
    for token in ["chrome", "chromium", "brave", "vivaldi", "microsoft-edge", "msedge"] {
        if hay.contains(token) {
            return Some(SingleInstanceFamily::Chromium);
        }
    }
    // Electron 系：ZCode、VS Code / VSCodium、Cursor、Discord、Slack 等
    for token in [
        "zcode",
        "vscode",
        "visual_studio_code",
        "visualstudiocode",
        "vscodium",
        "electron",
        "cursor",
        "discord",
        "slack",
        "obsidian",
        "notion",
    ] {
        if hay.contains(token) {
            return Some(SingleInstanceFamily::Electron);
        }
    }
    // VS Code 实际 Exec 是 /usr/share/code/code（basename=code）
    if base == "code" || cmd_l.contains("/share/code/") || cmd_l.contains("/code/code") {
        return Some(SingleInstanceFamily::Electron);
    }
    None
}

/// profile 根目录（可用 WAYLANDCRAFT_PROFILE_ROOT 覆盖，便于测试/部署）。
fn profile_root() -> PathBuf {
    if let Some(root) = std::env::var_os("WAYLANDCRAFT_PROFILE_ROOT") {
        if !root.is_empty() {
            return PathBuf::from(root);
        }
    }
    if let Some(xdg) = std::env::var_os("XDG_DATA_HOME") {
        if !xdg.is_empty() {
            return PathBuf::from(xdg).join("waylandcraft").join("profiles");
        }
    }
    if let Some(home) = std::env::var_os("HOME") {
        return PathBuf::from(home).join(".local/share/waylandcraft/profiles");
    }
    std::env::temp_dir().join("waylandcraft-profiles")
}

fn sanitize_profile_component(raw: &str) -> String {
    let mut out = String::new();
    for c in raw.chars() {
        if c.is_ascii_alphanumeric() || c == '.' || c == '-' || c == '_' {
            out.push(c);
        } else {
            out.push('_');
        }
    }
    if out.is_empty() {
        out.push_str("app");
    }
    out
}

fn profile_dir_for(app_id: &str, cmd: &str) -> PathBuf {
    let key = if app_id.is_empty() {
        cmd.rsplit('/').next().unwrap_or("app")
    } else {
        app_id
    };
    profile_root().join(sanitize_profile_component(&key.to_lowercase()))
}

/// profile 环境变量（与宿主 ~/.config / ~/.cache 等隔离；直接/非沙箱应用导出到子进程）。
pub fn profile_env_entries(profile_dir: &Path) -> Vec<(String, String)> {
    vec![
        ("XDG_CONFIG_HOME".to_string(), profile_dir.join("config").to_string_lossy().into_owned()),
        ("XDG_CACHE_HOME".to_string(), profile_dir.join("cache").to_string_lossy().into_owned()),
        ("XDG_DATA_HOME".to_string(), profile_dir.join("data").to_string_lossy().into_owned()),
        ("XDG_STATE_HOME".to_string(), profile_dir.join("state").to_string_lossy().into_owned()),
    ]
}

/// 直接 exec 应用：追加独立 user-data-dir 参数。
pub fn isolate_direct_args(args: &mut Vec<String>, profile_dir: &Path) {
    let arg = format!("--user-data-dir={}", profile_dir.to_string_lossy());
    if !args.iter().any(|a| a == &arg || a.starts_with("--user-data-dir=")) {
        args.push(arg);
    }
}

fn find_flatpak_app_pos(args: &[String]) -> Option<usize> {
    let mut after_run = false;
    for (i, a) in args.iter().enumerate() {
        if a == "run" {
            after_run = true;
            continue;
        }
        if after_run && !a.starts_with('-') {
            return Some(i);
        }
    }
    None
}

/// flatpak：在 app_id 之前注入 --filesystem=<profile>，在 app_id 之后注入应用参数。
pub fn inject_flatpak_profile(args: &mut Vec<String>, profile_dir: &Path) {
    let Some(app_pos) = find_flatpak_app_pos(args) else { return };
    let fs_opt = format!("--filesystem={}", profile_dir.to_string_lossy());
    if !args.iter().any(|a| a == &fs_opt) {
        args.insert(app_pos, fs_opt);
    }
    let app_pos = find_flatpak_app_pos(args).unwrap_or(app_pos);
    let arg = format!("--user-data-dir={}", profile_dir.to_string_lossy());
    if !args.iter().any(|a| a == &arg) {
        args.insert((app_pos + 1).min(args.len()), arg);
    }
}

fn prepare_profile(app_id: &str, cmd: &str, args: &[String]) -> Option<(SingleInstanceFamily, PathBuf)> {
    let family = single_instance_family(app_id, cmd, args)?;
    let dir = profile_dir_for(app_id, cmd);
    if let Err(e) = std::fs::create_dir_all(&dir) {
        log(&format!("[profile] create profile dir failed {}: {}", dir.display(), e));
        return None;
    }
    for child in ["config", "cache", "data", "state"] {
        let _ = std::fs::create_dir_all(dir.join(child));
    }
    Some((family, dir))
}

/// 写一个调试脚本，启动前先 dump 环境变量到文件
fn write_env_dump_script(cmd: &str, args: &[String], env_list: &[(String, String)]) -> String {
    let dump_file = format!("/tmp/wlc-env-{}.log", std::process::id());
    let mut script = String::new();
    script.push_str("#!/bin/bash\n");
    script.push_str(&format!("echo '=== ENV DUMP for {}' > {}\n", cmd, dump_file));
    script.push_str(&format!("echo 'WAYLAND_DISPLAY='$WAYLAND_DISPLAY >> {}\n", dump_file));
    script.push_str(&format!("echo 'DISPLAY='$DISPLAY >> {}\n", dump_file));
    script.push_str(&format!("echo 'GDK_BACKEND='$GDK_BACKEND >> {}\n", dump_file));
    script.push_str(&format!("echo 'QT_QPA_PLATFORM='$QT_QPA_PLATFORM >> {}\n", dump_file));
    script.push_str(&format!("echo 'OZONE_PLATFORM='$OZONE_PLATFORM >> {}\n", dump_file));
    script.push_str(&format!("echo 'ELECTRON_OZONE_PLATFORM_HINT='$ELECTRON_OZONE_PLATFORM_HINT >> {}\n", dump_file));
    script.push_str(&format!("echo 'XDG_RUNTIME_DIR='$XDG_RUNTIME_DIR >> {}\n", dump_file));
    script.push_str(&format!("env | sort >> {}\n", dump_file));
    script.push_str(&format!("echo '=== END ENV DUMP' >> {}\n", dump_file));
    // 然后 exec 真正的程序
    script.push_str(&format!("exec {} {}\n", shell_quote(cmd), args.iter().map(|a| shell_quote(a)).collect::<Vec<_>>().join(" ")));
    
    let script_path = "/tmp/wlc-spawn-wrapper.sh".to_string();
    if let Ok(mut f) = std::fs::File::create(&script_path) {
        let _ = f.write_all(script.as_bytes());
    }
    let _ = std::fs::set_permissions(&script_path, std::os::unix::fs::PermissionsExt::from_mode(0o755));
    script_path
}

fn shell_quote(s: &str) -> String {
    if s.is_empty() {
        return "''".to_string();
    }
    if s.chars().all(|c| c.is_alphanumeric() || c == '-' || c == '_' || c == '.' || c == '/' || c == '=') {
        return s.to_string();
    }
    format!("'{}'", s.replace('\'', "'\\''"))
}

pub fn spawn(
    cmd: String,
    args: Vec<String>,
    env: Vec<(OsString, OsString)>,
    wayland_display: String,
    _runtime_dir: String,
    app_id: String,
) -> Result<(), ()> {
    log("========================================");
    log(&format!("[spawn] cmd={}", cmd));
    log(&format!("[spawn] args={:?}", args));
    log(&format!("[spawn] WAYLAND_DISPLAY target={}", wayland_display));
    log(&format!("[spawn] current env: WAYLAND_DISPLAY={:?}, DISPLAY={:?}", 
        std::env::var("WAYLAND_DISPLAY").unwrap_or_default(),
        std::env::var("DISPLAY").unwrap_or_default()));

    // 从 bridge 传入的 env 中提取 DISPLAY（xwayland-satellite 提供时）
    let display = env.iter()
        .find(|(k, _)| k == "DISPLAY")
        .map(|(_, v)| v.to_string_lossy().to_string())
        .unwrap_or_default();
    log(&format!("[spawn] DISPLAY from bridge={:?}", display));

    let app_type = detect_app_type(&cmd);
    log(&format!("[detect] type={}", app_type));

    let runtime_dir = std::env::var("XDG_RUNTIME_DIR").unwrap_or_else(|_| "/run/user/1000".to_string());
    let session_marker = session_marker_for(&wayland_display);
    // v1.6.14：宿主已存在同名 Chromium/Electron 实例时，用独立 profile 目录创建
    // 一个完全独立的实例（不杀宿主、不受宿主单实例锁/D-Bus 交接影响）。
    let profile = prepare_profile(&app_id, &cmd, &args);
    if let Some((family, dir)) = profile.as_ref() {
        log(&format!("[profile] isolating single-instance app={} family={:?} profile={}", app_id, family, dir.display()));
    }

    let mut wrapped_in_dbus_session = false;
    let (final_cmd, final_args) = if app_type == "flatpak" {
        let mut flatpak_args = args.clone();
        inject_flatpak_env(&mut flatpak_args, &wayland_display, &display, &session_marker);
        if let Some((_family, dir)) = profile.as_ref() {
            inject_flatpak_profile(&mut flatpak_args, dir);
        }
        log(&format!("[flatpak] final args={:?}", flatpak_args));
        (cmd.clone(), flatpak_args)
    } else {
        if app_type == "snap" {
            // snap 是沙箱运行器但没有 flatpak 那样的 --socket 注入选项：
            // snap 的沙箱接口（wayland / x11 / audio-playback）在安装时由 snap connect
            // 配置，运行时 snap run 继承宿主环境变量 → 下面的通用 bash 注入一样生效。
            // 若应用连不上，多半是接口没连，提示用户：
            //   snap connect <app>:wayland snapd::wayland
            //   snap connect <app>:x11 snapd::x11
            //   snap connect <app>:audio-playback snapd::audio-playback
            log("[snap] universal env injection (ensure snap interfaces wayland/x11/audio-playback are connected)");
        }
        // 非沙箱 / snap: 用 bash -c 包装，强制设置环境变量后 exec
        let mut env_list = build_universal_env_list(&wayland_display, &display, &session_marker);
        let mut exec_args = args.clone();
        if let Some((_family, dir)) = profile.as_ref() {
            for (k, v) in profile_env_entries(dir) {
                env_list.push((k, v));
            }
            isolate_direct_args(&mut exec_args, dir);
        }
        log(&format!("[env] will set: {:?}", env_list));
        
        // 构建 bash 命令: export VAR=val; exec cmd args...
        //
        // v1.6.7：所有非沙箱直接 exec 应用统一包带受限 session.conf 的
        // dbus-run-session，强制子树走私有总线（portal/secrets 快速失败，
        // 文件选择器/对话框回退进程内窗口，不再被宿主 portal 开在宿主桌面）。
        // flatpak/snap 沙箱由 should_wrap_in_private_dbus 排除，保持原路径；
        // dbus-run-session 缺失时原样返回（降级）。
        let raw_argv: Vec<String> = std::iter::once(cmd.clone()).chain(exec_args.iter().cloned()).collect();
        let exec_argv = wrap_portal_isolated_exec(&raw_argv, *DBUS_RUN_SESSION);
        wrapped_in_dbus_session = exec_argv != raw_argv;
        if wrapped_in_dbus_session {
            let restricted_conf = exec_argv.iter().any(|a| a.starts_with("--config-file="));
            log(&format!(
                "[spawn] portal-isolated: '{}' → dbus-run-session 包裹 (known_service_activated={}, restricted_dbus_conf={})",
                cmd,
                is_service_activated_exec(&cmd),
                restricted_conf
            ));
            eprintln!(
                "[waylandcraft] spawn: '{}' 包进受限私有 session bus（dbus-run-session{}；portal 不可用→文件选择器/对话框走进程内）",
                cmd,
                if restricted_conf { "，受限服务目录：portal/secrets 激活快速失败" } else { "" }
            );
        }
        let mut bash_cmd = String::new();
        for (k, v) in &env_list {
            bash_cmd.push_str(&format!("export {}={}; ", k, shell_quote(v)));
        }
        // XDG_RUNTIME_DIR 已在外部获取
        bash_cmd.push_str(&format!("export XDG_RUNTIME_DIR={}; ", shell_quote(&runtime_dir)));
        
        bash_cmd.push_str("env > /tmp/wlc-env-dump.log; ");
        bash_cmd.push_str(&format!("exec {}", exec_argv.iter().map(|a| shell_quote(a)).collect::<Vec<_>>().join(" ")));
        
        log(&format!("[bash] cmd: {}", bash_cmd));
        ("/bin/bash".to_string(), vec!["-c".to_string(), bash_cmd])
    };
    
    log(&format!("[spawn] final_cmd={}, final_args={:?}", final_cmd, final_args));
    // 把最终命令打进游戏日志（stderr 会被 Minecraft 捕获），方便直接看 flatpak 注入是否生效
    eprintln!("[waylandcraft] spawn: cmd={} args={:?} WAYLAND_DISPLAY={} DISPLAY={:?} XDG_RUNTIME_DIR={}",
        final_cmd, final_args, wayland_display, display, runtime_dir);

    // 子进程 stdout/stderr -> per-app 日志文件，不再丢进 null
    let out_file = app_log_file(&final_cmd);
    let err_file = out_file.try_clone().unwrap_or_else(|_| {
        std::fs::File::open("/dev/null").unwrap_or_else(|_| panic!("cannot open /dev/null"))
    });

    let mut command = Command::new(&final_cmd);
    command
        .args(&final_args)
        .stdin(Stdio::null())
        .stdout(Stdio::from(out_file))
        .stderr(Stdio::from(err_file))
        // 游戏进程继承的启动器环境不应透传给被拉起的客户端 [upstream f21ea6f]：
        // - LD_LIBRARY_PATH: 启动器为游戏注入的 native 库路径（nix/mesa、
        //   Android native-deps 预载目录等），会污染子应用的动态链接
        //   （与 satellite.rs 的 env_remove 先例一致；Android 的 .so 预载发生
        //   在游戏自身进程里，删子进程的环境变量不影响它）
        // - RUST_BACKTRACE: 仅对 waylandcraft/游戏自身调试有意义
        // - NO_COLOR: Prism 等启动器默认设置，不应强制子应用禁色
        // - __GL_THREADED_OPTIMIZATIONS: 为游戏性能追加的驱动调优，
        //   泄漏给子进程会改变其 GL 线程模型
        // 注意：与上游不同，fork 特意不删 DISPLAY/WAYLAND_DISPLAY——嵌套合成器
        // 需要客户端连它们（下方显式覆盖为 compositor 的值）。
        .env_remove("LD_LIBRARY_PATH")
        .env_remove("RUST_BACKTRACE")
        .env_remove("NO_COLOR")
        .env_remove("__GL_THREADED_OPTIMIZATIONS")
        // 统一给子进程设置正确的 Wayland 环境
        // （flatpak 运行器需要宿主 XDG_RUNTIME_DIR 才能用 --filesystem=xdg-run 构建沙箱）
        .env("WAYLAND_DISPLAY", &wayland_display)
        .env("XDG_RUNTIME_DIR", &runtime_dir)
        .env("DISPLAY", &display)
        // 会话标记对**所有**路径生效（flatpak runner 外层进程也带上，
        // 沙箱内层经 --env= 注入，见 inject_flatpak_env）
        .env("WAYLANDCRAFT_SESSION", &session_marker);

    // double-fork：子进程立即退出，孙进程被 init 收养，避免僵尸；
    // 孙进程里直接 exec（不再调用 Command::spawn，避免 fork 后重用 std 的锁/allocator 风险）。
    // 收养登记：子进程把孙进程 PID 经 pipe 写回父进程（孙进程 exec 后即应用主进程，
    // 其进程组 = 子进程 setsid 后的 PGID）。没有这个 PID，跨会话孤儿就无从终止。
    let mut fds = [0 as libc::c_int; 2];
    let pipe_ok = unsafe { libc::pipe(fds.as_mut_ptr()) } == 0;
    if !pipe_ok {
        log("[spawn] pipe() failed - app will spawn untracked (adoption disabled for this launch)");
    }

    match unsafe { libc::fork() } {
        0 => {
            if pipe_ok {
                unsafe { libc::close(fds[0]); }
            }
            unsafe { libc::setsid(); }
            match unsafe { libc::fork() } {
                0 => {
                    // 孙进程：关闭 pipe 端再 exec（fd 绝不能泄进应用）。
                    // pipe_ok=false 时 fds 是 [0,0]，碰都不许碰（会关掉 stdin）。
                    if pipe_ok {
                        unsafe { libc::close(fds[1]); }
                    }
                    let err = command.exec();
                    log(&format!("[spawn] exec FAILED for '{}': {}", final_cmd, err));
                    eprintln!("[waylandcraft] exec FAILED for '{}': {}", final_cmd, err);
                    unsafe { libc::_exit(127); }
                }
                -1 => {
                    // 第二层 fork 失败：回写 -1，父进程据此返回 Err（不误报启动成功）。
                    if pipe_ok {
                        write_pid(fds[1], -1);
                        unsafe { libc::close(fds[1]); }
                    }
                    log("[spawn] second fork() failed!");
                    unsafe { libc::_exit(1); }
                }
                grandchild => {
                    if pipe_ok {
                        write_pid(fds[1], grandchild);
                        unsafe { libc::close(fds[1]); }
                    }
                    unsafe { libc::_exit(0); }
                }
            }
        }
        -1 => {
            if pipe_ok {
                unsafe { libc::close(fds[0]); libc::close(fds[1]); }
            }
            log("[spawn] fork() failed!");
            return Err(());
        }
        middle => {
            // 父进程（游戏 JVM 内的 native 线程）：读孙 PID → 收尸中间子进程 → 登记。
            if pipe_ok {
                unsafe { libc::close(fds[1]); }
            }
            let grandchild = if pipe_ok { read_pid(fds[0]) } else { 0 };
            if pipe_ok {
                unsafe { libc::close(fds[0]); }
            }
            unsafe { libc::wait(std::ptr::null_mut()); }
            match grandchild {
                -1 => {
                    log("[spawn] second fork failed in child; launch reported as error");
                    return Err(());
                }
                g if g > 0 => record_adopted(g, middle, &cmd, &app_id, wrapped_in_dbus_session),
                _ => {
                    // pipe 不可用/读失败：进程可能已正常 spawn，但本会话无法收养它。
                    log("[spawn] adopted pid unavailable - app running untracked this session");
                }
            }
        }
    }

    log(&format!("[spawn] done for cmd={}", cmd));
    Ok(())
}

fn write_pid(fd: libc::c_int, pid: libc::pid_t) {
    let bytes = pid.to_ne_bytes();
    let mut off = 0usize;
    while off < bytes.len() {
        let n = unsafe {
            libc::write(fd, bytes[off..].as_ptr() as *const libc::c_void, bytes.len() - off)
        };
        if n <= 0 {
            return; // 短写：读端拿到残缺数据由 read_pid 的循环长度校验兜住
        }
        off += n as usize;
    }
}

/// 读满 4 字节返回 PID；读不满（pipe 关闭/损坏）返回 0（视为"无 PID 可收养"）。
fn read_pid(fd: libc::c_int) -> i32 {
    let mut buf = [0u8; 4];
    let mut off = 0usize;
    while off < buf.len() {
        let n = unsafe { libc::read(fd, buf[off..].as_mut_ptr() as *mut libc::c_void, buf.len() - off) };
        if n <= 0 {
            return 0;
        }
        off += n as usize;
    }
    i32::from_ne_bytes(buf)
}

#[cfg(test)]
mod tests {
    use super::*;

    // ── A4 服务激活包裹（纯函数）──────────────────────────────────

    #[test]
    fn service_activation_list_hits_known_and_gnome_prefix() {
        assert!(is_service_activated_exec("gnome-terminal"));
        assert!(is_service_activated_exec("/usr/bin/gnome-terminal"));
        assert!(is_service_activated_exec("org.gnome.TextEditor")); // 前缀命中
        assert!(is_service_activated_exec("org.gnome.Console"));
        assert!(is_service_activated_exec("konsole"));
        assert!(is_service_activated_exec("org.kde.konsole"));
        assert!(is_service_activated_exec("kate"));
        assert!(is_service_activated_exec("org.kde.kate"));
        assert!(is_service_activated_exec("gtklp"));
        // v1.6.4 扩充：已知 D-Bus 单实例终端（含绝对路径形态）
        for name in [
            "kgx",
            "gnome-console",
            "tilix",
            "terminator",
            "mate-terminal",
            "xfce4-terminal",
        ] {
            assert!(is_service_activated_exec(name), "missing terminal {name}");
            assert!(
                is_service_activated_exec(&format!("/usr/bin/{name}")),
                "missing abspath terminal {name}"
            );
        }
        // 名单语义保留：仅作已知 D-Bus 服务激活应用的诊断标注；包裹已全量
        for name in [
            "chrome", "firefox", "flatpak", "snap", "xterm", "uxterm", "alacritty", "kitty",
            "foot", "wezterm", "",
        ] {
            assert!(!is_service_activated_exec(name), "must not be classified {name}");
        }
    }

    #[test]
    fn wrap_portal_isolated_exec_wraps_all_direct_execs_idempotent() {
        let argv = |s: &[&str]| -> Vec<String> { s.iter().map(|x| x.to_string()).collect() };
        // v1.6.7：所有非沙箱直接 exec 应用都包一层
        // `dbus-run-session --config-file=<受限 conf> -- /bin/bash -c '<client>; <保活循环>'`
        for cmd in [
            "gnome-terminal",
            "google-chrome",
            "/usr/share/code/code",
            "/home/server/ZCode-4.2.1-linux-x64.AppImage",
        ] {
            let wrapped = wrap_portal_isolated_exec(&argv(&[cmd, "--tab"]), true);
            assert_eq!(wrapped[0], "/usr/bin/dbus-run-session", "{cmd}");
            let conf_arg = wrapped.get(1).expect("missing --config-file arg");
            assert!(
                conf_arg.starts_with("--config-file="),
                "expected restricted config arg for {cmd}, got {:?}",
                wrapped
            );
            let conf_path = Path::new(conf_arg.strip_prefix("--config-file=").unwrap());
            assert!(
                conf_path.is_file(),
                "restricted conf must exist: {}",
                conf_path.display()
            );
            assert_eq!(wrapped[2], "--", "{cmd}");
            assert_eq!(wrapped[3], "/bin/bash", "{cmd}");
            assert_eq!(wrapped[4], "-c", "{cmd}");
            let script = wrapped.get(5).expect("missing keepalive script arg");
            assert!(
                script.starts_with(&format!("{cmd} --tab; ")),
                "client command must lead the script: {script}"
            );
            assert!(script.contains("ListNames"), "keepalive loop missing: {script}");
            assert!(script.contains("command -v gdbus"), "gdbus guard missing: {script}");
            assert_eq!(wrapped.len(), 6, "unexpected extra args: {wrapped:?}");
            // 幂等：已包裹再喂回来 → 原样
            let again = wrap_portal_isolated_exec(&wrapped, true);
            assert_eq!(again, wrapped, "{cmd}");
        }
        // 兼容旧调用名同样指向新全量包裹语义
        let plain = argv(&["chrome", "--new-window"]);
        let via_old_name = wrap_service_activation_exec(&plain, true);
        assert_eq!(via_old_name, wrap_portal_isolated_exec(&plain, true));
        assert_eq!(via_old_name[0], "/usr/bin/dbus-run-session");
        assert!(
            via_old_name[5].starts_with("chrome --new-window; "),
            "chrome must be wrapped now: {:?}",
            via_old_name
        );
        // dbus-run-session 不存在（如极简发行版）→ 一律原样（宁可不隔离）
        assert_eq!(wrap_portal_isolated_exec(&argv(&["gnome-terminal"]), false), argv(&["gnome-terminal"]));
        assert_eq!(
            wrap_portal_isolated_exec(&argv(&["/usr/share/code/code"]), false),
            argv(&["/usr/share/code/code"])
        );
        // 空 argv 防御
        assert!(wrap_portal_isolated_exec(&[], true).is_empty());
        assert!(wrap_service_activation_exec(&[], true).is_empty());
    }

    #[test]
    fn portal_isolation_skips_flatpak_and_snap_sandboxes() {
        for cmd in [
            "/usr/share/code/code",
            "/home/server/ZCode-4.2.1-linux-x64.AppImage",
            "google-chrome",
            "firefox",
        ] {
            assert!(should_wrap_in_private_dbus(cmd), "direct exec must wrap: {cmd}");
        }
        for cmd in [
            "flatpak",
            "/usr/bin/flatpak",
            "flatpak-spawn",
            "/usr/bin/flatpak-spawn",
            "snap",
            "/usr/bin/snap",
            "/snap/bin/firefox",
            "/usr/bin/snap-confine",
            "/var/lib/snapd/snap-confine",
        ] {
            assert!(!should_wrap_in_private_dbus(cmd), "sandbox must not wrap: {cmd}");
            let argv = vec![cmd.to_string(), "run".to_string()];
            assert_eq!(
                wrap_portal_isolated_exec(&argv, true),
                argv,
                "sandbox argv must stay unchanged: {cmd}"
            );
        }
    }

    #[test]
    fn build_wrapped_service_argv_forms() {
        let argv = |s: &[&str]| -> Vec<String> { s.iter().map(|x| x.to_string()).collect() };
        let base = argv(&["gnome-terminal", "--tab"]);
        let script = build_keepalive_script(&base);
        let with_conf = build_wrapped_service_argv(
            &base,
            Some(Path::new("/tmp/waylandcraft-dbus-1/session.conf")),
        );
        assert_eq!(
            with_conf,
            vec![
                "/usr/bin/dbus-run-session".to_string(),
                "--config-file=/tmp/waylandcraft-dbus-1/session.conf".to_string(),
                "--".to_string(),
                "/bin/bash".to_string(),
                "-c".to_string(),
                script.clone(),
            ]
        );
        // 配置生成失败 → 回退旧形态（无 config-file 的 dbus-run-session，仍带保活脚本）
        let fallback = build_wrapped_service_argv(&base, None);
        assert_eq!(
            fallback,
            vec![
                "/usr/bin/dbus-run-session".to_string(),
                "--".to_string(),
                "/bin/bash".to_string(),
                "-c".to_string(),
                script,
            ]
        );
    }

    #[test]
    fn keepalive_script_quotes_client_args_and_filters_facility_names() {
        // 空格/单引号/$()/反引号/分号全部转义进单引号，不产生裸注入
        let args = vec![
            "gnome-terminal".to_string(),
            "--title=a b".to_string(),
            "it's; rm -rf /".to_string(),
            "$(id)".to_string(),
        ];
        let script = build_keepalive_script(&args);
        let expected_client = "gnome-terminal '--title=a b' 'it'\\''s; rm -rf /' '$(id)'";
        assert!(
            script.starts_with(&format!("{}; ", expected_client)),
            "quoted client prefix wrong: {script}"
        );
        // 保活循环存在且带过滤规则（仅剩设施名时退出；gdbus 缺失/调用失败退出）
        assert!(script.contains("command -v gdbus"));
        assert!(script.contains("ListNames"));
        assert!(script.contains("sleep 1"));
        assert!(script.contains("org\\.a11y.*"));
        assert!(script.contains("org\\.gtk\\.vfs\\..*"));
        assert!(script.contains("org\\.freedesktop\\.portal\\..*"));
        assert!(script.contains("org\\.freedesktop\\.impl\\..*"));
        assert!(script.contains("org\\.freedesktop\\.secrets"));
        assert!(script.contains("org\\.gnome\\.keyring.*"));
        assert!(script.contains(":.*"));
        // 空 argv 防御：不生成裸分号开头的非法脚本
        assert!(build_keepalive_script(&[]).starts_with("true; "));

        // bash 语法检查（只解析不执行）：恶意参数下脚本仍是合法 bash
        if Path::new("/bin/bash").exists() {
            let status = Command::new("/bin/bash")
                .args(["-n", "-c", &script])
                .status();
            assert!(
                status.map(|s| s.success()).unwrap_or(false),
                "keepalive script has bash syntax error: {script}"
            );
        }

        // v1.6.7：带空格/单引号的 AppImage 路径也要整段安全引用
        let appimage_args = vec![
            "/home/server/ZCode 4.2.1-linux-x64.AppImage".to_string(),
            "--title=it's $(id); touch /tmp/pwn".to_string(),
        ];
        let appimage_script = build_keepalive_script(&appimage_args);
        assert!(
            appimage_script.starts_with(
                "'/home/server/ZCode 4.2.1-linux-x64.AppImage' '--title=it'\\''s $(id); touch /tmp/pwn'; "
            ),
            "appimage quoting wrong: {appimage_script}"
        );
        if Path::new("/bin/bash").exists() {
            let status = Command::new("/bin/bash")
                .args(["-n", "-c", &appimage_script])
                .status();
            assert!(
                status.map(|s| s.success()).unwrap_or(false),
                "appimage keepalive script has bash syntax error: {appimage_script}"
            );
        }
    }

    #[test]
    fn keepalive_script_exits_immediately_without_gdbus() {
        // 无 gdbus 时（PATH 里找不到）循环条件直接为假 → 客户端退出后立即结束，
        // 回退旧短命行为而不是死循环。
        if !Path::new("/bin/bash").exists() || !Path::new("/bin/true").exists() {
            return;
        }
        let script = build_keepalive_script(&["/bin/true".to_string()]);
        let start = Instant::now();
        let output = Command::new("/bin/bash")
            .args(["-c", &script])
            .env("PATH", "/nonexistent-waylandcraft-test-path")
            .output()
            .expect("bash should run");
        assert!(output.status.success(), "script failed: {:?}", output.status);
        assert!(
            start.elapsed() < Duration::from_secs(5),
            "keepalive loop must exit when gdbus missing (took {:?})",
            start.elapsed()
        );
    }

    #[test]
    fn restricted_conf_replaces_standard_servicedirs_space_variants() {
        for tag in [
            "<standard_session_servicedirs />",
            "<standard_session_servicedirs/>",
            "<standard_session_servicedirs   />",
            "<standard_session_servicedirs\n/>",
            "<standard_session_servicedirs\t/>",
        ] {
            let base = format!("<busconfig>{tag}</busconfig>");
            let out = restricted_session_conf_from(&base, "/tmp/services")
                .unwrap_or_else(|| panic!("tag variant not replaced: {tag:?}"));
            assert_eq!(
                out, "<busconfig><servicedir>/tmp/services</servicedir></busconfig>",
                "variant {tag:?}"
            );
        }
        // 路径 XML 特殊字符必须转义
        let escaped =
            restricted_session_conf_from("<standard_session_servicedirs />", "/tmp/a&b<c>/services")
                .unwrap();
        assert_eq!(
            escaped,
            "<servicedir>/tmp/a&amp;b&lt;c&gt;/services</servicedir>"
        );
        // 非标准配置找不到标签 → None（调用方回退旧行为，不冒险乱改）
        assert!(restricted_session_conf_from("<busconfig></busconfig>", "/tmp/services").is_none());
        // 系统 session.conf 缺失/不可读 → 内置最小模板兜底
        let builtin =
            build_restricted_session_conf(None, "/tmp/services").expect("builtin template");
        assert!(builtin.contains("<servicedir>/tmp/services</servicedir>"));
        assert!(builtin.contains("<auth>EXTERNAL</auth>"));
        assert!(!builtin.contains("<standard_session_servicedirs"));
    }

    #[test]
    fn dbus_service_filter_excludes_portal_and_keyring() {
        let excluded = [
            "org.freedesktop.portal.Desktop.service",
            "org.freedesktop.portal.Documents.service",
            "org.freedesktop.portal.Flatpak.service",
            "org.freedesktop.impl.portal.Secret.service",
            "org.freedesktop.impl.portal.PermissionStore.service",
            "org.freedesktop.impl.portal.desktop.gnome.service",
            "org.freedesktop.secrets.service",
            "org.gnome.keyring.service",
            "org.gnome.keyring.SystemPrompter.service",
        ];
        for name in excluded {
            assert!(is_excluded_dbus_service_file(name), "should exclude {name}");
            assert!(!should_link_dbus_service_file(name), "should not link {name}");
        }
        for name in [
            "org.gnome.Terminal.service",
            "org.kde.konsole.service",
            "org.freedesktop.FileManager1.service",
            "com.example.Terminal.service",
        ] {
            assert!(!is_excluded_dbus_service_file(name), "should keep {name}");
            assert!(should_link_dbus_service_file(name), "should link {name}");
        }
        assert!(!should_link_dbus_service_file("README"));
        assert!(!should_link_dbus_service_file("org.gnome.Terminal.service.bak"));
    }

    #[test]
    fn restricted_dbus_conf_generation_produces_valid_files_and_safe_links() {
        let wrapped = wrap_portal_isolated_exec(&["gnome-terminal".to_string()], true);
        let conf_arg = wrapped
            .iter()
            .find(|a| a.starts_with("--config-file="))
            .expect("expected --config-file=<conf> in wrapped argv");
        let conf_path = PathBuf::from(conf_arg.strip_prefix("--config-file=").unwrap());
        let conf_text = std::fs::read_to_string(&conf_path).expect("read generated conf");
        let services_dir = conf_path.parent().unwrap().join("services");
        assert!(
            conf_text.contains(&format!("<servicedir>{}</servicedir>", services_dir.display())),
            "generated conf missing our servicedir: {conf_text}"
        );
        assert!(!conf_text.contains("<standard_session_servicedirs"));

        let names: Vec<String> = std::fs::read_dir(&services_dir)
            .expect("read generated services dir")
            .flatten()
            .map(|e| e.file_name().to_string_lossy().into_owned())
            .collect();
        if Path::new("/usr/share/dbus-1/services").is_dir() {
            assert!(!names.is_empty(), "expected system .service links on this machine");
        }
        for n in &names {
            assert!(
                should_link_dbus_service_file(n),
                "unexpected link in restricted services dir: {n}"
            );
            assert!(!is_excluded_dbus_service_file(n), "excluded service leaked: {n}");
        }
        if Path::new("/usr/share/dbus-1/services/org.gnome.Terminal.service").exists() {
            assert!(
                names.iter().any(|n| n == "org.gnome.Terminal.service"),
                "org.gnome.Terminal.service missing from links: {names:?}"
            );
        }
        let link = services_dir.join("org.gnome.Terminal.service");
        if link.exists() {
            assert!(
                std::fs::read_to_string(&link)
                    .unwrap()
                    .contains("Name=org.gnome.Terminal")
            );
        }
    }

    #[test]
    fn launch_watch_warning_branches_differ_by_wrapped_marker() {
        let wrapped = launch_watch_warning("org.example.ElectronApp", 4242, true, true, 8);
        assert!(
            wrapped.contains("已在私有总线（dbus-run-session，portal 已快速失败）内启动"),
            "{wrapped}"
        );
        assert!(wrapped.contains("waylandcraft-app-bash.log"), "{wrapped}");
        assert!(wrapped.contains("进程仍在"), "{wrapped}");
        assert!(
            !wrapped.contains("SERVICE_ACTIVATED_EXECS"),
            "already-wrapped launch must not suggest whitelisting: {wrapped}"
        );
        assert!(
            !wrapped.contains("可能是 D-Bus 服务激活应用"),
            "v1.6.7 wrapped warning no longer blames service activation: {wrapped}"
        );

        let unwrapped = launch_watch_warning("org.example.FlatpakApp", 4243, false, false, 8);
        assert!(unwrapped.contains("flatpak/snap"), "{unwrapped}");
        assert!(unwrapped.contains("进程已退出"), "{unwrapped}");
        assert!(!unwrapped.contains("已在私有总线"), "{unwrapped}");
        assert!(!unwrapped.contains("SERVICE_ACTIVATED_EXECS"), "{unwrapped}");
        assert!(!unwrapped.contains("可能是 D-Bus 服务激活应用"), "{unwrapped}");
    }

    #[test]
    fn launch_pending_records_wrapped_marker() {
        if let Ok(mut q) = LAUNCH_PENDING.lock() {
            q.clear();
        }
        note_launch_watch(5001, "org.test.Wrapped", true);
        note_launch_watch(5002, "org.test.Plain", false);
        {
            let q = LAUNCH_PENDING.lock().unwrap();
            let w = q
                .iter()
                .find(|(pid, _, _, _)| *pid == 5001)
                .expect("wrapped entry missing");
            assert_eq!(w.1, "org.test.Wrapped");
            assert!(w.3);
            let p = q
                .iter()
                .find(|(pid, _, _, _)| *pid == 5002)
                .expect("plain entry missing");
            assert!(!p.3);
        }
        // 同 app 重复登记只保留最新项（含 marker 更新）
        note_launch_watch(5003, "org.test.Wrapped", false);
        {
            let q = LAUNCH_PENDING.lock().unwrap();
            let matches: Vec<_> = q
                .iter()
                .filter(|(_, app, _, _)| app == "org.test.Wrapped")
                .collect();
            assert_eq!(matches.len(), 1);
            assert_eq!(matches[0].0, 5003);
            assert!(!matches[0].3);
        }
        if let Ok(mut q) = LAUNCH_PENDING.lock() {
            q.clear();
        }
    }

    #[test]
    fn session_marker_formula_stable_and_distinct() {
        // 公式 = "<jvmPid>-<wayland-N>"：同 JVM 同 socket 两次调用一致；
        // socket 名不同（新旧会话）必然不同——陈旧判定的唯一锚点。
        let a = session_marker_for("wayland-1");
        let b = session_marker_for("wayland-1");
        let c = session_marker_for("wayland-2");
        assert_eq!(a, b);
        assert_ne!(a, c);
        assert!(a.contains(&std::process::id().to_string()));
        assert!(a.ends_with("-wayland-1"));
    }

    #[test]
    fn universal_env_carries_session_marker() {
        let env = build_universal_env_list("wayland-3", ":0", "4242-wayland-3");
        let hit = env.iter().find(|(k, _)| k == "WAYLANDCRAFT_SESSION");
        assert_eq!(hit.map(|(_, v)| v.as_str()), Some("4242-wayland-3"));
        // 空标记（理论不可达，防御）不注入垃圾变量
        let env2 = build_universal_env_list("wayland-3", ":0", "");
        assert!(!env2.iter().any(|(k, _)| k == "WAYLANDCRAFT_SESSION"));
    }

    #[test]
    fn universal_env_disables_gtk_portal_and_keeps_core_vars() {
        fn env_val<'a>(env: &'a [(String, String)], key: &str) -> Option<&'a str> {
            env.iter()
                .find(|(k, _)| k == key)
                .map(|(_, v)| v.as_str())
        }
        let env = build_universal_env_list("wayland-1", ":2", "4242-wayland-1");
        // v1.6.7：portal 隔离的 belt-and-suspenders —— 强制 GTK/Chromium
        // 文件选择器走进程内对话框，不触发宿主 portal。
        assert_eq!(env_val(&env, "GTK_USE_PORTAL"), Some("0"));
        assert_eq!(env_val(&env, "WAYLAND_DISPLAY"), Some("wayland-1"));
        assert_eq!(env_val(&env, "DISPLAY"), Some(":2"));
        assert_eq!(env_val(&env, "XDG_SESSION_TYPE"), Some("wayland"));
        assert_eq!(env_val(&env, "GDK_BACKEND"), Some("wayland,x11"));
        assert_eq!(env_val(&env, "QT_QPA_PLATFORM"), Some("wayland;xcb"));
        assert_eq!(env_val(&env, "MOZ_ENABLE_WAYLAND"), Some("1"));
        assert_eq!(env_val(&env, "OZONE_PLATFORM_HINT"), Some("auto"));
        assert_eq!(env_val(&env, "ELECTRON_OZONE_PLATFORM_HINT"), Some("auto"));
        // v1.6.9：私有总线隔离下仍强制深色主题（不依赖宿主 portal/gsettings）
        assert_eq!(env_val(&env, "GTK_THEME"), Some("Adwaita:dark"));
        assert_eq!(env_val(&env, "ADW_DEBUG_COLOR_SCHEME"), Some("prefer-dark"));
        assert_eq!(env_val(&env, "GTK_APPLICATION_PREFER_DARK_THEME"), Some("1"));
    }

    #[test]
    fn flatpak_opts_carry_session_marker_before_app_id() {
        // flatpak run [opts] app-id --args：选项必须在 run 之后 app_id 之前，
        // 且标记必须进沙箱（否则 flatpak 版单实例应用逃过陈旧检测）。
        let mut args = vec!["run".to_string(), "--branch=x".to_string(),
            "com.tencent.WeChat".to_string(), "--foo".to_string()];
        inject_flatpak_env(&mut args, "wayland-1", ":9", "777-wayland-1");
        let marker_pos = args.iter().position(|a| a == "--env=WAYLANDCRAFT_SESSION=777-wayland-1")
            .expect("marker opt missing");
        let app_pos = args.iter().position(|a| a == "com.tencent.WeChat").unwrap();
        let run_pos = args.iter().position(|a| a == "run").unwrap();
        assert!(run_pos < marker_pos && marker_pos < app_pos);
        assert!(args.iter().any(|a| a == "--env=WAYLAND_DISPLAY=wayland-1"));
        // v1.6.9：flatpak --env 路径与通用环境一致注入深色主题变量
        for dark_opt in [
            "--env=GTK_THEME=Adwaita:dark",
            "--env=ADW_DEBUG_COLOR_SCHEME=prefer-dark",
            "--env=GTK_APPLICATION_PREFER_DARK_THEME=1",
        ] {
            let pos = args
                .iter()
                .position(|a| a == dark_opt)
                .unwrap_or_else(|| panic!("missing {}", dark_opt));
            assert!(run_pos < pos && pos < app_pos, "{} 须在 run 之后 app_id 之前", dark_opt);
        }
    }

    #[test]
    fn proc_alive_semantics() {
        assert!(proc_alive(std::process::id() as i32));
        assert!(!proc_alive(0));
        assert!(!proc_alive(-1));
        // 几乎不可能存在的超界 pid（Linux pid_max <= 4194304）
        assert!(!proc_alive(4194303));
    }

    #[test]
    fn group_kill_guard_rejects_dangerous_ids() {
        // pgid<=1 与本进程组绝不发信号（-1 = 全体进程，杀到游戏自己就是灾难）。
        // 用 0 号信号验证守卫不外溢：函数直接返回，不产生任何 EPERM/ESRCH 副作用。
        let our_pgid = unsafe { libc::getpgid(0) };
        kill_group(1, 0);
        kill_group(0, 0);
        kill_group(-1, 0);
        kill_group(our_pgid, 0); // 本组被守卫拒绝——绝不误伤 JVM 自身
        kill_pid(1, 0); // init（pid 1）被 `pid > 1` 守卫排除
        kill_pid(0, 0); // 0 号同样被拒（kill(0)=发给本组）
    }

    /// 真机闭环（非沙箱环境手动跑）：spawn → pipe 回读 PID → environ 带会话标记
    /// → kill_adopted(force) 进程树消亡。验证收养机制的三个关键事实，而不是 mock。
    /// 运行：cargo test --lib -- --ignored --test-threads=1 adopted_spawn_end_to_end
    #[test]
    #[ignore = "fork/exec 真实进程操作，单测并行环境下隔离运行（见 docs/APPS.md 验证节）"]
    fn adopted_spawn_end_to_end() {
        let marker_before = session_marker_for("wayland-77");
        spawn(
            "/bin/sleep".to_string(),
            vec!["600".to_string()],
            vec![],
            "wayland-77".to_string(),
            String::new(),
            "org.test.Sleep".to_string(),
        )
        .expect("spawn failed");

        let apps = list_adopted();
        let me = apps.iter().find(|a| a.cmd == "/bin/sleep").expect("adopted entry missing");
        assert_eq!(me.app_id, "org.test.Sleep", "app_id label must reach the registry");
        let pid = me.pid;

        // /proc/pid/environ 是**最近一次 exec 时刻**的快照：孙进程 fork 后、
        // Command::exec 完成前读到的是 JVM 的旧环境。轮询等待 exec 落地，
        // 任何断言失败路径都必须先杀掉进程再 panic（绝不留孤儿测试进程）。
        let mut marker_found = false;
        let mut env_str = String::new();
        for _ in 0..30 {
            if let Ok(raw) = std::fs::read(format!("/proc/{}/environ", pid)) {
                env_str = String::from_utf8_lossy(&raw).into_owned();
                if env_str.contains("WAYLANDCRAFT_SESSION=") {
                    marker_found = true;
                    break;
                }
            }
            std::thread::sleep(std::time::Duration::from_millis(100));
        }
        // 失败路径一律先 SIGKILL 再 panic：真机测试绝不留孤儿进程
        if !(marker_found && env_str.contains(&marker_before)) {
            kill_pid(pid, libc::SIGKILL);
            panic!(
                "marker absent/wrong in exec'd environ (pid {} killed): {}",
                pid, &env_str[..env_str.len().min(200)]
            );
        }

        // 独立进程组（setsid 生效）：pgid == 登记的中间子 PID
        // /proc 格式：pid (comm) state ppid pgrp … → 末')'后第 3 个字段（索引 2）是 pgrp
        let stat = std::fs::read_to_string(format!("/proc/{}/stat", pid)).unwrap_or_default();
        let pgid_field = stat.rsplit(')').next().unwrap().split_whitespace().nth(2).unwrap_or("");
        if pgid_field != me.pgid.to_string() {
            kill_pid(pid, libc::SIGKILL);
            panic!("child pgid {} != adopted pgid {} (pid killed)", pgid_field, me.pgid);
        }

        assert!(kill_adopted(pid, true), "kill_adopted rejected tracked pid");
        for _ in 0..50 {
            if !proc_alive(pid) {
                return; // 树已消亡，闭环成立
            }
            std::thread::sleep(std::time::Duration::from_millis(100));
        }
        kill_pid(pid, libc::SIGKILL);
        panic!("adopted pid {} survived force kill", pid);
    }

    #[test]
    fn terminate_and_kill_adopted_reject_untracked_pids() {
        // 未登记的 PID 一律 false（close 路径据此回退提示，绝不盲杀）。
        assert!(!kill_adopted(std::process::id() as i32, true));
        assert!(!kill_adopted(4194303, false));
        // 空表时 terminate_all 早退，不派线程、不 panic。
        // （注：本测试与登记表共享进程全局状态，但纯单测进程里 spawn 从未发生，表恒空。）
        terminate_all_adopted();
        assert!(list_adopted().is_empty());
    }

    // ── v1.6.14 单实例 profile 隔离（纯函数）──────────────────────

    #[test]
    fn single_instance_family_detects_chrome_zcode_vscode_only() {
        let empty: Vec<String> = Vec::new();
        assert_eq!(single_instance_family("com.google.Chrome", "/usr/bin/flatpak", &empty), Some(SingleInstanceFamily::Chromium));
        assert_eq!(single_instance_family("chromium", "/usr/bin/chromium", &empty), Some(SingleInstanceFamily::Chromium));
        assert_eq!(single_instance_family("zcode", "/home/server/ZCode-4.2.1-linux-x64.AppImage", &empty), Some(SingleInstanceFamily::Electron));
        assert_eq!(single_instance_family("com.microsoft.VSCode", "/usr/share/code/code", &empty), Some(SingleInstanceFamily::Electron));
        assert_eq!(single_instance_family("code", "/usr/bin/code", &empty), Some(SingleInstanceFamily::Electron));
        assert_eq!(single_instance_family("org.gnome.Terminal", "gnome-terminal", &empty), None);
        assert_eq!(single_instance_family("firefox", "/usr/lib/firefox/firefox", &empty), None);
    }

    #[test]
    fn profile_isolation_injects_direct_and_flatpak_args() {
        let profile = Path::new("/tmp/wc-profile-test/com.google.Chrome");
        let mut direct = vec!["--new-window".to_string()];
        isolate_direct_args(&mut direct, profile);
        assert_eq!(direct.len(), 2);
        assert_eq!(direct[1], "--user-data-dir=/tmp/wc-profile-test/com.google.Chrome");
        // 重复调用幂等
        isolate_direct_args(&mut direct, profile);
        assert_eq!(direct.len(), 2);

        let mut fp = vec![
            "run".to_string(),
            "--branch=stable".to_string(),
            "com.google.Chrome".to_string(),
            "--some-app-arg".to_string(),
        ];
        inject_flatpak_profile(&mut fp, profile);
        let fs = "--filesystem=/tmp/wc-profile-test/com.google.Chrome";
        let ud = "--user-data-dir=/tmp/wc-profile-test/com.google.Chrome";
        let fs_pos = fp.iter().position(|a| a == fs).expect("missing --filesystem");
        let app_pos = fp.iter().position(|a| a == "com.google.Chrome").expect("missing app id");
        let ud_pos = fp.iter().position(|a| a == ud).expect("missing --user-data-dir");
        assert!(fs_pos < app_pos, "filesystem option must precede app id: {fp:?}");
        assert!(ud_pos > app_pos, "user-data-dir must follow app id: {fp:?}");
    }

    #[test]
    fn profile_env_entries_separate_xdg_dirs() {
        let p = Path::new("/tmp/wc-profile-test/zcode");
        let env = profile_env_entries(p);
        let keys: Vec<&str> = env.iter().map(|(k, _)| k.as_str()).collect();
        for expected in ["XDG_CONFIG_HOME", "XDG_CACHE_HOME", "XDG_DATA_HOME", "XDG_STATE_HOME"] {
            assert!(keys.contains(&expected), "missing {expected}");
        }
        assert!(env.iter().any(|(k, v)| k == "XDG_CONFIG_HOME" && v == "/tmp/wc-profile-test/zcode/config"));
    }
}
