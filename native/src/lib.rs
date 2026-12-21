use crate::bridge::BridgeState;
use crate::ddm::WLCDataState;
use crate::egl::EGLHelper;
use crate::ime::ImeState;
use crate::output::WLCOutput;
use crate::satellite::SatelliteState;
use crate::seat::WLCSeatState;
use crate::xdg_spec::XDGSpecHelper;
use smithay::{
    backend::allocator::dmabuf::Dmabuf,
    delegate_compositor, delegate_dmabuf, delegate_shm,
    delegate_single_pixel_buffer, delegate_viewporter,
    delegate_xdg_shell,
    reexports::{
        calloop::{self, EventLoop, generic::Generic as GenericEvent},
        wayland_protocols::xdg::shell::server::xdg_toplevel::ResizeEdge,
        wayland_server::{
            self, Display, DisplayHandle, Resource,
            backend::{ClientData, ClientId, DisconnectReason},
            protocol::{
                wl_buffer::WlBuffer, wl_output::WlOutput, wl_seat::WlSeat,
                wl_surface::WlSurface,
            },
        },
    },
    utils::{Serial, Size},
    wayland::{
        buffer::BufferHandler,
        compositor::{
            CompositorClientState, CompositorHandler, CompositorState,
            SurfaceAttributes, with_states,
        },
        dmabuf::{
            DmabufFeedbackBuilder, DmabufGlobal, DmabufHandler, DmabufState,
            ImportNotifier,
        },
        shell::xdg::{
            PopupSurface, PositionerState, ToplevelSurface, XdgShellHandler,
            XdgShellState,
        },
        shm::{ShmHandler, ShmState},
        single_pixel_buffer::SinglePixelBufferState,
        socket::ListeningSocketSource,
        viewporter::ViewporterState,
    },
};
use std::ffi::OsString;
use std::ops::DerefMut;
use std::sync::Arc;
use std::time::Duration;

mod bridge;
mod diagnostic;
mod ddm;
mod desktop_windows;
// Portal/PipeWire 捕获只在 Linux/Android 编译：darwin 上 libc::eventfd 与
// pipewire 不存在，整模块按 target_os 在真实实现与 stub 间二选一
// （bridge.rs/status.rs 调用点因此零改动）。macOS 的捕获在 capture_macos。
#[cfg(any(target_os = "linux", target_os = "android"))]
mod portal_capture;
#[cfg(not(any(target_os = "linux", target_os = "android")))]
#[path = "portal_capture_stub.rs"]
mod portal_capture;
// Windows 窗口/桌面捕获后端。mod 行不做 cfg 门控：portable 核心（帧槽状态机/
// 过滤谓词/wire 编码/stop 幂等机）平台无关且需在 Linux cargo test 下可测，
// 平台实现整体 #[cfg(windows)] 于文件内部门控（无 windows 依赖泄漏到 Linux 构建）。
mod capture_windows;
#[cfg(any(target_os = "linux", target_os = "android"))]
mod audio_capture;
#[cfg(not(any(target_os = "linux", target_os = "android")))]
#[path = "audio_capture_stub.rs"]
mod audio_capture;
// macOS ScreenCaptureKit 捕获后端（纯逻辑区 cfg 无关可单测，FFI 区 macos-only）。
mod capture_macos;
mod egl;
// v0.13.4：ime 和 host_bridge 改为 pub 以让集成测试能 import
// （测试是 waylandcraft/native/tests/ime_integration.rs）。
// 暴露的是内部模块——公共 API 仍由 java_types/bridge 决定。
pub mod host_bridge;
pub mod ime;
mod java_types;
mod status;
mod output;
mod process;
mod satellite;
mod seat;
mod svg;
mod utils;
mod xdg_spec;

pub(crate) struct WaylandCraft<'a> {
    pub state: WLCState,
    pub event_loop: EventLoop<'a, WLCState>,
    pub bridge: BridgeState,
    pub egl: EGLHelper,
    pub xdg: XDGSpecHelper,
    /// 宿主 IME 桥接（dbus-ibus / dbus-fcitx5）。
    /// ⑧：update() 周期重探——缺失/dead/not-ready 时按 next_host_probe
    /// 节流重建（此前注释宣称"断开后由 update() 重建"从未实现，
    /// 导致启动时 IME daemon 未就绪 = 整个会话键盘直通失效、永不恢复）。
    pub host_bridge: Option<crate::host_bridge::HostBridgeHandle>,
    /// ⑧ 下次 host_bridge 重探测时刻（Transient/Unsupported 5s、Ready 死亡也走同一路）
    pub next_host_probe: std::time::Instant,
    /// 启动时间（v0.13.4 status.rs 用）。`Instant` 而非 `SystemTime`——
    /// 状态报告关心"uptime 秒数"，不关心 wall clock。
    pub start_time: std::time::Instant,
    /// A4 诊断：launch→窗口缺席看门狗的下一次巡检时刻（1s 节流）。
    pub next_launch_watch: std::time::Instant,
}

pub struct WLCState {
    pub display_handle: DisplayHandle,
    pub socket: OsString,
    pub satellite: Option<SatelliteState>,
    pub compositor_state: CompositorState,
    pub shm_state: ShmState,
    pub xdg_state: XdgShellState,
    pub viewporter_state: ViewporterState,
    pub single_pixel_buffer_state: SinglePixelBufferState,
    pub dmabuf_state: DmabufState,
    pub requests: WindowRequests,
    pub seat: WLCSeatState,
    /// dmabuf 共享全局；无可用渲染节点时为 None（客户端自动回退 shm 路径）。
    pub dmabuf_global: Option<DmabufGlobal>,
    /// 宿主 IME 桥接（v0.9.45+：让 apply_ti3_outcome / lib.rs::update
    /// 都能访问；之前只在 WaylandCraft 上有，但 Dispatch 路径拿不到）。
    pub host_bridge: Option<crate::host_bridge::HostBridgeHandle>,
    pub ime: ImeState,
    pub data: WLCDataState,
    pub output: WLCOutput,
    /// v1.6.6：全局固定窗口分辨率（Java `setWindowDefaultSize` 下发）。
    /// Some 时新 toplevel 初始 configure 采用该尺寸；None 时由客户端自选初始尺寸。
    pub default_window_size: Option<(i32, i32)>,
}

#[derive(Default)]
pub struct WindowRequests {
    pub minimize: Vec<ToplevelSurface>,
    pub maximize: Vec<ToplevelSurface>,
    pub unmaximize: Vec<ToplevelSurface>,
    pub fullscreen: Vec<ToplevelSurface>,
    pub unfullscreen: Vec<ToplevelSurface>,
    pub move_interactive: Vec<Serial>,
    pub resize_interactive: Vec<(Serial, ResizeEdge)>,
}

impl WLCState {
    /// `egl` 传 None 用于无 GPU 环境（单元测试 / 软件渲染回退）：
    /// 此时跳过 dmabuf 全局，客户端走 shm 缓冲。
    fn new(disp: DisplayHandle, egl: Option<&EGLHelper>) -> Self {
        let compositor_state = CompositorState::new::<WLCState>(&disp);
        let shm_state = ShmState::new::<WLCState>(&disp, vec![]);
        let xdg_state = XdgShellState::new::<WLCState>(&disp);
        let viewporter_state = ViewporterState::new::<WLCState>(&disp);
        let single_pixel_buffer_state =
            SinglePixelBufferState::new::<WLCState>(&disp);

        let mut dmabuf_state = DmabufState::new();
        let dmabuf_global = match egl.and_then(|e| e.get_render_node().ok()) {
            Some(node) => Some(init_dmabuf(&disp, &mut dmabuf_state, egl.unwrap(), &node)),
            None => {
                // 上游 4a6c11a：说明查询失败常见原因，便于用户排查（移植到 fork 的
                // Rust 侧等价路径；上游对应代码在 Java EGLHelper，fork 走 native EGL）
                eprintln!(
                    "[waylandcraft] no usable render node -> dmabuf sharing disabled (shm fallback)"
                );
                eprintln!("[waylandcraft] this usually means you are on a software renderer like llvmpipe or using programs that hook into OpenGL");
                eprintln!("[waylandcraft] make sure to disable or reconfigure things like mangohud, obs-gamecapture or Zink");
                eprintln!("[waylandcraft] for more information, visit the waylandcraft Github and consult the README");
                None
            }
        };

        let seat = WLCSeatState::new();
        seat.create_globals(&disp);

        let mut ime = ImeState::default();
        ime.create_globals(&disp);
        // 内置拼音词库在 init 阶段解析（内嵌零拷贝，µs~ms 级）——不占游戏 tick。
        ime.init_builtin_dict();

        let data = WLCDataState::new(&disp);
        data.create_global();

        let output = WLCOutput::new(&disp);
        output.create_global();

        Self {
            display_handle: disp.clone(),
            socket: OsString::new(),
            satellite: None,
            compositor_state,
            shm_state,
            xdg_state,
            viewporter_state,
            single_pixel_buffer_state,
            dmabuf_state,
            dmabuf_global,
            requests: WindowRequests::default(),
            seat,
            ime,
            data,
            output,
            default_window_size: None,
            host_bridge: None, // WaylandCraft::update() 每帧同步（避免双 owner）
        }
    }
}

fn init_dmabuf(
    disp: &DisplayHandle,
    state: &mut DmabufState,
    egl: &EGLHelper,
    render_node: &smithay::backend::drm::DrmNode,
) -> DmabufGlobal {
    let render_node_id = render_node.dev_id();
    let formats = egl.query_dmabuf_formats();

    let feedback = DmabufFeedbackBuilder::new(render_node_id, formats)
        .build()
        .unwrap();

    state.create_global_with_default_feedback::<WLCState>(disp, &feedback)
}

impl CompositorHandler for WLCState {
    fn compositor_state(&mut self) -> &mut CompositorState {
        &mut self.compositor_state
    }

    fn client_compositor_state<'a>(
        &self,
        client: &'a wayland_server::Client,
    ) -> &'a CompositorClientState {
        &client.get_data::<WLCClient>().unwrap().compositor_state
    }

    fn commit(&mut self, surface: &WlSurface) {
        // v1.4.4 协议保命线（用户实测"窗口第一帧后永不刷新/mapped:0/无图标"
        // 根因修复之一，见 docs 与报告 /tmp/wc-repro/wire-report.md）：
        // wl_surface.frame 回调必须在 commit 时兑现 done——此前 done 只在
        // Java 轮询链尾部的 sendFrame 里发，而 Java 侧一次瞬时异常导致
        // root surface 被 deleteUnvisitedSurfaces 销毁后，sendFrame 永远
        // 不再触及该 surface，Chromium（ozone，dmabuf 池 2-3 槽）首帧后
        // 饿死，窗口永久冻结。协议层存活自此与 Java 显示链解耦：
        // smithay 在 commit 分发时已把 frame 回调并入 current，这里
        // pending/current 两侧都排空（drain 幂等，与 sendFrame 竞速安全）。
        crate::ime::input_popup::on_popup_commit(self, surface);

        with_states(surface, |states| {
            let mut guard = states.cached_state.get::<SurfaceAttributes>();
            let attrs = guard.deref_mut();
            for c in attrs.pending().frame_callbacks.drain(..) {
                c.done(crate::utils::get_time());
            }
            for c in attrs.current().frame_callbacks.drain(..) {
                c.done(crate::utils::get_time());
            }
        });
    }
}

impl BufferHandler for WLCState {
    fn buffer_destroyed(&mut self, _buffer: &WlBuffer) {}
}

impl ShmHandler for WLCState {
    fn shm_state(&self) -> &ShmState {
        &self.shm_state
    }
}

impl DmabufHandler for WLCState {
    fn dmabuf_state(&mut self) -> &mut DmabufState {
        &mut self.dmabuf_state
    }

    fn dmabuf_imported(
        &mut self,
        _global: &DmabufGlobal,
        _dmabuf: Dmabuf,
        notifier: ImportNotifier,
    ) {
        let _ = notifier.successful::<WLCState>();
    }
}

impl XdgShellHandler for WLCState {
    fn xdg_shell_state(&mut self) -> &mut XdgShellState {
        &mut self.xdg_state
    }

    fn new_toplevel(&mut self, surface: ToplevelSurface) {
        // v1.6.6：全局固定窗口分辨率——设置后新窗口以此尺寸初始 configure；
        // 未设置（None）保持旧行为，由客户端自行选择初始尺寸。
        if let Some((w, h)) = self.default_window_size {
            surface.with_pending_state(|state| {
                state.size = Some(Size::new(w, h));
            });
        }
        surface.send_configure();
    }

    fn new_popup(
        &mut self,
        surface: PopupSurface,
        positioner: PositionerState,
    ) {
        surface.with_pending_state(|state| {
            state.geometry = positioner.get_geometry();
            state.positioner = positioner;
        });
        // P1-3: 失败只记日志，不在 handler 路径 panic——该调用链运行在 Java 线程
        // （update→dispatch）上，panic 即便被 JNI 包装层兜成 Java 异常，也会打断
        // 本帧全部 wayland 事件处理，弹窗 configure 仍然丢，且其他调用方未必有兜底。
        if let Err(e) = surface.send_configure() {
            eprintln!("[waylandcraft] popup initial configure failed: {e}");
        }
    }

    fn grab(&mut self, _surface: PopupSurface, _seat: WlSeat, _serial: Serial) {
    }

    fn reposition_request(
        &mut self,
        surface: PopupSurface,
        positioner: PositionerState,
        token: u32,
    ) {
        surface.with_pending_state(|state| {
            state.geometry = positioner.get_geometry();
            state.positioner = positioner;
        });
        surface.send_repositioned(token);
    }

    fn minimize_request(&mut self, surface: ToplevelSurface) {
        self.requests.minimize.push(surface);
    }

    fn maximize_request(&mut self, surface: ToplevelSurface) {
        self.requests.maximize.push(surface);
    }

    fn unmaximize_request(&mut self, surface: ToplevelSurface) {
        self.requests.unmaximize.push(surface);
    }

    fn fullscreen_request(
        &mut self,
        surface: ToplevelSurface,
        _output: Option<WlOutput>,
    ) {
        self.requests.fullscreen.push(surface);
    }

    fn unfullscreen_request(&mut self, surface: ToplevelSurface) {
        self.requests.unfullscreen.push(surface);
    }

    fn move_request(
        &mut self,
        _surface: ToplevelSurface,
        _seat: WlSeat,
        serial: Serial,
    ) {
        self.requests.move_interactive.push(serial);
    }

    fn resize_request(
        &mut self,
        _surface: ToplevelSurface,
        _seat: WlSeat,
        serial: Serial,
        edges: ResizeEdge,
    ) {
        self.requests.resize_interactive.push((serial, edges));
    }
}

pub(crate) struct WLCClient {
    compositor_state: CompositorClientState,
}

impl WLCClient {
    // pub(crate)：ime 集成测试（tests_real）需按生产路径给外部 client
    // 挂同样的 WLCClient 数据（wl_compositor 请求要求该 data 在场）。
    pub(crate) fn new() -> Self {
        Self {
            compositor_state: CompositorClientState::default(),
        }
    }
}

impl ClientData for WLCClient {
    fn initialized(&self, _id: ClientId) {}

    fn disconnected(&self, _id: ClientId, _reason: DisconnectReason) {}
}

pub(crate) fn wlc_init(
    egl: EGLHelper,
    wayland_display: usize,
) -> Result<WaylandCraft<'static>, Box<dyn std::error::Error>> {
    let event_loop: EventLoop<WLCState> = EventLoop::try_new()?;
    let display: Display<WLCState> = Display::new()?;
    let socket = ListeningSocketSource::new_auto()?;

    let mut state = WLCState::new(display.handle(), Some(&egl));
    state.socket = socket.socket_name().to_os_string();

    // 系统桌面输入法穿透：按探测顺序选择宿主后端
    // （wayland-ti3 → dbus-ibus → …）。全部不可用为结构性不支持（不再重试）；
    // 暂时性失败（连接/总线问题）会在 update() 里自动重试。
    let mut ime_ready = false;
    // C 方案：探测宿主 IME daemon（dbus-ibus / dbus-fcitx5）。
    // 启动成功仅记录日志——当前 firefox 通过 GdkIMContext 直通宿主，
    // 不需要 mod 介入。XIM server 上线后 host_bridge 才真正被使用。
    let host_bridge = match crate::host_bridge::probe() {
        crate::host_bridge::BridgeInit::Ready(b) => {
            eprintln!(
                "[waylandcraft][host_bridge] OK -> {} (C 方案 Layer 3)",
                b.name()
            );
            ime_ready = true;
            Some(crate::host_bridge::HostBridgeHandle::new(b))
        }
        crate::host_bridge::BridgeInit::Transient(msg) => {
            eprintln!(
                "[waylandcraft][host_bridge] TRANSIENT: {msg}（无宿主 IME daemon；XIM server 上线后将不可用）"
            );
            None
        }
        crate::host_bridge::BridgeInit::Unsupported(msg) => {
            eprintln!(
                "[waylandcraft][host_bridge] UNSUPPORTED: {msg}（无 ibus/fcitx5 守护进程）"
            );
            None
        }
    };

    // Start xwayland-satellite to provide an X11 display for X11-only apps
    match satellite::start_satellite(&state.socket) {
        Ok(s) => {
            state.satellite = Some(s);
            eprintln!("[waylandcraft] xwayland-satellite started: DISPLAY={}", state.satellite.as_ref().unwrap().get_display());
        }
        Err(e) => eprintln!("[waylandcraft] Failed to start xwayland-satellite! Error: {e}"),
    }

    let ev_handle = event_loop.handle();

    ev_handle
        .insert_source(socket, |stream, _, state| {
            let client = WLCClient::new();
            // v1.6.2 panic=abort 收口：客户端版本/握手被 daemon 拒绝
            // （异常或不兼容的 wayland 客户端连入 socket）时 insert_client
            // 返回 Err——旧版 .unwrap() 直接 panic abort 整个 MC 宿主。
            // 拒绝一个连接不该拖垮合成器：丢弃连接（stream 随作用域关闭）。
            if let Err(e) = state
                .display_handle
                .insert_client(stream, Arc::new(client))
            {
                eprintln!(
                    "[waylandcraft] wayland 客户端接入被拒（版本/握手失败，连接已丢弃）: {e:?}"
                );
                crate::status::note_error("warn", "[lib] insert_client refused");
            }
        })
        .unwrap();

    let display_source = GenericEvent::new(
        display,
        calloop::Interest::READ,
        calloop::Mode::Level,
    );
    ev_handle
        .insert_source(display_source, |_, display_io, state| {
            // v1.6.2：dispatch_clients 在任一连接读写出错（客户端中途暴毙
            // 的 EPIPE/ECANCELED 等）返回 Err——v1.4.4 只收了外层 dispatch，
            // 这个 socket 源回调仍 .unwrap()，panic=abort 即全宿主死。改
            // 2s 节流记录并继续：死连接由 smithay 在后续轮清理（同外层
            // flush_clients 的 if-let-Err 范式，见本文件 tick 路径）。
            if let Err(e) =
                unsafe { display_io.get_mut().dispatch_clients(state) }
            {
                use std::sync::atomic::{AtomicU64, Ordering};
                static LAST_LOG: AtomicU64 = AtomicU64::new(0);
                let now = crate::utils::get_time() as u64;
                if now.saturating_sub(LAST_LOG.load(Ordering::Relaxed)) > 2000 {
                    LAST_LOG.store(now, Ordering::Relaxed);
                    eprintln!(
                        "[waylandcraft] dispatch_clients error: {e}（继续运行；同类日志 2s 节流）"
                    );
                }
                crate::status::note_error("warn", &format!("[lib] dispatch_clients: {e}"));
            }
            Ok(calloop::PostAction::Continue)
        })
        .unwrap();

    let xdg = XDGSpecHelper::init();

    let _ = ime_ready; // 抑制 unused warning；未来 XIM server/im1 global 加回时用

    let instance = WaylandCraft {
        state,
        event_loop,
        bridge: BridgeState::new(),
        egl,
        xdg,
        host_bridge,
        next_host_probe: std::time::Instant::now() + std::time::Duration::from_secs(5),
        start_time: std::time::Instant::now(),
        next_launch_watch: std::time::Instant::now() + std::time::Duration::from_secs(1),
    };
    Ok(instance)
}

impl<'a> WaylandCraft<'a> {
    pub fn update(&mut self) {
        // v0.9.45：把 host_bridge 句柄共享给 state（让 apply_ti3_outcome
        // 也能访问——ti3 enter/leave 时需要给 host_bridge 发 FocusIn/FocusOut）。
        // 用 std::mem::take 避免双 &mut self 借用冲突：
        //   1. 从 self.host_bridge 取出 Option
        //   2. 把它移到 self.state.host_bridge
        //   3. dispatch 期间 dispatch 路径可能调用 apply_ti3_outcome（state borrow）
        //   4. dispatch 完后把它从 state 拿回 self.host_bridge
        // （更干净的做法是用 Rc<RefCell<Option<...>>>——但当前路径已经正确工作）
        let hb = self.host_bridge.take();
        if hb.is_some() {
            self.state.host_bridge = hb;
        }

        // 嵌套合成器更新：嵌套应用通过原生 IME 协议（XIM / im2 / im1）
        // 直接连宿主 IME daemon。mod 不参与 IME 桥接。
        // 待办：实现 XIM server（X11 应用）+ im1 global（ibus-wayland）
        //       + host_bridge 跟 im2 grab / XIM / im1 三路对接

        // host_bridge 每帧 drain 上行事件（commit/preedit/delete/lookup），
        // 灌入 relay → 原子推到 firefox 等嵌套应用的 ti3 text_input。
        if let Some(hb) = &mut self.state.host_bridge {
            for batch in hb.take_up_events_batched() {
                self.state.ime.apply_up_events(batch);
            }
        }

        // v0.14 嵌套 IME daemon：探活/bind 超时/退避/spawn 每帧裁决
        // （5s 退避、10s bind 超时、连续 3 次封顶；决策全走 ime.log ⑥
        // 时间戳行，失败进 error ring）。spawn 双 fork 同步返回，无阻塞。
        // 未拿到 Java 注入的隔离 HOME（settings 未同步）时只会停在
        // Unconfigured——不会有孤儿进程。
        {
            let st = &mut self.state;
            let now = std::time::Instant::now();
            st.ime.nested_tick(now, &st.socket);
            // sync15：热路径仪表推进 + 每 10s 一行聚合 debug 日志
            // （轮询驱动，无定时器；update_rounds 计数即 dispatch 轮次）。
            st.ime.metrics_tick(now);
        }

        // v0.13.6：每帧检查 satellite 是否还活着——死了自动 restart。
        // 这是修复"firefox 30 秒后 crash / cannot open display: :2"的根因：
        // xwayland-satellite panic 死掉后，DISPLAY=:2 永久不可用。restart 让
        // 下一次 /wl launch X11 应用能拿到新的 X server。
        if let Some(sat) = &self.state.satellite {
            if let Err(e) = sat.ensure_alive() {
                // 节流错误不致命——只记一次
                eprintln!("[waylandcraft] satellite ensure_alive: {e}");
                crate::status::note_error("error", &format!("[satellite] ensure_alive failed: {e}"));
            }
        }

        // A4 诊断（1s 节流）：最近 spawn 的收养 pid 至今没有任何 toplevel
        // 客户端进程与它同树 → "窗口没出现"，落一条 WARN（launch 日志 +
        // status error ring）。窗口出现的判定：toplevel 客户端 pid 经
        // SO_PEERCRED 采集（与音频 A1 同源），pid 树关系走 utils。
        let now = std::time::Instant::now();
        if self.next_launch_watch <= now {
            self.next_launch_watch = now + std::time::Duration::from_secs(1);
            let toplevel_pids: Vec<u32> = self
                .bridge
                .toplevels
                .iter()
                .filter_map(|t| {
                    t.wl_surface()
                        .client()
                        .and_then(|c| c.get_credentials(&self.state.display_handle).ok())
                        .map(|creds| creds.pid.max(0) as u32)
                })
                .collect();
            crate::process::launch_watch(&toplevel_pids);
        }

        let state = &mut self.state;
        let event_loop = &mut self.event_loop;
        // P1-3: dispatch/flush 的 IO 错误（客户端暴毙、EAGAIN 等）是 wayland 异步模型
        // 下的合法事件，旧实现 unwrap panic 直接炸掉本 tick（依赖 JNI 包装层兜底才不 abort）。
        // 改为记错误日志并跳过本帧——下一帧 dispatch 会自然感知断连。
        if let Err(e) = event_loop.dispatch(Some(Duration::ZERO), state) {
            eprintln!("[waylandcraft] event loop dispatch error (frame skipped): {e}");
            crate::status::note_error("error", &format!("[dispatch] {e}"));
        }
        if let Err(e) = state.display_handle.flush_clients() {
            eprintln!("[waylandcraft] flush_clients error: {e}");
        }

        // dispatch 后把 host_bridge 取回 self.host_bridge（避免下一帧重复 take）
        self.host_bridge = state.host_bridge.take();

        // ⑧ host_bridge 周期自愈：None（启动时无 daemon）/ dead（fcitx5 单次
        // dbus 错误即永久 dead）/ not-ready（ibus 连接降级）时，每 5s 重探一次。
        // 没有这个路径，用户"先开游戏后开 fcitx5"或 daemon 中途重启都会让
        // 整会话输入法永久失效。probe() 只做 NameHasOwner 级别的总线握手，
        // 5s 节流下主线程成本可忽略；成功后下一帧 update 顶部自动挂回 state。
        let hb_broken = match &self.host_bridge {
            None => true,
            Some(hb) => hb.is_dead() || !hb.is_ready(),
        };
        if hb_broken {
            let now = std::time::Instant::now();
            if self.next_host_probe <= now {
                self.next_host_probe = now + std::time::Duration::from_secs(5);
                match crate::host_bridge::probe() {
                    crate::host_bridge::BridgeInit::Ready(b) => {
                        let name = b.name().to_string();
                        eprintln!(
                            "[waylandcraft][host_bridge] ⑧ re-probe OK -> {name} (auto recovered)"
                        );
                        crate::status::note_error("info", &format!("[host_bridge] recovered -> {name}"));
                        self.host_bridge = Some(crate::host_bridge::HostBridgeHandle::new(b));
                    }
                    crate::host_bridge::BridgeInit::Transient(msg) | crate::host_bridge::BridgeInit::Unsupported(msg) => {
                        // 去重保证同一失败只在 ring 出现一次（note_error 相邻同消息抑制）
                        crate::status::note_error("warn", &format!("[host_bridge] re-probe failed: {msg}"));
                    }
                }
            }
        }
    }
}

delegate_compositor!(WLCState);
delegate_shm!(WLCState);
delegate_xdg_shell!(WLCState);
delegate_viewporter!(WLCState);
delegate_single_pixel_buffer!(WLCState);
delegate_dmabuf!(WLCState);
// v0.13 ti3 server：**自己实现** Dispatch（见 ime/text_input_v3.rs），
// **不**用 `delegate_text_input_manager!`——后者要求 `WLCState: SeatHandler`
// trait bound（smithay 标准 seat 接入），我们的 WLCSeat 是自定义的。
// 自己写 Dispatch 绕过这个限制。
// 不实现 `delegate_input_method_manager!`——v0.13 走 dbus-ibus host_bridge。
