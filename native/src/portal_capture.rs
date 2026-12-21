use std::io::{BufRead, BufReader};
use std::path::Path;
use std::process::{Child, Command, Stdio};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};

use pipewire as pw;
use pw::prelude::*;

// ═══════════════ v1.6.5：嵌入式 Python3(Gio) 捕获 helper ═══════════════
//
// 旧实现用一次性 `gdbus call` 子进程走 XDG portal：拿到 CreateSession 的
// request path 后 gdbus 立即退出 → portal 认为调用方断开 → 取消请求且
// **不发 Response 信号**，SelectSources/Start 永远等不到应答，弹窗从未
// 出现；且整个 start 在 Java 命令线程同步阻塞约 28s → Minecraft 卡死。
//
// 现在改为嵌入式 PyGObject(Gio) 脚本（/usr/bin/python3 -c <脚本> <模式参数>）：
// 单进程持有一条**持久** D-Bus 连接，先 signal_subscribe 再调用 portal /
// GNOME Mutter ScreenCast，收到应答打印 `OK <node_id>` 后保持连接存活直到
// 被 Rust stop kill 掉（连接关闭即自动撤销会话与桌面的录屏指示）。
// 同时支持无弹窗的 GNOME 直连模式（monitor/area）与显示器枚举（list），
// 详见 native/src/portal_helper.py 顶部说明。Rust 侧只负责 spawn、逐行读
// 协议（PROGRESS/OK/ERR）、把节点 id 接入现有 pw-stream 管线。
const HELPER_SCRIPT: &str = include_str!("portal_helper.py");
/// helper 的 stderr（Python traceback 等）追加写这里，便于真机诊断。
const HELPER_ERR_LOG: &str = "/tmp/waylandcraft-portal.err";

// v1.6.6：帧槽存 `Arc<FrameData>`，get_frame() 采用 consume-on-new-frame
// （锁内 `.take()`）——无新帧时返回 None，避免 Java 每渲染帧重复深拷贝/上传旧帧。
static CAPTURE_FRAMES: std::sync::Mutex<Option<Arc<Mutex<Option<Arc<FrameData>>>>>> =
    std::sync::Mutex::new(None);

/// P1-4：捕获生命周期状态。
///
/// 旧实现 start_pw_stream spawn 的 "pw-stream" 线程在 `mainloop.run()` 上永不返回，
/// portal_capture_stop 是空函数——每次 start/stop 泄漏 1 个 30fps 收帧的僵尸线程
/// （每帧新建 8MB+ Vec，约 250MB/s 分配，2-5% CPU，8-16MB 常驻），且 portal
/// Session 从不 Close（桌面持续显示"正在录屏"）。
/// 现在 quit 标志 + join + helper kill/wait（v1.6.5：连接关闭自动撤会话/指示）
/// + 唯一 token，stop 后资源全部归零。
struct CaptureEntry {
    quit: Arc<AtomicBool>,
    join: Option<std::thread::JoinHandle<()>>,
    /// 捕获 helper 子进程（存活期间持有 D-Bus 连接 → portal/Mutter 会话存活）
    helper: Option<Child>,
}

static CAPTURE: Mutex<Option<CaptureEntry>> = Mutex::new(None);

// v1.6.6：帧数据经 Arc 共享，取出时不再深拷贝整个 Vec。
pub struct FrameData {
    pub data: Vec<u8>,
    pub width: u32,
    pub height: u32,
}

// ═════════════ portal 日志通道（v1.5.2 issue3 取证修复④）═════════════
// 旧实现全部裸 eprintln!——进程 stderr 不进任何日志文件（latest.log /
// waylandcraft-kb.log 均无 [portal] 行实证），用户报"捕获失败"时无法定位
// 是哪一步（CreateSession / SelectSources / Start 确认 / node id）失败。
// 现在每行同时写 stderr 和 kb.log（bridge 现成通道，带时间戳，
// setKbLogFile 未设置时 kb 侧静默、stderr 不受影响）。
macro_rules! portal_log {
    ($($arg:tt)*) => {{
        let s = ::std::format!($($arg)*);
        eprintln!("{s}");
        $crate::bridge::kb_log_write(&s);
    }};
}

/// 宿主会话总线地址（缺失时按 XDG 惯例回退，行为与旧版逐字一致）。
fn session_bus() -> String {
    std::env::var("DBUS_SESSION_BUS_ADDRESS")
        .unwrap_or_else(|_| format!("unix:path=/run/user/{}/bus", unsafe { libc::getuid() }))
}

/// 优先 /usr/bin/python3，不存在时回退 PATH 里的 python3。
fn python_program() -> &'static str {
    if Path::new("/usr/bin/python3").exists() {
        "/usr/bin/python3"
    } else {
        "python3"
    }
}

/// 纯函数（可单测）：把 Java 传入的捕获规格解析为 helper 参数。
/// 支持：
/// - `"portal"`（空串也等价 portal）：XDG portal 弹窗选窗口
/// - `"monitor <connector>"`：GNOME Mutter 直连录显示器
/// - `"area <x> <y> <w> <h>"`：GNOME Mutter 直连录区域（x/y 可为负，w/h 1..16384）
///
/// 参数最终通过 `Command::args` 传 Python（不过 shell），此处校验值域与
/// 字符集防止奇怪输入。
pub fn helper_args_for_spec(spec: &str) -> Result<Vec<String>, String> {
    let trimmed = spec.trim();
    if trimmed.is_empty() {
        return Ok(vec!["portal".to_string()]);
    }
    let parts: Vec<&str> = trimmed.split_whitespace().collect();
    if parts.len() == 1 && parts[0] == "portal" {
        return Ok(vec!["portal".to_string()]);
    }
    if parts.len() == 2 && parts[0] == "monitor" {
        let connector = parts[1];
        if connector.is_empty()
            || connector.len() > 128
            || connector.starts_with('-')
            || !connector
                .chars()
                .all(|c| c.is_ascii_alphanumeric() || c == '-' || c == '_' || c == '.')
        {
            return Err(format!(
                "显示器名称非法: {}",
                crate::utils::truncate_chars(connector, 80)
            ));
        }
        return Ok(vec!["monitor".to_string(), connector.to_string()]);
    }
    if parts.len() == 5 && parts[0] == "area" {
        let parse_i32 = |name: &str, s: &str| -> Result<i32, String> {
            s.parse::<i32>()
                .map_err(|_| format!("区域参数 {name} 不是整数: {s}"))
        };
        let x = parse_i32("x", parts[1])?;
        let y = parse_i32("y", parts[2])?;
        let w = parse_i32("w", parts[3])?;
        let h = parse_i32("h", parts[4])?;
        if !(1..=16384).contains(&w) || !(1..=16384).contains(&h) {
            return Err(format!("区域宽高须在 1–16384 之间: {w}x{h}"));
        }
        return Ok(vec![
            "area".to_string(),
            x.to_string(),
            y.to_string(),
            w.to_string(),
            h.to_string(),
        ]);
    }
    Err(format!(
        "未知捕获规格: {}（支持 portal | monitor <名称> | area <x> <y> <w> <h>）",
        crate::utils::truncate_chars(trimmed, 80)
    ))
}

/// helper stdout 单行协议（纯函数解析，可单测）。
#[derive(Debug, PartialEq, Eq)]
pub enum HelperLine {
    Progress(String),
    Ok(u32),
    Err(String),
    Other(String),
}

pub fn parse_helper_line(line: &str) -> HelperLine {
    let t = line.trim();
    if t.is_empty() {
        return HelperLine::Other(String::new());
    }
    if let Some(rest) = t.strip_prefix("PROGRESS ") {
        HelperLine::Progress(rest.trim().to_string())
    } else if let Some(rest) = t.strip_prefix("OK ") {
        let val = rest.trim();
        match val.parse::<u32>() {
            Ok(id) if id > 0 => HelperLine::Ok(id),
            _ => HelperLine::Err(format!(
                "捕获助手返回非法节点 ID: {}",
                crate::utils::truncate_chars(val, 120)
            )),
        }
    } else if let Some(rest) = t.strip_prefix("ERR ") {
        HelperLine::Err(rest.trim().to_string())
    } else {
        HelperLine::Other(t.to_string())
    }
}

/// spawn 捕获 helper（标准输出 piped 供协议读取；stderr 追加到诊断日志）。
fn spawn_helper(args: &[String]) -> Result<Child, String> {
    let stderr = match std::fs::OpenOptions::new()
        .create(true)
        .append(true)
        .open(HELPER_ERR_LOG)
    {
        Ok(f) => Stdio::from(f),
        Err(_) => Stdio::null(),
    };
    let mut command = Command::new(python_program());
    command
        .arg("-c")
        .arg(HELPER_SCRIPT)
        .args(args)
        .env("DBUS_SESSION_BUS_ADDRESS", session_bus())
        .env("PYTHONIOENCODING", "utf-8")
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(stderr);
    let child = command
        .spawn()
        .map_err(|e| format!("启动捕获助手失败（缺少 python3 或 python3-gi？）: {e}"))?;
    portal_log!(
        "[portal] helper spawned: {} -c <script> {} (pid={})",
        python_program(),
        args.join(" "),
        child.id()
    );
    Ok(child)
}

/// 启动一次桌面捕获（先回收上一轮残留，保持 P1-4 "一次 start 一个会话"语义）。
/// 返回 PipeWire 节点 ID；内部已把节点接入 pw-stream 线程并登记 helper。
///
/// `spec` 见 `helper_args_for_spec`：`portal`（系统弹窗选窗口）/
/// `monitor <connector>` / `area <x> <y> <w> <h>`。
///
/// 错误串带简短中文原因（经 bridge 截断进 Java 聊天回执），同时落 kb.log。
pub fn start_portal_capture(spec: &str) -> Result<u32, String> {
    stop_portal_capture();

    let args = helper_args_for_spec(spec)?;
    portal_log!(
        "[portal] starting capture helper (spec={})",
        crate::utils::truncate_chars(spec.trim(), 120)
    );
    let mut child = spawn_helper(&args)?;
    let stdout = match child.stdout.take() {
        Some(s) => s,
        None => {
            let _ = child.kill();
            let _ = child.wait();
            return Err("捕获助手 stdout 不可用".to_string());
        }
    };
    let mut reader = BufReader::new(stdout);
    let mut line = String::new();
    let node_id = loop {
        line.clear();
        match reader.read_line(&mut line) {
            Ok(0) => {
                let _ = child.kill();
                let _ = child.wait();
                return Err(format!(
                    "捕获助手未返回节点即退出（stderr 见 {HELPER_ERR_LOG}）"
                ));
            }
            Ok(_) => match parse_helper_line(&line) {
                HelperLine::Progress(msg) => {
                    portal_log!("[portal] {}", msg);
                }
                HelperLine::Ok(id) => break id,
                HelperLine::Err(msg) => {
                    let _ = child.kill();
                    let _ = child.wait();
                    portal_log!(
                        "[portal] helper failed: {}",
                        crate::utils::truncate_chars(&msg, 240)
                    );
                    return Err(format!("捕获失败: {msg}"));
                }
                HelperLine::Other(t) => {
                    if !t.is_empty() {
                        portal_log!(
                            "[portal] helper: {}",
                            crate::utils::truncate_chars(&t, 240)
                        );
                    }
                }
            },
            Err(e) => {
                let _ = child.kill();
                let _ = child.wait();
                return Err(format!("读取捕获助手输出失败: {e}"));
            }
        }
    };

    // 先登记 helper（之后任何失败路径 stop 都能杀掉它 → 撤会话/录屏指示），
    // 再让 start_pw_stream 补 quit/线程句柄。锁 guard 必须在调用
    // start_pw_stream 前释放（后者也会锁 CAPTURE）。
    match CAPTURE.lock() {
        Ok(mut g) => {
            *g = Some(CaptureEntry {
                quit: Arc::new(AtomicBool::new(false)),
                join: None,
                helper: Some(child),
            });
        }
        Err(e) => {
            let _ = child.kill();
            let _ = child.wait();
            return Err(format!("lock: {e}"));
        }
    }

    if let Err(e) = start_pw_stream(node_id) {
        stop_portal_capture();
        return Err(format!("PipeWire 流连接失败（node {node_id}）: {e}"));
    }
    portal_log!(
        "[portal] capture ready (node={}, spec={})",
        node_id,
        crate::utils::truncate_chars(spec.trim(), 120)
    );
    Ok(node_id)
}

/// 同步枚举可选显示器（GNOME Mutter DisplayConfig / DRM sysfs 兜底）。
/// 成功返回多行文本：每行 `MON <connector> <W>x<H>`。
pub fn list_portal_monitors() -> Result<String, String> {
    let output = Command::new(python_program())
        .arg("-c")
        .arg(HELPER_SCRIPT)
        .arg("list")
        .env("DBUS_SESSION_BUS_ADDRESS", session_bus())
        .env("PYTHONIOENCODING", "utf-8")
        .stdin(Stdio::null())
        .output()
        .map_err(|e| format!("启动捕获助手失败（缺少 python3 或 python3-gi？）: {e}"))?;
    let stdout = String::from_utf8_lossy(&output.stdout).trim().to_string();
    if output.status.success() {
        if stdout.is_empty() {
            return Err("未发现任何可捕获的显示器".to_string());
        }
        return Ok(stdout);
    }
    let err_line = stdout
        .lines()
        .find_map(|l| l.trim().strip_prefix("ERR ").map(|s| s.trim().to_string()))
        .or_else(|| {
            let stderr = String::from_utf8_lossy(&output.stderr).trim().to_string();
            if stderr.is_empty() {
                None
            } else {
                Some(stderr)
            }
        })
        .unwrap_or_else(|| {
            format!(
                "捕获助手 list 失败（退出码 {:?}）",
                output.status.code()
            )
        });
    Err(crate::utils::truncate_chars(&err_line, 200))
}

/// P1-4：关闭捕获——退线程、清帧槽、杀 helper（关闭 D-Bus 连接 → portal/Mutter
/// 自动撤销会话与桌面"正在录屏"指示）。幂等：未启动/已停止时空操作。
///
/// 由 portal_capture_stop（Java stop 路径）与 start 的失败/重入路径调用。
/// join 有界（pw-stream 线程每 ≤50ms 检查一次 quit 标志），在 Java 调用线程上等待可接受。
pub fn stop_portal_capture() {
    let entry = match CAPTURE.lock() {
        Ok(mut g) => g.take(),
        Err(_) => None,
    };
    let Some(mut entry) = entry else { return };

    // 1. 让 pw-stream 线程退出 iterate 循环
    entry.quit.store(true, Ordering::Relaxed);
    // 2. join：stream/context/core/mainloop 都在该线程上释放（pipewire 对象
    //    必须在自己的 loop 线程上销毁；join 保证 stop 返回时资源已归还）
    if let Some(join) = entry.join.take() {
        if join.join().is_err() {
            portal_log!("[portal] pw-stream thread panicked while stopping");
        }
    }
    // 3. 帧槽清零：get_frame() 之后立即返回 None，不会再拷旧帧
    if let Ok(mut g) = CAPTURE_FRAMES.lock() {
        *g = None;
    }
    // 4. 杀 helper：D-Bus 连接关闭，portal/Mutter 撤销会话与录屏指示
    if let Some(mut helper) = entry.helper.take() {
        let pid = helper.id();
        let _ = helper.kill();
        let _ = helper.wait();
        portal_log!("[portal] capture helper stopped (pid={})", pid);
    }
}

/// 把一行/整帧 PipeWire 常见格式转换为 RGBA（每像素 4 字节，R,G,B,A）。
///
/// - `stride == 0` 或 `< width*4`（无效/未提供）按紧凑行布局（`width*4`）处理；
/// - `stride >= width*4` 时按行跨距逐行拷贝，跳过每行尾部 padding；
/// - BGRx 强制 alpha=0xFF（X 填充字节不是 alpha）；
/// - BGRA 保留源 alpha；
/// - RGBA 及未知格式按原字节直通（与旧实现非 BGR 分支的宽松行为一致）；
/// - 短输入只转换完整可用的像素，绝不越界 panic。
/// - 输出预分配上限 `width*height*4` 容量，通过 `chunks_exact_mut` 索引写入，
///   不做逐像素 Vec `extend`。
fn convert_frame_to_rgba(
    src: &[u8],
    width: u32,
    height: u32,
    stride: usize,
    fmt: pw::spa::param::video::VideoFormat,
) -> Vec<u8> {
    use pw::spa::param::video::VideoFormat;

    enum Layout {
        Bgrx,
        Bgra,
        PassThrough,
    }

    if width == 0 || height == 0 || src.is_empty() {
        return Vec::new();
    }

    let w = width as usize;
    let h = height as usize;
    let row_bytes = match w.checked_mul(4) {
        Some(n) => n,
        None => return Vec::new(),
    };
    if row_bytes.checked_mul(h).is_none() {
        return Vec::new();
    }
    // 0 表示紧凑排列；小于一行宽度的 stride 视为无效，回退连续布局。
    let effective_stride = if stride >= row_bytes { stride } else { row_bytes };

    // 第一遍计算实际可转换的像素数：避免短输入/异常尺寸下过度分配或越界。
    let mut available_pixels = 0usize;
    for row in 0..h {
        let row_start = match row.checked_mul(effective_stride) {
            Some(v) => v,
            None => break,
        };
        if row_start >= src.len() {
            break;
        }
        let row_end = row_start.saturating_add(row_bytes).min(src.len());
        let pixels = (row_end - row_start) / 4;
        available_pixels += pixels;
        if pixels < w {
            break;
        }
    }
    if available_pixels == 0 {
        return Vec::new();
    }

    let layout = match fmt {
        VideoFormat::BGRx => Layout::Bgrx,
        VideoFormat::BGRA => Layout::Bgra,
        _ => Layout::PassThrough,
    };

    // 按实际可转换像素数一次性分配（旧实现按理论最大 max_out 预留容量，
    // 短输入/异常尺寸下会多占内存）。
    let mut out = vec![0u8; available_pixels * 4];
    let mut out_pixels = out.chunks_exact_mut(4);
    'rows: for row in 0..h {
        let row_start = match row.checked_mul(effective_stride) {
            Some(v) => v,
            None => break,
        };
        if row_start >= src.len() {
            break;
        }
        let row_end = row_start.saturating_add(row_bytes).min(src.len());
        let row_src = &src[row_start..row_end];
        for px in row_src.chunks_exact(4) {
            let Some(dst) = out_pixels.next() else {
                break 'rows;
            };
            match layout {
                Layout::Bgrx => {
                    dst[0] = px[2];
                    dst[1] = px[1];
                    dst[2] = px[0];
                    dst[3] = 0xFF;
                }
                Layout::Bgra => {
                    dst[0] = px[2];
                    dst[1] = px[1];
                    dst[2] = px[0];
                    dst[3] = px[3];
                }
                Layout::PassThrough => dst.copy_from_slice(px),
            }
        }
        if row_src.len() < row_bytes {
            break;
        }
    }
    out
}

/// 连接 PipeWire 节点并读取帧
pub fn start_pw_stream(node_id: u32) -> Result<(), String> {
    let frame_data: Arc<Mutex<Option<Arc<FrameData>>>> = Arc::new(Mutex::new(None));
    {
        let mut guard = CAPTURE_FRAMES.lock().map_err(|e| format!("lock: {}", e))?;
        *guard = Some(frame_data.clone());
    }

    // P1-4：线程句柄登记进 CAPTURE，stop 时 quit 标志 + join，线程可回收
    let quit = Arc::new(AtomicBool::new(false));
    let quit_thread = quit.clone();
    let join = std::thread::Builder::new()
        .name("pw-stream".to_string())
        .spawn(move || {
            if let Err(e) = pw_stream_loop(node_id, frame_data, quit_thread) {
                portal_log!("[portal] PW error: {}", e);
            }
        })
        .map_err(|e| format!("spawn: {}", e))?;

    let mut guard = CAPTURE.lock().map_err(|e| format!("lock: {}", e))?;
    match guard.as_mut() {
        // 正常路径：start_portal_capture 已建条目（含 session/helper），补线程句柄
        Some(entry) => {
            entry.quit = quit;
            entry.join = Some(join);
        }
        // 乱序调用防御（只有 start_pw_stream 没有 start_portal_capture）：
        // 也登记进 CAPTURE，保证 stop 能收线程
        None => {
            *guard = Some(CaptureEntry {
                quit,
                join: Some(join),
                helper: None,
            });
        }
    }

    Ok(())
}

fn pw_stream_loop(
    node_id: u32,
    frame_data: Arc<Mutex<Option<Arc<FrameData>>>>,
    quit: Arc<AtomicBool>,
) -> Result<(), String> {
    pw::init();

    let mainloop = pw::main_loop::MainLoop::new(None).map_err(|e| format!("mainloop: {}", e))?;
    let context = pw::context::Context::new(&mainloop).map_err(|e| format!("context: {}", e))?;
    let core = context.connect(None).map_err(|e| format!("connect: {}", e))?;

    let stream = pw::stream::Stream::new(
        &core,
        "wc-capture",
        pw::properties::properties! {
            *pw::keys::MEDIA_TYPE => "Video",
            *pw::keys::MEDIA_CATEGORY => "Capture",
            *pw::keys::MEDIA_ROLE => "Screen",
        },
    ).map_err(|e| format!("stream: {}", e))?;

    let frame_ref = frame_data;
    let mut video_info: pw::spa::param::video::VideoInfoRaw = Default::default();

    let _listener = stream
        .add_local_listener_with_user_data(&mut video_info)
        .state_changed(|_, _, old, new| {
            portal_log!("[portal] PW state: {:?} -> {:?}", old, new);
        })
        .param_changed(|_stream, user_data, _id, param| {
            let Some(param) = param else { return; };
            if let Ok((media_type, media_subtype)) = pw::spa::param::format_utils::parse_format(param) {
                if media_type == pw::spa::param::format::MediaType::Video
                    && media_subtype == pw::spa::param::format::MediaSubtype::Raw
                {
                    // P1-3：pw-stream 线程上的 panic 会让捕获线程静默死亡
                    //（Java 侧以为还在录屏）——格式解析失败只记日志跳过。
                    if let Err(e) = user_data.parse(param) {
                        portal_log!("[portal] parse video format failed: {}", e);
                    } else {
                        portal_log!("[portal] Video: {}x{}", user_data.size().width, user_data.size().height);
                    }
                }
            }
        })
        .process(move |stream, user_data| {
            if let Some(mut buffer) = stream.dequeue_buffer() {
                let datas = buffer.datas_mut();
                if !datas.is_empty() {
                    let data = &mut datas[0];
                    let size = data.chunk().size() as usize;
                    // PipeWire SPA chunk.stride：每行字节跨距（可能含行尾 padding；
                    // <=0 视为未提供，由转换函数按紧凑 width*4 处理）。
                    let raw_stride = data.chunk().stride();
                    let stride = if raw_stride > 0 { raw_stride as usize } else { 0 };
                    if size > 0 {
                        if let Some(slice) = data.data() {
                            let w = user_data.size().width;
                            let h = user_data.size().height;
                            // 统一转换为 RGBA（PipeWire 可能给 BGRx/BGRA/RGBA）
                            let fmt = user_data.format();
                            let src = &slice[..size.min(slice.len())];
                            let rgba = convert_frame_to_rgba(src, w, h, stride, fmt);
                            // P1-3：锁中毒（其他持有者 panic）时跳过本帧而不是连锁 panic
                            if let Ok(mut frame) = frame_ref.lock() {
                                *frame = Some(Arc::new(FrameData {
                                    data: rgba,
                                    width: w,
                                    height: h,
                                }));
                            }
                        }
                    }
                }
            }
        })
        .register()
        .map_err(|e| format!("register: {}", e))?;

    let obj = pw::spa::pod::object!(
        pw::spa::utils::SpaTypes::ObjectParamFormat,
        pw::spa::param::ParamType::EnumFormat,
        pw::spa::pod::property!(
            pw::spa::param::format::FormatProperties::MediaType,
            Id,
            pw::spa::param::format::MediaType::Video
        ),
        pw::spa::pod::property!(
            pw::spa::param::format::FormatProperties::MediaSubtype,
            Id,
            pw::spa::param::format::MediaSubtype::Raw
        ),
        pw::spa::pod::property!(
            pw::spa::param::format::FormatProperties::VideoFormat,
            Choice,
            Enum,
            Id,
            pw::spa::param::video::VideoFormat::BGRx,
            pw::spa::param::video::VideoFormat::BGRA,
            pw::spa::param::video::VideoFormat::RGBA,
        ),
        pw::spa::pod::property!(
            pw::spa::param::format::FormatProperties::VideoSize,
            Choice,
            Range,
            Rectangle,
            pw::spa::utils::Rectangle { width: 1920, height: 1080 },
            pw::spa::utils::Rectangle { width: 1, height: 1 },
            pw::spa::utils::Rectangle { width: 7680, height: 4320 }
        ),
        pw::spa::pod::property!(
            pw::spa::param::format::FormatProperties::VideoFramerate,
            Choice,
            Range,
            Fraction,
            pw::spa::utils::Fraction { num: 30, denom: 1 },
            pw::spa::utils::Fraction { num: 0, denom: 1 },
            pw::spa::utils::Fraction { num: 120, denom: 1 }
        ),
    );

    let values: Vec<u8> = pw::spa::pod::serialize::PodSerializer::serialize(
        std::io::Cursor::new(Vec::new()),
        &pw::spa::pod::Value::Object(obj),
    )
    .map_err(|e| format!("serialize: {}", e))?
    .0
    .into_inner();

    let mut params = [pw::spa::pod::Pod::from_bytes(&values).ok_or("pod from bytes")?];

    stream.connect(
        pw::spa::utils::Direction::Input,
        Some(node_id),
        pw::stream::StreamFlags::AUTOCONNECT | pw::stream::StreamFlags::MAP_BUFFERS,
        &mut params,
    ).map_err(|e| format!("connect: {}", e))?;

    portal_log!("[portal] PW stream connected to node {}", node_id);
    // P1-4：mainloop.run() 永不返回（线程只能随进程退出而死）——换成带 50ms
    // 超时的 iterate 轮询 quit 标志。视频流以 30fps 产生事件，iterate 立即返回，
    // 无事件时最多睡 50ms；stop 置标志后线程 ≤50ms 内退出并在本线程释放
    // stream/context/core/mainloop（pipewire 对象须在自身 loop 线程销毁）。
    while !quit.load(Ordering::Relaxed) {
        mainloop.loop_().iterate(std::time::Duration::from_millis(50));
    }
    portal_log!("[portal] pw-stream loop exit (node {})", node_id);

    Ok(())
}

/// v1.6.6：consume-on-new-frame——取走最新一帧（`.take()`）。
/// 无新帧/已被取走时返回 None；返回 Arc 避免整帧 Vec 深拷贝。
pub fn get_frame() -> Option<Arc<FrameData>> {
    let guard = CAPTURE_FRAMES.lock().ok()?;
    let slot = guard.as_ref()?;
    let mut latest = slot.lock().ok()?;
    latest.take()
}

// ═══════════════ v1.6.7：零 Java 堆分配的 direct-buffer 帧读取 ═══════════════
//
// 旧 JNI `portal_capture_frame` 每帧新建 Rust Vec + JNI byte[]（4.2MB/帧
// @30fps），GC 压力与停顿明显。新 JNI `portal_capture_frame_into` 直接把
// [width u32 LE][height u32 LE][rgba...] 拷进 Java 侧已分配的 direct buffer
// （`MemoryUtil.memAddress`），Java 堆零分配。
//
// 返回约定：
// - `0`：无新帧（不消费）或 ptr==0 / capacity<=0；
// - `>0`：写入字节数（帧已消费）；
// - `<0`：缓冲区不足（帧保留不消费），`-needed`；needed 超出 i32 范围时
//   `i32::MIN`。

/// 帧线协议头长度：`[width u32 LE][height u32 LE]`。
pub const FRAME_HEADER_BYTES: usize = 8;

/// 纯函数（可单测）：一帧的线协议字节数 = 8 字节头 + RGBA 数据。
/// 溢出时返回 None（防御异常长度，绝不 panic/回绕）。
pub fn frame_wire_size(data_len: usize) -> Option<usize> {
    data_len.checked_add(FRAME_HEADER_BYTES)
}

/// 纯函数（可单测）：缓冲区不足时返回给 Java 的负哨兵。
/// `needed <= i32::MAX` → `-(needed as i32)`；否则 `i32::MIN`
/// （避免 `-needed` 在 i32 溢出/回绕成非负值）。
pub fn buffer_too_small_code(needed: usize) -> i32 {
    if needed <= i32::MAX as usize {
        -(needed as i32)
    } else {
        i32::MIN
    }
}

/// 纯函数（可单测）：判断 needed 字节能否写入 capacity 字节缓冲区。
/// Ok(写入字节数) / Err(负哨兵：帧不消费，调用方放大缓冲后重试)。
pub fn plan_frame_copy(needed: usize, capacity: usize) -> Result<i32, i32> {
    // capacity 来自 jint（≤ i32::MAX）；needed 也可能 > i32::MAX（超大帧）。
    // 先判容量，再判 i32 可表示性，避免 `needed as i32` 截断。
    if needed > capacity || needed > i32::MAX as usize {
        return Err(buffer_too_small_code(needed));
    }
    Ok(needed as i32)
}

/// 纯函数：线协议头 `[width u32 LE][height u32 LE]`。
fn encode_frame_header(width: u32, height: u32) -> [u8; FRAME_HEADER_BYTES] {
    let mut header = [0u8; FRAME_HEADER_BYTES];
    header[..4].copy_from_slice(&width.to_le_bytes());
    header[4..].copy_from_slice(&height.to_le_bytes());
    header
}

/// 把一帧按线协议写入调用方原始缓冲区；先校验容量，不足时不写并返回
/// 负哨兵（帧保留由调用方处理）。返回 Ok(写入字节数)。
///
/// # Safety
/// `ptr` 非空且指向至少 `capacity` 字节可写内存，且该内存与 `frame.data`
/// 不重叠；调用方保证（JNI 侧来自已分配 direct buffer）。
unsafe fn write_frame_to_raw(
    frame: &FrameData,
    ptr: *mut u8,
    capacity: usize,
) -> Result<i32, i32> {
    let Some(needed) = frame_wire_size(frame.data.len()) else {
        return Err(i32::MIN);
    };
    let written = plan_frame_copy(needed, capacity)?;
    let header = encode_frame_header(frame.width, frame.height);
    unsafe {
        std::ptr::copy_nonoverlapping(header.as_ptr(), ptr, FRAME_HEADER_BYTES);
        if !frame.data.is_empty() {
            std::ptr::copy_nonoverlapping(
                frame.data.as_ptr(),
                ptr.add(FRAME_HEADER_BYTES),
                frame.data.len(),
            );
        }
    }
    Ok(written)
}

/// 零 Java 堆分配的帧读取：把最新新帧写入调用方提供的原始内存。
///
/// 返回：
/// - `0`：无新帧（不消费），或 `ptr == 0` / `capacity <= 0`；
/// - `>0`：写入字节数（帧已消费）；
/// - `<0`：缓冲区不足，帧未消费（保留在槽内，下次更大缓冲可取）；
///   值为 `-needed`，needed 超出 i32 范围时为 `i32::MIN`。
///
/// # Safety
/// `ptr == 0` 时不解引用。非零时调用方必须保证 `ptr` 指向至少 `capacity`
/// 字节可写内存（Java 侧传已分配 direct buffer 的 `MemoryUtil.memAddress`，
/// `capacity` ≤ 该 buffer 的 capacity），且该内存不得与帧数据重叠。本函数
/// 只在 `[0, capacity)` 内写入。
pub unsafe fn frame_into_raw(ptr: *mut u8, capacity: i32) -> i32 {
    if ptr.is_null() || capacity <= 0 {
        return 0;
    }
    let capacity = capacity as usize;
    // 与 get_frame() 同一帧槽协议：consume-on-new-frame。先在锁内取出最新帧；
    // 容量不足/异常时原样放回（不消费），成功写入后才真正消费。
    let guard = match CAPTURE_FRAMES.lock() {
        Ok(g) => g,
        Err(_) => return 0,
    };
    let Some(slot) = guard.as_ref() else {
        return 0;
    };
    let mut latest = match slot.lock() {
        Ok(l) => l,
        Err(_) => return 0,
    };
    let frame = match latest.take() {
        Some(f) => f,
        None => return 0,
    };
    match unsafe { write_frame_to_raw(&frame, ptr, capacity) } {
        Ok(written) => written,
        Err(code) => {
            *latest = Some(frame);
            code
        }
    }
}

#[cfg(test)]
mod portal_tests {
    use super::*;

    // ── v1.6.5 helper 协议/规格纯函数回归 ──────────────────────────

    #[test]
    fn helper_args_portal_and_default() {
        assert_eq!(helper_args_for_spec("portal").unwrap(), vec!["portal"]);
        assert_eq!(helper_args_for_spec("").unwrap(), vec!["portal"]);
        assert_eq!(helper_args_for_spec("  ").unwrap(), vec!["portal"]);
        // 多余参数/未知模式拒收（不把半截规格传给 helper）
        assert!(helper_args_for_spec("portal extra").is_err());
        assert!(helper_args_for_spec("window").is_err());
    }

    #[test]
    fn helper_args_monitor_validates_connector() {
        assert_eq!(
            helper_args_for_spec("monitor eDP-1").unwrap(),
            vec!["monitor", "eDP-1"]
        );
        assert_eq!(
            helper_args_for_spec("  monitor DP-2  ").unwrap(),
            vec!["monitor", "DP-2"]
        );
        assert!(helper_args_for_spec("monitor").is_err());
        assert!(helper_args_for_spec("monitor eDP-1 extra").is_err());
        assert!(helper_args_for_spec("monitor -bad").is_err());
        assert!(helper_args_for_spec("monitor 'x;rm'").is_err());
        assert!(helper_args_for_spec("monitor ../x").is_err());
        assert!(helper_args_for_spec(&format!("monitor {}", "a".repeat(200))).is_err());
    }

    #[test]
    fn helper_args_area_parses_negative_and_bounds() {
        assert_eq!(
            helper_args_for_spec("area -10 -20 640 480").unwrap(),
            vec!["area", "-10", "-20", "640", "480"]
        );
        assert_eq!(
            helper_args_for_spec("area 0 0 1 1").unwrap(),
            vec!["area", "0", "0", "1", "1"]
        );
        assert_eq!(
            helper_args_for_spec("area 0 0 16384 16384").unwrap(),
            vec!["area", "0", "0", "16384", "16384"]
        );
        // w/h 越界或非法整数/缺参拒收
        assert!(helper_args_for_spec("area 0 0 0 480").is_err());
        assert!(helper_args_for_spec("area 0 0 640 0").is_err());
        assert!(helper_args_for_spec("area 0 0 640 16385").is_err());
        assert!(helper_args_for_spec("area 0 0 640").is_err());
        assert!(helper_args_for_spec("area 0 0 640 480 12").is_err());
        assert!(helper_args_for_spec("area a 0 640 480").is_err());
    }

    #[test]
    fn parse_helper_line_protocol() {
        assert_eq!(
            parse_helper_line("PROGRESS step 1/4 CreateSession...\n"),
            HelperLine::Progress("step 1/4 CreateSession...".to_string())
        );
        assert_eq!(parse_helper_line("OK 97\n"), HelperLine::Ok(97));
        assert_eq!(
            parse_helper_line("ERR 用户取消\n"),
            HelperLine::Err("用户取消".to_string())
        );
        // 非法节点 ID 走 Err，不把 0 当合法节点（会导致连错流/静默失败）
        assert_eq!(
            parse_helper_line("OK 0\n"),
            HelperLine::Err("捕获助手返回非法节点 ID: 0".to_string())
        );
        assert_eq!(
            parse_helper_line("OK abc\n"),
            HelperLine::Err("捕获助手返回非法节点 ID: abc".to_string())
        );
        // 空行忽略，未知行只记日志不当作成功
        assert_eq!(parse_helper_line("\n"), HelperLine::Other(String::new()));
        assert_eq!(
            parse_helper_line("something else\n"),
            HelperLine::Other("something else".to_string())
        );
    }

    #[test]
    fn helper_script_embeds_all_modes() {
        // include_str! 在编译期嵌入脚本；确保关键协议/接口没被误删
        assert!(HELPER_SCRIPT.contains("PROGRESS "));
        assert!(HELPER_SCRIPT.contains("SelectSources"));
        assert!(HELPER_SCRIPT.contains("CreateSession"));
        assert!(HELPER_SCRIPT.contains("PipeWireStreamAdded"));
        assert!(HELPER_SCRIPT.contains("RecordMonitor"));
        assert!(HELPER_SCRIPT.contains("RecordArea"));
        assert!(HELPER_SCRIPT.contains("GetCurrentState"));
        assert!(HELPER_SCRIPT.contains("MON "));
    }

    #[test]
    fn stop_without_start_is_safe_noop() {
        // P1-4：stop 幂等——从未 start（CAPTURE 空）时不得 panic、不得发起 D-Bus 调用
        stop_portal_capture();
        stop_portal_capture();
        assert!(CAPTURE.lock().unwrap().is_none());
    }

    // ── v1.6.6：像素格式/stride 转换纯函数回归 ──────────────────────

    use pipewire::spa::param::video::VideoFormat;

    #[test]
    fn convert_bgrx_swaps_channels_and_forces_opaque_alpha() {
        let src = [10u8, 20, 30, 0x77];
        assert_eq!(
            convert_frame_to_rgba(&src, 1, 1, 0, VideoFormat::BGRx),
            vec![30, 20, 10, 0xFF]
        );
    }

    #[test]
    fn convert_bgra_preserves_alpha() {
        let src = [10u8, 20, 30, 0x44];
        assert_eq!(
            convert_frame_to_rgba(&src, 1, 1, 0, VideoFormat::BGRA),
            vec![30, 20, 10, 0x44]
        );
    }

    #[test]
    fn convert_rgba_passthrough() {
        let src = [10u8, 20, 30, 0x44];
        assert_eq!(
            convert_frame_to_rgba(&src, 1, 1, 4, VideoFormat::RGBA),
            vec![10, 20, 30, 0x44]
        );
    }

    #[test]
    fn convert_padded_stride_ignores_row_padding() {
        // 宽 2 高 2：每行 8 字节有效像素 + 4 字节 padding，stride = 12。
        let mut src = Vec::new();
        src.extend_from_slice(&[1, 2, 3, 4, 5, 6, 7, 8]); // row 0
        src.extend_from_slice(&[0xAA; 4]); // padding
        src.extend_from_slice(&[9, 10, 11, 12, 13, 14, 15, 16]); // row 1
        src.extend_from_slice(&[0xBB; 4]); // padding
        assert_eq!(src.len(), 24);
        let out = convert_frame_to_rgba(&src, 2, 2, 12, VideoFormat::BGRA);
        assert_eq!(
            out,
            vec![
                3, 2, 1, 4, 7, 6, 5, 8, // row 0
                11, 10, 9, 12, 15, 14, 13, 16, // row 1
            ]
        );
        assert_eq!(out.len(), 2 * 2 * 4);
    }

    #[test]
    fn convert_invalid_small_stride_falls_back_to_contiguous() {
        let src = [1u8, 2, 3, 4, 5, 6, 7, 8];
        assert_eq!(
            convert_frame_to_rgba(&src, 2, 1, 1, VideoFormat::BGRx),
            vec![3, 2, 1, 0xFF, 7, 6, 5, 0xFF]
        );
    }

    #[test]
    fn convert_short_input_never_panics() {
        // 不足一个像素 → 空输出
        assert!(convert_frame_to_rgba(&[1, 2, 3], 4, 4, 0, VideoFormat::BGRx).is_empty());
        // 一个完整像素 + 半截像素 → 只输出完整像素
        assert_eq!(
            convert_frame_to_rgba(&[1, 2, 3, 4, 5, 6], 4, 1, 0, VideoFormat::BGRx),
            vec![3, 2, 1, 0xFF]
        );
        // 空输入 / 零尺寸
        assert!(convert_frame_to_rgba(&[], 2, 2, 0, VideoFormat::RGBA).is_empty());
        assert!(convert_frame_to_rgba(&[1, 2, 3, 4], 0, 2, 0, VideoFormat::RGBA).is_empty());
        assert!(convert_frame_to_rgba(&[1, 2, 3, 4], 2, 0, 0, VideoFormat::RGBA).is_empty());
    }

    // ── v1.6.7：零分配 direct-buffer 帧协议纯函数回归 ──────────────

    #[test]
    fn frame_wire_protocol_size_and_too_small_codes() {
        assert_eq!(FRAME_HEADER_BYTES, 8);
        assert_eq!(frame_wire_size(0), Some(8));
        assert_eq!(frame_wire_size(1920 * 1080 * 4), Some(8 + 1920 * 1080 * 4));
        // 长度溢出防御：不 panic、返回 None
        assert_eq!(frame_wire_size(usize::MAX), None);

        assert_eq!(buffer_too_small_code(8), -8);
        assert_eq!(buffer_too_small_code(i32::MAX as usize), -i32::MAX);
        assert_eq!(buffer_too_small_code(i32::MAX as usize + 1), i32::MIN);
        assert_eq!(buffer_too_small_code(usize::MAX), i32::MIN);

        assert_eq!(plan_frame_copy(16, 16), Ok(16));
        assert_eq!(plan_frame_copy(16, 15), Err(-16));
        assert_eq!(plan_frame_copy(16, 0), Err(-16));
        assert_eq!(
            plan_frame_copy(i32::MAX as usize + 1, usize::MAX),
            Err(i32::MIN)
        );
    }

    #[test]
    fn write_frame_to_raw_encodes_header_and_rgba_without_overrun() {
        let frame = FrameData {
            data: vec![1, 2, 3, 4, 5, 6, 7, 8],
            width: 2,
            height: 1,
        };
        let mut buf = vec![0xEEu8; 16];
        let ok = unsafe { write_frame_to_raw(&frame, buf.as_mut_ptr(), buf.len()) };
        assert_eq!(ok, Ok(16));
        assert_eq!(&buf[..4], &2u32.to_le_bytes()[..]);
        assert_eq!(&buf[4..8], &1u32.to_le_bytes()[..]);
        assert_eq!(&buf[8..], &[1u8, 2, 3, 4, 5, 6, 7, 8][..]);

        // 缓冲差 1 字节：返回 -needed 且不写任何字节（帧保留给下次重试）
        let mut small = vec![0xAAu8; 15];
        let too_small = unsafe { write_frame_to_raw(&frame, small.as_mut_ptr(), small.len()) };
        assert_eq!(too_small, Err(-16));
        assert!(small.iter().all(|b| *b == 0xAA));
    }

    #[test]
    fn frame_into_raw_rejects_null_or_nonpositive_capacity() {
        // 契约：ptr==0 / capacity<=0 直接返回 0，不解引用也不消费帧槽
        let mut buf = [0u8; 16];
        unsafe {
            assert_eq!(frame_into_raw(std::ptr::null_mut(), 4096), 0);
            assert_eq!(frame_into_raw(buf.as_mut_ptr(), 0), 0);
            assert_eq!(frame_into_raw(buf.as_mut_ptr(), -1), 0);
        }
    }
}
