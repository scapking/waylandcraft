use crate::WLCState;
use crate::utils::{get_time, new_serial, to_fixed2};
use smithay::reexports::wayland_server::{
    Client, DataInit, Dispatch, DisplayHandle, GlobalDispatch, New, Resource,
    backend::ClientId,
    protocol::{
        wl_data_device::{self, WlDataDevice},
        wl_data_device_manager as wl_ddm,
        wl_data_device_manager::DndAction,
        wl_data_device_manager::WlDataDeviceManager as WlDDM,
        wl_data_offer::{self, WlDataOffer},
        wl_data_source::{self, WlDataSource},
        wl_surface::WlSurface,
    },
};
use std::ops::DerefMut;
use std::os::fd::{AsFd, AsRawFd, FromRawFd, OwnedFd};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, LazyLock, Mutex};

/// [ddm] 低频里程碑/失败行（clipboard 事件流、slurp 结果）——写 kb.log，
/// 不再静默（v1.5.2 issue4 审计：剪贴板链路此前零日志，坏了无从取证）。
macro_rules! ddm_log {
    ($($arg:tt)*) => {{
        let s = format!($($arg)*);
        eprintln!("{s}");
        crate::bridge::kb_log_write(&s);
    }};
}

// ═══════════════════════════════════════════════════════════════════
// A3 宿主剪贴板桥（v1.5.2 issue4）
//
// 现状逐事件审计：copy 方向 offer→destination 的 receive/send **转发**在
// wl_data_device v3 内是通的（destination.receive → source.send 直通 fd）；
// 缺的是三件事：
//   1. 与 MC 宿主剪贴板**没有桥**——MC 侧应用（Java）看不见嵌套 app 的
//      selection 内容，宿主复制的文本也进不了 app。补 slurp（clipboard-
//      manager 语义主动读源）+ hosted offer（合成选主注入），JNI 面 =
//      clipboardPoll / clipboardPasteToFocus。
//   2. **源死即失**：app 复制后销毁 data source（焦点切换/应用退出），旧
//      实现把 clipboard 置 None，其他窗口手里的 offer 全部作废——复制的
//      文本就此消失。现在源死时把缓存内容升级为 hosted selection 续供。
//   3. 新设备晚绑定拿不到既有 selection（send_clipboard 只在焦点变更时
//      跑）——GetDataDevice 时按焦点补发一次 offer。
//
// 线程纪律（与 audio/pw 崩溃复盘同款）：所有 fd 读写泵都在**独立线程**
// （wc-clip-pump / wc-clip-write）完成——dispatch 主循环（Java 渲染线程
// 驱动的 update）绝不阻塞在管道上；跨线程共享只有纯数据缓存
// （CLIPBOARD_CACHE，std Mutex），wayland 对象只在本线程创建/发送事件。
// ═══════════════════════════════════════════════════════════════════

/// selection 缓存字节上限（2MB）：文本粘贴远够用；超限整段放弃（不把
/// 大位图/文件列表拖进常驻内存），与 PCM 环形上限同一防御思路。
const CLIPBOARD_MAX_BYTES: usize = 2 * 1024 * 1024;

/// slurp 泵读取总时限（3s）：应用不响应 wl_data_source.send 就放弃，
/// 泵线程必须自终止——绝不能有线程挂在客户端连接的节奏上。
const CLIPBOARD_SLURP_BUDGET_MS: u64 = 3000;

/// 宿主可见的剪贴板缓存（app 复制 → clipboardPoll → Java/MC；
/// Java/MC 复制 → clipboardPasteToFocus → hosted offer → app 粘贴）。
#[derive(Default)]
pub struct HostClipboard {
    /// 单调代际：每次"内容可用"（slurp 完成 / 宿主注入）+1，poll 端
    /// 与 CLIP_LAST_POLLED 比较得出"是否有新复制"。
    generation: u64,
    /// mime → bytes（slurp 只收文本类）
    entries: Vec<(String, Vec<u8>)>,
    /// true = 来自宿主注入（paste_host_text），不是应用新复制——poll 端
    /// 据此防写回回声环（Java→app→Java 无限 bump）。
    from_host: bool,
}

static CLIPBOARD_CACHE: LazyLock<Mutex<HostClipboard>> =
    LazyLock::new(|| Mutex::new(HostClipboard::default()));

/// clipboardPoll 消费位点（进程级：一次游戏会话一个合成器，与缓存同生命周期）。
static CLIP_LAST_POLLED: AtomicU64 = AtomicU64::new(0);

/// 发布一批 selection 内容（slurp 泵线程 / 宿主注入路径调用）。
fn clip_publish(entries: Vec<(String, Vec<u8>)>, from_host: bool) {
    let Ok(mut g) = CLIPBOARD_CACHE.lock() else { return };
    g.generation += 1;
    g.entries = entries;
    g.from_host = from_host;
}

/// 源死亡续供用的快照：仅当缓存是**应用复制**（非宿主注入）且非空。
fn clip_app_entries_snapshot() -> Option<Vec<(String, Vec<u8>)>> {
    let g = CLIPBOARD_CACHE.lock().ok()?;
    (!g.from_host && !g.entries.is_empty()).then(|| g.entries.clone())
}

/// clipboardPoll 语义（纯状态机部分，可单测）：返回自上次 poll 以来应用
/// 复制的新文本；无新内容 / 新内容是宿主注入回声 → None。
fn clip_poll_with(
    cache: &HostClipboard,
    last_polled: u64,
) -> (u64, Option<String>) {
    if cache.generation <= last_polled {
        return (last_polled, None); // 无新代际
    }
    if cache.from_host {
        return (cache.generation, None); // 吞掉宿主注入回声，仅推进位点
    }
    match pick_text(&cache.entries) {
        Some(bytes) => (cache.generation, Some(String::from_utf8_lossy(bytes).into_owned())),
        None => (cache.generation, None), // 新内容没有可用文本 mime
    }
}

/// JNI 入口：自上次调用以来应用复制的新文本（UTF-8）；无则 None。
pub fn clipboard_poll_text() -> Option<String> {
    let guard = CLIPBOARD_CACHE.lock().ok()?;
    let last = CLIP_LAST_POLLED.load(Ordering::Relaxed);
    let (next, text) = clip_poll_with(&guard, last);
    drop(guard);
    CLIP_LAST_POLLED.store(next, Ordering::Relaxed);
    text
}

/// mime 优先级表：现代约定在前，X11 遗留在后，泛 text/* 兜底。
const CLIP_TEXT_PRIORITY: [&str; 6] = [
    "text/plain;charset=utf8",
    "UTF8_STRING",
    "text/plain",
    "TEXT",
    "STRING",
    "text/uri-list",
];

/// 纯函数（可单测）：从 (mime, bytes) 表里挑最优**非空**文本条目下标。
/// 优先级 = CLIP_TEXT_PRIORITY 表序，之后任何 text/*；大小写不敏感。
fn pick_text_index(entries: &[(String, Vec<u8>)]) -> Option<usize> {
    for want in CLIP_TEXT_PRIORITY {
        if let Some(i) = entries
            .iter()
            .position(|(m, b)| !b.is_empty() && m.eq_ignore_ascii_case(want))
        {
            return Some(i);
        }
    }
    entries
        .iter()
        .position(|(m, b)| !b.is_empty() && m.to_lowercase().starts_with("text/"))
}

/// 纯函数：按 pick_text_index 的优先级取字节。
fn pick_text(entries: &[(String, Vec<u8>)]) -> Option<&[u8]> {
    pick_text_index(entries).map(|i| entries[i].1.as_slice())
}

/// 纯函数（可单测）：从应用 offer 的 mime 列表挑要 slurp 的类型——
/// 按优先级最多取 2 个（首选 + 一个备用实现，覆盖"只认真名"的 app），
/// 同一类型只取一次。全空返回空表（不 slurp：图片/文件不参与文本桥）。
fn preferred_text_mimes(mimes: &[String]) -> Vec<String> {
    let mut out: Vec<String> = Vec::new();
    for want in CLIP_TEXT_PRIORITY {
        if out.len() >= 2 {
            return out;
        }
        for m in mimes {
            if m.eq_ignore_ascii_case(want) && !out.iter().any(|o| o == m) {
                out.push(m.clone());
                break;
            }
        }
    }
    if out.is_empty() {
        if let Some(t) = mimes.iter().find(|m| m.to_lowercase().starts_with("text/")) {
            out.push(t.clone());
        }
    }
    out
}

/// slurp 泵核心（纯 I/O 循环，可注入 cap/budget）：非阻塞 poll+read 直到
/// EOF（Some）/ 超上限、超时、出错（None——整段弃用，不留半截）。
/// fd 必须是读端且 O_NONBLOCK（send_slurp 里 pipe 后单独设读端）。
fn slurp_fd(fd: &OwnedFd, cap: usize, budget: std::time::Duration) -> Option<Vec<u8>> {
    use std::time::Instant;
    let deadline = Instant::now() + budget;
    let mut out: Vec<u8> = Vec::new();
    let mut buf = [0u8; 32 * 1024];
    loop {
        let Some(remaining) = deadline.checked_duration_since(Instant::now()) else {
            return None; // 预算烧完（应用不回数据）
        };
        let slice_ms = remaining.as_millis().min(500).min(i32::MAX as u128) as i32;
        let mut pfd = libc::pollfd {
            fd: fd.as_raw_fd(),
            events: libc::POLLIN,
            revents: 0,
        };
        // SAFETY: 栈上 pollfd，n=1，超时受 slice_ms 约束
        let rc = unsafe { libc::poll(&mut pfd, 1, slice_ms) };
        if rc < 0 {
            let errno = std::io::Error::last_os_error().raw_os_error().unwrap_or(0);
            if errno == libc::EINTR {
                continue;
            }
            return None;
        }
        if rc == 0 {
            continue; // 窗口到期，回到 deadline 判定
        }
        // SAFETY: NONBLOCK 读端，buf 容量合法
        let n = unsafe {
            libc::read(fd.as_raw_fd(), buf.as_mut_ptr() as *mut libc::c_void, buf.len())
        };
        match n {
            0 => return Some(out), // EOF：应用写完并关闭写端
            k if k > 0 => {
                out.extend_from_slice(&buf[..k as usize]);
                if out.len() > cap {
                    return None; // 超上限整段弃（防大对象挤爆缓存）
                }
            }
            _ => {
                let errno = std::io::Error::last_os_error().raw_os_error().unwrap_or(0);
                if errno == libc::EAGAIN {
                    continue;
                }
                return None;
            }
        }
    }
}

pub struct WLCDataState {
    pub devices: Vec<WlDataDevice>,
    pub clipboard: Option<WlDataSource>,
    /// A3: 宿主注入的合成 selection 内容（clipboardPasteToFocus 写入，
    /// 或 app 源死亡后从缓存续供）。offer 时与 live source 二选一。
    pub host_clipboard: Option<Arc<Vec<(String, Vec<u8>)>>>,
    pub clipboard_focus: Option<Client>,
    pub dnd: Option<WLCDndEvent>,
    display_handle: DisplayHandle,
}

// Drag and drop session
// `dropped` is set when the user successfully performed a drop over a surface
pub struct WLCDndEvent {
    pub start_serial: u32,
    pub request_sent: bool,
    pub client: Client,
    pub source: Option<WlDataSource>,
    pub icon: Option<WlSurface>,
    pub focus: Option<WlSurface>,
    pub mime: Option<String>,
    pub action: DndAction,
    pub dropped: bool,
}

#[derive(Debug, PartialEq)]
enum SourceUsage {
    Unused,
    Selection,
    Drag,
}

type WLCDataSource = Arc<Mutex<WLCDataSourceData>>;
struct WLCDataSourceData {
    usage: SourceUsage,
    mime: Vec<String>,
    actions: DndAction,
}

/// selection offer 的内容后端（A3）：
/// - Live：嵌套 app 之间的直通转发（既有零拷贝路径，行为不变）；
/// - Hosted：宿主剪贴板桥的合成 offer（paste 注入 / app 源死亡续供），
///   destination.receive 时由 wc-clip-write 线程把缓存字节写回 fd。
enum OfferSource {
    Live(WlDataSource),
    Hosted(Arc<Vec<(String, Vec<u8>)>>),
}

type WLCDataOffer = Arc<Mutex<WLCDataOfferData>>;
struct WLCDataOfferData {
    // NOTE: The source is in the id space of the source client!!
    source: OfferSource,
    device: WlDataDevice,
}

type WLCDataDevice = Arc<Mutex<WLCDataDeviceData>>;
struct WLCDataDeviceData {
    // Device focus (see enter, leave)
    dnd_focus: Option<WlSurface>,
    last_dnd_motion: Option<(i32, i32)>,
    // Currently active data offer. May be present even when no dnd_focus set
    dnd_offer: Option<WlDataOffer>,
}

fn with_source_data<F, R>(source: &WlDataSource, f: F) -> R
where
    F: FnOnce(&mut WLCDataSourceData) -> R,
{
    let mut guard = source.data::<WLCDataSource>().unwrap().lock().unwrap();
    let data = guard.deref_mut();
    f(data)
}

fn with_offer_data<F, R>(offer: &WlDataOffer, f: F) -> R
where
    F: FnOnce(&mut WLCDataOfferData) -> R,
{
    let mut guard = offer.data::<WLCDataOffer>().unwrap().lock().unwrap();
    let data = guard.deref_mut();
    f(data)
}

fn with_device_data<F, R>(device: &WlDataDevice, f: F) -> R
where
    F: FnOnce(&mut WLCDataDeviceData) -> R,
{
    let mut guard = device.data::<WLCDataDevice>().unwrap().lock().unwrap();
    let data = guard.deref_mut();
    f(data)
}

impl WLCDataState {
    pub fn new(display_handle: &DisplayHandle) -> Self {
        WLCDataState {
            devices: vec![],
            clipboard: None,
            host_clipboard: None,
            clipboard_focus: None,
            dnd: None,
            display_handle: display_handle.clone(),
        }
    }

    pub fn create_global(&self) {
        self.display_handle
            .create_global::<WLCState, WlDDM, ()>(3, ());
    }

    pub fn update_clipboard_client(&mut self, client: Option<Client>) {
        if self.clipboard_focus != client {
            self.clipboard_focus = client;
            self.send_clipboard();
        }
    }

    // Send clipboard data to client with clipboard focus
    fn send_clipboard(&self) {
        let client = match &self.clipboard_focus {
            Some(c) => c,
            None => {
                return;
            }
        };
        for device in &self.devices {
            if !device.client().is_some_and(|c| c == *client) {
                continue;
            }
            self.offer_selection_to(device);
        }
    }

    /// 向单个设备补发当前 selection（live source 直通 / hosted 合成）。
    /// A3：GetDataDevice 也调用（新客户端晚绑定不再看不到既有选主——
    /// 旧实现只在焦点变更时 send_clipboard）。
    fn offer_selection_to(&self, device: &WlDataDevice) {
        let Some(client) = device.client() else {
            return;
        };
        // live 与 hosted 互斥：paste_host_text 注入时会清空 clipboard，
        // app 新复制时 SetSelection 接管；此优先级只是防御性定序。
        let backend = if let Some(clipboard) = &self.clipboard {
            OfferSource::Live(clipboard.clone())
        } else if let Some(host) = &self.host_clipboard {
            OfferSource::Hosted(host.clone())
        } else {
            device.selection(None);
            return;
        };
        let mimes: Vec<String> = match &backend {
            OfferSource::Live(s) => with_source_data(s, |d| d.mime.clone()),
            OfferSource::Hosted(entries) => {
                entries.iter().map(|(m, _)| m.clone()).collect()
            }
        };
        let offer_data = WLCDataOfferData {
            source: backend,
            device: device.clone(),
        };
        let offer_data = Arc::new(Mutex::new(offer_data));
        let Ok(offer) = client.create_resource::<WlDataOffer, WLCDataOffer, WLCState>(
            &self.display_handle,
            device.version(),
            offer_data,
        ) else {
            // 客户端已死/连接错误：本次补发作废，焦点变更会再试
            return;
        };
        device.data_offer(&offer);
        for m in mimes {
            offer.offer(m);
        }
        device.selection(Some(&offer));
    }

    /// A3 copy 方向（slurp）：app 设了 selection 后，以 clipboard-manager
    /// 语义主动把文本读进宿主缓存，供 clipboardPoll → MC 剪贴板。
    ///
    /// **只可在 dispatch/JNI 线程上下文调用**：这里只做 pipe 建立 + 向
    /// source 客户端排队 wl_data_source.send 事件（帧末 flush 自然送达）；
    /// fd 的实际读取全部交给独立泵线程（wc-clip-pump），主循环对管道
    /// 零阻塞——应用不回数据时泵在预算内自行超时退出。
    fn slurp_selection(&self, source: &WlDataSource) {
        let mimes = with_source_data(source, |d| d.mime.clone());
        let wanted = preferred_text_mimes(&mimes);
        if wanted.is_empty() {
            return; // 非文本 selection（图片/文件）不参与文本桥
        }
        let mut pipes: Vec<(String, OwnedFd)> = Vec::new();
        for mime in wanted {
            let mut fds = [0 as libc::c_int; 2];
            // SAFETY: 基础 pipe(2)；随后只把**读端**设为 NONBLOCK——写端
            // 随消息进应用，保持阻塞语义（app 大文本写入不得 EAGAIN 半途
            // 而废；读端慢消费由 64K 管道缓冲 + 32K 批量读兜底）。
            if unsafe { libc::pipe(fds.as_mut_ptr()) } != 0 {
                ddm_log!("[ddm] clipboard pipe() failed: {}", std::io::Error::last_os_error());
                break;
            }
            let (r, w) =
                unsafe { (OwnedFd::from_raw_fd(fds[0]), OwnedFd::from_raw_fd(fds[1])) };
            unsafe {
                let fl = libc::fcntl(r.as_raw_fd(), libc::F_GETFL);
                if fl >= 0 {
                    libc::fcntl(r.as_raw_fd(), libc::F_SETFL, fl | libc::O_NONBLOCK);
                }
                libc::fcntl(r.as_raw_fd(), libc::F_SETFD, libc::FD_CLOEXEC);
                libc::fcntl(w.as_raw_fd(), libc::F_SETFD, libc::FD_CLOEXEC);
            }
            // send 事件把 w dup 进 source 客户端；我们的副本立刻关闭，
            // 此后写端只剩应用手里，EOF = 应用写完。
            source.send(mime.clone(), w.as_fd());
            drop(w);
            pipes.push((mime, r));
        }
        if pipes.is_empty() {
            return;
        }
        let spawned = std::thread::Builder::new()
            .name("wc-clip-pump".to_string())
            .spawn(move || {
                let mut entries: Vec<(String, Vec<u8>)> = Vec::new();
                for (mime, fd) in pipes {
                    match slurp_fd(
                        &fd,
                        CLIPBOARD_MAX_BYTES,
                        std::time::Duration::from_millis(CLIPBOARD_SLURP_BUDGET_MS),
                    ) {
                        Some(bytes) if !bytes.is_empty() => entries.push((mime, bytes)),
                        Some(_) => {}
                        None => ddm_log!("[ddm] clipboard slurp 放弃 mime={mime}（超时/错误/超 {CLIPBOARD_MAX_BYTES} 上限）"),
                    }
                }
                if entries.is_empty() {
                    return;
                }
                let count = entries.len();
                let total: usize = entries.iter().map(|(_, b)| b.len()).sum();
                clip_publish(entries, false);
                ddm_log!("[ddm] clipboard slurp OK — {count} mime(s), {total}B 进宿主缓存");
            });
        if spawned.is_err() {
            ddm_log!("[ddm] clipboard pump spawn failed");
        }
    }

    /// A3 paste 方向：把宿主文本（MC 剪贴板）以 text/plain;charset=utf8 +
    /// text/plain 两个 mime 注入当前键盘焦点 client——焦点窗口 Ctrl+V 时
    /// 收到 hosted offer，receive 由 wc-clip-write 线程回写 fd。
    /// 返回 false = 没有焦点客户端（缓存已更新，焦点到来时自动补发）。
    pub fn paste_host_text(&mut self, text: &str) -> bool {
        let bytes = text.as_bytes().to_vec();
        if bytes.len() > CLIPBOARD_MAX_BYTES {
            ddm_log!(
                "[ddm] clipboard paste 拒绝：{}B 超上限 {CLIPBOARD_MAX_BYTES}B",
                bytes.len()
            );
            return false;
        }
        let len = bytes.len();
        let entries: Vec<(String, Vec<u8>)> = vec![
            ("text/plain;charset=utf8".to_string(), bytes.clone()),
            ("text/plain".to_string(), bytes),
        ];
        // 应用旧 selection 作废（协议要求给旧主发 cancelled）
        if let Some(old) = self.clipboard.take() {
            old.cancelled();
        }
        self.host_clipboard = Some(Arc::new(entries.clone()));
        clip_publish(entries, true);
        self.send_clipboard();
        ddm_log!("[ddm] clipboard paste → 焦点窗口（{len}B）");
        self.clipboard_focus.is_some()
    }

    fn print_dnd_debug(&self, header: &str) {
        /*
        println!("\n{}", header);
        print!("DND: ");
        if self.dnd.is_none() {
            println!("NONE");
            return;
        }
        println!();
        let dnd = self.dnd.as_ref().unwrap();
        println!("\tsource: {:?}", dnd.source);
        println!("\tfocus: {:?}", dnd.focus);
        println!("\tmime: {:?}", dnd.mime);
        println!("\taction: {:?}", dnd.action);
        println!("\tdropped: {:?}", dnd.dropped);
        */
        let _ = header;
    }

    pub fn check_dnd_request(&mut self) -> Option<u32> {
        let dnd = self.dnd.as_mut()?;
        if dnd.request_sent {
            return None;
        }
        dnd.request_sent = true;
        Some(dnd.start_serial)
    }

    /// 为目标 device 建并发送 dnd offer。**v1.6.2 panic=abort 收口**：
    /// device 的 client 暴毙时 client()/create_resource 都会失败——返回
    /// None 让调用方跳过本轮（offer 无意义且不可达），绝不再 unwrap panic。
    fn dnd_send_offer(
        &self,
        source: &WlDataSource,
        device: &WlDataDevice,
        data: &mut WLCDataDeviceData,
    ) -> Option<WlDataOffer> {
        let device_client = device.client()?;

        // Create offer（dnd 恒为 Live：宿主合成只服务 selection/paste 方向）
        let offer_data = WLCDataOfferData {
            source: OfferSource::Live(source.clone()),
            device: device.clone(),
        };
        let offer_data = Arc::new(Mutex::new(offer_data));
        let Ok(offer) = device_client
            .create_resource::<WlDataOffer, WLCDataOffer, WLCState>(
                &self.display_handle,
                device.version(),
                offer_data,
            )
        else {
            // client 在 client() 检查与建资源之间断开（竞态窗）：静默放弃
            return None;
        };
        data.dnd_offer = Some(offer.clone());

        // Send offer to client
        device.data_offer(&offer);
        with_source_data(source, |data| {
            for m in data.mime.iter().cloned() {
                offer.offer(m);
            }
            offer.source_actions(data.actions);
        });

        Some(offer)
    }

    pub fn dnd_motion(
        &mut self,
        mut surface: Option<&WlSurface>,
        x: f64,
        y: f64,
    ) {
        self.print_dnd_debug("dnd motion");

        if self.dnd.is_none() {
            return;
        }
        if self.dnd.as_ref().unwrap().dropped {
            return;
        }

        let client = self.dnd.as_ref().unwrap().client.clone();
        let source = self.dnd.as_ref().unwrap().source.clone();
        let focus = self.dnd.as_ref().unwrap().focus.clone();

        if source.is_none()
            && let Some(s) = surface
        {
            // v1.6.2：surface 的 client 已死 → 等同"不属于 dnd client"，
            // 移出焦点考量（旧版 .unwrap() 在断连竞态下 panic）。
            let foreign_or_dead = match s.client() {
                Some(surface_client) => surface_client != client,
                None => true,
            };
            if foreign_or_dead {
                // Non-source drag and focus is on a different client
                surface = None;
            }
        }

        if surface != focus.as_ref() {
            // Reset the accepted type when moving to different surface
            if let Some(s) = &source {
                s.target(None);
            }
            self.dnd.as_mut().unwrap().mime = None;
        }
        self.dnd.as_mut().unwrap().focus = surface.cloned();

        // Unfocus devices focused on wrong surface
        self.for_all_devices(|device, data| {
            let focus = match &data.dnd_focus {
                Some(s) => s,
                None => return,
            };
            let unfocus = match surface {
                Some(s) => s != focus,
                None => true,
            };
            if unfocus {
                device.leave();
                data.dnd_focus = None;
            }
        });

        let surface = match surface {
            Some(s) => s,
            None => return,
        };

        // Send device enter events
        self.for_all_devices(|device, data| {
            // Already focused
            if data.dnd_focus.is_some() {
                return;
            }

            // Check if client does not own surface
            // v1.6.2：任一 client 已死 → 本拍不 enter（下拍 motion 重试）
            let Some(surface_client) = surface.client() else { return };
            let Some(device_client) = device.client() else { return };
            if surface_client != device_client {
                return;
            }

            let mut offer = None;
            if let Some(ref s) = source {
                offer = self.dnd_send_offer(s, device, data);
                if offer.is_none() {
                    // 建 offer 时 device 的 client 恰好断开：不置焦点，
                    // 下一拍 motion 重入重试
                    return;
                }
            }

            // Make device enter surface
            device.enter(new_serial(), surface, x, y, offer.as_ref());
            data.dnd_focus = Some(surface.clone());
            data.last_dnd_motion = None;
        });

        let time = get_time();
        let pos: (i32, i32) = to_fixed2(x, y);

        // Send device motion events
        self.for_all_devices(|device, data| {
            if data.dnd_focus.is_none() {
                return;
            }
            if data.last_dnd_motion == Some(pos) {
                return;
            }

            device.motion(time, x, y);
            data.last_dnd_motion = Some(pos);
        });
    }

    pub fn dnd_drop(&mut self) {
        self.print_dnd_debug("dnd drop");
        let dnd = match &mut self.dnd {
            Some(d) => d,
            None => return,
        };
        if dnd.dropped {
            return;
        }
        dnd.dropped = true;

        let action = dnd.action;
        if dnd.focus.is_none() || dnd.mime.is_none() || action.is_empty() {
            self.dnd_cancel();
            return;
        }

        if let Some(s) = dnd.source.as_ref() {
            s.action(action);
            s.dnd_drop_performed();
        }

        self.for_all_devices(|device, data| {
            if data.dnd_focus.is_none() {
                return;
            }
            data.dnd_focus = None;
            // v1.6.2：无 offer 的焦点设备（source 为空的拖拽）此前 panic；
            // 没有 offer 就跳过 action 通知，drop/leave 照常。
            if let Some(o) = data.dnd_offer.as_ref() {
                o.action(action);
            }
            device.drop();
            device.leave();
        });

        if self.dnd.as_ref().unwrap().source.is_none() {
            // Immediately destroy dnd when the drag doesn't have a source
            self.dnd = None;
        }
    }

    fn unfocus_devices(&self) {
        self.for_all_devices(|device, data| {
            match data.dnd_focus.take() {
                Some(_) => (),
                None => return,
            };
            device.leave();
        });
    }

    pub fn dnd_cancel(&mut self) {
        self.print_dnd_debug("dnd cancel");
        let dnd = match &self.dnd {
            Some(d) => d,
            None => return,
        };
        self.unfocus_devices();

        if let Some(s) = dnd.source.as_ref() {
            s.cancelled();
        } else {
            // Immediately destroy dnd when the drag doesn't have a source
            self.dnd = None;
        }
    }

    fn for_all_devices<F>(&self, mut f: F)
    where
        F: FnMut(&WlDataDevice, &mut WLCDataDeviceData),
    {
        for device in &self.devices {
            with_device_data(device, |data| f(device, data));
        }
    }
}

impl GlobalDispatch<WlDDM, ()> for WLCState {
    fn bind(
        _state: &mut Self,
        _handle: &DisplayHandle,
        _client: &Client,
        resource: New<WlDDM>,
        _data: &(),
        data_init: &mut DataInit<'_, Self>,
    ) {
        let _ddm: WlDDM = data_init.init(resource, ());
    }
}

impl Dispatch<WlDDM, ()> for WLCState {
    fn request(
        state: &mut Self,
        _client: &Client,
        _ddm: &WlDDM,
        request: wl_ddm::Request,
        _data: &(),
        _disp: &DisplayHandle,
        data_init: &mut DataInit<'_, Self>,
    ) {
        match request {
            wl_ddm::Request::CreateDataSource { id } => {
                let source_data = WLCDataSourceData {
                    usage: SourceUsage::Unused,
                    mime: vec![],
                    actions: DndAction::None,
                };
                let source_data = Arc::new(Mutex::new(source_data));
                let _source = data_init.init(id, source_data.clone());
            }
            wl_ddm::Request::GetDataDevice { id, .. } => {
                let device_data = WLCDataDeviceData {
                    dnd_focus: None,
                    last_dnd_motion: None,
                    dnd_offer: None,
                };
                let device_data = Arc::new(Mutex::new(device_data));
                let device = data_init.init(id, device_data.clone());

                state.data.devices.push(device.clone());

                // A3 审计缺口修复：复制**之后**才连上来的客户端（新开窗
                // 口）此前永远收不到 selection 事件——这里对焦点客户端
                // 立刻补发当前选主（live 或 hosted）。
                let is_focus = device
                    .client()
                    .is_some_and(|c| Some(&c) == state.data.clipboard_focus.as_ref());
                if is_focus {
                    state.data.offer_selection_to(&device);
                }
            }
            _ => unreachable!(),
        }
    }
}

impl Dispatch<WlDataSource, WLCDataSource> for WLCState {
    fn request(
        state: &mut Self,
        _client: &Client,
        source: &WlDataSource,
        request: wl_data_source::Request,
        _data: &WLCDataSource,
        _disp: &DisplayHandle,
        _data_init: &mut DataInit<'_, Self>,
    ) {
        match request {
            wl_data_source::Request::Offer { mime_type } => {
                with_source_data(source, |data| {
                    data.mime.push(mime_type);
                });
            }
            wl_data_source::Request::Destroy => {
                let dnd = match &state.data.dnd {
                    Some(d) => d,
                    None => return,
                };
                if Some(source) == dnd.source.as_ref() {
                    state.data.print_dnd_debug("data source destroy");
                    state.data.unfocus_devices();
                    state.data.dnd = None;
                }
            }
            wl_data_source::Request::SetActions { dnd_actions } => {
                let actions = match dnd_actions.into_result() {
                    Ok(a) => a,
                    Err(_) => return,
                };

                with_source_data(source, |data| {
                    data.actions = actions;
                });

                state.data.for_all_devices(|_device, data| {
                    if data.dnd_offer.is_none() {
                        return;
                    }
                    let offer = data.dnd_offer.as_ref().unwrap();
                    // dnd_offer 恒为 Live 后端（hosted 只出现在 selection offer）
                    let matches_source = with_offer_data(offer, |data| {
                        matches!(&data.source, OfferSource::Live(s) if s == source)
                    });
                    if matches_source {
                        offer.source_actions(actions);
                    }
                });
            }
            _ => unreachable!(),
        }
    }

    fn destroyed(
        state: &mut Self,
        _client: ClientId,
        source: &WlDataSource,
        _data: &WLCDataSource,
    ) {
        if state.data.clipboard.as_ref().is_some_and(|c| c == source) {
            state.data.clipboard = None;
            // A3 审计缺口修复（源死即失）：应用复制后销毁了 data source
            // （切窗/退出），旧实现让已 slurp 的内容直接失踪——现在把
            // 宿主缓存升级为 hosted selection，其他窗口仍可粘贴。
            if state.data.host_clipboard.is_none() {
                if let Some(entries) = clip_app_entries_snapshot() {
                    ddm_log!("[ddm] clipboard source 已亡，缓存续供 hosted offer");
                    state.data.host_clipboard = Some(Arc::new(entries));
                }
            }
            state.data.send_clipboard();
        }
        if let Some(dnd) = &state.data.dnd
            && Some(source) == dnd.source.as_ref()
        {
            state.data.unfocus_devices();
            state.data.dnd = None;
        }
    }
}

impl Dispatch<WlDataDevice, WLCDataDevice> for WLCState {
    fn request(
        state: &mut Self,
        client: &Client,
        device: &WlDataDevice,
        request: wl_data_device::Request,
        _data: &WLCDataDevice,
        _disp: &DisplayHandle,
        _data_init: &mut DataInit<'_, Self>,
    ) {
        match request {
            wl_data_device::Request::StartDrag {
                source,
                serial,
                icon,
                ..
            } => {
                if let Some(ref s) = source {
                    with_source_data(s, |data| {
                        if data.usage != SourceUsage::Unused {
                            device.post_error(
                                wl_data_device::Error::UsedSource,
                                "reused data source",
                            );
                            return;
                        }
                        data.usage = SourceUsage::Drag;
                    });
                }

                state.data.print_dnd_debug("drag start");

                // Cancel if drag is already active
                if state.data.dnd.is_some() {
                    if let Some(s) = source {
                        s.cancelled();
                    }
                    return;
                }

                state.data.dnd = Some(WLCDndEvent {
                    start_serial: serial,
                    request_sent: false,
                    client: client.clone(),
                    source: source.clone(),
                    icon: icon.clone(),
                    focus: None,
                    mime: None,
                    action: DndAction::None,
                    dropped: false,
                });
            }
            wl_data_device::Request::SetSelection { source, serial: _ } => {
                let focus = state.data.clipboard_focus.as_ref();
                if !focus.is_some_and(|c| c == client) {
                    return;
                }

                if let Some(source) = &source {
                    let mime =
                        with_source_data(source, |data| data.mime.clone());

                    // STOP SENDING ME EMPTY CLIPBOARD SELECTIONS WITH THE
                    // SAVE_TARGETS MIME. I HAVE NO CLUE WHAT THAT IS.
                    // WHYYYYYYYY. I blame X11.
                    if mime.iter().any(|m| m == "SAVE_TARGETS") {
                        return;
                    }

                    with_source_data(source, |data| {
                        if data.usage != SourceUsage::Unused {
                            device.post_error(
                                wl_data_device::Error::UsedSource,
                                "reused data source",
                            );
                            return;
                        }
                        data.usage = SourceUsage::Selection;
                    });
                }

                if let Some(old_clipboard) = &state.data.clipboard {
                    old_clipboard.cancelled();
                }
                // 应用重新复制：宿主注入内容让位（否则焦点切换时旧 hosted
                // offer 会盖过新 selection）
                state.data.host_clipboard = None;
                state.data.clipboard = source.clone();
                state.data.send_clipboard();
                // A3 copy 方向：clipboard-manager 语义主动 slurp 文本进宿主
                // 缓存（clipboardPoll 消费）。事件排队，读取在泵线程。
                if let Some(src) = &state.data.clipboard {
                    state.data.slurp_selection(src);
                }
            }
            wl_data_device::Request::Release => {}
            _ => unreachable!(),
        }
    }

    fn destroyed(
        state: &mut Self,
        _client: ClientId,
        device: &WlDataDevice,
        _data: &WLCDataDevice,
    ) {
        state.data.devices.retain(|d| d != device);
    }
}

impl Dispatch<WlDataOffer, WLCDataOffer> for WLCState {
    fn request(
        state: &mut Self,
        _client: &Client,
        offer: &WlDataOffer,
        request: wl_data_offer::Request,
        _data: &WLCDataOffer,
        _disp: &DisplayHandle,
        _data_init: &mut DataInit<'_, Self>,
    ) {
        match request {
            wl_data_offer::Request::Receive { mime_type, fd } => {
                // destination 粘贴方向。两条路（A3）：
                // - Live：直通转发（既有零拷贝路径，destination 的 fd 原样
                //   交给 source 客户端写入）；
                // - Hosted：宿主缓存 → 独立写线程回写 fd（主循环零阻塞；
                //   客户端提前挂断时 write 报错自然终止，fd 随线程关闭）。
                let (backend, ok_mime) = with_offer_data(offer, |data| match &data.source {
                    OfferSource::Live(source) => {
                        let alive = source.is_alive();
                        let mime = if alive {
                            with_source_data(source, |sd| sd.mime.clone())
                        } else {
                            Vec::new()
                        };
                        (OfferSource::Live(source.clone()), alive && mime.contains(&mime_type))
                    }
                    OfferSource::Hosted(entries) => {
                        let hit = entries.iter().any(|(m, _)| m == &mime_type);
                        (OfferSource::Hosted(entries.clone()), hit)
                    }
                });
                if !ok_mime {
                    return;
                }
                match backend {
                    OfferSource::Live(source) => {
                        source.send(mime_type, fd.as_fd());
                    }
                    OfferSource::Hosted(entries) => {
                        let Some((_, bytes)) = entries.iter().find(|(m, _)| m == &mime_type) else {
                            return;
                        };
                        let bytes = bytes.clone();
                        let spawned = std::thread::Builder::new()
                            .name("wc-clip-write".to_string())
                            .spawn(move || {
                                use std::io::Write;
                                let mut f = std::fs::File::from(fd);
                                let _ = f.write_all(&bytes);
                                // drop(f) 关闭 fd → destination 读到 EOF
                            });
                        if spawned.is_err() {
                            ddm_log!("[ddm] clipboard writer spawn failed");
                        }
                    }
                }
            }
            wl_data_offer::Request::Accept { mime_type, .. } => {
                let dnd = match &mut state.data.dnd {
                    Some(d) => d,
                    None => return,
                };
                with_offer_data(offer, |data| {
                    // dnd 协商只对 Live source 有意义（hosted 是合成 selection）
                    let OfferSource::Live(source) = &data.source else {
                        return;
                    };
                    if Some(source) != dnd.source.as_ref() {
                        return;
                    }
                    source.target(mime_type.clone());
                    dnd.mime = mime_type;
                });
            }
            wl_data_offer::Request::Destroy => {
                with_offer_data(offer, |data| {
                    with_device_data(&data.device, |dev| {
                        if dev.dnd_offer.as_ref() == Some(offer) {
                            dev.dnd_offer = None;
                        }
                    });
                });
            }
            wl_data_offer::Request::Finish => {
                // finish 只可能来自 dnd 的 Live offer；hosted selection offer
                // 无后续动作（写入已由 Receive 线程完成）。
                with_offer_data(offer, |data| {
                    if let OfferSource::Live(source) = &data.source {
                        source.dnd_finished();
                    }
                });
            }
            wl_data_offer::Request::SetActions {
                dnd_actions,
                preferred_action,
            } => {
                let dnd_actions = match dnd_actions.into_result() {
                    Ok(a) => a,
                    Err(_) => return,
                };
                let preferred_action = match preferred_action.into_result() {
                    Ok(a) => a,
                    Err(_) => return,
                };

                let source_actions = with_offer_data(offer, |data| {
                    match &data.source {
                        OfferSource::Live(s) => {
                            Some(with_source_data(s, |sdata| sdata.actions))
                        }
                        // hosted 合成 offer 不参与 dnd action 协商
                        OfferSource::Hosted(_) => None,
                    }
                });
                let Some(source_actions) = source_actions else { return };

                let actions = dnd_actions & source_actions;
                let action = if actions.contains(preferred_action)
                    && preferred_action != DndAction::Ask
                {
                    preferred_action
                } else {
                    actions
                        .iter()
                        .find(|a| *a != DndAction::Ask)
                        .unwrap_or(DndAction::None)
                };

                assert!(action.iter().count() <= 1);
                assert_eq!(action.iter().find(|a| *a == DndAction::Ask), None);
                assert!(actions.contains(action));

                let dnd = match state.data.dnd.as_mut() {
                    Some(d) => d,
                    None => return,
                };
                dnd.action = action;

                if dnd.source.is_none() {
                    return;
                }

                offer.action(dnd.action);
                dnd.source.as_ref().unwrap().action(dnd.action);
            }
            _ => unreachable!(),
        }
    }

    fn destroyed(
        _state: &mut Self,
        _client: ClientId,
        _offer: &WlDataOffer,
        _data: &WLCDataOffer,
    ) {
    }
}

#[cfg(test)]
mod clipboard_tests {
    use super::*;

    fn entries(pairs: &[(&str, &[u8])]) -> Vec<(String, Vec<u8>)> {
        pairs.iter().map(|(m, b)| (m.to_string(), b.to_vec())).collect()
    }

    // ── mime 协商 / 选择序列 ──────────────────────────────────────

    #[test]
    fn pick_text_priority_and_case() {
        // charset=utf8 必须赢过泛名（X11 桥常见同时挂五个名）
        let e = entries(&[
            ("STRING", b"latin1?".as_slice()),
            ("TEXT", b"legacy".as_slice()),
            ("text/plain", b"plain".as_slice()),
            ("UTF8_STRING", b"utf8-legacy".as_slice()),
            ("text/plain;charset=utf8", b"best".as_slice()),
        ]);
        assert_eq!(pick_text(&e), Some(b"best".as_slice()));
        // 乱序不影响（按表找，不按 offer 顺序）
        let e2 = entries(&[("text/plain;charset=utf8", b"best".as_slice()), ("STRING", b"x".as_slice())]);
        assert_eq!(pick_text(&e2), Some(b"best".as_slice()));
        // 大小写变体（Chrome 用全小写 charset）
        let e3 = entries(&[("text/plain;Charset=UTF-8", b"mixed".as_slice())]);
        // 该键不在优先级表精确位——按 text/* 泛兜底命中
        assert_eq!(pick_text(&e3), Some(b"mixed".as_slice()));
    }

    #[test]
    fn pick_text_skips_empty_and_prefers_first_text_generic() {
        // 首选 mime 有空值 → 落表内次选；全空表 → None
        let e = entries(&[
            ("text/plain;charset=utf8", b"".as_slice()),
            ("text/plain", b"body".as_slice()),
            ("image/png", b"bin".as_slice()),
        ]);
        assert_eq!(pick_text(&e), Some(b"body".as_slice()));
        assert_eq!(pick_text(&entries(&[("text/plain", b"".as_slice())])), None);
        // 只有泛 text/*：兜底命中；纯图片：不参与文本桥
        assert_eq!(pick_text(&entries(&[("text/html", b"<b>".as_slice())])), Some(b"<b>".as_slice()));
        assert_eq!(pick_text(&entries(&[("image/png", b"bin".as_slice())])), None);
    }

    #[test]
    fn slurp_mime_selection_caps_at_two_and_dedups() {
        // Chrome 类常见全家桶 offer：取前两名（charset 优先），且同值不重
        let mimes: Vec<String> = ["SAVE_TARGETS", "text/plain", "UTF8_STRING", "text/plain;charset=utf8", "image/png"]
            .iter().map(|s| s.to_string()).collect();
        let picked = preferred_text_mimes(&mimes);
        assert_eq!(picked.len(), 2);
        assert_eq!(picked[0], "text/plain;charset=utf8");
        assert_eq!(picked[1], "UTF8_STRING");
        // 只有一个文本 → 只 slurp 一个
        let only: Vec<String> = vec!["text/plain".to_string()];
        assert_eq!(preferred_text_mimes(&only), vec!["text/plain".to_string()]);
        // 无文本 → 空（图片/文件粘贴不进文本桥）
        let img: Vec<String> = vec!["image/png".to_string(), "application/x-ole-storage".to_string()];
        assert!(preferred_text_mimes(&img).is_empty());
        // 泛 text/* 兜底
        let html: Vec<String> = vec!["text/html".to_string()];
        assert_eq!(preferred_text_mimes(&html), vec!["text/html".to_string()]);
    }

    // ── poll 状态机（代际 + 宿主回声抑制）─────────────────────────

    #[test]
    fn poll_state_machine_gen_and_echo() {
        // 新代际应用复制 → 文本透出，位点推进
        let c = HostClipboard {
            generation: 3,
            entries: entries(&[("text/plain;charset=utf8", b"copied".as_slice())]),
            from_host: false,
        };
        let (next, text) = clip_poll_with(&c, 2);
        assert_eq!(text.as_deref(), Some("copied"));
        assert_eq!(next, 3);
        // 无新代际 → None，位点不动
        let (next, text) = clip_poll_with(&c, 3);
        assert_eq!(text, None);
        assert_eq!(next, 3);
        // 宿主注入（from_host）→ 吞掉回声但仍推进位点（防下轮回放旧内容）
        let h = HostClipboard { generation: 4, entries: c.entries.clone(), from_host: true };
        let (next, text) = clip_poll_with(&h, 3);
        assert_eq!(text, None);
        assert_eq!(next, 4);
        // 新内容没有可用文本 mime → 位点照样推进（不卡死后续代际）
        let bin = HostClipboard { generation: 5, entries: entries(&[("image/png", b"x".as_slice())]), from_host: false };
        let (next, text) = clip_poll_with(&bin, 4);
        assert_eq!(text, None);
        assert_eq!(next, 5);
    }

    // ── 泵核心：fd 读取 + 上限 ────────────────────────────────────

    fn drain_pipe(data: &[u8], cap: usize) -> Option<Vec<u8>> {
        let mut fds = [0 as libc::c_int; 2];
        assert_eq!(unsafe { libc::pipe(fds.as_mut_ptr()) }, 0);
        let read_end = unsafe { OwnedFd::from_raw_fd(fds[0]) };
        let mut write_end = std::fs::File::from(unsafe { OwnedFd::from_raw_fd(fds[1]) });
        {
            use std::io::Write;
            write_end.write_all(data).unwrap();
            drop(write_end); // 关闭写端 → EOF
        }
        // 读端不设 NONBLOCK 也安全：数据已在缓冲内，EOF 已知
        slurp_fd(&read_end, cap, std::time::Duration::from_secs(2))
    }

    #[test]
    fn slurp_fd_reads_to_eof() {
        assert_eq!(drain_pipe(b"hello clipboard", 1024).as_deref(), Some(b"hello clipboard".as_slice()));
        assert_eq!(drain_pipe(b"", 1024).as_deref(), Some(b"".as_slice()));
    }

    #[test]
    fn slurp_fd_drops_oversized_entirely() {
        // 2MB 上限语义：超限**整段弃用**（不留半截文本——粘贴半截比粘贴
        // 失败更糟），返回 None → 缓存不更新。
        let big = vec![b'x'; 4096];
        assert_eq!(drain_pipe(&big, 2048), None);
        assert_eq!(drain_pipe(&big, 4096).as_deref(), Some(big.as_slice())); // 恰好等于上限：保留
    }

    #[test]
    fn slurp_fd_times_out_on_silent_source() {
        // 应用不回数据（挂起的 clipboard owner）：泵必须在预算内自终止，
        // 绝不留线程——30ms 预算，写端**不关**（故意持有）。
        let mut fds = [0 as libc::c_int; 2];
        assert_eq!(unsafe { libc::pipe(fds.as_mut_ptr()) }, 0);
        let read_end = unsafe { OwnedFd::from_raw_fd(fds[0]) };
        let keep = unsafe { OwnedFd::from_raw_fd(fds[1]) };
        let t0 = std::time::Instant::now();
        assert_eq!(slurp_fd(&read_end, 1024, std::time::Duration::from_millis(30)), None);
        assert!(t0.elapsed() < std::time::Duration::from_secs(2), "泵未按预算退出");
        drop(keep);
    }

    // ── clip_publish / snapshot 语义（单线程内跑，无并发干扰）─────

    #[test]
    fn hosted_snapshot_only_from_app_copies() {
        // 该用例与 paste/publish 共享进程级静态缓存：只在本测试函数内
        // 顺序操作，断言相对变化而非绝对值。
        let before = CLIPBOARD_CACHE.lock().unwrap().generation;
        clip_publish(entries(&[("text/plain", b"app-copied".as_slice())]), false);
        let g = CLIPBOARD_CACHE.lock().unwrap().generation;
        assert_eq!(g, before + 1);
        assert!(clip_app_entries_snapshot().is_some(), "应用复制的缓存必须可续供");
        clip_publish(entries(&[("text/plain", b"host".as_slice())]), true);
        assert!(clip_app_entries_snapshot().is_none(), "宿主注入内容不得当 app 复制续供");
    }
}
