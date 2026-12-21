use std::collections::HashMap;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex};

use pipewire as pw;
use pw::prelude::*;

static CAPTURE_FRAMES: std::sync::Mutex<Option<Arc<Mutex<Option<FrameData>>>>> =
    std::sync::Mutex::new(None);

/// P1-4：捕获生命周期状态。
///
/// 旧实现 start_pw_stream spawn 的 "pw-stream" 线程在 `mainloop.run()` 上永不返回，
/// portal_capture_stop 是空函数——每次 start/stop 泄漏 1 个 30fps 收帧的僵尸线程
/// （每帧新建 8MB+ Vec，约 250MB/s 分配，2-5% CPU，8-16MB 常驻），且 portal
/// Session 从不 Close（桌面持续显示"正在录屏"）。
/// 现在 quit 标志 + join + Session.Close + 唯一 token，stop 后资源全部归零。
struct CaptureEntry {
    quit: Arc<AtomicBool>,
    join: Option<std::thread::JoinHandle<()>>,
    session: Option<String>,
}

static CAPTURE: Mutex<Option<CaptureEntry>> = Mutex::new(None);

/// portal handle token 序列号（同进程内单调，配合 pid 保证跨重启唯一）
static TOKEN_SEQ: AtomicU64 = AtomicU64::new(0);

/// CreateSession 的 NoReply 重试上限（初始调用之外最多再试 2 次）。
const CREATE_SESSION_MAX_RETRIES: u32 = 2;
/// portal 崩溃后由 D-Bus 自动激活重启的等待窗口。
const CREATE_SESSION_RETRY_DELAY_MS: u64 = 700;

fn portal_token(prefix: &str) -> String {
    let seq = TOKEN_SEQ.fetch_add(1, Ordering::Relaxed);
    // v1.6.4 批 3：token 必须是合法 D-Bus object path 元素（[A-Za-z0-9_]，
    // 以字母开头）。旧格式 "{prefix}{pid}-{seq}" 含 '-'，会触发 portal 1.20.3
    // 的 SIGSEGV（CreateSession 得到 NoReply）；统一改为下划线分隔。
    format!("{}{}_{}", prefix, std::process::id(), seq)
}

/// 纯函数（可单测）：gdbus 错误文本是否表示门户在调用期间崩溃/退出
/// （D-Bus NoReply: Message recipient disconnected from message bus without replying）。
/// portal 崩溃后 D-Bus 会自动拉起新实例，CreateSession 是幂等可重试步骤。
fn is_no_reply_error(error: &str) -> bool {
    error.contains("NoReply")
}

/// 纯函数：CreateSession 是否应在本次失败后重试（仅 NoReply 且未超上限）。
fn should_retry_create_session(attempt: u32, error: &str) -> bool {
    attempt < CREATE_SESSION_MAX_RETRIES && is_no_reply_error(error)
}

#[derive(Clone)]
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

/// 调用 gdbus call 并返回 stdout
fn gdbus_call(args: &[&str]) -> Result<String, String> {
    let output = std::process::Command::new("gdbus")
        .args(args)
        .env("DBUS_SESSION_BUS_ADDRESS", session_bus())
        .output()
        .map_err(|e| format!("gdbus: {}", e))?;

    if !output.status.success() {
        let stderr = String::from_utf8_lossy(&output.stderr);
        return Err(format!("gdbus failed: {}", stderr.trim()));
    }

    Ok(String::from_utf8_lossy(&output.stdout).trim().to_string())
}

/// 从 gdbus monitor/call 的一行输出解析 Response 应答码。
///
/// **v1.5.2 issue3 代码级 bug① 修复**：旧实现取"行内第一个数字"——
/// monitor 的信号行自带 object path
/// `signal[6, /org/freedesktop/portal/desktop/request/1_60/wcr4242_3, …, Response, (uint32 0, …)]`，
/// `1_60` 里的 "1" 先于 Response 参数被当成 code → **成功应答也判成 code=1
/// → 假失败**。现在锚定行内第一个 "Response"，取其后第一个**独立**数字：
/// - uintNN/intNN 类型名的一部分（数字紧跟字母/下划线）跳过——与
///   extract_node_id_from_response 同规则；
/// - 超长数字（解析溢出）跳过继续扫；
/// - 旧风格 `Response (0,`、标注风格 `Response, (uint32 0,`、JSON 双引号
///   风格都命中；行内无 "Response" 或无可解析数字 → None。
fn parse_response_code(line: &str) -> Option<u32> {
    let anchor = line.find("Response")? + "Response".len();
    let tail = &line[anchor..];
    let b = tail.as_bytes();
    let mut i = 0usize;
    while i < b.len() {
        if b[i].is_ascii_digit() {
            let start = i;
            while i < b.len() && b[i].is_ascii_digit() {
                i += 1;
            }
            // uint32 等类型名的数字：前一个字符是字母/下划线 → 不是应答码
            if start > 0 && (b[start - 1].is_ascii_alphabetic() || b[start - 1] == b'_') {
                continue;
            }
            if let Ok(code) = tail[start..i].parse::<u32>() {
                return Some(code);
            }
            // 解析溢出（异常长数字）→ 继续向后扫
        } else {
            i += 1;
        }
    }
    None
}

/// 先订阅、后调用（v1.5.2 issue3 代码级 bug② 修复）。
///
/// Response 是一次性 D-Bus 信号：旧实现等 gdbus call 返回 request path 之后
/// 才 spawn monitor，CreateSession/SelectSources 这类**秒回**的应答在订阅
/// 生效前就发完了 → 永远收不到 → 10s 超时"假失败"。
///
/// 现在反转时序：spawn `timeout N gdbus monitor --dest … | grep -m1 -F <token>`
/// → 等 ~200ms 让 AddMatch 订阅真正生效 → 调用方再发 gdbus call → 收管道
/// stdout 解析。token 是本步的 handle_token（pid+自增序列，进程内唯一），
/// request 对象路径 `…/request/<sender>/<token>` 必然含它，grep 按 token
/// 精确匹配这一步的信号——不再需要（也无法提前知道）object path 过滤。
struct PortalWaiter {
    token: String,
    child: Option<std::process::Child>,
    timeout_secs: u64,
}

fn spawn_response_waiter(token: &str, timeout_secs: u64) -> Result<PortalWaiter, String> {
    // token 字符集 [A-Za-z0-9_]（portal_token 生成），单引号包裹安全；
    // grep -F 按完整 token 子串匹配 request 对象路径（新下划线格式仍含前缀与 token）。
    let shell_cmd = format!(
        "timeout {} gdbus monitor --session --dest org.freedesktop.portal.Desktop 2>/dev/null | grep -m1 -F -- '{}'",
        timeout_secs, token
    );
    let child = std::process::Command::new("sh")
        .args(["-c", &shell_cmd])
        .env("DBUS_SESSION_BUS_ADDRESS", session_bus())
        .stdout(std::process::Stdio::piped())
        .stderr(std::process::Stdio::null())
        .spawn()
        .map_err(|e| format!("monitor spawn: {}", e))?;
    // 订阅生效窗口（D-Bus AddMatch 一个来回）；此后的应答必然进入管道。
    std::thread::sleep(std::time::Duration::from_millis(200));
    Ok(PortalWaiter { token: token.to_string(), child: Some(child), timeout_secs })
}

impl PortalWaiter {
    /// 阻塞收管道输出并解析应答码。管道自身有 `timeout N` 上界：grep -m1
    /// 命中即退（gdbus 随后 SIGPIPE 死），未命中由 timeout 兜底——本调用
    /// 最多阻塞 N + 零头秒（Start 步 = 60s，等用户弹窗确认，超时保留）。
    fn wait(mut self) -> Result<(u32, String), String> {
        let child = self.child.take().ok_or("waiter reused")?;
        let output = child
            .wait_with_output()
            .map_err(|e| format!("monitor wait: {}", e))?;
        let stdout = String::from_utf8_lossy(&output.stdout);
        let line = stdout
            .lines()
            .find(|l| l.contains(&self.token))
            .unwrap_or("")
            .trim()
            .to_string();
        portal_log!(
            "[portal] Response({}): {}",
            self.token,
            crate::utils::truncate_chars(&line, 240)
        );
        if line.is_empty() {
            return Err(format!(
                "no Response signal for token {} (timeout={}s — portal 没应答/用户没点确认?)",
                self.token, self.timeout_secs
            ));
        }
        let code = parse_response_code(&line).ok_or_else(|| {
            format!(
                "Response line present but code unparsable: {}",
                crate::utils::truncate_chars(&line, 120)
            )
        })?;
        Ok((code, line))
    }

    /// 提前放弃等待（gdbus call 本身已失败等路径）：杀掉滞留 monitor 子进程，
    /// 防每次失败泄漏一条 timeout 全长的管道。
    fn abort(mut self) {
        if let Some(mut c) = self.child.take() {
            let _ = c.kill();
            let _ = c.wait();
        }
    }
}

/// 从 CreateSession 的 Response 信号中提取 session_handle
/// Response 行形如（gdbus call 与 gdbus monitor 的引号/标注风格不同）:
///   ... Response (uint32 0, {'session_handle': <'/org/freedesktop/portal/desktop/session/1_xxx/wcs1'>, ...})
///   "session_handle": objectpath "/org/freedesktop/portal/desktop/session/1_xxx/wcs1"
/// P1-4：旧实现只认"session_handle 之后第一对单引号"，在带类型标注
/// （objectpath '/org/...'）或双引号打印时拿到的是 `: <objectpath ` 之类的
/// 垃圾段而返回 None。改为扫描全行的引号片段（' 与 " 都认），取第一个
/// 以 session 路径前缀开头的——对旧格式仍然成立（超集）。
fn extract_session_handle(response: &str) -> Option<String> {
    const PREFIX: &str = "/org/freedesktop/portal/desktop/session/";
    let b = response.as_bytes();
    let mut i = 0usize;
    while i < b.len() {
        let q = b[i];
        if q == b'\'' || q == b'"' {
            // 配对同类引号（对象路径本身不含引号）
            if let Some(l) = response[i + 1..].find(q as char) {
                let token = &response[i + 1..i + 1 + l];
                if token.starts_with(PREFIX) {
                    return Some(token.to_string());
                }
                i = i + 1 + l + 1; // 跳到闭引号之后
                continue;
            }
        }
        i += 1;
    }
    None
}

/// 通过 XDG Desktop Portal ScreenCast 启动捕获
/// 返回 PipeWire 节点 ID。
///
/// 错误串规则（issue3 修复③④）：每一步失败都返回**带步骤名与原始原因**的
/// Err（bridge 端截断 200 字符进 Java 异常，聊天回执可见是哪一步、为什么）；
/// 同一信息以 [portal] step N/4 行落 kb.log。
pub fn start_portal_capture() -> Result<u32, String> {
    // P1-4：先回收上一轮残留（Java 侧漏 stop / start 失败半途），
    // 保证"一次 start 对应一次会话+一个线程"，不再叠加泄漏。
    stop_portal_capture();

    // 1. CreateSession
    // P1-4：token 固定 wcs1/wcr1 → 第二次 start 被 portal 以重复 token 拒绝。
    // 改为 pid+自增序列，进程内单调、重启后仍唯一（v1.6.4：下划线分隔）。
    // v1.6.4 批 3：每轮（含重试）都生成**新 token** 并新建 waiter——失败
    // attempt 可能已在 portal 侧留下同名 session/request，复用 token 会被
    // 拒绝；失败路径先 abort() 回收 monitor 子进程再重试（不泄漏管道）。
    let session = {
        let mut attempt: u32 = 0;
        loop {
            let tok_session = portal_token("wcs");
            let tok_request = portal_token("wcr");
            if attempt == 0 {
                portal_log!(
                    "[portal] step 1/4 CreateSession (session_token={tok_session} request_token={tok_request})..."
                );
            } else {
                portal_log!(
                    "[portal] step 1/4 CreateSession retry {}/{} (session_token={tok_session} request_token={tok_request})...",
                    attempt, CREATE_SESSION_MAX_RETRIES
                );
            }
            // 时序（bug② 修复）：先订阅，再发调用。
            let waiter = match spawn_response_waiter(&tok_request, 10) {
                Ok(w) => w,
                Err(e) => {
                    portal_log!("[portal] step 1/4 FAILED: monitor: {e}");
                    return Err(format!("CreateSession monitor: {e}"));
                }
            };
            let session_opts = format!(
                "{{'session_handle_token': <'{}'>, 'handle_token': <'{}'>}}",
                tok_session, tok_request
            );
            let out = match gdbus_call(&[
                "call", "--session",
                "--dest", "org.freedesktop.portal.Desktop",
                "--object-path", "/org/freedesktop/portal/desktop",
                "--method", "org.freedesktop.portal.ScreenCast.CreateSession",
                &session_opts,
            ]) {
                Ok(v) => v,
                Err(e) => {
                    waiter.abort();
                    if should_retry_create_session(attempt, &e) {
                        attempt += 1;
                        portal_log!(
                            "[portal] step 1/4 retry after NoReply ({}/{}, {}ms 后重建 waiter 与新 token): {}",
                            attempt, CREATE_SESSION_MAX_RETRIES, CREATE_SESSION_RETRY_DELAY_MS, e
                        );
                        std::thread::sleep(std::time::Duration::from_millis(
                            CREATE_SESSION_RETRY_DELAY_MS,
                        ));
                        continue;
                    }
                    portal_log!("[portal] step 1/4 FAILED: call: {e}");
                    return Err(format!("CreateSession call failed: {e}"));
                }
            };
            // 返回: (objectpath '/org/.../wcr…',)
            let req1 = match extract_object_path(&out) {
                Ok(p) => p,
                Err(e) => {
                    waiter.abort();
                    portal_log!("[portal] step 1/4 FAILED: reply path ({e}) in: {}", crate::utils::truncate_chars(&out, 120));
                    return Err(format!("CreateSession reply path: {e}"));
                }
            };
            portal_log!("[portal] step 1/4 request object: {req1}");

            let (code, create_response) = match waiter.wait() {
                Ok(v) => v,
                Err(e) => {
                    portal_log!("[portal] step 1/4 FAILED: {e}");
                    return Err(format!("CreateSession response: {e}"));
                }
            };
            if code != 0 {
                portal_log!("[portal] step 1/4 FAILED: portal 返回 code={code}（0=成功 1=用户取消 2=其他）");
                return Err(format!("CreateSession refused: code={code}"));
            }
            // session_handle 从 Response 中提取，而不是靠固定 token 硬编码推导
            // （硬编码 replace("wcr1","wcs1") 依赖 handle_token 恰好是 wcr1/wcs1，
            //   一旦 portal 返回不同 token 就会得到错误路径）
            let session = match extract_session_handle(&create_response) {
                Some(s) => s,
                None => {
                    portal_log!("[portal] step 1/4 FAILED: cannot extract session_handle");
                    return Err("CreateSession: cannot extract session_handle from Response".to_string());
                }
            };
            portal_log!("[portal] step 1/4 OK — session={session}");
            break session;
        }
    };

    // 会话已建立——立即登记，此后任何失败路径都能被 stop_portal_capture 关闭
    match CAPTURE.lock() {
        Ok(mut g) => *g = Some(CaptureEntry {
            quit: Arc::new(AtomicBool::new(false)),
            join: None,
            session: Some(session.clone()),
        }),
        Err(e) => return Err(format!("lock: {e}")),
    }

    // 说明（v1.6.4）：仅 CreateSession 对 NoReply 重试（上一步已覆盖 portal
    // 崩溃/重启场景）；后续步骤若 NoReply 说明会话已随 portal 崩溃，直接报错
    // 由 stop_portal_capture 清理，不自动重试以免重复弹选窗确认。
    // 2. SelectSources
    let tok_select = portal_token("wcr");
    portal_log!("[portal] step 2/4 SelectSources (token={tok_select})...");
    let waiter = match spawn_response_waiter(&tok_select, 10) {
        Ok(w) => w,
        Err(e) => {
            portal_log!("[portal] step 2/4 FAILED: {e}");
            stop_portal_capture();
            return Err(format!("SelectSources monitor: {e}"));
        }
    };
    let select_opts = format!("{{'handle_token': <'{}'>, 'types': <uint32 2>, 'multiple': <false>}}", tok_select);
    let out = match gdbus_call(&[
        "call", "--session",
        "--dest", "org.freedesktop.portal.Desktop",
        "--object-path", "/org/freedesktop/portal/desktop",
        "--method", "org.freedesktop.portal.ScreenCast.SelectSources",
        &session,
        &select_opts,
    ]) {
        Ok(v) => v,
        Err(e) => {
            waiter.abort();
            portal_log!("[portal] step 2/4 FAILED: call: {e}");
            stop_portal_capture();
            return Err(format!("SelectSources call failed: {e}"));
        }
    };
    let req2 = match extract_object_path(&out) {
        Ok(p) => p,
        Err(e) => {
            waiter.abort();
            portal_log!("[portal] step 2/4 FAILED: reply path: {e}");
            stop_portal_capture();
            return Err(format!("SelectSources reply path: {e}"));
        }
    };
    portal_log!("[portal] step 2/4 request object: {req2}");
    let (code, _) = match waiter.wait() {
        Ok(v) => v,
        Err(e) => {
            portal_log!("[portal] step 2/4 FAILED: {e}");
            stop_portal_capture();
            return Err(format!("SelectSources response: {e}"));
        }
    };
    if code != 0 {
        portal_log!("[portal] step 2/4 FAILED: portal 返回 code={code}");
        stop_portal_capture();
        return Err(format!("SelectSources refused: code={code}"));
    }
    portal_log!("[portal] step 2/4 OK");

    // 3. Start (用户需要在弹窗中确认；60s 等待窗口——保留，见 v1.5.2 评审⑤)
    let tok_start = portal_token("wcr");
    portal_log!("[portal] step 3/4 Start (token={tok_start})——请在弹窗中选择窗口并点击分享（60s 内）...");
    let waiter = match spawn_response_waiter(&tok_start, 60) {
        Ok(w) => w,
        Err(e) => {
            portal_log!("[portal] step 3/4 FAILED: {e}");
            stop_portal_capture();
            return Err(format!("Start monitor: {e}"));
        }
    };
    let start_opts = format!("{{'handle_token': <'{}'>}}", tok_start);
    let out = match gdbus_call(&[
        "call", "--session",
        "--dest", "org.freedesktop.portal.Desktop",
        "--object-path", "/org/freedesktop/portal/desktop",
        "--method", "org.freedesktop.portal.ScreenCast.Start",
        &session,
        "''",
        &start_opts,
    ]) {
        Ok(v) => v,
        Err(e) => {
            waiter.abort();
            portal_log!("[portal] step 3/4 FAILED: call: {e}");
            stop_portal_capture();
            return Err(format!("Start call failed: {e}"));
        }
    };
    let req3 = match extract_object_path(&out) {
        Ok(p) => p,
        Err(e) => {
            waiter.abort();
            portal_log!("[portal] step 3/4 FAILED: reply path: {e}");
            stop_portal_capture();
            return Err(format!("Start reply path: {e}"));
        }
    };
    portal_log!("[portal] step 3/4 request object: {req3}");

    let (code, response) = match waiter.wait() {
        Ok(v) => v,
        Err(e) => {
            portal_log!("[portal] step 3/4 FAILED: {e}");
            stop_portal_capture();
            return Err(format!("Start response: {e}"));
        }
    };
    if code != 0 {
        // 用户在弹窗里点了取消/超时：会话同样必须关闭，否则"正在录屏"指示灯长亮
        portal_log!("[portal] step 3/4 FAILED: portal 返回 code={code}（1=用户取消）");
        stop_portal_capture();
        return Err(format!("Start refused/cancelled: code={code}"));
    }
    portal_log!("[portal] step 3/4 OK — 用户已确认");

    // 4. 从 Response 中提取 PipeWire 节点 ID
    let node_id = match extract_node_id_from_response(&response) {
        Ok(id) => id,
        Err(e) => {
            portal_log!("[portal] step 4/4 FAILED: {e}");
            stop_portal_capture();
            return Err(format!("node id extraction: {e}"));
        }
    };
    portal_log!("[portal] step 4/4 OK — PipeWire node: {node_id}");

    Ok(node_id)
}

/// P1-4：关闭捕获——退线程、清帧槽、Close portal Session。幂等：未启动/已停止时空操作。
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
    // 4. Session.Close：撤掉桌面的"正在录屏"指示并释放 portal 侧资源
    if let Some(session) = entry.session.take() {
        close_session(&session);
    }
}

fn close_session(session_path: &str) {
    match gdbus_call(&[
        "call", "--session",
        "--dest", "org.freedesktop.portal.Desktop",
        "--object-path", session_path,
        "--method", "org.freedesktop.portal.Session.Close",
    ]) {
        Ok(_) => portal_log!("[portal] Session closed: {}", session_path),
        Err(e) => portal_log!("[portal] Session.Close {} failed: {}", session_path, e),
    }
}

fn extract_object_path(s: &str) -> Result<String, String> {
    // 格式: (objectpath '/org/freedesktop/portal/desktop/request/1_109/wr1',)
    let start = s.find('\'').ok_or("no quote")?;
    let rest = &s[start + 1..];
    let end = rest.find('\'').ok_or("no closing quote")?;
    Ok(rest[..end].to_string())
}

fn extract_node_id_from_response(response: &str) -> Result<u32, String> {
    // Response 格式: Response(uint32 0, @a{sv} {...streams: [(uint32 NODE_ID, {...})]...})
    // 取 "streams" 之后的第一个独立数字作为 node_id。
    // P1-4 加固：旧实现按"非数字分段"取第一个数字串——带类型标注的打印
    // （[(uint32 42, ...)]）会先撞上 "uint32" 里的 32，连到错误节点。
    // 现在跳过紧跟在字母后面的数字段（uintNN/intNN 等类型名的一部分），
    // 仍然取后面第一个 >0 的数；对无标注格式 [(42, ...)] 行为不变。
    if let Some(pos) = response.find("streams") {
        let rest = &response[pos..];
        let b = rest.as_bytes();
        let mut i = 0usize;
        while i < b.len() {
            if b[i].is_ascii_digit() {
                let start = i;
                while i < b.len() && b[i].is_ascii_digit() {
                    i += 1;
                }
                // 前一个字符是字母 → 是类型名（uint32 等）的一部分，跳过
                if start > 0 && (b[start - 1].is_ascii_alphabetic() || b[start - 1] == b'_') {
                    continue;
                }
                if let Ok(id) = rest[start..i].parse::<u32>() {
                    if id > 0 {
                        return Ok(id);
                    }
                }
            } else {
                i += 1;
            }
        }
    }

    Err(format!("cannot extract node ID from: {}", &response[..response.len().min(500)]))
}

/// 把 PipeWire 常见的 BGRx/BGRA/RGBA 帧统一转换为 RGBA（每像素4字节，R,G,B,A）
fn convert_to_rgba(src: &[u8], fmt: pw::spa::param::video::VideoFormat) -> Vec<u8> {
    // 宽松的 BGR 判断：VideoFormat 枚举里 BGRx/BGRA 都是 BGR 序
    let bgr = matches!(
        fmt,
        pw::spa::param::video::VideoFormat::BGRx
            | pw::spa::param::video::VideoFormat::BGRA
    );

    let mut out = Vec::with_capacity(src.len());
    // 按 4 字节一组处理；末尾不足 4 字节的直接原样拷贝
    let mut i = 0;
    while i + 4 <= src.len() {
        let b = src[i];
        let g = src[i + 1];
        let r = src[i + 2];
        let a = src[i + 3];
        if bgr {
            out.extend_from_slice(&[r, g, b, a]);
        } else {
            out.extend_from_slice(&[b, g, r, a]);
        }
        i += 4;
    }
    out.extend_from_slice(&src[i..]);
    out
}

/// 连接 PipeWire 节点并读取帧
pub fn start_pw_stream(node_id: u32) -> Result<(), String> {
    let frame_data = Arc::new(Mutex::new(None));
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
        // 正常路径：start_portal_capture 已建条目（含 session），补线程句柄
        Some(entry) => {
            entry.quit = quit;
            entry.join = Some(join);
        }
        // 乱序调用防御（只有 start_pw_stream 没有 start_portal_capture）：
        // 也登记进 CAPTURE，保证 stop 能收线程
        None => {
            *guard = Some(CaptureEntry { quit, join: Some(join), session: None });
        }
    }

    Ok(())
}

fn pw_stream_loop(
    node_id: u32,
    frame_data: Arc<Mutex<Option<FrameData>>>,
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
                    if size > 0 {
                        if let Some(slice) = data.data() {
                            let w = user_data.size().width;
                            let h = user_data.size().height;
                            // 统一转换为 RGBA（PipeWire 可能给 BGRx/BGRA/RGBA）
                            let fmt = user_data.format();
                            let src = &slice[..size.min(slice.len())];
                            let data = convert_to_rgba(src, fmt);
                            // P1-3：锁中毒（其他持有者 panic）时跳过本帧而不是连锁 panic
                            if let Ok(mut frame) = frame_ref.lock() {
                                *frame = Some(FrameData {
                                    data,
                                    width: w,
                                    height: h,
                                });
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

pub fn get_frame() -> Option<FrameData> {
    let guard = CAPTURE_FRAMES.lock().ok()?;
    guard.as_ref().and_then(|arc| arc.lock().ok()?.clone())
}

#[cfg(test)]
mod portal_tests {
    use super::*;

    // ── issue3 bug① 回归：Response 应答码锚定解析 ────────────────────

    #[test]
    fn parse_code_object_path_digits_do_not_leak() {
        // gdbus monitor 真实信号行：前缀数字 "6"、object path 的 "1_60" 与
        // unique name ":1.24" 全部出现在 Response 之前——旧"行内第一个数字"
        // 把它们当码，成功应答（uint32 0）被判成非 0 → 假失败。
        let line = "signal[6, /org/freedesktop/portal/desktop/request/1_60/wcr4242_3, :1.24, org.freedesktop.portal.Request, Response, (uint32 0, {})]";
        assert_eq!(parse_response_code(line), Some(0));
    }

    #[test]
    fn parse_code_new_and_legacy_styles() {
        // 旧风格（gdbus call 打印）：无类型标注
        assert_eq!(parse_response_code("Response (0, {'x': <1>})"), Some(0));
        // 取消=1、其他=2 必须如实透出（聊天回执带码值）
        assert_eq!(parse_response_code("Response (uint32 1, @a{sv} {})"), Some(1));
        let cancelled = "signal[3, /org/freedesktop/portal/desktop/request/1_9/wcr7_2, :1.11, org.freedesktop.portal.Request, Response, (uint32 2, {\"message\": <'user dismissed'>})]";
        assert_eq!(parse_response_code(cancelled), Some(2));
        // JSON 双引号风格：payload 里 "1_7" 在应答码之后，不干扰
        assert_eq!(parse_response_code("\"Response (0, {\\\"x\\\": <'1_7'>})\""), Some(0));
    }

    #[test]
    fn parse_code_skips_type_annotations_and_junk() {
        // uintNN 类型名的数字不能当应答码
        assert_eq!(parse_response_code("Response (uint64 0, {})"), Some(0));
        // 异常超长数字（解析溢出）跳过继续扫
        assert_eq!(parse_response_code("Response (99999999999999999999, uint32 0)"), Some(0));
        // 行内没有 Response 信号名 / 没有可解析数字 → None（调用方判失败）
        assert_eq!(parse_response_code("signal[1, /org/freedesktop/portal/desktop/session/1_2/wcs3]"), None);
        assert_eq!(parse_response_code("Response, ()"), None);
        assert_eq!(parse_response_code(""), None);
        // 小写 payload 键不是锚点，真正的 "Response" 才锚定
        assert_eq!(parse_response_code("{\"response\": 7} Response (0,)"), Some(0));
    }

    #[test]
    fn portal_tokens_are_unique_and_valid_dbus_tokens() {
        // P1-4：固定 wcs1/wcr1 会让第二次 start 被 portal 以重复 token 拒绝。
        // v1.6.4：token 必须是合法 D-Bus object path 元素（[A-Za-z0-9_]，字母
        // 开头）；旧格式的 '-' 会让 portal 1.20.3 SIGSEGV。
        let mut seen = std::collections::HashSet::new();
        for _ in 0..200 {
            let a = portal_token("wcs");
            let b = portal_token("wcr");
            assert!(a.starts_with("wcs"), "prefix 丢失: {a}");
            assert!(b.starts_with("wcr"), "prefix 丢失: {b}");
            for t in [&a, &b] {
                assert!(
                    t.chars().next().is_some_and(|c| c.is_ascii_alphabetic()),
                    "token 须以字母开头: {t}"
                );
                assert!(!t.contains('-'), "token 不得含连字符: {t}");
                assert!(
                    t.chars().all(|c| c.is_ascii_alphanumeric() || c == '_'),
                    "非法 token 字符（portal 1.20.3 对 '-' SIGSEGV）: {t}"
                );
            }
            assert!(seen.insert(a.clone()) && seen.insert(b.clone()), "token 重复: {a}/{b}");
        }
        // 进程内单调格式：<prefix><pid>_<seq>
        let tok = portal_token("wcs");
        let pid = std::process::id().to_string();
        let rest = tok.strip_prefix("wcs").expect("prefix missing");
        let expected_prefix = format!("{pid}_");
        assert!(rest.starts_with(&expected_prefix), "unexpected token shape: {tok}");
        assert!(
            rest[expected_prefix.len()..].chars().all(|c| c.is_ascii_digit()),
            "seq not numeric: {tok}"
        );
    }

    #[test]
    fn new_token_format_still_matches_monitor_response_line() {
        // spawn_response_waiter 用 `grep -F <token>` 过滤 gdbus monitor 输出：
        // 新下划线 token 仍出现在 request 对象路径与 Response 信号行内。
        let tok = portal_token("wcr");
        let sig = format!(
            "signal[6, /org/freedesktop/portal/desktop/request/1000_42/{tok}, :1.24, org.freedesktop.portal.Request, Response, (uint32 0, {{'session_handle': <'/org/freedesktop/portal/desktop/session/1000_42/wcs1000_1'>}})]"
        );
        assert!(sig.contains(&tok));
        assert_eq!(parse_response_code(&sig), Some(0));
        assert_eq!(
            extract_session_handle(&sig).as_deref(),
            Some("/org/freedesktop/portal/desktop/session/1000_42/wcs1000_1")
        );
    }

    #[test]
    fn no_reply_error_detection_covers_real_portal_crash_stderr() {
        // 用户真机复现的错误串（portal SIGSEGV 后调用方拿到的 NoReply）
        let real = "gdbus failed: 错误：GDBus.Error:org.freedesktop.DBus.Error.NoReply: Message recipient disconnected from message bus without replying";
        assert!(is_no_reply_error(real));
        assert!(is_no_reply_error("GDBus.Error:org.freedesktop.DBus.Error.NoReply: x"));
        assert!(!is_no_reply_error("gdbus failed: 错误：GDBus.Error:org.freedesktop.DBus.Error.ServiceUnknown: x"));
        assert!(!is_no_reply_error("gdbus failed: 错误：GDBus.Error:org.freedesktop.DBus.Error.Failed: denied"));
        assert!(!is_no_reply_error(""));
    }

    #[test]
    fn create_session_retry_policy_is_bounded() {
        let noreply = "GDBus.Error:org.freedesktop.DBus.Error.NoReply: disconnected";
        assert!(should_retry_create_session(0, noreply));
        assert!(should_retry_create_session(1, noreply));
        // 最多重试 2 次（attempt=2 即已重试 2 次，不再继续）
        assert!(!should_retry_create_session(2, noreply));
        // 仅针对 NoReply；其他错误不重试
        assert!(!should_retry_create_session(0, "ServiceUnknown"));
        assert!(!should_retry_create_session(0, "Timeout was reached"));
    }

    #[test]
    fn extract_session_handles_quoted_and_annotated_forms() {
        // gdbus call 风格：'...' 直接包裹
        let line = "Response (uint32 0, {'session_handle': <'/org/freedesktop/portal/desktop/session/1_42/wcs12345_7'>, })";
        assert_eq!(
            extract_session_handle(line).as_deref(),
            Some("/org/freedesktop/portal/desktop/session/1_42/wcs12345_7")
        );
        // gdbus monitor 风格："..." + objectpath 类型标注
        let line2 = "  \"session_handle\": objectpath \"/org/freedesktop/portal/desktop/session/1_7/wcs99_3\"\n";
        assert_eq!(
            extract_session_handle(line2).as_deref(),
            Some("/org/freedesktop/portal/desktop/session/1_7/wcs99_3")
        );
        // 混入 request token 干扰也不误取
        let line3 = "Response (uint32 0, {'x': <'wcs5_1'>, 'session_handle': <'/org/freedesktop/portal/desktop/session/1_9/wcs5_2'>})";
        assert_eq!(
            extract_session_handle(line3).as_deref(),
            Some("/org/freedesktop/portal/desktop/session/1_9/wcs5_2")
        );
        assert_eq!(extract_session_handle("Response (uint32 1, {})"), None);
    }

    #[test]
    fn extract_node_id_skips_type_annotation_digits() {
        // 带类型标注：uint32 的 "32" 是类型名的一部分，不能当 node id
        let annotated = "Response (uint32 0, {'streams': [(uint32 1899, {'node.id': <1899>})], })";
        assert_eq!(extract_node_id_from_response(annotated), Ok(1899));
        // 无标注格式行为不变
        let plain = "Response (0, {'streams': [(42, {})], })";
        assert_eq!(extract_node_id_from_response(plain), Ok(42));
        assert!(extract_node_id_from_response("nothing here").is_err());
    }

    #[test]
    fn stop_without_start_is_safe_noop() {
        // P1-4：stop 幂等——从未 start（CAPTURE 空）时不得 panic、不得发起 D-Bus 调用
        stop_portal_capture();
        stop_portal_capture();
        assert!(CAPTURE.lock().unwrap().is_none());
    }
}
