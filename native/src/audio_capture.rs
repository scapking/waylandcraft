// 多人共享音频捕获 —— "只要共享窗口的声音，不是录音的声音"
//
// ── v1.7.0 连法裁决：端口级 pw-link 是 per-app **首选**连法（用户真机取证
// 2026-12-02，logs/2026-12-02-3.log.gz）──────────────────────────────────
// 真机证据链：target.object=<流节点>+AUTOCONNECT 绑定成功、192KB/s 字节流
// 恒定、节点销毁/重绑全部正常——但用户仍听到"录音不是窗口"。唯一能同时
// 解释全部证据的假说：本机 PipeWire router 对 target.object=流节点 的支持
// 退化为**默认 sink monitor**（流确实建了、字节确实流，内容=整机混音）。
// v1.5.5/v1.6.0 的 live 用例只验 bytes>0、从未验内容归属——"绑定成功"一直是
// 假阳性。本次改造两条腿：
//
// ① 连法：窗口 → 进程 PID（Java 侧 SO_PEERCRED / X11 _NET_WM_PID 解析）
//    → 找该 PID 的播放流节点（五级匹配不变）→ 建**裸** capture stream
//    （无 target.object、无 AUTOCONNECT，只有裸 input 端口）→ 等双方 Port
//    global 到齐（registry 实时收录）→ `pw-link <目标 output port> <我方
//    input port>` 端口级直连。pw-link 建的是**定向单边**（fan-out）：
//    应用→sink 的原连线不动、本机照常外放，我们只是旁路分一路——
//    链路内容必为该节点自身，router 没有降级机会。
//    target.object+AUTOCONNECT 降为救援备选：pw-link CLI 不可用（未装
//    pipewire-utils / 执行失败）或 Port 超 PORTS_WAIT_MS 未齐时重建。
//    target.object 同时仍是 monitor 手动通道（kept: unused）唯一连法。
//
// ② 验证：registry 增记 **Link 全局**（link.{output,input}.{node,port}，
//    缺键时经 Port 表反查节点归属）。绑定后确认存在一条"目标节点端口→
//    我方节点端口"的有向 Link = link_verified=yes——进状态 JSON、BOUND
//    INFO 与 brief。救援路径若"字节在流但 Link 表没有目标→我方的边"
//    → 当场 WARN router 改连 sink monitor（内容=整机混音），假阳性在
//    真机日志里直接可见，不再靠 bytes>0 自证。
//
// ── 播放流的 media.class 方向（v1.5.5 反转，live pw-dump 取证 2026-11-30）──
// PipeWire 的流方向命名以**数据流**为参照：应用播放 = 数据从应用"输出"进图，
// 即 media.class "Stream/Output/Audio"；capture（我方录音流/麦克风输入）才是
// "Stream/Input/Audio"。用户机器（PipeWire 1.4.2，pw-dump 实时）：
//   node 82  class=Stream/Output/Audio  node.pid=190(pipewire-pulse)
//            application.process.binary=chrome  client.id→client 83(pid 190)
//            —— Chrome 走 PulseAudio 代理，node/client 都拿不到应用真 pid
//   node 85  class=Stream/Output/Audio  node.pid=None
//            client.id→client 86(pid 195961 = 直连 pw 应用的**真 pid**)
// 注意（v1.5.6 根因补记）：pw-dump 打的是 node/client **info** 全量 props；
// registry global props 稀疏，binary/app_name/node.name 可能只存在于 info
// ——故 info 回调必须完整合并（merge_node_props/merge_client_props），
// 且 name/appname 两级证据分槽（NodeEntry.binary / .app_name）。
//
// ── 本机取证补充（2026-12-02，Debian trixie pipewire 1.4.2-1）──────────
// - paplay **真实播放**节点：class Stream/Output/Audio（与用户机一致，v1.5.5
//   红线成立）、node 直接带**真 pid**（本机 pulse 代理不遮蔽 pid → exact 级
//   直接命中；用户机 Chrome pid=222 被 pipewire-pulse 遮蔽 → 靠 name 级）、
//   binary="pacat"（Debian paplay→pacat 符号链接，comm=paplay≠binary——
//   name 级天然失配，appname 级经 app.name="paplay"∋comm 兜底）。
// - 原生 pw-play：class Stream/Output/Audio、无 node pid/binary，真 pid 只在
//   client info（client 级，v1.5.6 Client bind 修复后本机实测命中）。
// - **pacat 系工具陷阱**：paplay 是 pacat 符号链接，而 pacat 的 `-r` 是
//   **RECORD（录音）不是循环**！`paplay -r FILE` 会把 FILE 当录音输出覆写、
//   且节点是 Stream/Input/Audio 采集流——live 用例曾因此"制造"出一台
//   pulse 播放=Stream/Input 的假象并覆写自己的测试 wav（v1.5.5 之前
//   历史测试的同款隐患）。播放需要长音时：用 30s wav 直播 + 完事 kill，
//   绝不对 paplay 传 -r。
// 37d5e56 起曾把播放流误判为 Stream/Input（语义恰好颠倒，v1.5.4 及以前
// per-app 候选恒 0 —— audio.log "candidates=0 [no playback stream nodes]"），
// 1.4.x 时代听到的"窗口声"其实是 sink monitor。本文件判据以以上取证为准：
// **播放流 := starts_with("Stream/Output")（含 "Audio"）**；"Stream/Input*"
// 是 capture 流（我方自己的流/麦克风），排除。
//
// 等待路径（waiting，用户裁定 2026-11-30）：应用没出声（无 Stream/Output 节点）、
// PID 未知、或直连失败时 → **绝不降级整机 monitor**（"不退避始终窗口，
// 没有声音就是没有声音，不要录音的声音"——推翻 v1.3.0 起的 monitor-fallback
// 默认行为）。进入 mode="waiting"：无 PCM、无捕获流，会话保持存活；watchdog
// 每 ~1s 重扫拓扑（exact → client → tree → name → appname 五级证据分级，
// 见 find_app_stream_tiered；v1.5.6 起 Node/Client info 回调完整合并
// application.process.binary / application.name / node.name——v1.5.5 只合并
// pid、名字证据到达即丢，是 Chrome 场景四级全 miss 的根因），
// 该窗口进程树一出现播放流节点立即绑定，出声即有。monitor 捕获实现代码保留
// （connect_monitor_fallback / watchdog_monitor，kept: unused）但所有自动路径
// 不可达，仅显式手动通道可达（当前 Java 调用面无 /wl audio monitor 子命令）。
//
// 断流自愈：per-app 目标节点会随应用重开流/退出而消失。会话内注册的循环
// timer 定期重验目标节点存在性与 id（应用重开流 id 会变 → 对新 node id 重走
// 端口级绑定，pw-link 尝试/link_verified 计数随新绑定全部重置），并辅以
// "process 回调 ~2s 无字节" 的断流信号；连续失败退回 waiting（不再降级
// monitor，应用重新出声由 waiting 重扫自动绑定，重绑同样走端口级首选）；
// 全部重试有节流 + 指数退避（端口级建链未完成期间按 LINK_POLL_MS≈1s 固定
// 节拍，不参与退避）。
// 注意（本机 PipeWire 1.4 实测）：目标节点消失后 daemon 会把孤儿 capture
// stream 重新路由到默认 sink monitor 并继续全速投递（静音）数据——只看字节流
// 会误判"捕获正常"，所以存在性重验是主判据，0 字节只是辅助信号；内容归属的
// 硬保证是端口级直连 + Link 表有向边验证（v1.7.0，见文件头连法裁决）。
//
// 已知局限：单进程多窗口应用（如 Firefox 多标签）的声音按进程合并 ——
// PipeWire 层面无法细分到窗口，这是粒度极限。
//
// ── 线程模型（hs_err_pid8053 崩溃修复后的单一所有者模型）──────────────
// 崩溃复盘：旧实现里 capture stream / mainloop / listener 的生命周期横跨多个
// 线程——Java stop 线程与 watchdog 线程各自 `pw_main_loop_quit` 后只 sleep
// 150ms 就**在自己线程上 drop pw 对象**，而 mainloop 线程可能仍在
// `pw_main_loop_run` 里引用它们；重连又整套更换 mainloop/context/core。
// hs_err：SIGSEGV@libspa-support.so+0x7030（循环 source 迭代解引用一个已被
// 字符串数据覆写的指针——典型 use-after-free），崩溃线程 "native thread"。
//
// 新模型铁律：**capture 会话的所有 pw 对象只存在于 owner 线程**
// （"wc-audio-main"），只在该线程创建/操作/销毁：
//   - owner 线程跑 pw_main_loop_run；MainLoop/Context/Core/Registry/
//     Node proxies/Stream/StreamListener 全部由它持有；收到 Quit 先
//     mainloop.quit()，run 返回后在本线程按 依赖反向 释放（stream listener →
//     stream → registry listener → registry → core → context）。
//     任何 pw 对象都不进入跨线程共享状态。
//   - 外部线程（Java JNI / 测试）与 owner 的通信只有两条线程安全通道：
//     mpsc 命令队列 + eventfd 唤醒（owner 用 pw_loop add_io 注册读端；
//     Java 只 write 计数 + send 命令，永不调用 pw）。
//   - watchdog / 重连 / 降级 / 升级 = owner 线程上 pw_loop add_timer 注册的
//     周期回调（500ms tick），在循环线程内直接执行——不存在跨线程 pw 调用。
//   - 拓扑（node → pid/class/name）由会话内**常驻 Registry 监听**实时维护
//     （global / global_remove / core.done），不再"另起一条 pw 连接做枚举"
//     （旧 watchdog 每轮新建 mainloop+context+core 同样是跨线程抖动源）。
//   - stop：Java 置 active=false → 发 Quit → 唤醒 → join owner 线程。
//     join 返回即 owner 线程已完成全部 pw 对象释放——不存在旧实现
//     "sleep(150ms) 赌线程已退出"的竞态。
//   - start/stop 全程被 SESSION_LIFECYCLE 互斥量串行化：任意时刻最多一个
//     owner 线程活着，两个会话不可能并存。
//   - poll 的 pcm 交换经 Mutex 原子完成；共享状态里只有纯数据（Vec<u8> +
//     数值/字符串，PCM 带 PCM_BUFFER_CAP_BYTES 环形上限防 poll 停摆 OOM），
//     Send+Sync 由类型系统保证（静态测试断言）。
//
// `enumerate_topology`（独立连接、调用线程自持自放 + quit 回执 join）仅供
// 测试/诊断使用，不参与捕获会话生命周期。

use std::cell::{Cell, RefCell};
use std::collections::HashMap;
use std::os::fd::{AsRawFd, FromRawFd, OwnedFd, RawFd};
use std::rc::Rc;
use std::sync::mpsc::{self, Receiver, Sender};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use pipewire as pw;

/// [audio] 日志宏（**分级=里程碑/失败行**：start/stop 结果、stage 1-4
/// 摘要、FALLBACK、watchdog 状态迁移与失败——任何档位都写。分级表见
/// docs/LOGGING.md）。同时写 stderr 和 audio 日志文件（bridge::audio_log_write）。
macro_rules! audio_log {
    ($($arg:tt)*) => {
        crate::bridge::audio_log_write(&format!($($arg)*))
    };
}

/// [audio] 细节级日志（poll 周期行：watchdog round、capture ongoing
/// 计数、拓扑逐节点 dump）：发布档在判定处短路——不 format、不写。
macro_rules! audio_log_v {
    ($($arg:tt)*) => {{
        if $crate::bridge::verbose_logging() {
            $crate::bridge::audio_log_write(&format!($($arg)*));
        }
    }};
}

/// 全局捕获会话（native 侧单例，一次只允许一个音频捕获会话）。
/// 只在 SESSION_LIFECYCLE 锁内替换；其中没有任何 pw 对象。
static AUDIO_CAPTURE: Mutex<Option<Arc<RunningSession>>> = Mutex::new(None);

/// start/stop 串行化：保证"同一时刻至多一个 owner 线程"，并且 stop 的 join
/// 与下一个 start 的 spawn 之间不会交错（旧实现此处靠 sleep 150ms 兜底）。
static SESSION_LIFECYCLE: Mutex<()> = Mutex::new(());

/// owner 线程名（hs_err 线程列表 / ps 定位用）。
const SESSION_THREAD_NAME: &str = "wc-audio-main";

/// 捕获模式（对外字符串见 `CaptureMode::as_str`，Java/UI 按此透出）。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum CaptureMode {
    /// 直连共享窗口应用自身的播放流节点（"窗口的声音"）
    PerApp,
    /// 整机默认 sink monitor 捕获。
    /// kept: unused per user ruling 2026-11-30——自动路径全部改走 Waiting，
    /// 本模式仅显式手动入口可达（当前无：/wl audio 只有 status 子命令）。
    MonitorFallback,
    /// 窗口应用播放流尚未出现（没出声 / pid 未知 / 直连竞态失败）：
    /// 无 PCM、无捕获流、会话存活，watchdog 按 WAIT_SCAN_MS 节拍重扫拓扑，
    /// 节点一出现即绑定 per-app。绝不退避整机录音（用户裁定）。
    Waiting,
}

impl CaptureMode {
    pub fn as_str(self) -> &'static str {
        match self {
            CaptureMode::PerApp => "per-app",
            CaptureMode::MonitorFallback => "monitor-fallback",
            CaptureMode::Waiting => "waiting",
        }
    }
}

/// capture 流的建链方式（v1.7.0，见文件头连法裁决）。per-app 一律先走
/// PortLink；target.object 只剩两处可达：pw-link 救援降级 + monitor 手动通道。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum BindVia {
    /// 裸 input 流（无 target.object、无 AUTOCONNECT）+ watchdog 里
    /// `pw-link 目标output端口 我方input端口` 端口级直连。内容必为目标节点
    /// 自身（fan-out，应用→sink 原连线不动）。
    PortLink,
    /// target.object=<node id>+AUTOCONNECT（v1.6.0 及以前的主路径，v1.7.0 降为
    /// 救援/monitor 连法——router 可能把它退化为 sink monitor 直连，内容归属
    /// 必须由 Link 表验证，不可默认信任）。
    TargetObject,
}

// ── watchdog 时序常量 ─────────────────────────────────────────────
/// process 回调持续无数据超过该时长 → 判定断流，触发重验
const STALL_MS: u64 = 2000;
/// 相邻两次断流检查的最小间隔（节流）
const CHECK_THROTTLE_MS: u64 = 1500;
/// per-app 模式下"目标节点存在性"定期重验周期（数据正常时也用，见 watchdog 注释）
const REVALIDATE_MS: u64 = 2000;
/// 断流但目标节点仍在（应用只是静音）时的退避上限，避免长时间静音下高频轮询
const MAX_BACKOFF_MS: u64 = 15_000;
/// monitor-fallback 下尝试升级回 per-app 的周期。
/// kept: unused per user ruling 2026-11-30——仅手动 monitor 通道可达时使用
const PROMOTION_MS: u64 = 5_000;
/// per-app 连续失败达到该次数 → 退回 waiting（不再降级整机 monitor）
const MAX_RECONNECT_FAILURES: u32 = 3;
/// waiting 态重扫拓扑的节拍（~1s：应用一出声即绑，无节点时每拍只在
/// verbose 档落一行候选摘要，默认档静默）
const WAIT_SCAN_MS: u64 = 1_000;
// ── v1.7.0 端口级首选连法时序 ─────────────────────────────────────
/// 裸流建立后等待双方 Port global 到齐（目标 output 端口 + 我方 input 端口）
/// 的上限：超时说明端口枚举异常（daemon/版本问题）→ target.object+AUTOCONNECT
/// 救援重建（见 perapp_link_round / BindVia）。
const PORTS_WAIT_MS: u64 = 6_000;
/// per-app 链路未验证完成（等端口 / 等 Link 全局）期间的 watchdog 节拍——
/// 建链动作与验证必须及时到达，不参与 stalled 指数退避。
const LINK_POLL_MS: u64 = 1_000;
/// 救援路径（target.object）改连嫌疑观察窗：出字节持续超过该窗、Link 表仍无
/// "目标→我方" 有向边 → WARN 一次（router 退化 sink monitor 假说的现场直证）。
const REROUTE_WARN_MS: u64 = 3_000;
/// 循环 timer 轮询周期（原 watchdog 线程的 500ms sleep 步长，行为一致）
const TICK_MS: u64 = 500;
/// start 后等待 registry 初始同步（core.done）的上限；超时用现有拓扑尽力开始
const START_SYNC_BUDGET_MS: u64 = 1500;
/// start 等 owner 线程就绪（boot）的上限
const BOOT_BUDGET_MS: u64 = 10_000;
/// start 等连接结果回执的上限（>= START_SYNC_BUDGET + pw 操作余量）
const START_ACK_BUDGET_MS: u64 = 15_000;
/// stop join owner 线程的兜底上限（正常 <50ms；超时说明 pw daemon stall，
/// 记录后放弃等待——即便超时也不存在跨线程 pw 操作：对象仍由 owner 线程
/// 自行释放，外部线程只是不再等它）。
const STOP_JOIN_BUDGET_MS: u64 = 10_000;

/// 单流 PCM 缓冲上限（字节）。process 回调只 append，消费靠 Java poll 取走；
/// 若 poll 停摆（GC 长暂停 / 渲染卡顿 / 断线），缓冲原本会无限增长直到 OOM。
/// 依据：48kHz × 2ch × 16bit(S16LE) = 192,000 B/s，2 秒 PCM 仅 ~384KB；Java
/// 正常 poll 间隔为亚秒级（渲染循环每帧取走一次）。取 8MB ≈ 43s 音频余量，
/// 即把最坏情形（poll 彻底停摆）的内存上界钉死在单流 8MB，超限丢最旧保最新。
const PCM_BUFFER_CAP_BYTES: usize = 8 * 1024 * 1024;

/// 跨线程共享的捕获状态：累积 PCM 缓冲 + 诊断字段。
/// **只允许线程安全纯数据**——历史上 `_stream/_mainloop/_listener` 字段 +
/// `unsafe impl Send` 就是本次崩溃的载体（pw 对象被 move 进 state 后由任意
/// 调 stop/重连的线程销毁）。本类型 Send+Sync 由静态测试
/// `shared_state_is_send_sync_by_construction` 把关。
pub struct AudioCaptureState {
    pub pcm: Vec<u8>,
    pub sample_rate: u32,
    pub channels: u32,
    pub active: bool,
    /// 诊断计数：process 回调触发次数 / 累计捕获字节
    pub capture_events: u64,
    pub total_bytes: u64,
    /// PCM 环形上限触发后从最旧端丢弃的累计字节数（透出状态 JSON
    /// pcm_overflow_drops，供 /wl audio status 观察 poll 停摆丢数据）。
    pub pcm_overflow_drops: u64,
    /// "溢出丢数据"只播报一次，防 poll 长时间停摆时日志刷屏
    /// （poll 取空缓冲后复位 → 下一次溢出事件再报一行）。同 silence_logged 模式。
    pub pcm_overflow_logged: bool,
    /// 全链路状态（JSON 字符串，供 Java audioCaptureStatus 查询）
    pub pid: u32,
    /// 当前捕获模式与目标（per-app: 应用播放流节点；monitor: sink 节点；
    /// waiting: 无目标）
    pub mode: CaptureMode,
    pub target_node: u32,
    pub target_name: String,
    /// mode=monitor-fallback 时记录降级原因；mode=waiting 时记录进入等待的
    /// 原因（键名保留 fallback_reason 兼容既有状态解析/测试）
    pub fallback_reason: Option<String>,
    /// 会话创建时刻（绑定成功 INFO 的"等待时长"基准）
    pub start_at: Instant,
    /// 进入 waiting 的时刻（绑定 INFO 用它报本段等待时长；绑定后置 None）
    pub waiting_since: Option<Instant>,
    /// waiting 每轮候选扫描摘要（默认档也透出到状态 JSON/Java getStatusSummary：
    /// 目标 pid/comm、候选节点数与前几条、命中级别/不命中原因）
    pub last_scan: Option<String>,
    /// 最近一次 per-app 绑定所用的匹配级别
    /// （exact/client/tree/name/appname，诊断用，状态 JSON bind_level 透出）
    pub bind_level: Option<String>,
    /// 最近一次绑定成功的时刻（端口级建链窗口 PORTS_WAIT_MS 基准）
    pub bound_at: Instant,
    /// 端口级主连法：已对哪个目标节点执行过 pw-link CLI（防同节点反复 CLI；
    /// 重绑/换节点由 connect_capture 重置为 0）
    pub pwlink_tried_node: u32,
    /// 本次绑定时的 capture_events 基线（重连后旧字节不算本轮数据）
    pub bind_events: u64,
    /// 实际生效的连接方式（v1.7.0 语义）：None=端口级建链进行中（pw-link 待
    /// 执行/Link 全局未到齐）；Some("pw-link")=端口级直连且 Link 表验证通过
    /// （内容必为目标节点）；Some("target.object")=救援/monitor 路径
    /// （router 建链，内容归属看 link_verified，不可默认信任）。
    pub link_method: Option<String>,
    /// Link 全局表确认存在"目标节点端口→我方节点端口"的有向边（内容归属
    /// 硬证据；进状态 JSON link_verified 与 BOUND/LINK INFO）。
    /// 每次（重）绑定重置为 no，由 perapp_link_round 验证后置 yes。
    pub link_verified: bool,
    /// 当前 capture 流是按 target.object+AUTOCONNECT 建立的（BindVia 救援/
    /// monitor 路径）。端口级主路径为 false。
    pub via_target_object: bool,
    /// 救援路径"字节在流但 Link 表无目标→我方边"的 WARN 只播报一次
    /// （防刷屏；重绑重置）。
    pub monitor_reroute_warned: bool,
    /// watchdog 依据：最后一次 process 回调拿到 >0 字节的时刻 / 下次检查时刻
    pub last_data_at: Instant,
    pub next_check_at: Instant,
    pub check_backoff: Duration,
    /// per-app 重连连续失败计数 / 历史重连次数 / 是否禁止再升级回 per-app
    pub reconnect_failures: u32,
    pub total_reconnects: u64,
    pub promotion_disabled: bool,
    pub last_promotion_at: Instant,
    /// "节点还在但无数据（应用静音）"只播报一次，防刷屏
    pub silence_logged: bool,
    /// 兼容旧字段：最近一次 monitor 捕获使用的 sink（per-app 时为 0/""）
    pub sink_node: u32,
    pub sink_name: String,
    pub stream_node: u32,
    pub linked: bool,
    pub last_error: Option<String>,
}

/// 计算为维持 PCM 环形上限（cap）需从缓冲**最旧端**丢弃的字节数。
/// 纯函数，便于单测：
/// - `Some(0)`：未溢出，整块追加；
/// - `Some(n)`：先从头部丢 n 字节再追加 incoming（append 后 len 恒 <= cap）；
/// - `None`：单块 incoming 本身 >= cap（正常 PipeWire quantum 不可能，
///   防御分支）——整块丢弃不追加，保持缓冲长度不变式。
fn pcm_ring_drop_for(buffered: usize, incoming: usize, cap: usize) -> Option<usize> {
    if incoming >= cap {
        return None;
    }
    Some((buffered + incoming).saturating_sub(cap))
}

impl AudioCaptureState {
    fn new(pid: u32) -> Self {
        let now = Instant::now();
        Self {
            pcm: Vec::new(),
            sample_rate: 48000,
            channels: 2,
            active: true,
            capture_events: 0,
            total_bytes: 0,
            pcm_overflow_drops: 0,
            pcm_overflow_logged: false,
            pid,
            mode: CaptureMode::Waiting,
            target_node: 0,
            target_name: String::new(),
            fallback_reason: None,
            start_at: now,
            waiting_since: None,
            last_scan: None,
            bind_level: None,
            bound_at: now,
            pwlink_tried_node: 0,
            bind_events: 0,
            link_method: None,
            link_verified: false,
            via_target_object: false,
            monitor_reroute_warned: false,
            last_data_at: now,
            next_check_at: now + Duration::from_millis(STALL_MS),
            check_backoff: Duration::from_millis(CHECK_THROTTLE_MS),
            reconnect_failures: 0,
            total_reconnects: 0,
            promotion_disabled: false,
            last_promotion_at: now,
            silence_logged: false,
            sink_node: 0,
            sink_name: String::new(),
            stream_node: 0,
            linked: false,
            last_error: None,
        }
    }

    /// process 回调的字节入口：追加 PCM 并维护环形上限（超限丢最旧保最新）。
    /// 返回本次丢弃的字节数（0 = 未溢出）。**调用方必须已持有 shared 锁**
    /// （owner 线程 process 回调 / 测试）——缓冲操作全部在锁内完成，
    /// 不引入任何跨线程 pw/缓冲访问（v1.3.0-sync7 单 owner 线程模型不变）。
    fn push_pcm(&mut self, src: &[u8]) -> u64 {
        match pcm_ring_drop_for(self.pcm.len(), src.len(), PCM_BUFFER_CAP_BYTES) {
            Some(0) => {
                self.pcm.extend_from_slice(src);
                0
            }
            Some(n) => {
                self.pcm.drain(..n);
                self.pcm.extend_from_slice(src);
                let dropped = n as u64;
                self.pcm_overflow_drops += dropped;
                dropped
            }
            // 防御分支：单块 >= 上限，整块丢弃不追加（缓冲长度不变式保持）
            None => {
                let dropped = src.len() as u64;
                self.pcm_overflow_drops += dropped;
                dropped
            }
        }
    }
}

// ── 线程安全命令通道 ──────────────────────────────────────────────

/// 投递给 owner 线程的命令（只在 owner 线程的循环回调里被消费）。
enum Command {
    /// 启动捕获：pid + 结果回执（owner 线程 send，start 调用方 recv）
    Start(u32, Sender<Result<(), String>>),
    /// 停止并退出 owner 线程
    Quit,
}

/// 已启动会话的线程安全句柄（存在 AUDIO_CAPTURE 全局里；不含 pw 对象）。
struct RunningSession {
    shared: Arc<Mutex<AudioCaptureState>>,
    cmd_tx: Sender<Command>,
    /// eventfd 写端 dup（与 owner 线程注册进 pw_loop 的读端同一 open file
    /// description）。写计数器唤醒循环——外部线程唯一允许的"触 pw"动作。
    wake_tx: OwnedFd,
    join: Mutex<Option<std::thread::JoinHandle<()>>>,
}

impl RunningSession {
    fn wake(&self) {
        let one: [u8; 8] = 1u64.to_ne_bytes();
        // eventfd write：单写者计数递增；读端在循环线程 drain。
        let _ = unsafe { libc::write(self.wake_tx.as_raw_fd(), one.as_ptr().cast(), 8) };
    }
}

/// owner 线程注册进 pw_loop 的唤醒 fd（读端；回调里把计数读干）。
struct WakeFd(OwnedFd);

impl AsRawFd for WakeFd {
    fn as_raw_fd(&self) -> RawFd {
        self.0.as_raw_fd()
    }
}

/// 读干 eventfd 计数（EAGAIN 即止）。
fn drain_wake(fd: RawFd) {
    let mut buf = [0u8; 8];
    loop {
        let n = unsafe { libc::read(fd, buf.as_mut_ptr().cast(), 8) };
        if n <= 0 {
            break;
        }
    }
}

/// 创建 eventfd（NONBLOCK|CLOEXEC）。
fn make_wake_eventfd() -> Result<OwnedFd, String> {
    let fd = unsafe { libc::eventfd(0, libc::EFD_CLOEXEC | libc::EFD_NONBLOCK) };
    if fd < 0 {
        return Err(format!("eventfd: {}", std::io::Error::last_os_error()));
    }
    Ok(unsafe { OwnedFd::from_raw_fd(fd) })
}

fn dup_fd(fd: &OwnedFd) -> Result<OwnedFd, String> {
    fd.try_clone().map_err(|e| format!("eventfd clone: {}", e))
}

// ── 拓扑（owner 线程常驻 registry 实时维护） ──────────────────────

/// PipeWire 拓扑快照（registry global 事件实时维护，owner 线程独占）。
///
/// v1.5.5 起除 Node 外还收录 Client 与 Port 两类 global；v1.5.6（本次）
/// 关键修复：**证据在 info 回调完整合并，且分槽存放**——旧实现把
/// `application.process.binary ||| application.name` 混装进一个 proc_name 槽、
/// node info 回调又"没有 pid 就 return"把 binary/name 全部丢弃，导致
/// live 节点证据槽恒空、name 级恒 miss（logs/2026-11-30-4.log 取证）。
#[derive(Debug, Clone, PartialEq, Eq)]
struct NodeEntry {
    /// media.class（"Stream/Output/Audio" 等）
    media_class: String,
    /// application.process.id；PipeWire≥1.0 global props 稀疏，主要靠 node
    /// info 合并（0=未收录）
    pid: u32,
    /// node.name（pw-dump 证据：Chrome 的 node.name="Google Chrome"——
    /// v1.5.5 head 里显示的正是它，而当时四元组证据槽实际为空）
    name: String,
    /// application.process.binary —— **name 级唯一强证据槽**，与 app_name
    /// 分开存放；到达即覆盖（强证据），绝不接受弱证据灌入
    binary: String,
    /// application.name —— appname 最弱级唯一数据源（"Google Chrome"）
    app_name: String,
    /// client.id（指向 Client global；client 级匹配的连接者）
    client_id: u32,
}

impl Default for NodeEntry {
    fn default() -> Self {
        Self {
            media_class: String::new(),
            pid: 0,
            name: String::new(),
            binary: String::new(),
            app_name: String::new(),
            client_id: 0,
        }
    }
}

/// Client global 条目。Node 的 `client.id` 指向它：直连 pw 的应用（pw-dump
/// 证据 node 85）node props 没有 node.pid，真 pid 在 client 86 的
/// `application.process.id`——client 级匹配的数据源。pulse 代理应用的
/// client pid = pipewire-pulse（证据 node 82 → client 83 pid=190），
/// client 级自然落空、由 name 级接住（Chrome: binary=chrome ↔ comm=chrome）。
/// v1.5.6：与 Node 同款教训——Client global props 同样稀疏，需 bind
/// Client proxy 由 info 回调合并；binary 收录用于 verbose 取证
/// （区分"真代理 pid"与"直连漏 pid"），不参与匹配判据。
#[derive(Debug, Clone, PartialEq, Eq, Default)]
struct ClientEntry {
    /// application.process.id（0=未收录）
    pid: u32,
    /// application.process.binary（空=未收录）
    binary: String,
}

/// Link 全局条目：有向边 output_node.output_port → input_node.input_port
/// （v1.7.0 内容归属验证的数据源）。Link global props 即带
/// link.{output,input}.{node,port} 四键（pw-dump 同源，无需 info proxy）；
/// 个别键缺席时由 directed_link_present 经 ports 表反查节点归属兜底。
/// target.object 若被 router 退化成 sink monitor 直连，表里的边是
/// sink→我方——"目标→我方"有向检查立刻识破（link_verified=no 维持诚实）。
#[derive(Debug, Clone, PartialEq, Eq, Default)]
struct LinkEntry {
    output_node: u32,
    output_port: u32,
    input_node: u32,
    input_port: u32,
}

#[derive(Default, Clone)]
struct PwTopology {
    pub nodes: HashMap<u32, NodeEntry>,
    pub clients: HashMap<u32, ClientEntry>,
    /// port global id -> (owner node global id, is_output_port)：pw-link
    /// 端口级直连的端口枚举源（证据：pw-dump 的 port props 有 node.id 与
    /// port.direction，global 阶段即可靠收录，无需 info）。
    pub ports: HashMap<u32, (u32, bool)>,
    /// link global id -> 有向边两端（Link 全局收录，v1.7.0 link_verified 判据）
    pub links: HashMap<u32, LinkEntry>,
}

/// Link global props → LinkEntry（会话与测试枚举共用，四键同源）。
fn link_entry_from_props(props: Option<&pw::spa::utils::dict::DictRef>) -> LinkEntry {
    LinkEntry {
        output_node: prop_u32(props, "link.output.node"),
        output_port: prop_u32(props, "link.output.port"),
        input_node: prop_u32(props, "link.input.node"),
        input_port: prop_u32(props, "link.input.port"),
    }
}

/// 节点证据合并（global 回调与 node info 回调共用，v1.5.6 根因修复核心）。
/// get 抽象成键查找闭包：global/info 两侧都是 DictRef，测试侧是 HashMap，
/// 纯函数可单测。合并规则（证据分层，见 MatchLevel）：
/// - **只写非空值**——已拿到的证据永不被空值覆盖；
/// - `application.process.binary` 到达即覆盖 binary 槽（强证据优先；旧版
///   binary|||name 混装时，弱值先到会永久占槽）；
/// - `application.name` 只填 app_name 空槽（弱证据，不反复改写）；
/// - `node.name` / pid / client.id / media.class 只填空槽（先到先得）。
fn merge_node_props<'d, G>(entry: &mut NodeEntry, get: G)
where
    G: Fn(&str) -> Option<&'d str>,
{
    if entry.pid == 0 {
        if let Some(pid) = get("application.process.id").and_then(|v| v.parse::<u32>().ok()) {
            entry.pid = pid;
        }
    }
    if let Some(v) = get("application.process.binary").filter(|v| !v.is_empty()) {
        entry.binary = v.to_string();
    }
    if entry.app_name.is_empty() {
        if let Some(v) = get("application.name").filter(|v| !v.is_empty()) {
            entry.app_name = v.to_string();
        }
    }
    if entry.name.is_empty() {
        if let Some(v) = get("node.name").filter(|v| !v.is_empty()) {
            entry.name = v.to_string();
        }
    }
    if entry.client_id == 0 {
        if let Some(v) = get("client.id").and_then(|v| v.parse::<u32>().ok()) {
            entry.client_id = v;
        }
    }
    if entry.media_class.is_empty() {
        if let Some(v) = get("media.class").filter(|v| !v.is_empty()) {
            entry.media_class = v.to_string();
        }
    }
}

/// Client 证据合并（Client global 回调 + Client info 回调共用），规则与
/// merge_node_props 一致：只写非空、已收录不被空值覆盖。
fn merge_client_props<'d, G>(entry: &mut ClientEntry, get: G)
where
    G: Fn(&str) -> Option<&'d str>,
{
    if entry.pid == 0 {
        if let Some(pid) = get("application.process.id").and_then(|v| v.parse::<u32>().ok()) {
            entry.pid = pid;
        }
    }
    if entry.binary.is_empty() {
        if let Some(v) = get("application.process.binary").filter(|v| !v.is_empty()) {
            entry.binary = v.to_string();
        }
    }
}

/// 从一组 registry props 里读 u32（读不到/解析失败 → 0）。
fn prop_u32(props: Option<&pw::spa::utils::dict::DictRef>, key: &str) -> u32 {
    props
        .and_then(|p| p.get(key))
        .and_then(|s| s.parse::<u32>().ok())
        .unwrap_or(0)
}

/// port global props → 是否"输出端口"（port.direction == "out"）。
fn port_is_output(props: Option<&pw::spa::utils::dict::DictRef>) -> bool {
    props
        .and_then(|p| p.get("port.direction"))
        .map(|d| d == "out")
        .unwrap_or(false)
}

/// 该节点的 props 值得我们 bind 成 Node proxy 去取全量 info（含 app pid）。
/// 只 bind 音频相关 node，省得给 Video/Midi/Port 建 proxy。
fn node_worth_binding(media_class: &str) -> bool {
    media_class.contains("Audio") || media_class.contains("Stream")
}

/// 拓扑 + 已 bind 的 Node proxies。**与 Session 分开**放独立 Rc<RefCell>：
/// registry 事件回调只碰这个 cell，begin/connect 流程只碰 Session——避免
/// pw 事件上下文与重连流程互踩 RefCell 借用。
#[derive(Default)]
struct TopoState {
    topo: PwTopology,
    bound: HashMap<u32, (Box<dyn pw::proxy::ProxyT>, Box<dyn pw::proxy::Listener>)>,
}

/// owner 线程内部会话状态——**全部 pw 对象只在这里出现、只在这个线程访问**。
struct Session {
    shared: Arc<Mutex<AudioCaptureState>>,
    cmd_rx: Receiver<Command>,
    /// 写端 dup（owner 线程自唤醒用：core.done 回调只置 flag + 写 eventfd，
    /// 把"开始捕获"排到 io 回调统一处理，不在 pw 事件上下文里做重操作）。
    wake_self_fd: RawFd,
    _wake_self_keep: OwnedFd,
    /// registry 初始同步标志（core.done 事件置位；Rc<Cell> 让 done 闭包不必
    /// 借用 Session）。
    synced_flag: Rc<Cell<bool>>,
    _context: Option<pw::context::Context>,
    core: Option<pw::core::Core>,
    registry: Option<Rc<pw::registry::Registry>>,
    _registry_listener: Option<pw::registry::Listener>,
    _core_listener: Option<pw::core::Listener>,
    /// capture 会话对象（重连 = 在本线程 drop 旧的再建新的，复用 core）
    cap_stream: Option<pw::stream::Stream>,
    cap_listener: Option<pw::stream::StreamListener<()>>,
    pending_start: Option<(u32, Sender<Result<(), String>>, Instant)>,
    quit: bool,
}

// ── owner 线程主体 ────────────────────────────────────────────────

/// owner 线程主体：pw 对象在这里创建、在这里销毁；外部世界只有
/// cmd_rx + eventfd + shared 状态。
fn session_main(
    cmd_rx: Receiver<Command>,
    wake_for_loop: WakeFd,
    wake_self_fd: RawFd,
    wake_self_keep: OwnedFd,
    shared: Arc<Mutex<AudioCaptureState>>,
    boot_tx: Sender<Result<(), String>>,
) {
    pw::init();

    let mainloop = match pw::main_loop::MainLoop::new(None) {
        Ok(m) => m,
        Err(e) => {
            let _ = boot_tx.send(Err(format!("mainloop: {}", e)));
            return;
        }
    };

    let synced_flag = Rc::new(Cell::new(false));
    let sess_rc = Rc::new(RefCell::new(Session {
        shared: shared.clone(),
        cmd_rx,
        wake_self_fd,
        _wake_self_keep: wake_self_keep,
        synced_flag: synced_flag.clone(),
        _context: None,
        core: None,
        registry: None,
        _registry_listener: None,
        _core_listener: None,
        cap_stream: None,
        cap_listener: None,
        pending_start: None,
        quit: false,
    }));
    let topo_rc = Rc::new(RefCell::new(TopoState::default()));

    if let Err(e) = session_setup(&mainloop, &sess_rc, &topo_rc) {
        audio_log!("[audio] session setup failed: {}", e);
        // 失败路径：可能已建了部分 pw 对象——仍在本线程、run 从未开始，
        // 同线程丢弃即可，绝不留给别的线程。
        release_pw_objects(&sess_rc, &topo_rc);
        let _ = boot_tx.send(Err(e));
        return;
    }

    let raw_loop = mainloop.loop_();
    let ml_ptr = mainloop.as_raw_ptr();

    // 命令通道唯一消费入口：eventfd io source（循环线程回调）。
    let sess_io = sess_rc.clone();
    let topo_io = topo_rc.clone();
    let _wake_io = raw_loop.add_io(
        wake_for_loop,
        pw::spa::support::system::IoFlags::IN,
        move |fd| {
            drain_wake(fd.as_raw_fd());
            handle_commands(&sess_io, &topo_io, ml_ptr);
        },
    );

    // watchdog：循环 timer（500ms tick），替代原独立 watchdog 线程——
    // 重枚举判据、重连、降级、升级全部在循环线程内执行。
    let sess_t = sess_rc.clone();
    let topo_t = topo_rc.clone();
    let timer = raw_loop.add_timer(move |_expirations| {
        watchdog_tick(&sess_t, &topo_t);
    });
    if timer
        .update_timer(
            Some(Duration::from_millis(TICK_MS)),
            Some(Duration::from_millis(TICK_MS)),
        )
        .into_result()
        .is_err()
    {
        audio_log!("[audio] watchdog timer arm 失败（无断流自愈）");
    }

    audio_log!("[audio] session owner thread started (watchdog tick={}ms)", TICK_MS);
    let _ = boot_tx.send(Ok(()));

    mainloop.run();

    // run 返回后：本线程已不会再被 pw 回调进入。统一释放。
    audio_log!("[audio] mainloop exited; releasing pw objects on owner thread");
    release_pw_objects(&sess_rc, &topo_rc);
    // 局部 drop 顺序（逆声明序）：timer/_wake_io（source 销毁，loop 仍活）
    // → topo_rc / sess_rc（pw 对象已在 release_pw_objects 里清空）→ mainloop。
}

/// 在 owner 线程建立 context/core/registry + 常驻监听。
fn session_setup(
    mainloop: &pw::main_loop::MainLoop,
    sess_rc: &Rc<RefCell<Session>>,
    topo_rc: &Rc<RefCell<TopoState>>,
) -> Result<(), String> {
    let context = pw::context::Context::new(mainloop).map_err(|e| format!("context: {}", e))?;
    let core = context.connect(None).map_err(|e| format!("core connect: {}", e))?;

    // ⑤⑦ 沿用已验证教训（git 历史）+ v1.5.6 取证修订：
    //  - Registry 必须具名保活到循环结束（Drop 会 pw_proxy_destroy；监听器
    //    挂早 = 0 个 global，即旧版"找不到默认 sink"真根因）。
    //  - PipeWire ≥1.0 registry global props **稀疏**（实测 1.4.2）：不只
    //    application.process.id 缺席，application.process.binary /
    //    application.name 同样不可靠（v1.5.5 事故根因：proc_name 只在 global
    //    回调取、info 回调只合并 pid，Chrome 场景 name 级恒 miss）。
    //    Node/Client 一律 bind proxy 从 info 事件**完整合并**证据键
    //    （merge_node_props / merge_client_props）。
    //  - Node 的 `client.id`（registry props 有，pw-dump 同源）指向 Client
    //    global；直连 pw 应用的真 pid 只在 client info 的
    //    application.process.id 里（pw-dump 取证：node 85 → client 86
    //    pid=195961）。注意：pulse 代理应用的 client
    //    pid = pipewire-pulse（node 82 → client 83 pid=190），client 级落空
    //    属预期，由 name 级（binary↔comm）接住 Chrome。
    //  - Port global（id→node.id+direction）供 pw-link 端口级直连枚举端口，
    //    只记 props、不建 proxy（这两键 global 阶段即可靠，pw-dump 同源）。
    //  - Link global（v1.7.0）记四键 link.{output,input}.{node,port} 进
    //    links 表：per-app 绑定后的内容归属验证（directed_link_present）
    //    就查这张表；同样只记 props 不建 proxy。
    //  - proxy+listener 保活在 topo_rc.bound（node/client 共用 global id
    //    空间）；global_remove 时剔除。
    // ⑦新模型：registry 常驻整个会话——watchdog 不再另起一条 pw 连接枚举。
    let registry = Rc::new(core.get_registry().map_err(|e| format!("registry: {}", e))?);
    let reg_weak = Rc::downgrade(&registry);

    let topo_c = topo_rc.clone();
    let topo_c_remove = topo_rc.clone();
    let reg_listener = registry
        .add_listener_local()
        .global(move |global| {
            // Port：只记 props 进表。Link：只记 props 进表（v1.7.0 验证源）。
            // Client：记 props，pid 未拿到时 bind 补 info（v1.5.6——global
            // props 稀疏与 Node 同款教训）。
            match global.type_ {
                pw::types::ObjectType::Link => {
                    // 重复 global 事件（resync）幂等覆盖为同一份 props。
                    topo_c
                        .borrow_mut()
                        .topo
                        .links
                        .insert(global.id, link_entry_from_props(global.props));
                    return;
                }
                pw::types::ObjectType::Port => {
                    let node_id = prop_u32(global.props, "node.id");
                    if node_id != 0 {
                        topo_c
                            .borrow_mut()
                            .topo
                            .ports
                            .insert(global.id, (node_id, port_is_output(global.props)));
                    }
                    return;
                }
                pw::types::ObjectType::Client => {
                    let id = global.id;
                    let (have_pid, already_bound) = {
                        let mut t = topo_c.borrow_mut();
                        let e = t.topo.clients.entry(id).or_default();
                        merge_client_props(e, |k| global.props.and_then(|p| p.get(k)));
                        let p = e.pid != 0; // e 的可变借用到此结束，再查 bound 表
                        (p, t.bound.contains_key(&id))
                    };
                    if have_pid || already_bound {
                        return; // 证据齐 / 已 bind / 重同步重复事件
                    }
                    let Some(reg) = reg_weak.upgrade() else { return };
                    if let Ok(client) = reg.bind::<pw::client::Client, _>(global) {
                        let topo_c2 = topo_c.clone();
                        let cl = client
                            .add_listener_local()
                            .info(move |info| {
                                let Some(props) = info.props() else { return };
                                if let Some(e) = topo_c2.borrow_mut().topo.clients.get_mut(&id) {
                                    merge_client_props(e, |k| props.get(k));
                                }
                            })
                            .register();
                        topo_c
                            .borrow_mut()
                            .bound
                            .insert(id, (Box::new(client), Box::new(cl)));
                    }
                    return;
                }
                _ => {}
            }
            if global.type_ != pw::types::ObjectType::Node {
                return;
            }
            let mut entry = NodeEntry::default();
            merge_node_props(&mut entry, |k| global.props.and_then(|p| p.get(k)));
            if entry.media_class.is_empty() {
                return; // 无 media.class 的 global 无法分类，不收录
            }
            let node_id = global.id;
            let worth = node_worth_binding(&entry.media_class);
            {
                let mut t = topo_c.borrow_mut();
                t.topo.nodes.insert(node_id, entry);
                if !worth || t.bound.contains_key(&node_id) {
                    return; // 非音频流不建 proxy；重同步的重复 global 事件不重复 bind
                }
            }
            let Some(reg) = reg_weak.upgrade() else { return };
            if let Ok(node) = reg.bind::<pw::node::Node, _>(global) {
                let topo_c2 = topo_c.clone();
                let nl = node
                    .add_listener_local()
                    .info(move |info| {
                        // v1.5.6 根因修复：旧版这里"props 没有
                        // application.process.id 就 return"，binary/app_name/
                        // node.name 到达即被丢弃——global 稀疏时证据槽恒空、
                        // name 级恒 miss。现在 info 完整合并全部证据键。
                        let Some(props) = info.props() else { return };
                        if let Some(e) = topo_c2.borrow_mut().topo.nodes.get_mut(&node_id) {
                            merge_node_props(e, |k| props.get(k));
                        }
                    })
                    .register();
                topo_c
                    .borrow_mut()
                    .bound
                    .insert(node_id, (Box::new(node), Box::new(nl)));
            }
        })
        .global_remove(move |id| {
            // 对象消失：拓扑立即剔除 + 本线程 drop Node proxy/listener。
            // （旧 watchdog 靠"500ms 枚举一次"发现节点消失，这里事件驱动，
            //  判据更快且不再触碰第二条 pw 连接。）
            // nodes/clients/ports/links 共用 global id 空间，四张表都试删
            // （Link 消失=断开：directed_link_present 下一拍即报 no）。
            let mut t = topo_c_remove.borrow_mut();
            t.topo.nodes.remove(&id);
            t.topo.clients.remove(&id);
            t.topo.ports.remove(&id);
            t.topo.links.remove(&id);
            t.bound.remove(&id);
        })
        .register();

    // core.done = registry 初始同步完成。回调不碰 Session（避免与 begin
    // 流程互踩借用、也不在 pw 事件上下文里重入建流）：只置 flag + 自唤醒。
    let wake_fd_raw = sess_rc.borrow().wake_self_fd;
    let flag = sess_rc.borrow().synced_flag.clone();
    let core_listener = core
        .add_listener_local()
        .done(move |_id, _seq| {
            flag.set(true);
            let one: [u8; 8] = 1u64.to_ne_bytes();
            unsafe {
                libc::write(wake_fd_raw, one.as_ptr().cast(), 8);
            }
        })
        .register();

    let mut sess = sess_rc.borrow_mut();
    sess._context = Some(context);
    sess.core = Some(core);
    sess.registry = Some(registry);
    sess._registry_listener = Some(reg_listener);
    sess._core_listener = Some(core_listener);
    Ok(())
}

/// owner 线程退出时的 pw 对象释放（依赖反向；此刻 run() 已返回，
/// 不可能再有 pw 回调引用它们）。
fn release_pw_objects(sess_rc: &Rc<RefCell<Session>>, topo_rc: &Rc<RefCell<TopoState>>) {
    {
        let mut sess = sess_rc.borrow_mut();
        sess.cap_listener = None;
        sess.cap_stream = None;
        sess._registry_listener = None;
        sess._core_listener = None;
        sess.registry = None;
        sess.pending_start = None;
        sess.core = None; // pw_proxy_destroy（owner 线程、循环已停）
        sess._context = None; // pw_context_destroy
    }
    let mut t = topo_rc.borrow_mut();
    t.bound.clear();
    t.topo.nodes.clear();
    t.topo.clients.clear();
    t.topo.ports.clear();
    t.topo.links.clear();
}

/// 消费命令队列（eventfd io 回调 / 循环线程内）。
fn handle_commands(
    sess_rc: &Rc<RefCell<Session>>,
    topo_rc: &Rc<RefCell<TopoState>>,
    ml_ptr: *mut pw::sys::pw_main_loop,
) {
    loop {
        let cmd = match sess_rc.borrow().cmd_rx.try_recv() {
            Ok(c) => Some(c),
            Err(mpsc::TryRecvError::Empty) => None,
            // 通道断开 = 所有句柄已 drop（外部世界不会再发 Quit）：等价 Quit。
            Err(mpsc::TryRecvError::Disconnected) => Some(Command::Quit),
        };
        let Some(cmd) = cmd else { break };
        match cmd {
            Command::Start(pid, ack) => {
                let begin_now = {
                    let mut sess = sess_rc.borrow_mut();
                    if sess.quit {
                        let _ = ack.send(Err("session quitting".to_string()));
                        continue;
                    }
                    {
                        let Ok(mut s) = sess.shared.lock() else {
                            let _ = ack.send(Err("state lock poisoned".to_string()));
                            continue;
                        };
                        s.pid = pid;
                    }
                    sess.pending_start = Some((pid, ack, Instant::now()));
                    sess.synced_flag.get()
                };
                if begin_now {
                    try_begin_start(sess_rc, topo_rc);
                } else {
                    audio_log!(
                        "[audio] start 等待 registry 同步（core.done，上限 {}ms）",
                        START_SYNC_BUDGET_MS
                    );
                }
            }
            Command::Quit => {
                {
                    let mut sess = sess_rc.borrow_mut();
                    sess.quit = true;
                    sess.pending_start = None;
                }
                // 先在同一循环上下文里丢弃 capture 对象，再 quit。
                // pw_stream_destroy 在主循环线程执行——正是崩溃修复点。
                release_captured_stream(sess_rc);
                // SAFETY: 在循环线程自身调用 pw_main_loop_quit 合法；
                // ml_ptr 指向本 session_main 栈上仍存活的 mainloop。
                unsafe { pw::sys::pw_main_loop_quit(ml_ptr) };
                // 通道可能已空：把剩余命令一次处理完
            }
        }
    }
}

/// 丢弃 capture stream/listener（重连前 / quit 时）。**owner 线程内**执行：
/// 此刻我们要么在循环回调里（pw 允许在主线程销毁本线程拥有的对象），
/// 要么在 run 返回后的收尾路径——两种情况都不存在并发 pw 回调。
fn release_captured_stream(sess_rc: &Rc<RefCell<Session>>) {
    let shared = {
        let mut sess = sess_rc.borrow_mut();
        sess.cap_listener = None; // 先注销 process 回调
        sess.cap_stream = None; // 再销毁 stream
        sess.shared.clone()
    };
    if let Ok(mut s) = shared.lock() {
        s.linked = false;
    }
}

/// start 请求 → 选目标 → 建 capture 会话。仅在循环线程、registry 同步后
/// （或同步预算超时后尽力）调用。
fn try_begin_start(sess_rc: &Rc<RefCell<Session>>, topo_rc: &Rc<RefCell<TopoState>>) {
    let Some((pid, ack, _since)) = sess_rc.borrow_mut().pending_start.take() else {
        return;
    };
    let topo = topo_rc.borrow().topo.clone();
    audio_log!("[audio] stage 1/4: registry 同步完成 — {} nodes", topo.nodes.len());

    audio_log!(
        "[audio] stage 2/4: 按 pid={} 匹配应用播放流节点（exact→client→tree→name→appname 五级）...",
        pid
    );
    let matched = find_app_stream_tiered(&topo, pid, crate::utils::read_proc_ppid, crate::utils::read_proc_comm);
    let target_comm = if pid > 0 { crate::utils::read_proc_comm(pid) } else { None };
    // 分级=细节（boot 扫描全候选 dump + 结论）→ verbose 档；stage 摘要行保留。
    log_scan_verbose(&topo, pid, target_comm.as_deref(), matched.as_ref(), "boot");
    let scan = build_scan_summary(&topo, pid, target_comm.as_deref(), matched.as_ref());
    with_shared(sess_rc, |s| s.last_scan = Some(scan));

    let result = match &matched {
        Some(m) => {
            let (node_id, node_name, media_class) = &m.node;
            audio_log!(
                "[audio] stage 2/4: OK — per-app 目标 node={} class={} name={} level={}",
                node_id, media_class, node_name, m.level.as_str()
            );
            match m.level {
                MatchLevel::Name => {
                    // binary==comm 是强证据名级，但仍属降级路径（pid 证据
                    // 全缺席才轮到）——单独留痕
                    audio_log!("[audio] stage 2/4: 注意——exact/client/tree 均落空，按 application.process.binary==comm 命中（降级证据）");
                }
                MatchLevel::Appname => {
                    let app = topo.nodes.get(&m.node.0).map(|n| n.app_name.as_str()).unwrap_or("");
                    audio_log!(
                        "[audio] stage 2/4: 注意——exact/client/tree/name 均落空，weak-evidence appname: '{}' ∋ comm '{}'（最弱证据，建议人工复核）",
                        app,
                        target_comm.as_deref().unwrap_or("?")
                    );
                }
                _ => {}
            }
            audio_log!("[audio] stage 3/4: 创建裸 capture stream（无 target.object/AUTOCONNECT，待端口级 pw-link）...");
            match connect_capture(sess_rc, CaptureMode::PerApp, *node_id, node_name, None, BindVia::PortLink) {
                Ok(()) => {
                    log_bound_info(sess_rc, m);
                    Ok(())
                }
                Err(e) => {
                    // 目标节点在枚举与连接之间消失等竞态 → 退回 waiting 重扫
                    //（用户裁定 2026-11-30：绝不降级整机 monitor）
                    let msg = format!("per-app connect failed (node {}): {}", node_id, e);
                    audio_log!("[audio] stage 3/4: 直连失败: {} — 转 waiting 重扫（不退避整机录音）", msg);
                    enter_waiting(sess_rc, msg);
                    Ok(())
                }
            }
        }
        None => {
            let reason = if pid == 0 {
                "pid unknown — 无法按应用匹配；mode=waiting 等窗口应用出声".to_string()
            } else {
                format!("pid {} 没有播放流节点（应用没出声/没打开流）；mode=waiting 等出声即绑", pid)
            };
            audio_log!("[audio] stage 2/4: 未找到应用节点 → {}", reason);
            audio_log!(
                "[audio] stage 3/4: mode=waiting（不退避整机录音；每 {}ms 重扫拓扑）",
                WAIT_SCAN_MS
            );
            enter_waiting(sess_rc, reason);
            Ok(())
        }
    };

    match result {
        Ok(()) => {
            let mode = with_shared(sess_rc, |s| s.mode);
            if mode == CaptureMode::Waiting {
                audio_log!(
                    "[audio] stage 4/4: OK — 会话存活（mode=waiting，无流无声），每 {}ms 重扫拓扑等出声即绑",
                    WAIT_SCAN_MS
                );
            } else {
                audio_log!(
                    "[audio] stage 4/4: OK — 捕获会话已启动（mode={}），等待 process 回调产出 PCM",
                    mode.as_str()
                );
            }
            let _ = ack.send(Ok(()));
        }
        Err(e) => {
            let msg = format!("[audio] 启动捕获失败: {}", e);
            audio_log!("{}", msg);
            crate::status::note_error("error", &msg);
            let _ = ack.send(Err(e));
        }
    }
}

/// 整机 sink monitor 捕获（要求 topo 已同步）。
/// 返回 Err = 连 sink 都找不到/连不上。
/// kept: unused per user ruling 2026-11-30——"不退避始终窗口，没有声音就是没有
/// 声音，不要录音的声音"：自动路径（boot 未匹配 / per-app 连续失败）全部改走
/// enter_waiting，本函数不再被任何自动路径调用；实现保留仅备显式手动通道
/// （当前 Java 面无 /wl audio monitor 子命令，不可达）。
#[allow(dead_code)]
fn connect_monitor_fallback(
    sess_rc: &Rc<RefCell<Session>>,
    topo: &PwTopology,
    reason: String,
) -> Result<(), String> {
    let (sink_node, sink_name) =
        find_default_sink(topo).map_err(|e| format!("monitor fallback 也找不到默认 sink: {}", e))?;
    audio_log!(
        "[audio] FALLBACK monitor-fallback: sink node={} name={} — {}",
        sink_node,
        sink_name,
        reason
    );
    crate::status::note_error("warn", &format!("[audio] monitor fallback: {}", reason));
    // monitor 手动通道：sink 节点本就依赖 router AUTOCONNECT 连 monitor（kept:
    // unused per user ruling 2026-11-30，自动路径不可达）。
    connect_capture(
        sess_rc,
        CaptureMode::MonitorFallback,
        sink_node,
        &sink_name,
        Some(reason),
        BindVia::TargetObject,
    )
}

/// 建立（或重建）capture 会话并连到指定目标节点。**只允许 owner 线程调用**：
/// stream/listener 在本线程创建、连接、销毁；共享状态只写纯数据。
/// - target_id：per-app 时为应用播放流节点 id，monitor 时为 sink 节点 id。
///   BindVia::TargetObject 时 SPA_KEY_TARGET_OBJECT 用数字 id
///   （pw_core_find_object 同时支持名字/id，id 更精确：多个 node 可能同名）。
/// - stream.capture.sink 不设（=false）：per-app 不经 sink，monitor 用默认 monitor。
/// - 内部自行丢弃旧 stream（同线程），调用方无需预 teardown。
/// - via（v1.7.0）：
///   - `BindVia::PortLink`：**裸流**——不设 target.object、connect 不带
///     AUTOCONNECT，只留裸 input 端口。router 无从"降级连 sink monitor"；
///     真正的连接由 watchdog 的 perapp_link_round 等双方 Port global 到齐后
///     `pw-link 目标output端口 我方input端口` 建立（定向 fan-out，内容必为
///     目标节点），Link 表验证后置 link_verified=yes。
///   - `BindVia::TargetObject`：target.object+AUTOCONNECT（pw-link 救援备选
///     与 monitor 手动通道）。router 建链后同样由 Link 表做有向验证，
///     bytes>0 不再单独作为"绑定成功"的证据。
fn connect_capture(
    sess_rc: &Rc<RefCell<Session>>,
    mode: CaptureMode,
    target_id: u32,
    target_name: &str,
    reason: Option<String>,
    via: BindVia,
) -> Result<(), String> {
    audio_log!(
        "[audio] connect_capture: mode={} target_node={} target_name={} via={}{}",
        mode.as_str(),
        target_id,
        target_name,
        if via == BindVia::PortLink { "pw-link" } else { "target.object" },
        reason.as_deref().map(|r| format!(" reason={r}")).unwrap_or_default()
    );

    // 重连场景：在本线程丢弃旧 stream/listener（此刻就在循环线程里，
    // process 回调不可能并发执行——旧实现的"跨线程销毁"问题不复存在）。
    release_captured_stream(sess_rc);

    // 新建 stream（复用会话 core——不再每次重连都新开 mainloop/context/core）。
    // v1.7.0：per-app 首选建**裸流**（无 target.object，连上后由 pw-link 指定
    // 唯一一条入边）；TargetObject 仅救援/monitor。字面量 "target.object" =
    // SPA/PW_KEY_TARGET_OBJECT（pipewire-rs 里该常量键在 v0_3_44 feature 后，
    // 用字符串避免依赖 feature 开关）。
    let props = if via == BindVia::TargetObject {
        pw::properties::properties! {
            *pw::keys::MEDIA_TYPE => "Audio",
            *pw::keys::MEDIA_CATEGORY => "Capture",
            *pw::keys::MEDIA_ROLE => "Communication",
            // router 自行建链（目标=sink 节点或应用播放流节点——后者即被
            // 真机证据怀疑会退化为 sink monitor 的连法，故只作救援）。
            "target.object" => target_id.to_string(),
        }
    } else {
        pw::properties::properties! {
            *pw::keys::MEDIA_TYPE => "Audio",
            *pw::keys::MEDIA_CATEGORY => "Capture",
            *pw::keys::MEDIA_ROLE => "Communication",
        }
    };
    let stream = {
        let sess = sess_rc.borrow();
        let core = sess.core.as_ref().ok_or("session core gone")?;
        pw::stream::Stream::new(core, "wc-audio-capture", props)
            .map_err(|e| format!("stream: {}", e))?
    };

    let shared = { sess_rc.borrow().shared.clone() };
    let shared_process = shared.clone();
    let shared_state = shared.clone();
    let listener = stream
        .add_local_listener::<()>()
        .process(move |stream, _| {
            if let Some(mut buffer) = stream.dequeue_buffer() {
                let datas = buffer.datas_mut();
                if !datas.is_empty() {
                    let data = &mut datas[0];
                    let size = data.chunk().size() as usize;
                    if size > 0 {
                        if let Some(slice) = data.data() {
                            let src = &slice[..size.min(slice.len())];
                            let mut log_line = None;
                            {
                                let mut s = shared_process.lock().unwrap();
                                if s.active {
                                    let incoming = src.len();
                                    let dropped = s.push_pcm(src);
                                    s.total_bytes += incoming as u64;
                                    s.capture_events += 1;
                                    // watchdog 的存活依据：收到数据的最新时刻
                                    s.last_data_at = Instant::now();
                                    if dropped > 0 && !s.pcm_overflow_logged {
                                        // 分级=失败行（poll 停摆丢数据）：每次
                                        // "溢出事件段"只报一行，poll 取空缓冲后复位。
                                        s.pcm_overflow_logged = true;
                                        log_line = Some(format!(
                                            "[audio] PCM buffer overflow: dropped {} bytes this event, {} total (cap={} bytes, Java poll 停摆？) — 后续丢弃仅累计 pcm_overflow_drops",
                                            dropped, s.pcm_overflow_drops, PCM_BUFFER_CAP_BYTES
                                        ));
                                    }
                                    if s.capture_events == 1 {
                                        // 分级=里程碑（首包 LIVE 证据，会话一次）：保留。
                                        log_line = Some(format!(
                                            "[audio] FIRST capture — {} bytes (process 回调 LIVE, mode={})",
                                            src.len(),
                                            s.mode.as_str()
                                        ));
                                    } else if s.capture_events % 2000 == 0
                                        && crate::bridge::verbose_logging()
                                    {
                                        // 分级=细节（process 周期计数行）→ verbose 档，
                                        // 判定在持锁热路径内联，跳过 format。
                                        log_line = Some(format!(
                                            "[audio] capture ongoing: {} events, {} bytes",
                                            s.capture_events, s.total_bytes
                                        ));
                                    }
                                }
                            }
                            if let Some(line) = log_line {
                                audio_log!("{}", line);
                            }
                        }
                    }
                }
            }
        })
        // node id 要等 daemon 分发到 info/state 事件后才有效（connect 刚
        // 返回时恒为 ID_NONE——旧实现状态里 stream_node 一直是 -1 的原因）。
        // 回调在 owner 线程，读自己的 stream 合法。
        .state_changed(move |stream, _, _old, _new| {
            let id = stream.node_id();
            if id != u32::MAX {
                if let Ok(mut s) = shared_state.lock() {
                    if s.stream_node != id {
                        s.stream_node = id;
                    }
                }
            }
        })
        .register()
        .map_err(|e| format!("register: {}", e))?;

    // 格式：S16LE / 48k / 2ch（与接收端 SharedWindowAudioPayload 约定一致；
    // PipeWire adapter 会在目标端口格式不同时自动重采样/转格式）
    let format_obj = pw::spa::pod::object!(
        pw::spa::utils::SpaTypes::ObjectParamFormat,
        pw::spa::param::ParamType::EnumFormat,
        pw::spa::pod::property!(
            pw::spa::param::format::FormatProperties::MediaType,
            Id,
            pw::spa::param::format::MediaType::Audio
        ),
        pw::spa::pod::property!(
            pw::spa::param::format::FormatProperties::MediaSubtype,
            Id,
            pw::spa::param::format::MediaSubtype::Raw
        ),
        pw::spa::pod::property!(
            pw::spa::param::format::FormatProperties::AudioFormat,
            Id,
            pw::spa::param::audio::AudioFormat::S16LE
        ),
        pw::spa::pod::property!(
            pw::spa::param::format::FormatProperties::AudioRate,
            Int,
            48000
        ),
        pw::spa::pod::property!(
            pw::spa::param::format::FormatProperties::AudioChannels,
            Int,
            2
        ),
    );

    let values: Vec<u8> = pw::spa::pod::serialize::PodSerializer::serialize(
        std::io::Cursor::new(Vec::new()),
        &pw::spa::pod::Value::Object(format_obj),
    )
    .map_err(|e| format!("serialize: {}", e))?
    .0
    .into_inner();

    let mut params = [pw::spa::pod::Pod::from_bytes(&values).ok_or("pod from bytes")?];

    // PortLink：不带 AUTOCONNECT——router 不会自行连任何边（这正是目的：
    // 杜绝"降级连 sink monitor"），入边只由 pw-link 显式指定。
    // TargetObject：维持 AUTOCONNECT（救援期望 router 至少连上点什么；
    // monitor 通道靠它连 sink monitor）。
    let flags = pw::stream::StreamFlags::MAP_BUFFERS
        | if via == BindVia::TargetObject {
            pw::stream::StreamFlags::AUTOCONNECT
        } else {
            pw::stream::StreamFlags::empty()
        };
    stream
        .connect(pw::spa::utils::Direction::Input, None, flags, &mut params)
        .map_err(|e| format!("connect: {}", e))?;

    let stream_node = stream.node_id(); // 可能仍 u32::MAX，state_changed 会补
    audio_log!(
        "[audio] connect_capture: our capture node={}（{} target {}）",
        stream_node,
        if via == BindVia::PortLink { "裸 input 端口，待 pw-link →" } else { "AUTOCONNECT →" },
        target_id
    );

    {
        let sess = sess_rc.borrow();
        if sess.quit {
            // 建立期间会话被 stop：对象只在本线程挂过，随本函数返回 drop，安全。
            return Err("session stopped during connect".to_string());
        }
        // 旧 stream 已在函数入口 release_captured_stream（本线程、锁外 pw 调用）。
    }
    {
        let mut sess = sess_rc.borrow_mut();
        sess.cap_stream = Some(stream);
        sess.cap_listener = Some(listener);
    }
    {
        let mut s = shared.lock().map_err(|e| format!("state lock: {}", e))?;
        s.stream_node = stream_node;
        s.linked = true;
        s.mode = mode;
        s.target_node = target_id;
        s.target_name = target_name.to_string();
        s.fallback_reason = reason;
        if mode == CaptureMode::MonitorFallback {
            s.sink_node = target_id;
            s.sink_name = target_name.to_string();
        }
        let now = Instant::now();
        // 每次（重）绑定把链路状态整套重置（建链尝试/link_verified/救援标记
        // 都是"本轮绑定的诊断"，换节点/重连即作废重来——节点重绑计数器随
        // 新绑定归零）。capture_events 是会话累计值，记基线以判断
        // "**本轮**绑定后是否 0 字节"。
        s.bound_at = now;
        s.pwlink_tried_node = 0;
        s.bind_events = s.capture_events;
        s.link_verified = false;
        s.via_target_object = via == BindVia::TargetObject;
        s.link_method = if via == BindVia::TargetObject {
            Some("target.object".to_string())
        } else {
            None // 端口级：pw-link 完成前不宣称任何连接方式
        };
        s.monitor_reroute_warned = false;
        s.last_data_at = now;
        // 端口级建链期：LINK_POLL_MS（≈1s）节拍推进（等端口→pw-link→等
        // Link 全局）；救援/monitor：常规 STALL 观察窗。
        s.next_check_at = now
            + Duration::from_millis(if via == BindVia::PortLink { LINK_POLL_MS } else { STALL_MS });
        s.check_backoff = Duration::from_millis(CHECK_THROTTLE_MS);
        s.silence_logged = false;
    }

    Ok(())
}

// ── waiting 态（用户裁定 2026-11-30：永不自动退避整机录音）────────────

/// 进入/维持 waiting：丢弃 capture 流（如有）、无 PCM、会话存活。
/// **只允许 owner 线程调用**（boot 未匹配 / per-app 连续失败退回 / 直连竞态失败）。
/// 后续绑定由 watchdog 的 waiting 重扫完成（~WAIT_SCAN_MS 一拍）。
/// `fallback_reason` 键名保留（兼容既有状态解析），内容为进入等待的原因。
fn enter_waiting(sess_rc: &Rc<RefCell<Session>>, reason: String) {
    release_captured_stream(sess_rc);
    with_shared(sess_rc, |s| {
        s.mode = CaptureMode::Waiting;
        s.target_node = 0;
        s.target_name.clear();
        s.linked = false;
        s.fallback_reason = Some(reason);
        // 本段等待起点：已在 waiting 时保留更早的时刻，waiting_since 语义
        // 是"距离下一次成功绑定已经等了多久"
        if s.waiting_since.is_none() {
            s.waiting_since = Some(Instant::now());
        }
        s.bind_level = None;
        s.pwlink_tried_node = 0;
        s.link_verified = false;
        s.via_target_object = false;
        s.monitor_reroute_warned = false;
        s.link_method = None;
        s.reconnect_failures = 0;
        s.silence_logged = false;
        let now = Instant::now();
        s.next_check_at = now + Duration::from_millis(WAIT_SCAN_MS);
        s.check_backoff = Duration::from_millis(CHECK_THROTTLE_MS);
    });
}

/// 绑定成功 INFO（改动三要求 + v1.7.0 链路字段）：node/class/pid/级别/等待
/// 时长/link=/verified=。绑定时刻链路刚发起（裸流→待 pw-link→待 Link 全局），
/// verified 恒为 no 属预期；Link 表确认时 perapp_link_round 另打 LINK INFO。
/// waiting_since（若有）优先，否则从会话创建起算。
fn log_bound_info(sess_rc: &Rc<RefCell<Session>>, m: &TieredMatch) {
    let (waited_ms, pid, link_tag) = with_shared(sess_rc, |s| {
        let base = s.waiting_since.unwrap_or(s.start_at);
        let waited = base.elapsed().as_millis() as u64;
        s.waiting_since = None;
        s.bind_level = Some(m.level.as_str().to_string());
        s.last_scan = None;
        let tag = format!(
            "link={} verified={}",
            if s.via_target_object { "target.object(rescue)" } else { "pw-link(pending)" },
            if s.link_verified { "yes" } else { "no" }
        );
        (waited, s.pid, tag)
    });
    audio_log!(
        "[audio] BOUND per-app: node={} name={} class={} app.pid={} level={} waited_ms={} {}",
        m.node.0, m.node.1, m.node.2, pid, m.level.as_str(), waited_ms, link_tag
    );
}

/// waiting/boot 每轮的 compact 候选摘要（进状态 JSON，Java getStatusSummary 透出）：
/// 目标 pid/comm、候选播放节点数、前几条候选、命中级别或不命中原因。
/// 纯函数（不打日志、不触 /proc——comm 由调用方注入）。
fn build_scan_summary(
    topo: &PwTopology,
    pid: u32,
    comm: Option<&str>,
    matched: Option<&TieredMatch>,
) -> String {
    let mut cands: Vec<(&u32, &NodeEntry)> = topo
        .nodes
        .iter()
        .filter(|(_, n)| is_playback_stream_class(&n.media_class))
        .collect();
    cands.sort_by_key(|(id, _)| **id);
    // v1.5.6：head 直接把两个名字证据槽（binary/app）打出来——v1.5.5 取证时
    // head 显示的 "Google Chrome" 来自 node.name，proc_name 槽实际为空，
    // 排查者无法从摘要区分证据缺席与证据混装。
    let head: Vec<String> = cands
        .iter()
        .take(6)
        .map(|(id, n)| {
            format!(
                "{}(pid={},client={},bin={},app={},{}:{})",
                id,
                n.pid,
                n.client_id,
                if n.binary.is_empty() { "-" } else { n.binary.as_str() },
                if n.app_name.is_empty() { "-" } else { n.app_name.as_str() },
                n.name,
                n.media_class
            )
        })
        .collect();
    match matched {
        Some(m) => format!(
            "pid={} comm={} candidates={} hit level={} node={} \"{}\"",
            pid,
            comm.unwrap_or("?"),
            cands.len(),
            m.level.as_str(),
            m.node.0,
            m.node.1
        ),
        None => {
            let why = if pid == 0 {
                "target pid unknown".to_string()
            } else if cands.is_empty() {
                "no playback stream nodes".to_string()
            } else {
                "no exact/client/tree/name/appname match".to_string()
            };
            format!(
                "pid={} comm={} candidates={} hit=none [{}] head=[{}]",
                pid,
                comm.unwrap_or("?"),
                cands.len(),
                why,
                head.join(", ")
            )
        }
    }
}

/// verbose 档每轮扫描的完整证据（改动三）：目标 pid + comm + PPid 链（现查）、
/// 全部候选播放节点 (id, class, app pid, binary, name)、匹配/不匹配结论。
/// 默认档整体短路（audio_log_v 判定在宏里，这里连遍历都不做）。
fn log_scan_verbose(
    topo: &PwTopology,
    pid: u32,
    comm: Option<&str>,
    matched: Option<&TieredMatch>,
    tag: &str,
) {
    if !crate::bridge::verbose_logging() {
        return;
    }
    let chain = ppid_chain(pid, crate::utils::read_proc_ppid);
    audio_log_v!(
        "[audio] scan[{}]: target pid={} comm={} ppid-chain={}",
        tag,
        pid,
        comm.unwrap_or("?"),
        if chain.is_empty() { "-".to_string() } else { chain.iter().map(|p| p.to_string()).collect::<Vec<_>>().join("->") }
    );
    let mut cands: Vec<&u32> = topo
        .nodes
        .iter()
        .filter(|(_, n)| is_playback_stream_class(&n.media_class))
        .map(|(id, _)| id)
        .collect();
    cands.sort();
    for id in cands {
        let n = &topo.nodes[id];
        // v1.5.6：bin=（application.process.binary，name 级强证据）与
        // app=（application.name，appname 级弱证据）分列——v1.5.5 单槽混装
        // 时无法从日志区分"缺席"与"降级"。client= 透出 client.id
        // （pw-dump 可对照），client 级匹配排查用。
        let client_bin = topo
            .clients
            .get(&n.client_id)
            .map(|c| c.binary.as_str())
            .unwrap_or("");
        audio_log_v!(
            "[audio] scan[{}]: candidate id={} class={} app.pid={} client={}({}) binary={} app.name={} node.name={}",
            tag, id, n.media_class, n.pid, n.client_id, client_bin,
            if n.binary.is_empty() { "-" } else { n.binary.as_str() },
            if n.app_name.is_empty() { "-" } else { n.app_name.as_str() },
            n.name
        );
    }
    match matched {
        Some(m) => {
            let note = match m.level {
                MatchLevel::Name => " (降级证据：comm==application.process.binary)".to_string(),
                MatchLevel::Appname => topo
                    .nodes
                    .get(&m.node.0)
                    .map(|n| {
                        format!(
                            " (weak-evidence appname: '{}' ∋ comm)",
                            n.app_name
                        )
                    })
                    .unwrap_or_else(|| " (weak-evidence appname)".to_string()),
                _ => String::new(),
            };
            audio_log_v!(
                "[audio] scan[{}]: conclusion=MATCH level={} node={} \"{}\"{}",
                tag,
                m.level.as_str(),
                m.node.0,
                m.node.1,
                note
            );
        }
        None => audio_log_v!("[audio] scan[{}]: conclusion=NOMATCH", tag),
    }
}

/// 沿 /proc PPid 上溯链（含起点），深度上限与 pid_tree_related 一致（16）。
/// 纯函数（parent_of 注入，便于单测）；pid<=0 返回空。
fn ppid_chain<P: Fn(u32) -> Option<u32>>(pid: u32, parent_of: P) -> Vec<u32> {
    let mut chain = Vec::new();
    if pid == 0 {
        return chain;
    }
    chain.push(pid);
    let mut cur = pid;
    for _ in 0..16 {
        match parent_of(cur) {
            Some(p) if p != 0 && !chain.contains(&p) => {
                chain.push(p);
                cur = p;
            }
            _ => break,
        }
    }
    chain
}

// ── 对外 JNI 入口（Java 线程）：只投递命令 / join，绝不碰 pw 对象 ────

/// 启动音频捕获：优先 per-app 直连共享窗口应用的播放流节点；
/// 找不到（应用没出声 / PID 未知）→ mode=waiting 等出声即绑
/// （用户裁定 2026-11-30：绝不自动退避整机录音）。start 对 waiting 返回 Ok——
/// 会话存活、watchdog 周期重扫，没有声音就是没有声音。
/// 全程被 SESSION_LIFECYCLE 串行化（与 stop 互斥）。
pub fn start_audio_capture(pid: u32) -> Result<(), String> {
    let _lifecycle = SESSION_LIFECYCLE
        .lock()
        .unwrap_or_else(|e| e.into_inner());

    // 确保没有正在运行的捕获：stop_locked join 完上一个 owner 线程后才继续。
    stop_locked();

    audio_log!(
        "[audio] ===== start_audio_capture (per-app 优先; 未出声窗口 → waiting 重扫, 绝不整机录音; 窗口 pid={}) =====",
        pid
    );

    // eventfd：读端进 pw_loop（WakeFd），两个写端 dup——一个给外部命令通道
    // （RunningSession.wake_tx），一个给 owner 线程自唤醒（done 事件）。
    let wake = make_wake_eventfd()?;
    let wake_for_sender = dup_fd(&wake)?;
    let wake_self_keep = dup_fd(&wake)?;
    let wake_self_fd = wake_self_keep.as_raw_fd();
    let wake_for_loop = WakeFd(wake);

    let shared = Arc::new(Mutex::new(AudioCaptureState::new(pid)));
    let (cmd_tx, cmd_rx) = mpsc::channel();
    let (boot_tx, boot_rx) = mpsc::channel::<Result<(), String>>();

    let thread_shared = shared.clone();
    let join = std::thread::Builder::new()
        .name(SESSION_THREAD_NAME.to_string())
        .spawn(move || {
            session_main(
                cmd_rx,
                wake_for_loop,
                wake_self_fd,
                wake_self_keep,
                thread_shared,
                boot_tx,
            );
        })
        .map_err(|e| format!("spawn: {}", e))?;

    let session = Arc::new(RunningSession {
        shared,
        cmd_tx: cmd_tx.clone(),
        wake_tx: wake_for_sender,
        join: Mutex::new(Some(join)),
    });

    // 1) 等 owner 线程完成 pw setup 并进入 run。
    let boot = boot_rx.recv_timeout(Duration::from_millis(BOOT_BUDGET_MS));
    if !matches!(boot, Ok(Ok(()))) {
        let err = match boot {
            Ok(Err(e)) => e,
            Ok(Ok(())) => unreachable!(),
            Err(e) => format!("session boot wait: {}", e),
        };
        let msg = format!("[audio] 会话启动失败: {}", err);
        audio_log!("{}", msg);
        crate::status::note_error("error", &msg);
        join_owner(&session); // 线程可能已退出（setup 失败路径自行收尾）
        return Err(err);
    }

    // 2) 投 Start 命令 + 唤醒（Java 线程到此为止只做这两件事）。
    let (ack_tx, ack_rx) = mpsc::channel();
    if cmd_tx.send(Command::Start(pid, ack_tx)).is_err() {
        join_owner(&session);
        return Err("session exited before start".to_string());
    }
    session.wake();

    // 3) 等循环线程的连接回执。
    let result = ack_rx.recv_timeout(Duration::from_millis(START_ACK_BUDGET_MS));
    match result {
        Ok(Ok(())) => {
            let mut guard = AUDIO_CAPTURE.lock().unwrap_or_else(|e| e.into_inner());
            *guard = Some(session.clone());
            Ok(())
        }
        Ok(Err(e)) => {
            // 连接失败：回收线程（本会话没进全局，直接 Quit+join）
            join_owner(&session);
            Err(e)
        }
        Err(e) => {
            let err = format!("start ack: {}", e);
            audio_log!("[audio] start 超时: {}", err);
            join_owner(&session);
            Err(err)
        }
    }
}

/// 停止音频捕获（对外）：lifecycle 锁内走 stop_locked。
pub fn stop_audio_capture() {
    let _lifecycle = SESSION_LIFECYCLE
        .lock()
        .unwrap_or_else(|e| e.into_inner());
    stop_locked();
}

/// stop 主体（**必须持 SESSION_LIFECYCLE 调用**）：
/// 摘全局 → active=false/clear pcm → Quit 命令 → 唤醒 → join owner 线程。
fn stop_locked() {
    let session = AUDIO_CAPTURE
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .take();
    let Some(session) = session else {
        return;
    };
    {
        let mut s = session.shared.lock().unwrap_or_else(|e| e.into_inner());
        s.active = false;
        s.pcm.clear();
        s.pcm_overflow_logged = false;
    }
    join_owner(&session);
    audio_log!("[audio] capture stopped");
}

/// 发 Quit、唤醒、join owner 线程回收。join 返回 = 该线程已释放全部
/// pw 对象（新模型把旧实现"sleep(150) 赌线程退出"换成了确定性的线程汇合）。
fn join_owner(session: &Arc<RunningSession>) {
    let _ = session.cmd_tx.send(Command::Quit);
    session.wake();
    let joiner = session
        .join
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .take();
    if let Some(h) = joiner {
        if !join_timeout(h, Duration::from_millis(STOP_JOIN_BUDGET_MS)) {
            audio_log!("[audio] WARN: owner 线程 join 超时（pw daemon stall？）；线程仍自行收尾，不存在跨线程 pw 操作");
        }
    }
}

/// join with budget；true=线程已结束。超时时保留线程（它只在自己线程里
/// 释放自己的 pw 对象，外部已无人引用），但把 JoinHandle 遗忘避免二次 join。
fn join_timeout(h: std::thread::JoinHandle<()>, budget: Duration) -> bool {
    let start = Instant::now();
    loop {
        if h.is_finished() {
            let _ = h.join();
            return true;
        }
        if start.elapsed() >= budget {
            std::mem::forget(h);
            return false;
        }
        std::thread::sleep(Duration::from_millis(10));
    }
}

/// 取走累积的 PCM（返回 [sampleRate(4), channels(4), pcm...]）。
/// 与 process 回调的互斥只在 memcpy 级别——owner 线程回调等锁最长
/// 一个缓冲拷贝的时间，poll 调用方（Java 渲染线程）同理。
pub fn poll_audio_capture() -> Option<Vec<u8>> {
    let guard = AUDIO_CAPTURE.lock().ok()?;
    let session = guard.as_ref()?;
    let mut s = session.shared.lock().ok()?;
    if s.pcm.is_empty() {
        return None;
    }
    let mut out = Vec::with_capacity(s.pcm.len() + 8);
    out.extend_from_slice(&(s.sample_rate as u32).to_le_bytes());
    out.extend_from_slice(&(s.channels as u32).to_le_bytes());
    // append：一次锁内整段转移（等价原子交换；s.pcm 变空、保留分配）
    out.append(&mut s.pcm);
    // 缓冲已取空 → 下一次溢出事件重新播报一行（与 pcm_overflow_logged 的一次性语义配套）
    s.pcm_overflow_logged = false;
    Some(out)
}

/// 返回当前音频捕获链路状态（JSON 字符串），供 Java /wl audio status 查询。
/// 覆盖全链路：是否有会话 → PID/mode → 目标节点 → 是否已 link → 回调/字节统计。
pub fn get_audio_capture_status() -> String {
    let guard = match AUDIO_CAPTURE.lock() {
        Ok(g) => g,
        Err(e) => e.into_inner(),
    };
    let Some(session) = guard.as_ref() else {
        return r#"{"active":false,"stage":"idle","mode":"none","note":"no capture session"}"#
            .to_string();
    };
    let s = match session.shared.lock() {
        Ok(s) => s,
        Err(e) => e.into_inner(),
    };

    let stage = if !s.active {
        "stopped"
    } else if s.mode == CaptureMode::Waiting {
        // 等待窗口应用出声：无流无 PCM，watchdog 周期重扫（用户裁定 2026-11-30）
        "waiting"
    } else if s.mode == CaptureMode::PerApp
        && !s.link_verified
        && !s.via_target_object
        && s.capture_events == s.bind_events
    {
        // v1.7.0：裸流已建，端口级 pw-link/Link 表验证未完成——
        // 链路尚未成立，不冒充 "linked"
        "pending_link"
    } else if s.capture_events == 0 {
        "linked_waiting_for_callback"
    } else {
        "streaming"
    };
    // Java/UI 的 mode 态：per-app / waiting / monitor-fallback（仅手动）/ none
    let mode = if s.active { s.mode.as_str() } else { "none" };

    format!(
        concat!(
            r#"{{"active":{},"stage":"{}","mode":"{}","pid":{},"#,
            r#""target_node":{},"target_name":"{}","fallback_reason":{},"#,
            r#""last_scan":{},"bind_level":{},"link_method":{},"#,
            r#""link_verified":{},"via_target_object":{},"#,
            r#""sink_node":{},"sink_name":"{}","stream_node":{},"linked":{},"#,
            r#""capture_events":{},"total_bytes":{},"pcm_overflow_drops":{},"#,
            r#""reconnects":{},"#,
            r#""sample_rate":{},"channels":{},"last_error":{}}}"#
        ),
        s.active,
        stage,
        mode,
        s.pid,
        s.target_node,
        s.target_name.replace('"', "'"),
        match &s.fallback_reason {
            Some(r) => format!("\"{}\"", r.replace('"', "'")),
            None => "null".to_string(),
        },
        match &s.last_scan {
            Some(t) => format!("\"{}\"", t.replace('"', "'")),
            None => "null".to_string(),
        },
        match &s.bind_level {
            Some(l) => format!("\"{}\"", l),
            None => "null".to_string(),
        },
        match &s.link_method {
            Some(l) => format!("\"{}\"", l),
            None => "null".to_string(),
        },
        // v1.7.0 内容归属两字段：Link 表有向验证结果 + 当前流是否 target.object 救援
        s.link_verified,
        s.via_target_object,
        s.sink_node,
        s.sink_name.replace('"', "'"),
        s.stream_node,
        s.linked,
        s.capture_events,
        s.total_bytes,
        s.pcm_overflow_drops,
        s.total_reconnects,
        s.sample_rate,
        s.channels,
        match &s.last_error {
            Some(e) => format!("\"{}\"", e.replace('"', "'")),
            None => "null".to_string(),
        }
    )
}

/// ⑥ 状态快照（status.rs audio_capture 子系统）用的轻量摘要。
/// try_lock：status 采集绝不与 mainloop/watchdog 抢锁阻塞帧循环，
/// 锁忙按 idle 处理（下一次采集再报）。
pub enum CaptureBrief {
    Idle(String),
    PerApp(String),
    /// kept: unused per user ruling 2026-11-30（自动路径不再进 monitor，仅手动可达）
    MonitorFallback(String),
    /// 等待窗口应用出声（无 PCM/无流，watchdog 重扫中）
    Waiting(String),
}

pub fn audio_capture_brief() -> CaptureBrief {
    let Ok(guard) = AUDIO_CAPTURE.try_lock() else {
        return CaptureBrief::Idle("status busy".to_string());
    };
    let Some(session) = guard.as_ref() else {
        return CaptureBrief::Idle("no capture session; see waylandcraft-audio.log".to_string());
    };
    let Ok(s) = session.shared.try_lock() else {
        return CaptureBrief::Idle("status busy".to_string());
    };
    if !s.active {
        return CaptureBrief::Idle(format!(
            "stopped (mode was {}, bytes={})",
            s.mode.as_str(),
            s.total_bytes
        ));
    }
    let common = format!(
        "node {} \"{}\" events={} bytes={} reconnects={}",
        s.target_node, s.target_name, s.capture_events, s.total_bytes, s.total_reconnects
    );
    match s.mode {
        // v1.7.0：per-app 摘要带链路证据（link=方式 verified=yes/no——
        // /wl audio status 一眼可辨"连的是不是窗口自己"）
        CaptureMode::PerApp => CaptureBrief::PerApp(format!(
            "{} link={} verified={}",
            common,
            s.link_method.as_deref().unwrap_or("pw-link(pending)"),
            if s.link_verified { "yes" } else { "no" }
        )),
        // kept: unused per user ruling 2026-11-30——monitor 仅手动通道可达
        CaptureMode::MonitorFallback => CaptureBrief::MonitorFallback(match &s.fallback_reason {
            Some(r) => format!("{} reason={}", common, r),
            None => common,
        }),
        CaptureMode::Waiting => CaptureBrief::Waiting(format!(
            "pid {} waited={}s reason={} last_scan={}",
            s.pid,
            s.waiting_since.map(|w| w.elapsed().as_secs()).unwrap_or(0),
            s.fallback_reason.as_deref().unwrap_or("?"),
            s.last_scan.as_deref().unwrap_or("(no scan yet)")
        )),
    }
}

// ── watchdog（owner 线程循环 timer，取代独立 watchdog 线程）──────────

/// 每轮需要的会话快照。
struct WatchdogSnapshot {
    mode: CaptureMode,
    pid: u32,
    target_node: u32,
    stalled: bool,
    promote_due: bool,
}

/// 循环 timer 回调（500ms）：start 同步预算兜底 + 断流自愈轮次。
/// 判据与旧 watchdog_loop 完全一致；区别有二：
///   1. 拓扑来自常驻 registry 监听（实时 global/global_remove），
///      不再也不能另起第二条 pw 连接做"每轮枚举"；
///   2. 所有重连动作在本线程执行（见 connect_capture 注释）。
fn watchdog_tick(sess_rc: &Rc<RefCell<Session>>, topo_rc: &Rc<RefCell<TopoState>>) {
    // 1) pending_start：迟到的 core.done → 立刻开始；同步预算超时 → 尽力开始
    let (begin_now, timed_out, quit) = {
        let sess = sess_rc.borrow_mut();
        let (begin_now, timed_out) = match &sess.pending_start {
            Some((_, _, since)) => {
                if sess.synced_flag.get() {
                    (true, false)
                } else {
                    (
                        since.elapsed() >= Duration::from_millis(START_SYNC_BUDGET_MS),
                        true,
                    )
                }
            }
            None => (false, false),
        };
        (begin_now, timed_out, sess.quit)
    };
    if begin_now && !quit {
        if timed_out {
            audio_log!("[audio] registry 同步等待超时，用现有拓扑尽力开始");
        }
        try_begin_start(sess_rc, topo_rc);
    }

    // 2) 断流自愈轮次（锁的粒度：快照 + 计时推进；pw 操作全部在锁外/本线程）
    let snap = {
        let (shared, quit) = {
            let sess = sess_rc.borrow();
            (sess.shared.clone(), sess.quit)
        };
        if quit {
            return;
        }
        let Ok(mut shared) = shared.lock() else { return };
        if !shared.active {
            return;
        }
        let now = Instant::now();
        let stalled = now.duration_since(shared.last_data_at) >= Duration::from_millis(STALL_MS);
        let promote_due = shared.mode == CaptureMode::MonitorFallback
            && !shared.promotion_disabled
            && shared.pid > 0
            && now.duration_since(shared.last_promotion_at) >= Duration::from_millis(PROMOTION_MS);

        // 轮次触发条件：
        // - per-app：定期重验"目标节点是否还在 / id 是否变了"。不能只靠
        //   "0 字节"判断流——PipeWire 1.4 实测：应用节点消失后 daemon 会把
        //   孤儿 capture stream 重新路由（连默认 sink monitor），process 回调
        //   继续全速投递静音数据，字节流正常但内容已不是该应用。
        //   因此无论有无数据都按周期核对；持续无数据（应用真静音）时指数
        //   退避降低轮询频率。
        // - waiting：按固定 WAIT_SCAN_MS 节拍重扫拓扑（用户裁定 2026-11-30，
        //   出声即绑）；不受 stalled 退避影响——waiting 本就无流、无数据。
        // - monitor-fallback（kept: unused per user ruling 2026-11-30，仅手动
        //   通道可达）：仅"断流（sink 变了）"或"到点尝试升级"才跑。
        let due = match shared.mode {
            CaptureMode::PerApp | CaptureMode::Waiting => now >= shared.next_check_at,
            CaptureMode::MonitorFallback => now >= shared.next_check_at && (stalled || promote_due),
        };
        if !due {
            return;
        }

        if shared.mode == CaptureMode::Waiting {
            shared.next_check_at = now + Duration::from_millis(WAIT_SCAN_MS);
        } else if shared.mode == CaptureMode::PerApp
            && !shared.link_verified
            && !shared.via_target_object
        {
            // v1.7.0 端口级建链未完成（等 Port 全局 / 已 pw-link 等 Link
            // 全局）：固定 LINK_POLL_MS≈1s 节拍推进，不参与 stalled 指数
            // 退避——此刻没字节是"链路未建"而非"应用静音"，快速建链与
            // 验证优先。
            shared.check_backoff = Duration::from_millis(CHECK_THROTTLE_MS);
            shared.next_check_at = now + Duration::from_millis(LINK_POLL_MS);
        } else if stalled {
            shared.check_backoff =
                (shared.check_backoff * 2).min(Duration::from_millis(MAX_BACKOFF_MS));
            shared.next_check_at = now + shared.check_backoff;
        } else {
            shared.check_backoff = Duration::from_millis(CHECK_THROTTLE_MS);
            shared.next_check_at = now
                + Duration::from_millis(if shared.mode == CaptureMode::PerApp {
                    REVALIDATE_MS
                } else {
                    CHECK_THROTTLE_MS
                });
        }
        if promote_due {
            shared.last_promotion_at = now;
        }

        // 分级=细节（poll 周期行，500ms tick 一条）→ verbose 档；同函数
        // 的状态迁移行（重连/降级/节点消失/升级）全部保留。
        audio_log_v!(
            "[audio] watchdog: round mode={} stalled={} promote_due={} events={} bytes={}",
            shared.mode.as_str(),
            stalled,
            promote_due,
            shared.capture_events,
            shared.total_bytes
        );
        WatchdogSnapshot {
            mode: shared.mode,
            pid: shared.pid,
            target_node: shared.target_node,
            stalled,
            promote_due,
        }
    };

    let topo = topo_rc.borrow().topo.clone();
    match snap.mode {
        CaptureMode::PerApp => watchdog_perapp(sess_rc, &topo, snap),
        // kept: unused per user ruling 2026-11-30——自动路径不再进 monitor，
        // 派发保留给手动通道可达的会话
        CaptureMode::MonitorFallback => watchdog_monitor(sess_rc, &topo, snap),
        CaptureMode::Waiting => watchdog_waiting(sess_rc, &topo, snap),
    }
}

/// waiting 态每拍：五级证据匹配重扫（exact→client→tree→name→appname），
/// 一出现播放流节点即绑定。
/// 无节点时保持静默（默认档零日志；verbose 档每轮一条候选摘要）。
fn watchdog_waiting(
    sess_rc: &Rc<RefCell<Session>>,
    topo: &PwTopology,
    snap: WatchdogSnapshot,
) {
    match waiting_scan_once(topo, snap.pid, crate::utils::read_proc_ppid, crate::utils::read_proc_comm)
    {
        WaitingEvent::Stay => {
            let comm = if snap.pid > 0 { crate::utils::read_proc_comm(snap.pid) } else { None };
            let summary = build_scan_summary(topo, snap.pid, comm.as_deref(), None);
            log_scan_verbose(topo, snap.pid, comm.as_deref(), None, "waiting");
            with_shared(sess_rc, |s| s.last_scan = Some(summary.clone()));
            audio_log_v!("[audio] waiting round: {}", summary);
        }
        WaitingEvent::Bind(m) => {
            let comm = if snap.pid > 0 { crate::utils::read_proc_comm(snap.pid) } else { None };
            let summary = build_scan_summary(topo, snap.pid, comm.as_deref(), Some(&m));
            log_scan_verbose(topo, snap.pid, comm.as_deref(), Some(&m), "waiting");
            match m.level {
                MatchLevel::Name => {
                    audio_log!("[audio] waiting: exact/client/tree 均落空，按 application.process.binary==comm 绑定（降级证据）node={}", m.node.0);
                }
                MatchLevel::Appname => {
                    let app = topo.nodes.get(&m.node.0).map(|n| n.app_name.as_str()).unwrap_or("");
                    audio_log!(
                        "[audio] waiting: exact/client/tree/name 均落空，weak-evidence appname: '{}' ∋ comm '{}'（最弱证据）node={}",
                        app,
                        comm.as_deref().unwrap_or("?"),
                        m.node.0
                    );
                }
                _ => {}
            }
            let (node_id, node_name, _) = &m.node;
            // 出声即绑 → 端口级首选（裸流 + watchdog pw-link 轮建链验证）
            match connect_capture(sess_rc, CaptureMode::PerApp, *node_id, node_name, None, BindVia::PortLink) {
                Ok(()) => {
                    audio_log!("[audio] waiting → per-app: 窗口应用出声，绑定 node={}（端口级 pw-link 建链中）", node_id);
                    log_bound_info(sess_rc, &m);
                    with_shared(sess_rc, |s| s.last_scan = Some(summary));
                }
                Err(e) => {
                    // 节点竞态消失等：保持 waiting，下一拍重试
                    with_shared(sess_rc, |s| {
                        s.last_error = Some(format!("waiting bind: {}", e));
                        s.next_check_at = Instant::now() + Duration::from_millis(WAIT_SCAN_MS);
                    });
                    audio_log!("[audio] waiting bind failed: {}", e);
                }
            }
        }
    }
}

/// per-app 重验（每轮都做）：应用重开流（节点 id 变了）→ 重连最新节点；
/// 节点消失 → 计入失败，连续达阈值退回 waiting（不再降级 monitor，裁定
/// 2026-11-30）；节点还在且 id 一致 → 链路有效（无数据只是静音）。
fn watchdog_perapp(
    sess_rc: &Rc<RefCell<Session>>,
    topo: &PwTopology,
    snap: WatchdogSnapshot,
) {
    // v1.7.0 端口级建链/验证轮（per-app 主路径状态机，替代旧"3s 零字节
    // 救援"）：等 Port 全局 → pw-link 目标→我方 → Link 表验证 link_verified；
    // CLI 不可用/端口超时 → target.object 救援 + 改连嫌疑 WARN。
    // 先于常规重验（重验换节点会重置整套建链状态）。
    perapp_link_round(sess_rc, topo);
    match find_app_stream_node(topo, snap.pid) {
        Some((node_id, node_name, _)) if node_id != snap.target_node => {
            audio_log!(
                "[audio] watchdog: per-app 节点更新 {} → {}（应用重开流），重连",
                snap.target_node,
                node_id
            );
            // 重绑新 node id：connect_capture 内 pwlink/link_verified 计数
            // 整套重置，重新走端口级首选（裸流 + pw-link + Link 验证）
            match connect_capture(sess_rc, CaptureMode::PerApp, node_id, &node_name, None, BindVia::PortLink) {
                Ok(()) => {
                    with_shared(sess_rc, |s| {
                        s.reconnect_failures = 0;
                        s.total_reconnects += 1;
                    });
                    audio_log!("[audio] watchdog: per-app 重连成功 node={}（端口级建链重启）", node_id);
                }
                Err(e) => note_reconnect_failure(sess_rc, format!("per-app reconnect: {}", e)),
            }
        }
        Some((_, _, _)) => {
            // 节点还在、id 没变 → 重绑不必要。"应用静音"的结论只在链路已
            // 成立（Link 表验证过，或救援路径由 router 建链）时才允许播报——
            // 端口级建链未完成期间本来就不该有字节，不是静音。
            // 目标有效即清零失败计数；静音只播报一次。
            let silence_note = with_shared(sess_rc, |s| {
                s.reconnect_failures = 0;
                if snap.stalled
                    && (s.link_verified || s.via_target_object)
                    && !s.silence_logged
                {
                    s.silence_logged = true;
                    true
                } else {
                    false
                }
            });
            if silence_note {
                audio_log!(
                    "[audio] watchdog: per-app 节点 {} 存活但无数据（应用静音？）— 保持链路",
                    snap.target_node
                );
            }
        }
        None => {
            // 应用节点消失（进程退了/流关了）→ 计入失败，达阈值降级
            audio_log!("[audio] watchdog: pid {} 播放流节点已消失", snap.pid);
            note_reconnect_failure(sess_rc, "app stream node gone".to_string());
        }
    }
}

/// monitor-fallback：定时探测该 pid 是否已出现应用流（应用开始出声）→ 升级
/// 回 per-app；否则 monitor 也断流时重连 sink（sink 一般不消失，少见）。
/// kept: unused per user ruling 2026-11-30——自动路径不再进入 monitor 模式，
/// 本函数仅当会话被显式手动置于 monitor 时才会派发到达。
fn watchdog_monitor(
    sess_rc: &Rc<RefCell<Session>>,
    topo: &PwTopology,
    snap: WatchdogSnapshot,
) {
    if snap.promote_due {
        if let Some((node_id, node_name, _)) = find_app_stream_node(topo, snap.pid) {
            audio_log!(
                "[audio] watchdog: 应用出现播放流 node={}，从 monitor 升级到 per-app",
                node_id
            );
            match connect_capture(sess_rc, CaptureMode::PerApp, node_id, &node_name, None, BindVia::PortLink) {
                Ok(()) => {
                    with_shared(sess_rc, |s| {
                        s.total_reconnects += 1;
                        s.reconnect_failures = 0;
                        s.fallback_reason = None;
                    });
                }
                Err(e) => {
                    with_shared(sess_rc, |s| {
                        s.last_error = Some(format!("promotion: {}", e));
                    });
                }
            }
            return;
        }
    }

    if snap.stalled {
        match find_default_sink(topo) {
            Ok((sink_node, sink_name)) if sink_node != snap.target_node => {
                audio_log!(
                    "[audio] watchdog: monitor sink 变化 {} → {}，重连",
                    snap.target_node,
                    sink_node
                );
                let reason = with_shared(sess_rc, |s| s.fallback_reason.clone());
                if let Err(e) = connect_capture(
                    sess_rc,
                    CaptureMode::MonitorFallback,
                    sink_node,
                    &sink_name,
                    reason,
                    BindVia::TargetObject,
                ) {
                    note_reconnect_failure(sess_rc, format!("monitor reconnect: {}", e));
                }
            }
            Ok(_) => {
                let note = with_shared(sess_rc, |s| {
                    if !s.silence_logged {
                        s.silence_logged = true;
                        true
                    } else {
                        false
                    }
                });
                if note {
                    audio_log!("[audio] watchdog: monitor sink 存活但无数据（整机静音）");
                }
            }
            Err(e) => note_reconnect_failure(sess_rc, format!("monitor enum sink: {}", e)),
        }
    }
}

/// per-app 重连失败计数；达 MAX_RECONNECT_FAILURES 退回 waiting。
/// 用户裁定 2026-11-30：不再降级 monitor-fallback——应用退出/断流后就安静等待，
/// 应用重新出声由 waiting 重扫自动绑定，绝不录整机的声音。
fn note_reconnect_failure(sess_rc: &Rc<RefCell<Session>>, err: String) {
    let (failures, should_wait, wait_pid) = {
        let (shared, quit) = {
            let sess = sess_rc.borrow();
            (sess.shared.clone(), sess.quit)
        };
        if quit {
            return;
        }
        let Ok(mut s) = shared.lock() else { return };
        s.last_error = Some(err.clone());
        s.reconnect_failures += 1;
        (
            s.reconnect_failures,
            s.reconnect_failures >= MAX_RECONNECT_FAILURES,
            s.pid,
        )
    };
    audio_log!(
        "[audio] watchdog: 失败 {}/{} — {}",
        failures,
        MAX_RECONNECT_FAILURES,
        err
    );
    if !should_wait {
        return;
    }
    let reason = format!(
        "per-app 连续失败 {} 次（最后: {}）— 退回 waiting，应用重新出声即自动绑回",
        failures, err
    );
    enter_waiting(sess_rc, reason);
    audio_log!("[audio] watchdog: 已退回 waiting (pid={})——不退避整机录音", wait_pid);
}

/// watchdog_tick/watchdog_* 共用的短临界区状态修改（避免到处手写
/// borrow→clone→lock 三步；**锁在闭包返回时立即释放**，闭包内禁止
/// 任何 pw 调用——由调用点纪律保证）。
fn with_shared<T>(sess_rc: &Rc<RefCell<Session>>, f: impl FnOnce(&mut AudioCaptureState) -> T) -> T {
    let shared = sess_rc.borrow().shared.clone();
    let mut s = shared.lock().unwrap_or_else(|e| e.into_inner());
    f(&mut s)
}

// ── 测试/诊断用的独立枚举（不进会话线程模型） ─────────────────────

#[cfg(test)]
/// pw_main_loop 指针的 Send 包装：libpipewire 保证 pw_main_loop_quit 可从
/// 其它线程调用（标准用法）；Rust 绑定因 NonNull 保守标记 !Send。
/// **仅** 用于 enumerate_topology（quit 之后调用方 join 回执再 drop——
/// 消除旧实现 quit-after-destroy 窗口）。
struct MainLoopPtr(*mut pipewire::sys::pw_main_loop);
#[cfg(test)]
unsafe impl Send for MainLoopPtr {}

/// 定时线程体：sleep → quit（libpipewire 允许跨线程）→ 回执。
/// 以 fn 参数整体接收 MainLoopPtr——避免 edition 2024 闭包按字段捕获裸指针
/// （字段捕获会把 !Send 的 `*mut pw_main_loop` 漏进闭包类型）。
#[cfg(test)]
fn mainloop_quit_after(ml: MainLoopPtr, delay: u64, ack: Sender<()>) {
    std::thread::sleep(Duration::from_millis(delay));
    unsafe { pipewire::sys::pw_main_loop_quit(ml.0) };
    let _ = ack.send(());
}

/// 通过 registry 枚举一次 PipeWire 拓扑（**仅供测试/诊断**）。
/// mainloop 在调用线程上 run/drop（单一所有者）；辅助线程只 quit 并回执，
/// 调用方收到回执才返回——任何线程都不会在 loop 销毁后触碰它。
#[cfg(test)]
fn enumerate_topology(collect_ms: u64) -> Result<PwTopology, String> {
    pw::init();

    let mainloop = pw::main_loop::MainLoop::new(None).map_err(|e| format!("mainloop: {}", e))?;
    let context = pw::context::Context::new(&mainloop).map_err(|e| format!("context: {}", e))?;
    let core = context.connect(None).map_err(|e| format!("connect: {}", e))?;

    let topo_state = Rc::new(RefCell::new(TopoState::default()));

    let registry = Rc::new(core.get_registry().map_err(|e| format!("registry: {}", e))?);
    let registry_weak = Rc::downgrade(&registry);

    let topo_ref = topo_state.clone();
    let _listener = registry
        .add_listener_local()
        .global(move |global| {
            // 与 session_setup 严格同款（会话与测试走同一 PwTopology 形状与
            // 同一合并逻辑，live 用例才能对拍取证）。v1.5.6：Client 缺 pid
            // 时 bind 补 info；Node info 完整合并 binary/app_name/node.name。
            // v1.7.0：Link 全局进 links 表（directed_link 验证与真机对拍源）。
            match global.type_ {
                pw::types::ObjectType::Link => {
                    topo_ref
                        .borrow_mut()
                        .topo
                        .links
                        .insert(global.id, link_entry_from_props(global.props));
                    return;
                }
                pw::types::ObjectType::Port => {
                    let node_id = prop_u32(global.props, "node.id");
                    if node_id != 0 {
                        topo_ref
                            .borrow_mut()
                            .topo
                            .ports
                            .insert(global.id, (node_id, port_is_output(global.props)));
                    }
                    return;
                }
                pw::types::ObjectType::Client => {
                    let id = global.id;
                    let (have_pid, already_bound) = {
                        let mut t = topo_ref.borrow_mut();
                        let e = t.topo.clients.entry(id).or_default();
                        merge_client_props(e, |k| global.props.and_then(|p| p.get(k)));
                        let p = e.pid != 0;
                        (p, t.bound.contains_key(&id))
                    };
                    if have_pid || already_bound {
                        return;
                    }
                    let Some(reg) = registry_weak.upgrade() else { return };
                    if let Ok(client) = reg.bind::<pw::client::Client, _>(global) {
                        let st = topo_ref.clone();
                        let cl = client
                            .add_listener_local()
                            .info(move |info| {
                                let Some(props) = info.props() else { return };
                                if let Some(e) = st.borrow_mut().topo.clients.get_mut(&id) {
                                    merge_client_props(e, |k| props.get(k));
                                }
                            })
                            .register();
                        topo_ref.borrow_mut().bound.insert(id, (Box::new(client), Box::new(cl)));
                    }
                    return;
                }
                _ => {}
            }
            if global.type_ != pw::types::ObjectType::Node {
                return;
            }
            let mut entry = NodeEntry::default();
            merge_node_props(&mut entry, |k| global.props.and_then(|p| p.get(k)));
            if entry.media_class.is_empty() {
                return;
            }
            let node_id = global.id;
            let worth = node_worth_binding(&entry.media_class);
            {
                let mut t = topo_ref.borrow_mut();
                t.topo.nodes.insert(node_id, entry);
                if !worth || t.bound.contains_key(&node_id) {
                    return;
                }
            }
            let Some(reg) = registry_weak.upgrade() else { return };
            if let Ok(node) = reg.bind::<pw::node::Node, _>(global) {
                let st = topo_ref.clone();
                let nl = node
                    .add_listener_local()
                    .info(move |info| {
                        if let Some(props) = info.props() {
                            if let Some(entry) = st.borrow_mut().topo.nodes.get_mut(&node_id) {
                                merge_node_props(entry, |k| props.get(k));
                            }
                        }
                    })
                    .register();
                topo_ref.borrow_mut().bound.insert(node_id, (Box::new(node), Box::new(nl)));
            }
        })
        .register();

    let (quit_done_tx, quit_done_rx) = mpsc::channel();
    let ml_ptr = MainLoopPtr(mainloop.as_raw_ptr());
    let quiter = std::thread::Builder::new()
        .name("wc-audio-enum-quit".to_string())
        .spawn(move || mainloop_quit_after(ml_ptr, collect_ms, quit_done_tx))
        .map_err(|e| format!("spawn: {}", e))?;

    mainloop.run();

    // 等 quit 调用真正返回（消除 quit-after-destroy 窗口）；join 是权威汇合。
    let _ = quit_done_rx.recv_timeout(Duration::from_secs(5));
    let _ = quiter.join();

    // 以下全部在调用线程：run 已返回 + quiter 已退出，无并发 pw 引用。
    // 依赖反向释放：listener → proxies → registry → core → context → mainloop。
    let topo = topo_state.borrow().topo.clone();
    drop(_listener);
    topo_state.borrow_mut().bound.clear();
    drop(registry);
    drop(core);
    drop(context);
    drop(mainloop);
    Ok(topo)
}

/// 判断一个 media.class 是否是**应用音频播放流**（要捕获的目标）。
///
/// **v1.5.5 方向反转（live pw-dump 取证 2026-11-30，PipeWire 1.4.2）**：
/// PipeWire 流类名按"数据流向图"命名——应用播放是把 PCM **输出**进图，
/// media.class = `Stream/Output/Audio`（pw-dump：node 82/85 两个应用播放流
/// 均为 Stream/Output/Audio）；`Stream/Input/Audio` 是 **capture 流**
/// （我方 wc-audio-capture、以及应用的麦克风输入），捕获目标是它的消费端，
/// 绝不能当播放流绑。此前版本把两者弄反，导致 per-app 候选恒 0。
///
/// - 播放流：`starts_with("Stream/Output")` 且含 "Audio"（排除同前缀的
///   `Stream/Output/Video`、`Stream/Output/Midi`——非 PCM 负载，直连必错）。
/// - 旧版命名 `Audio/Stream`（无方向前缀）继续按播放流兼容，但排除
///   `Stream/Input*` 前缀变体（那是 capture）。
/// - 设备节点（Audio/Sink、Audio/Source）与 `Stream/Input*` 不算。
fn is_playback_stream_class(media_class: &str) -> bool {
    let is_audio = media_class.contains("Audio");
    if !is_audio {
        return false;
    }
    if media_class.starts_with("Stream/Input") {
        return false; // capture 流（我方流/麦克风）——绝不作播放目标
    }
    media_class.starts_with("Stream/Output") || media_class.contains("Audio/Stream")
}

/// 播放流匹配的证据级别（v1.5.4 恢复 v1.4.9 的精确优先 + v1.5.5 增补
/// client 级 + v1.5.6 增补 appname 最弱级，见 find_app_stream_tiered 文档）。
/// 透出到日志/状态 JSON（bind_level ∈ exact|client|tree|name|appname）。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum MatchLevel {
    /// 节点 application.process.id == 窗口 pid（v1.4.9 唯一判据，实测能用）
    Exact,
    /// 节点无自身 pid 时，其 client.id 指向的 Client props
    /// application.process.id == 窗口 pid。live pw-dump 证据（2026-11-30）：
    /// 直连 PipeWire 的应用（node 85 node.pid=None）真 pid 只在 client 86
    /// 的 props 里——不收录 client 表这类应用永远只能靠 name 兜底。
    /// 强度仅次于 exact（client props 是 daemon 记录的连接者 pid，确定性高）。
    Client,
    /// /proc PPid 链祖先/后代关系（多进程浏览器子进程出声的补充通道）
    Tree,
    /// `application.process.binary` == /proc comm（大小写归一）——**强证据**
    /// 名字级：binary 是 daemon/libpulse 记录的进程可执行名，与 comm 同源。
    /// PulseAudio 代理应用如 Chrome：node/client 都只有 pipewire-pulse 的
    /// pid 190，靠 binary=chrome ↔ comm=chrome 命中。
    /// v1.5.6：仅认 binary 槽——旧版把 application.name 混进同一槽做相等
    /// 比较，证据强度无从区分（"Google Chrome" != "chrome" 本该走弱级）。
    Name,
    /// v1.5.6 新增最弱级：binary 槽缺席时，`application.name` 整 token 覆盖
    /// comm（"Google Chrome" ∋ "chrome"）。仅当 exact/client/tree/name
    /// 全空才允许命中；绑定时必须留痕 "weak-evidence appname"（人眼复核
    /// 入口，多同名应用机器上这是唯一可能错绑的级别）。
    Appname,
}

impl MatchLevel {
    fn as_str(self) -> &'static str {
        match self {
            MatchLevel::Exact => "exact",
            MatchLevel::Client => "client",
            MatchLevel::Tree => "tree",
            MatchLevel::Name => "name",
            MatchLevel::Appname => "appname",
        }
    }
}

/// 非字母数字切 token（调用方负责已小写归一）。
fn name_tokens(s: &str) -> impl Iterator<Item = &str> {
    s.split(|c: char| !c.is_ascii_alphanumeric()).filter(|t| !t.is_empty())
}

/// appname 弱级判据（纯函数，可单测）：`application.name` 与 /proc comm 的
/// **整 token 相等**覆盖关系，两个方向：
/// - app 名 token 化后含 comm："Google Chrome" ∋ "chrome"；
/// - comm token 化后含整段 app 名：comm "org.chromium.chrome" ∋ "chrome"。
/// 绝不做子串匹配（"Chromecast" 对 comm "chrome" 必须不命中——子串会把
/// 所有 chromium 系产品误吸进 Chrome 窗口）。
fn appname_covers(app_name: &str, comm: &str) -> bool {
    let app = app_name.trim().to_lowercase();
    let com = comm.trim().to_lowercase();
    if app.is_empty() || com.is_empty() {
        return false;
    }
    name_tokens(&app).any(|t| t == com) || name_tokens(&com).any(|t| t == app)
}

/// 分级匹配结果：命中级别 + (node_id, node_name, media_class)。
#[derive(Debug, Clone, PartialEq, Eq)]
struct TieredMatch {
    level: MatchLevel,
    node: (u32, String, String),
}

/// 按 PID 匹配该应用的播放流节点，返回 (node_id, node_name, media_class)。
/// 分级判定的薄包装（级别信息丢弃）——boot/watchdog 用带级别的
/// find_app_stream_tiered，本函数保留给只要节点的调用点。
fn find_app_stream_node(topo: &PwTopology, pid: u32) -> Option<(u32, String, String)> {
    find_app_stream_tiered(topo, pid, crate::utils::read_proc_ppid, crate::utils::read_proc_comm)
        .map(|m| m.node)
}

/// **v1.5.6 五级匹配（v1.5.5 四级 + appname 最弱级，用户真机取证修订）**：
/// v1.5.4 的三级建立在"播放流=Stream/Input"的错误判据上（候选恒 0，见文件头
/// pw-dump 取证），且缺少 client 层——直连 PipeWire 的应用 node props 没有
/// 自身 pid（pw-dump node 85 node.pid=None），真 pid 只在 client props 里。
/// v1.5.5 判据反转后又栽在 global props 稀疏 + info 只合并 pid 上（binary
/// 恒空 → name 级恒 miss，logs/2026-11-30-4.log）——数据源由本次
/// merge_node_props 修复，匹配层收紧证据分级。
/// 证据强度降序（同级内取 id 最大 = PipeWire node id 单调递增 = 最新一条流）：
/// 1. **exact**：`node_pid == target_pid`（7c0ba57 原语义，永不覆盖）；
/// 2. **client**（仅 exact 零候选）：node 的 `client.id` 指向的 Client
///    `application.process.id == target_pid`。daemon 记录的连接进程，确定性
///    只次于节点自带 pid；
/// 3. **tree**（仅前两级零候选）：/proc PPid 链互为祖先/后代
///    （深度上限 16；绝不横向扩链，见 utils::pid_tree_related）；
/// 4. **name**（仅前 3 级零候选）：`application.process.binary` ==
///    /proc comm（大小写归一）——**强证据**名级（binary 与 comm 同源，
///    daemon 记录）。PulseAudio 代理应用（Chrome→pipewire-pulse pid 190
///    遮蔽真 pid）即靠本级命中；
/// 5. **appname**（末级，仅前 4 级零候选，v1.5.6 新增）：binary 槽**缺席**
///    时，`application.name` 整 token 覆盖 comm（"Google Chrome" ∋
///    "chrome"）——最弱证据，调用方必须 verbose 留痕；binary 在场但不等
///    时绝不回落本级（强证据槽可信：说明这就是别的应用的流）。
fn find_app_stream_tiered<P, C>(
    topo: &PwTopology,
    pid: u32,
    parent_of: P,
    comm_of: C,
) -> Option<TieredMatch>
where
    P: Fn(u32) -> Option<u32>,
    C: Fn(u32) -> Option<String>,
{
    if pid == 0 {
        return None; // PID 未知 → 无从按应用匹配（waiting 兜底，绝不 monitor）
    }
    // 应用名兜底的比较目标：一次 /proc 读取，大小写归一
    let target_comm = comm_of(pid).map(|c| c.trim().to_lowercase());

    let mut exact_best: Option<(u32, String, String)> = None;
    let mut client_best: Option<(u32, String, String)> = None;
    let mut tree_best: Option<(u32, String, String)> = None;
    let mut name_best: Option<(u32, String, String)> = None;
    let mut appname_best: Option<(u32, String, String)> = None;
    for (id, node) in &topo.nodes {
        if !is_playback_stream_class(&node.media_class) {
            continue;
        }
        // 第 1 级：精确 pid 相等（v1.4.9 判据）——命中即入 exact，不再看其它级
        if node.pid == pid {
            if exact_best.as_ref().is_none_or(|(bid, _, _)| *bid < *id) {
                exact_best = Some((*id, node.name.clone(), node.media_class.clone()));
            }
            continue;
        }
        // 第 2 级：client 解析（node 无自身 pid 或 pid 是代理进程的，查它的
        // client 是谁建的连接）。client_id==0/表里没有/pid 未收录 → 不参与。
        if node.client_id != 0
            && topo.clients.get(&node.client_id).is_some_and(|c| c.pid == pid)
        {
            if client_best.as_ref().is_none_or(|(bid, _, _)| *bid < *id) {
                client_best = Some((*id, node.name.clone(), node.media_class.clone()));
            }
            continue;
        }
        // 第 3 级：进程树（不含相等——第 1 级已收）
        if node.pid != 0 && crate::utils::pid_tree_related(node.pid, pid, &parent_of) {
            if tree_best.as_ref().is_none_or(|(bid, _, _)| *bid < *id) {
                tree_best = Some((*id, node.name.clone(), node.media_class.clone()));
            }
            continue;
        }
        // 第 4/5 级：名字证据。binary 在场 → 只允许 name 级（强证据槽可信，
        // 不等就是不等于，绝不回落 appname 弱推断）；binary 缺席 → 允许
        // appname 级（application.name 整 token 覆盖）。
        if let Some(tc) = &target_comm {
            if !node.binary.is_empty() {
                if node.binary.to_lowercase() == *tc
                    && name_best.as_ref().is_none_or(|(bid, _, _)| *bid < *id)
                {
                    name_best = Some((*id, node.name.clone(), node.media_class.clone()));
                }
            } else if appname_covers(&node.app_name, tc)
                && appname_best.as_ref().is_none_or(|(bid, _, _)| *bid < *id)
            {
                appname_best = Some((*id, node.name.clone(), node.media_class.clone()));
            }
        }
    }
    // 证据强度排序：exact > client > tree > name > appname；
    // 级别越低绝不覆盖越高的命中
    exact_best
        .map(|node| TieredMatch { level: MatchLevel::Exact, node })
        .or_else(|| client_best.map(|node| TieredMatch { level: MatchLevel::Client, node }))
        .or_else(|| tree_best.map(|node| TieredMatch { level: MatchLevel::Tree, node }))
        .or_else(|| name_best.map(|node| TieredMatch { level: MatchLevel::Name, node }))
        .or_else(|| appname_best.map(|node| TieredMatch { level: MatchLevel::Appname, node }))
}

/// pw-link 端口配对（纯函数，可单测）：目标播放节点的**输出端口**
/// × 我方 capture 节点的**输入端口**。
///
/// PipeWire 里播放流（Stream/Output）把 PCM 从它的 output port 推向下游；
/// 我方 capture stream（Stream/Input）从它的 input port 拉。v1.7.0 首选连法
/// 就是显式建这一条边：裸流建好后 `pw-link <out_port> <in_port>` 定向强连
/// （fan-out——应用→sink 原连线不动、本机照常外放，我方只是旁路分一路，
/// 链路内容必为目标节点自身；v0.8.4 即此路径，本机验证可行）。
/// 同级取 id 最小（端口枚举序稳定；多声部取第一对即可先通）。
fn find_port_pair(topo: &PwTopology, target_node: u32, our_node: u32) -> Option<(u32, u32)> {
    if target_node == 0 || our_node == 0 {
        return None;
    }
    let mut out_port: Option<u32> = None;
    let mut in_port: Option<u32> = None;
    for (port_id, (node_id, is_output)) in &topo.ports {
        if *node_id == target_node && *is_output {
            out_port = Some(match out_port {
                Some(best) => best.min(*port_id),
                None => *port_id,
            });
        } else if *node_id == our_node && !*is_output {
            in_port = Some(match in_port {
                Some(best) => best.min(*port_id),
                None => *port_id,
            });
        }
    }
    match (out_port, in_port) {
        (Some(o), Some(i)) => Some((o, i)),
        _ => None,
    }
}

/// Link 表有向边检查（纯函数，可单测）：存在一条 target_node 的端口 →
/// our_node 的端口 的 Link？返回 Some(link global id)。
///
/// v1.7.0 内容归属验证：target.object 直连若被 router 退化为 sink monitor
/// 连法，表里的有向边是 **sink→我方**——本检查找"target→我方"永不成立，
/// link_verified 诚实保持 no（救援路径再叠加 bytes>0 的 reroute WARN）；
/// 端口级 pw-link 成功则该边必然存在。link props 的 node 键优先，缺席经
/// ports 表反查补齐（Port global 与 Link 同步可靠收录）。target/our 未就位
/// （0，绑定竞态/流未注册）→ 恒 None，不误报已验证。
fn directed_link_present(topo: &PwTopology, target_node: u32, our_node: u32) -> Option<u32> {
    if target_node == 0 || our_node == 0 {
        return None;
    }
    for (id, l) in &topo.links {
        let out_node = link_side_node(topo, l.output_node, l.output_port);
        let in_node = link_side_node(topo, l.input_node, l.input_port);
        if out_node == target_node && in_node == our_node {
            return Some(*id);
        }
    }
    None
}

/// Link 一侧（output 或 input）→ 归属 node id：props 的 link.*.node 优先，
/// 缺席时经 ports 表用 port id 反查；两边都查不到 → 0（不匹配任何节点）。
fn link_side_node(topo: &PwTopology, node_from_props: u32, port_id: u32) -> u32 {
    if node_from_props != 0 {
        return node_from_props;
    }
    topo.ports.get(&port_id).map(|(n, _)| *n).unwrap_or(0)
}

/// per-app 建链/验证轮决策（纯函数，可单测；v1.7.0 主路径状态机，替代旧
/// "3s 零字节救援"语义）。执行动作（端口枚举/CLI/重建流）由
/// perapp_link_round 完成。
#[derive(Debug, PartialEq, Eq)]
enum PwlinkStep {
    /// 不动作：已记账验证 / CLI 后等 Link 全局 / 救援路径等 router 建链
    Idle,
    /// 端口对已齐且未执行过 → `pw-link <目标output端口> <我方input端口>`
    /// （主连接动作，内容归属的构造性保证）
    Link,
    /// Port 全局未到齐且窗口未超 → 下一拍重试（不消耗额度）
    WaitPorts,
    /// 等端口超 PORTS_WAIT_MS 窗口 → target.object+AUTOCONNECT 救援重建
    Fallback,
    /// Link 表出现"目标→我方"有向边 → 记账 link_verified=yes/link_method
    /// （成功 INFO，本轮绑定一次）
    Verified,
}

/// - `link_seen`：directed_link_present 命中——有向边存在即归属证据，不论
///   谁建（pw-link / 救援后 router / 外部 pw-link 手工）；
/// - `verified`：link_verified 已记账（防成功 INFO 每拍重复）；
/// - `via_target_object`：当前流是救援/monitor 连法——不主动建链，只等
///   link_seen；"字节在流而无有向边"的嫌疑 WARN 由调用方负责；
/// - `cli_done`：本目标节点已执行过 pw-link CLI（等 Link 全局到达；换节点/
///   重绑由 connect_capture 重置）；
/// - `ports_ready`：find_port_pair 双边齐；
/// - `bound_ago_ms`：绑定后经过时长（PORTS_WAIT_MS 判据）。
fn pwlink_step(
    link_seen: bool,
    verified: bool,
    via_target_object: bool,
    cli_done: bool,
    ports_ready: bool,
    bound_ago_ms: u64,
) -> PwlinkStep {
    if link_seen {
        // 有向边存在：首次 Verified，之后 Idle
        return if verified { PwlinkStep::Idle } else { PwlinkStep::Verified };
    }
    if verified || via_target_object || cli_done {
        // verified 而有向边又消失（端口重建竞态/手工 unlink）：罕见，交给
        // 重验轮处理（节点变化→重绑重建流即整套重置）；本轮不重复 CLI。
        return PwlinkStep::Idle;
    }
    if ports_ready {
        return PwlinkStep::Link;
    }
    if bound_ago_ms >= PORTS_WAIT_MS {
        return PwlinkStep::Fallback;
    }
    PwlinkStep::WaitPorts
}

/// pw-link CLI 错误分类（v1.7.0 救援决策依据）：Unavailable=pw-link 无法
/// 启动（pipewire-utils 未装）；Failed=执行报错（端口消失/daemon 拒绝）。
/// 两种都立即转 target.object 救援，但日志分开留痕（排障语义不同）。
enum PwCliError {
    Unavailable(String),
    Failed(String),
}

/// owner 线程执行的端口级定向强连（v0.8.4 已在本机验证可行的路径，
/// v1.7.0 升为主连接动作）：`pw-link <target 输出端口 id> <我方输入端口 id>`。
/// CLI 短暂阻塞主循环（pw-link 只做一次 registry 往返，毫秒级），每目标
/// 节点至多一次——不在每拍热路径。
fn pw_cli_link(out_port: u32, in_port: u32) -> Result<(), PwCliError> {
    let out = std::process::Command::new("pw-link")
        .arg(out_port.to_string())
        .arg(in_port.to_string())
        .output()
        .map_err(|e| {
            PwCliError::Unavailable(format!(
                "pw-link 不可执行（pipewire-utils 未装？）: {}",
                e
            ))
        })?;
    if !out.status.success() {
        let stderr = String::from_utf8_lossy(&out.stderr);
        return Err(PwCliError::Failed(format!("pw-link failed: {}", stderr.trim())));
    }
    Ok(())
}

/// per-app 建链/验证轮（v1.7.0 主路径；watchdog_perapp 每拍调用）：
/// - Link：双方 Port 全局齐 → pw-link 目标→我方。CLI 失败（不可用/报错）
///   → 立即 target.object 救援重建（同节点不反复重试）。
/// - Verified：Link 表确认"目标节点端口→我方节点端口"有向边 →
///   link_verified=yes + link_method 记账 + LINK INFO（内容归属证明）。
/// - WaitPorts：端口时序未到 → 下拍（watchdog_tick 建链期固定 ~1s 节拍）。
/// - Fallback：等端口窗口超时 → target.object 救援重建。
/// - 救援路径 Idle：字节在流、窗口超、Link 表仍无目标→我方边 →
///   monitor 改连嫌疑 WARN 一行（v1.6.0 假阳性的现场直证，每绑定一次）。
fn perapp_link_round(sess_rc: &Rc<RefCell<Session>>, topo: &PwTopology) {
    let (step, bind_level) = with_shared(sess_rc, |s| {
        let cli_done = s.pwlink_tried_node != 0 && s.pwlink_tried_node == s.target_node;
        (
            pwlink_step(
                directed_link_present(topo, s.target_node, s.stream_node).is_some(),
                s.link_verified,
                s.via_target_object,
                cli_done,
                find_port_pair(topo, s.target_node, s.stream_node).is_some(),
                s.bound_at.elapsed().as_millis() as u64,
            ),
            s.bind_level.clone(),
        )
    });

    match step {
        PwlinkStep::Idle => {
            // 救援路径的改连嫌疑：出字节（本轮基线后有 process 回调）且
            // 窗口已过，Link 表却没有"目标→我方"的边。
            let warn = with_shared(sess_rc, |s| {
                if s.mode != CaptureMode::PerApp
                    || !s.via_target_object
                    || s.link_verified
                    || s.monitor_reroute_warned
                {
                    return false;
                }
                if s.capture_events > s.bind_events
                    && s.bound_at.elapsed() >= Duration::from_millis(REROUTE_WARN_MS)
                {
                    s.monitor_reroute_warned = true;
                    true
                } else {
                    false
                }
            });
            if warn {
                let (target, our) = with_shared(sess_rc, |s| (s.target_node, s.stream_node));
                // 分级=失败行（假阳性直证——旧版此形态被当"捕获正常"）：保留。
                audio_log!(
                    "[audio] WARN target.object 救援路径：字节在流但 Link 表无 node {} → 我方 capture 节点 {} 的有向边——router 很可能把流接去了 sink monitor（内容=整机混音），link_verified=no 维持诚实",
                    target, our
                );
            }
        }
        PwlinkStep::WaitPorts => {
            let (target, our) = with_shared(sess_rc, |s| (s.target_node, s.stream_node));
            audio_log_v!(
                "[audio] pw-link 等待端口枚举：target={} our_stream={} ports_in_topo={} links_in_topo={}（{}ms 后转 target.object 救援）",
                target, our, topo.ports.len(), topo.links.len(), PORTS_WAIT_MS
            );
        }
        PwlinkStep::Verified => {
            let (via_to, target, our) = with_shared(sess_rc, |s| {
                s.link_verified = true;
                if s.link_method.is_none() {
                    s.link_method = Some(if s.pwlink_tried_node == s.target_node {
                        "pw-link".to_string()
                    } else {
                        // CLI 没打过却出现有向边：外部工具/桌面策略替我们连的
                        // ——归属同样成立，但方式必须如实记
                        "external".to_string()
                    });
                }
                (s.via_target_object, s.target_node, s.stream_node)
            });
            let link_id = directed_link_present(topo, target, our).unwrap_or(0);
            // 分级=里程碑（内容归属验证，每轮绑定一次）：保留。
            audio_log!(
                "[audio] LINK verified: node {} -> 我方 capture 节点 {} 有向 Link（link global id={}，link={}，level={}）— link_verified=yes",
                target, our, link_id,
                if via_to { "target.object" } else { "pw-link" },
                bind_level.as_deref().unwrap_or("?")
            );
        }
        PwlinkStep::Link => {
            let (target, our) = with_shared(sess_rc, |s| (s.target_node, s.stream_node));
            let Some((out_port, in_port)) = find_port_pair(topo, target, our) else {
                // 本轮内端口消失（应用重开流竞态）：下一拍重验轮会处理
                return;
            };
            match pw_cli_link(out_port, in_port) {
                Ok(()) => {
                    with_shared(sess_rc, |s| s.pwlink_tried_node = s.target_node);
                    // 分级=里程碑（主连接动作，每节点一次）：保留。
                    audio_log!(
                        "[audio] pw-link 主连接执行：pw-link {} {}（target {} 输出端口 → 我方 {} 输入端口）— 等 Link 全局验证",
                        out_port, in_port, target, our
                    );
                }
                Err(e) => {
                    let (kind, msg) = match e {
                        PwCliError::Unavailable(m) => ("不可执行", m),
                        PwCliError::Failed(m) => ("执行失败", m),
                    };
                    with_shared(sess_rc, |s| {
                        s.pwlink_tried_node = s.target_node; // 同节点不每拍重试
                        s.last_error = Some(format!("pw-link {}: {}", kind, msg));
                    });
                    audio_log!(
                        "[audio] pw-link {}：{} — 降级 target.object+AUTOCONNECT 救援",
                        kind, msg
                    );
                    target_object_rescue(sess_rc, target);
                }
            }
        }
        PwlinkStep::Fallback => {
            let (target, our) = with_shared(sess_rc, |s| (s.target_node, s.stream_node));
            audio_log!(
                "[audio] 端口 {}ms 未齐（target={} our={} ports_in_topo={}）— 降级 target.object+AUTOCONNECT 救援",
                PORTS_WAIT_MS, target, our, topo.ports.len()
            );
            target_object_rescue(sess_rc, target);
        }
    }
}

/// target.object 救援重建（v1.7.0 降级备选）：connect_capture 以
/// BindVia::TargetObject 重建流并整套重置建链状态（via_target_object=true、
/// link_method="target.object"、link_verified=false）。之后这条连接究竟连到
/// 目标节点还是 sink monitor，由 Link 表有向验证裁决（Idle 路径 WARN）。
fn target_object_rescue(sess_rc: &Rc<RefCell<Session>>, target: u32) {
    let name = with_shared(sess_rc, |s| s.target_name.clone());
    match connect_capture(
        sess_rc,
        CaptureMode::PerApp,
        target,
        &name,
        None,
        BindVia::TargetObject,
    ) {
        Ok(()) => audio_log!(
            "[audio] target.object 救援重建完成：node={}（内容归属以 Link 表验证为准）",
            target
        ),
        Err(e) => with_shared(sess_rc, |s| {
            s.last_error = Some(format!("target.object 救援重连: {}", e))
        }),
    }
}

/// waiting 态每拍的纯决策（可单测）：pid 未知 / 五级全落空 → Stay（继续等，
/// 无流无 PCM 零日志）；任一命中 → Bind（owner 线程随即 connect_capture）。
#[derive(Debug, PartialEq, Eq)]
enum WaitingEvent {
    Stay,
    Bind(TieredMatch),
}

fn waiting_scan_once<P, C>(topo: &PwTopology, pid: u32, parent_of: P, comm_of: C) -> WaitingEvent
where
    P: Fn(u32) -> Option<u32>,
    C: Fn(u32) -> Option<String>,
{
    match find_app_stream_tiered(topo, pid, parent_of, comm_of) {
        Some(m) => WaitingEvent::Bind(m),
        None => WaitingEvent::Stay,
    }
}

/// 找系统默认输出 sink（monitor fallback 目标）。
///
/// 捕获目标 = sink 的 monitor 端口：PipeWire 每个输出设备（Audio/Sink）自带一个
/// monitor，能录到"所有正在往该设备播放的声音"。设置 target.object 指向 sink 后，
/// capture stream 用 AUTOCONNECT 自动连 monitor，无需 pw-link 手动连接。
///
/// 多 sink 时（HDMI + 耳机）选第一个；全部 dump 到日志便于核对。
fn find_default_sink(topo: &PwTopology) -> Result<(u32, String), String> {
    let mut sinks: Vec<(u32, String)> = topo
        .nodes
        .iter()
        .filter(|(_, n)| n.media_class == "Audio/Sink")
        .map(|(id, n)| (*id, n.name.clone()))
        .collect();

    // 精确 "Audio/Sink" 匹配不到时，兜底用 contains（某些版本可能带后缀）
    if sinks.is_empty() {
        sinks = topo
            .nodes
            .iter()
            .filter(|(_, n)| n.media_class.contains("Audio/Sink"))
            .map(|(id, n)| (*id, n.name.clone()))
            .collect();
    }
    sinks.sort();

    // 分级=细节（sink 枚举 dump；本函数在 watchdog 降级/重连路径会被
    // 周期性调用）→ verbose 档；空集 Err（失败证据）保留。
    for (id, name) in &sinks {
        audio_log_v!("[audio] candidate sink: id={} name={}", id, name);
    }

    if sinks.is_empty() {
        return Err("no Audio/Sink node found — PipeWire 可能没在跑，或没有音频输出设备".to_string());
    }

    // 选第一个（通常即默认输出）；如需精确默认 sink 可后续读 metadata default.audio.sink
    let (id, name) = sinks.remove(0);
    Ok((id, name))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn topo(entries: &[(u32, &str, u32, &str)]) -> PwTopology {
        topo_np(entries, &[])
    }

    /// 带 application.process.binary（name 级强证据槽）的拓扑构造。
    /// binaries 按 entries 顺序对齐；缺省空串。app_name/client_id 缺省空/0。
    fn topo_np(entries: &[(u32, &str, u32, &str)], binaries: &[&str]) -> PwTopology {
        topo_c(entries, binaries, &[], &[], &[])
    }

    /// 完整拓扑构造：binary/app_name 两个证据槽由对齐切片提供，client_id
    /// 由 clients 提供（clients[i] = entries[i] 的 client.id，缺省 0），
    /// 外加 client id→(pid) 表与 ports 表 (port_id → (node_id, is_output))。
    fn topo_c(
        entries: &[(u32, &str, u32, &str)],
        binaries: &[&str],
        app_names: &[&str],
        clients: &[(u32, (u32, u32))], // node_id → (client_id, client pid)
        ports: &[(u32, (u32, bool))],  // port_id → (node_id, is_output)
    ) -> PwTopology {
        let mut nodes = HashMap::new();
        let mut clients_map = HashMap::new();
        for (i, (id, mc, pid, name)) in entries.iter().enumerate() {
            let binary = binaries.get(i).copied().unwrap_or("");
            let app_name = app_names.get(i).copied().unwrap_or("");
            let (client_id, client_pid) = clients
                .iter()
                .find(|(nid, _)| nid == id)
                .map(|(_, v)| *v)
                .unwrap_or((0, 0));
            nodes.insert(
                *id,
                NodeEntry {
                    media_class: mc.to_string(),
                    pid: *pid,
                    name: name.to_string(),
                    binary: binary.to_string(),
                    app_name: app_name.to_string(),
                    client_id,
                },
            );
            if client_id != 0 {
                clients_map.insert(client_id, ClientEntry { pid: client_pid, binary: String::new() });
            }
        }
        PwTopology {
            nodes,
            clients: clients_map,
            ports: ports.iter().copied().collect(),
            links: HashMap::new(),
        }
    }

    /// 假 PPid 映射（A1 进程树单测专用，不触 /proc）。
    fn fake_parents(map: &[(u32, u32)]) -> impl Fn(u32) -> Option<u32> + '_ {
        move |p| map.iter().find(|(c, _)| *c == p).map(|(_, pp)| *pp)
    }

    /// 无树关系、无名字线索的纯环境（等价 v1.4.9 精确匹配语义——
    /// 注意 pid_tree_related 自反仍命中相等，但相等节点已被 exact 级先收，
    /// 结果与 7c0ba57 的 `node_pid == pid` 过滤完全一致）。
    fn find_app_exact(topo: &PwTopology, pid: u32) -> Option<(u32, String, String)> {
        find_app_stream_tiered(topo, pid, |_| None, |_| None).map(|m| m.node)
    }

    /// 带级别的四级匹配（默认无 client/树/名线索）。
    fn find_app_tiered(topo: &PwTopology, pid: u32) -> Option<TieredMatch> {
        find_app_stream_tiered(topo, pid, |_| None, |_| None)
    }

    /// v1.5.5 判据反转（**live pw-dump 取证 2026-11-30，PipeWire 1.4.2**）：
    /// 应用播放流 = `Stream/Output/Audio`（用户机器 node 82 Chrome[pulse 代理]
    /// 与 node 85[直连 pw 应用] 实测都是 Stream/Output/Audio）；
    /// `Stream/Input/Audio` 是 capture 流（我方 wc-audio-capture 自身、麦克风），
    /// 必须排除。旧红线 `assert!(!is_playback_stream_class("Stream/Output/Audio"))`
    /// 正是 37d5e56 以来 per-app 候选恒 0 的元凶——audio.log
    /// "candidates=0 [no playback stream nodes]" 的直接原因。
    #[test]
    fn playback_class_modern_and_legacy() {
        assert!(is_playback_stream_class("Stream/Output/Audio"));
        assert!(is_playback_stream_class("Stream/Output/Audio/1")); // 带后缀变体
        assert!(is_playback_stream_class("Audio/Stream")); // 旧版命名（无方向前缀）
        // 反向排除：capture 流（我方流）/ 设备 / 非音频流
        assert!(!is_playback_stream_class("Stream/Input/Audio"));
        assert!(!is_playback_stream_class("Stream/Input/Audio/1"));
        assert!(!is_playback_stream_class("Audio/Sink"));
        assert!(!is_playback_stream_class("Audio/Source"));
        assert!(!is_playback_stream_class("Stream/Output/Video"));
        assert!(!is_playback_stream_class("Stream/Output/Midi"));
        assert!(!is_playback_stream_class("Stream/Input/Video"));
        assert!(!is_playback_stream_class("Stream/Input/Midi"));
    }

    #[test]
    fn per_app_picks_newest_node_of_same_pid() {
        // PipeWire node id 单调递增 → 最大 id = 应用最新打开的播放流
        let t = topo(&[
            (60, "Stream/Output/Audio", 1000, "papay-output.60"),
            (75, "Stream/Output/Audio", 1000, "papay-output.75"),
            (66, "Stream/Output/Audio", 1000, "papay-output.66"),
        ]);
        let (id, name, _mc) = find_app_exact(&t, 1000).expect("match");
        assert_eq!(id, 75);
        assert_eq!(name, "papay-output.75");
    }

    #[test]
    fn per_app_ignores_other_pid_capture_and_devices() {
        let t = topo(&[
            (10, "Stream/Output/Audio", 2000, "other-app"),        // 别的进程
            (11, "Stream/Input/Audio", 1000, "our-capture"),     // 我们自己的 capture 流
            (12, "Audio/Sink", 0, "alsa_output"),                 // 设备
            (13, "Stream/Output/Audio", 1000, "target-app"),       // 目标
        ]);
        let (id, _, _) = find_app_exact(&t, 1000).expect("match");
        assert_eq!(id, 13);
    }

    #[test]
    fn legacy_class_matched_when_only_candidate() {
        let t = topo(&[(30, "Audio/Stream", 1000, "legacy-app")]);
        assert!(find_app_exact(&t, 1000).is_some());
    }

    #[test]
    fn pid_zero_never_matches() {
        let t = topo(&[(30, "Stream/Output/Audio", 0, "weird")]);
        assert!(find_app_exact(&t, 0).is_none());
    }

    #[test]
    fn no_match_returns_none() {
        let t = topo(&[(10, "Stream/Output/Audio", 2000, "other"), (12, "Audio/Sink", 0, "s")]);
        assert!(find_app_exact(&t, 1000).is_none());
    }

    // ── A1 分级匹配（v1.5.4 恢复 exact 优先；tree/name 降为补充级）────────

    #[test]
    fn exact_tier_wins_over_newer_tree_child() {
        // v1.5.3 回归核心：主进程 100 有精确节点 50，子进程 101 有更新节点 90。
        // v1.5.3 的"树整体压过一切"会抢选 90（子进程流可能已静音/非目标）→
        // 窗口声坏。v1.5.4 恢复 7c0ba57 语义：exact 命中永不覆盖，选 50。
        let map = [(101u32, 100u32)];
        let t = topo(&[
            (50, "Stream/Output/Audio", 100, "main-stream"),
            (90, "Stream/Output/Audio", 101, "renderer-stream-newer"),
        ]);
        let m = find_app_stream_tiered(&t, 100, fake_parents(&map), |_| None).expect("match");
        assert_eq!(m.level, MatchLevel::Exact);
        assert_eq!(m.node.0, 50, "精确命中必须赢过更新的树内节点");
    }

    #[test]
    fn exact_tier_picks_max_id_among_exact() {
        // 同级取最新（id 最大）：多条精确 pid 的流
        let t = topo(&[
            (60, "Stream/Output/Audio", 1000, "a.60"),
            (75, "Stream/Output/Audio", 1000, "a.75"),
            (66, "Stream/Output/Audio", 1000, "a.66"),
        ]);
        let m = find_app_tiered(&t, 1000).expect("match");
        assert_eq!(m.level, MatchLevel::Exact);
        assert_eq!(m.node.0, 75);
    }

    #[test]
    fn tree_match_hits_child_and_grandchild_stream_nodes() {
        // 主 100 → 子 101 → 孙 102（Chrome browser→zygote→renderer 形态）；
        // 无精确节点时树级兜上，同树内取最新（id 最大）。
        let map = [(101u32, 100u32), (102, 101), (100, 99)];
        let t = topo(&[
            (50, "Stream/Output/Audio", 101, "chrome-out.50"),
            (62, "Stream/Output/Audio", 102, "chrome-out.62"),
            (61, "Stream/Output/Audio", 102, "chrome-out.61"),
            (40, "Stream/Output/Audio", 99, "session-out.40"), // 祖先也命中
        ]);
        let m = find_app_stream_tiered(&t, 100, fake_parents(&map), |_| None).expect("树命中");
        assert_eq!(m.level, MatchLevel::Tree);
        assert_eq!(m.node.0, 62);
        // 祖先节点同样命中（target 上溯链包含 99）
        let t2 = topo(&[(40, "Stream/Output/Audio", 99, "session-out.40")]);
        assert_eq!(
            find_app_stream_tiered(&t2, 100, fake_parents(&map), |_| None).map(|m| m.level),
            Some(MatchLevel::Tree)
        );
    }

    #[test]
    fn tree_match_does_not_leak_to_sibling_process() {
        // 无关进程 500 与目标 100 同挂 systemd(900) 之下：不得互相命中
        let map = [(101u32, 100u32), (100, 900u32), (501, 500u32), (500, 900)];
        let t = topo(&[(70, "Stream/Output/Audio", 501, "firefox-renderer")]);
        assert!(find_app_stream_tiered(&t, 100, fake_parents(&map), |_| None).is_none());
    }

    #[test]
    fn tree_beats_name_tier_even_when_name_node_is_newer() {
        // 树命中节点 55；名字命中节点 80（更新的无关同名进程节点）——树证据优先，
        // 避免"应用名相同但进程树无关"（多用户/多 profile）抢走目标。
        let map = [(101u32, 100u32)];
        let t = topo_np(
            &[
                (55, "Stream/Output/Audio", 101, "app-stream-old"),
                (80, "Stream/Output/Audio", 777, "app-stream-new"),
            ],
            &["chrome", "chrome"],
        );
        let m = find_app_stream_tiered(&t, 100, fake_parents(&map), |p| if p == 100 { Some("chrome".to_string()) } else { None }).expect("match");
        assert_eq!(m.node.0, 55);
        assert_eq!(m.level, MatchLevel::Tree);
    }

    #[test]
    fn name_fallback_matches_case_insensitively() {
        // PPid 链不可读（跨 uid/容器）且无精确/client/树候选时，按 comm↔
        // application.process.binary 兜底——级别必须是 Name（调用方留痕降级证据）。
        // Chrome(pulse 代理) 实测形态：node pid=190、client 83→190 都不是真
        // pid 196793，只有 binary=chrome ↔ comm=chrome 接得住（pw-dump 2026-11-30）。
        let t = topo_np(
            &[(60, "Stream/Output/Audio", 777, "chrome-stream.60")],
            &["Chrome"],
        );
        let m = find_app_stream_tiered(
            &t,
            100,
            |_| None,
            |p| if p == 100 { Some("chrome".to_string()) } else { None },
        )
        .expect("名字兜底命中");
        assert_eq!(m.node.0, 60);
        assert_eq!(m.level, MatchLevel::Name);
        // comm 读不到 → 不兜底（进 waiting，绝不 monitor——用户裁定 2026-11-30）
        assert!(find_app_stream_tiered(&t, 100, |_| None, |_| None).is_none());
    }

    #[test]
    fn name_fallback_ignores_non_playback_and_empty_names() {
        let t = topo_np(
            &[
                (60, "Audio/Sink", 777, "alsa-sink"),          // 设备：不参与
                (61, "Stream/Input/Audio", 777, "cap"),        // capture 流：不参与
                (62, "Stream/Output/Audio", 777, "empty-name"),  // binary/app_name 均空：不参与
            ],
            &["chrome", "chrome", ""],
        );
        assert!(find_app_stream_tiered(
            &t, 100, |_| None, |_| Some("chrome".to_string())
        )
        .is_none());
    }

    // ── client 级（v1.5.5，pw-dump 取证：node 85 → client 86 → 真 pid）─────

    #[test]
    fn client_tier_hits_direct_pw_app_via_client_pid() {
        // 直连 PipeWire 的应用：node props 没有 application.process.id
        // （node.pid=None），真 pid 只在 client props 里——client 级必须接住
        let t = topo_c(
            &[(85, "Stream/Output/Audio", 0, "direct-app.85")],
            &[""],
            &[],
            &[(85u32, (86u32, 195961u32))],
            &[],
        );
        let m = find_app_stream_tiered(&t, 195961, |_| None, |_| None).expect("client 级命中");
        assert_eq!(m.level, MatchLevel::Client);
        assert_eq!(m.node.0, 85);
    }

    #[test]
    fn exact_wins_over_client_and_client_wins_over_tree_and_name() {
        // 三节点竞争：exact(50) / client(60) / name(70，更新 id)——
        // 证据强度必须 exact > client > name，同级取 id 最大
        let t = topo_c(
            &[
                (50, "Stream/Output/Audio", 100, "exact.50"),
                (60, "Stream/Output/Audio", 0, "via-client.60"),
                (70, "Stream/Output/Audio", 777, "byname.70"),
            ],
            &["", "", "target"],
            &[],
            &[(60u32, (61u32, 100u32))], // client 61 props pid=100=target
            &[],
        );
        let m = find_app_stream_tiered(&t, 100, |_| None, |p| {
            if p == 100 { Some("target".to_string()) } else { None }
        })
        .expect("match");
        assert_eq!(m.level, MatchLevel::Exact);
        assert_eq!(m.node.0, 50);

        // exact 缺席 → client 赢过更新的 name 节点
        let t2 = topo_c(
            &[
                (60, "Stream/Output/Audio", 0, "via-client.60"),
                (70, "Stream/Output/Audio", 777, "byname.70"),
            ],
            &["", "target"],
            &[],
            &[(60u32, (61u32, 100u32))],
            &[],
        );
        let m2 = find_app_stream_tiered(&t2, 100, |_| None, |p| {
            if p == 100 { Some("target".to_string()) } else { None }
        })
        .expect("match");
        assert_eq!(m2.level, MatchLevel::Client);
        assert_eq!(m2.node.0, 60);
    }

    #[test]
    fn client_tier_picks_max_id_among_client_matches() {
        // 同 pid 多条 client 解析命中：同级取最新（id 最大）
        let t = topo_c(
            &[
                (80, "Stream/Output/Audio", 0, "a.80"),
                (92, "Stream/Output/Audio", 0, "a.92"),
                (85, "Stream/Output/Audio", 0, "a.85"),
            ],
            &[],
            &[],
            &[
                (80u32, (81u32, 500u32)),
                (92u32, (93u32, 500u32)),
                (85u32, (86u32, 500u32)),
            ],
            &[],
        );
        let m = find_app_stream_tiered(&t, 500, |_| None, |_| None).expect("match");
        assert_eq!(m.level, MatchLevel::Client);
        assert_eq!(m.node.0, 92);
    }

    #[test]
    fn pulse_proxy_node_falls_to_name_tier_when_client_pid_is_proxy() {
        // Chrome 证据形态：node 82 pid=190、client 83 pid=190（pipewire-pulse
        // 代理）——client 级拿不到 196793，必须由 name 级（binary=chrome）接住
        let t = topo_c(
            &[(82, "Stream/Output/Audio", 190, "Google Chrome")],
            &["chrome"],
            &["Google Chrome"],
            &[(82u32, (83u32, 190u32))],
            &[],
        );
        let m = find_app_stream_tiered(&t, 196793, |_| None, |p| {
            if p == 196793 { Some("chrome".to_string()) } else { None }
        })
        .expect("name 级兜住 pulse 代理应用");
        assert_eq!(m.level, MatchLevel::Name);
        assert_eq!(m.node.0, 82);
    }

    #[test]
    fn unknown_client_id_never_hits_client_tier() {
        // client.id 有值但表里没有（Client global 晚到/pid 未透出）→
        // 不误命中；该节点只能走 tree/name 级
        let t = topo_c(
            &[(90, "Stream/Output/Audio", 0, "mystery.90")],
            &[],
            &[],
            &[(90u32, (91u32, 0u32))], // client 91 无 pid 记录
            &[],
        );
        assert!(find_app_stream_tiered(&t, 100, |_| None, |_| None).is_none());
    }

    // ── v1.7.0 端口级主链路（pw-link 首选建链 + Link 表有向验证）──────────

    #[test]
    fn port_pair_finds_target_output_and_our_input() {
        // 目标播放节点 85 的 output 端口 (96,97)、我方 capture 节点 100 的
        // input 端口 (101,102)；其它节点/方向的端口不参与
        let t = topo_c(
            &[],
            &[],
            &[],
            &[],
            &[
                (97u32, (85u32, true)),   // target out
                (96u32, (85u32, true)),   // target out（更小 id 优先）
                (98u32, (85u32, false)),  // target in（播放流无 input 端口，不参与）
                (101u32, (100u32, false)), // our capture in
                (102u32, (100u32, false)), // our capture in
                (103u32, (100u32, true)),  // our monitor out（不参与）
                (110u32, (70u32, true)),   // 别的节点（不参与）
            ],
        );
        assert_eq!(find_port_pair(&t, 85, 100), Some((96, 101)));
        // 目标/我方任一端口未收录 → None（救援轮稍后重试，不消耗额度）
        assert_eq!(find_port_pair(&t, 85, 0), None);
        assert_eq!(find_port_pair(&t, 85, 999), None);
    }

    #[test]
    fn pwlink_step_state_machine() {
        // 主路径（v1.7.0）：端口对一齐立刻 pw-link——不再"等 3s 零字节"
        assert_eq!(pwlink_step(false, false, false, false, true, 10), PwlinkStep::Link);
        // 端口未到齐、窗口未超 → WaitPorts（~1s 节拍重试，不消耗额度）
        assert_eq!(
            pwlink_step(false, false, false, false, false, PORTS_WAIT_MS - 1),
            PwlinkStep::WaitPorts
        );
        // 端口等待超窗 → target.object 救援
        assert_eq!(
            pwlink_step(false, false, false, false, false, PORTS_WAIT_MS),
            PwlinkStep::Fallback
        );
        // CLI 已打过：等 Link 全局到达期间不再重复打
        assert_eq!(pwlink_step(false, false, false, true, true, 10_000), PwlinkStep::Idle);
        // Link 表出现有向边：首次 Verified（INFO 一次），之后 Idle
        assert_eq!(pwlink_step(true, false, false, true, false, 10_000), PwlinkStep::Verified);
        assert_eq!(pwlink_step(true, true, false, true, false, 20_000), PwlinkStep::Idle);
        // 救援路径（target.object）的有向边同样 Verified——内容归属看 Link 表，
        // 不看连法宣称
        assert_eq!(pwlink_step(true, false, true, false, false, 10_000), PwlinkStep::Verified);
        // 救援路径字节在流但无有向边：状态机不干预（改连嫌疑由调用方 WARN）
        assert_eq!(pwlink_step(false, false, true, false, true, 10_000), PwlinkStep::Idle);
        // verified 后有向边又消失（unlink/端口重建竞态）：不重复 CLI、不重建
        assert_eq!(pwlink_step(false, true, false, true, true, 30_000), PwlinkStep::Idle);
    }

    #[test]
    fn directed_link_present_semantics() {
        // 正常有向边（link props 四键齐）：target 85 output → our 100 input
        let mut t = topo_c(&[], &[], &[], &[], &[(96, (85, true)), (101, (100, false))]);
        t.links.insert(
            210,
            LinkEntry { output_node: 85, output_port: 96, input_node: 100, input_port: 101 },
        );
        assert_eq!(directed_link_present(&t, 85, 100), Some(210));
        // 方向敏感：反向边（我方→target）绝不算命中
        let mut rev = topo_c(&[], &[], &[], &[], &[]);
        rev.links.insert(
            211,
            LinkEntry { output_node: 100, output_port: 101, input_node: 85, input_port: 96 },
        );
        assert_eq!(directed_link_present(&rev, 85, 100), None);
        // node 键缺席（global props 稀疏变体）：经 ports 表反查补齐
        let mut byport = topo_c(&[], &[], &[], &[], &[(96, (85, true)), (101, (100, false))]);
        byport.links.insert(
            212,
            LinkEntry { output_node: 0, output_port: 96, input_node: 0, input_port: 101 },
        );
        assert_eq!(directed_link_present(&byport, 85, 100), Some(212));
        // sink monitor 冒充（v1.6.0 假阳性的决定性形态）：表里只有
        // sink 40→我方 100——"target 85→我方"必须查无此边
        let mut monitor = topo_c(&[], &[], &[], &[], &[]);
        monitor.links.insert(
            213,
            LinkEntry { output_node: 40, output_port: 41, input_node: 100, input_port: 101 },
        );
        assert_eq!(directed_link_present(&monitor, 85, 100), None);
        // target/our 未就位（0）→ 恒不命中，不误报已验证
        assert_eq!(directed_link_present(&t, 0, 100), None);
        assert_eq!(directed_link_present(&t, 85, 0), None);
    }

    #[test]
    fn scan_summary_head_shows_client_id_for_pw_dump_crosscheck() {
        // 候选表带 client=（对照 pw-dump 排查 client 级为何命中/落空）
        let t = topo_c(
            &[(82, "Stream/Output/Audio", 190, "Google Chrome")],
            &["chrome"],
            &["Google Chrome"],
            &[(82u32, (83u32, 190u32))],
            &[],
        );
        let s = build_scan_summary(&t, 196793, Some("chrome"), None);
        assert!(s.contains("candidates=1"), "Stream/Output 节点必须进候选: {s}");
        assert!(s.contains("client=83"), "{s}");
        // v1.5.6：head 直接透出两个名字证据槽——v1.5.5 事故形态（node.name
        // 有值、证据槽为空）必须能在摘要里被看出来
        let t_empty = topo(&[(82, "Stream/Output/Audio", 190, "Google Chrome")]);
        let s2 = build_scan_summary(&t_empty, 196793, Some("chrome"), None);
        assert!(s2.contains("bin=-") && s2.contains("app=-"), "缺席证据必须显式打 '-'：{s2}");
        assert!(s2.contains("no exact/client/tree/name/appname match"), "{s2}");
    }

    // ── v1.5.6 证据合并与 appname 弱级 ─────────────────────────────────

    /// 把 &[(&str,&str)] 当 props 源的 getter（模拟 dict.get）。
    fn props_get<'a>(map: &'a [(&'a str, &'a str)]) -> impl Fn(&str) -> Option<&'a str> + 'a {
        move |k| map.iter().find(|(key, _)| *key == k).map(|(_, v)| *v)
    }

    #[test]
    fn merge_node_props_sparse_global_then_full_info() {
        // 事故场景重演（v1.5.5 根因）：PipeWire≥1.0 的 registry global props
        // 只有 class/name/client.id——binary/app_name/pid 缺席；随后 node
        // info 到达。旧实现在 info 回调"无 pid 即 return"，即便 info 带了
        // binary 也丢；新实现必须完整合并。
        let global = [
            ("media.class", "Stream/Output/Audio"),
            ("node.name", "Google Chrome"),
            ("client.id", "87"),
        ];
        let mut e = NodeEntry::default();
        merge_node_props(&mut e, props_get(&global));
        assert_eq!(e.media_class, "Stream/Output/Audio");
        assert_eq!(e.name, "Google Chrome");
        assert_eq!(e.client_id, 87);
        assert!(e.binary.is_empty() && e.app_name.is_empty() && e.pid == 0, "global 稀疏时证据槽必须为空");

        // node info（pw-dump 实证的完整 props 形态，logs/2026-11-30-4.log 场景）
        let info = [
            ("application.process.id", "222"),
            ("application.process.binary", "chrome"),
            ("application.name", "Google Chrome"),
            ("node.name", "Google Chrome"),
        ];
        merge_node_props(&mut e, props_get(&info));
        assert_eq!(e.pid, 222, "info 的 pid 必须合并");
        assert_eq!(e.binary, "chrome", "info 的 binary 必须合并（name 级数据源）");
        assert_eq!(e.app_name, "Google Chrome", "info 的 application.name 必须合并（appname 级数据源）");

        // 空值/缺席绝不覆盖已收集证据
        let empty = [("application.process.binary", ""), ("application.name", "")];
        merge_node_props(&mut e, props_get(&empty));
        assert_eq!(e.binary, "chrome");
        assert_eq!(e.app_name, "Google Chrome");

        // binary 在场再来一次（info 重复推送）：覆盖同值无害；
        // 反向：先 info 全量后 global 稀疏重放，不降级
        let again = global;
        merge_node_props(&mut e, props_get(&again));
        assert_eq!(e.binary, "chrome", "重放的稀疏 global 不得清空 info 证据");
    }

    #[test]
    fn merge_client_props_fills_pid_and_binary() {
        let mut c = ClientEntry::default();
        // global 稀疏：什么都没有
        merge_client_props(&mut c, props_get(&[("application.name", "Minecraft")]));
        assert_eq!(c.pid, 0);
        // client info：真 pid + binary 到达（client 级数据源）
        merge_client_props(
            &mut c,
            props_get(&[("application.process.id", "195961"), ("application.process.binary", "java")]),
        );
        assert_eq!(c.pid, 195961);
        assert_eq!(c.binary, "java");
        // 空值不覆盖
        merge_client_props(&mut c, props_get(&[("application.process.id", "0")]));
        assert_eq!(c.pid, 195961);
    }

    #[test]
    fn appname_covers_token_semantics() {
        // 主场景：application.name="Google Chrome"，comm="chrome"
        assert!(appname_covers("Google Chrome", "chrome"));
        assert!(appname_covers("Google Chrome", "google"));
        // 反向：comm token 化后含整段 app 名（comm 罕见带点分，钉语义）
        assert!(appname_covers("chrome", "org.chromium.chrome"));
        // 大小写归一
        assert!(appname_covers("GOOGLE chrome", "Chrome"));
        // 绝不子串匹配：Chromecast/Chromebox 不能冒充 chrome
        assert!(!appname_covers("Chromecast", "chrome"));
        assert!(!appname_covers("Google Chromedev Tools", "chrome"));
        // 空/空白不参与
        assert!(!appname_covers("", "chrome"));
        assert!(!appname_covers("Google Chrome", ""));
        assert!(!appname_covers("   ", "chrome"));
    }

    #[test]
    fn appname_tier_hits_only_when_binary_absent() {
        // v1.5.5 事故原始形态：binary 槽缺席（global 拿不到、info 修复前到不了），
        // 只有 application.name="Google Chrome" → 必须以 appname 最弱级接住
        let t = topo_c(
            &[(90, "Stream/Output/Audio", 222, "Google Chrome")],
            &[""],
            &["Google Chrome"],
            &[],
            &[],
        );
        let m = find_app_stream_tiered(&t, 196793, |_| None, |_| Some("chrome".to_string()))
            .expect("appname 弱级必须兜住（v1.5.5 四级全 miss 的场景）");
        assert_eq!(m.level, MatchLevel::Appname);
        assert_eq!(m.node.0, 90);
    }

    #[test]
    fn binary_present_but_mismatch_blocks_appname_fallback() {
        // binary 在场（强证据槽可信）但不等于 comm → 这条流就是别的应用的，
        // 绝不回落到 app_name 弱推断（app_name "Google Chrome" 是干扰值）
        let t = topo_c(
            &[(60, "Stream/Output/Audio", 222, "Google Chrome")],
            &["firefox"],
            &["Google Chrome"],
            &[],
            &[],
        );
        assert!(find_app_stream_tiered(&t, 100, |_| None, |_| Some("chrome".to_string())).is_none());
    }

    #[test]
    fn name_tier_beats_newer_appname_tier() {
        // 55：binary=chrome（name 强证据，旧 id）；90：只有 app_name "chrome"
        // 且更新——证据强度压过 id 新旧：必须 55/Name
        let t = topo_c(
            &[
                (55, "Stream/Output/Audio", 222, "chrome-stream.55"),
                (90, "Stream/Output/Audio", 333, "Surf Browser.90"),
            ],
            &["chrome", ""],
            &["", "chrome"],
            &[],
            &[],
        );
        let m = find_app_stream_tiered(&t, 100, |_| None, |_| Some("chrome".to_string())).expect("match");
        assert_eq!(m.level, MatchLevel::Name);
        assert_eq!(m.node.0, 55);
    }

    #[test]
    fn chrome_scene_chain_name_bind_to_port_pair() {
        // 链式走查（纯函数桩，v1.5.5 事故日志的完整形态重演）：
        // node 90 pid=222(pipewire-pulse)、client 87→222、binary=chrome、
        // node.name="Google Chrome"；目标窗口 pid=196793 comm=chrome，
        // 与 222 无树关系。端到端顺序 waiting 重扫 → Bind(name, node 90)
        // → connect_capture(裸流, v1.7.0 主路径) → find_port_pair 必须给出
        // pw-link 主建链端口对（node 90 output × 我方 capture input）——
        // 端口级直连是首选连法，Link 表随后验证 link_verified。
        let t = topo_c(
            &[(90, "Stream/Output/Audio", 222, "Google Chrome")],
            &["chrome"],
            &["Google Chrome"],
            &[(90u32, (87u32, 222u32))],
            &[(93u32, (90u32, true)), (101u32, (777u32, false))],
        );
        match waiting_scan_once(&t, 196793, |_| None, |p| {
            if p == 196793 { Some("chrome".to_string()) } else { None }
        }) {
            WaitingEvent::Bind(m) => {
                assert_eq!(m.level, MatchLevel::Name);
                assert_eq!(m.node.0, 90, "binary==comm 必须 name 级命中 node 90");
                assert_eq!(find_port_pair(&t, m.node.0, 777), Some((93, 101)), "救援端口对必须在");
            }
            WaitingEvent::Stay => panic!("binary=chrome 场景绝不再四级全 miss"),
        }
        // exact/client/tree 在场时 appname 永不插队：pid=222 恰好就是目标
        // （直连形态）→ exact，name/appname 不参与
        let m = find_app_stream_tiered(&t, 222, |_| None, |_| Some("chrome".to_string())).expect("match");
        assert_eq!(m.level, MatchLevel::Exact);
    }

    // ── waiting 状态机（用户裁定 2026-11-30：不退避整机录音）────────────

    #[test]
    fn waiting_stays_quietly_while_no_stream_node() {
        // 长期无节点：每拍都 Stay（无流、无 PCM、会话存活），绝不产生 Bind/monitor
        let t = topo(&[
            (12, "Audio/Sink", 0, "alsa_output"),      // 设备不是播放流
            (11, "Stream/Input/Audio", 1000, "cap"),  // capture 流不是目标
        ]);
        for round in 0..30 {
            assert_eq!(
                waiting_scan_once(&t, 1000, |_| None, |_| None),
                WaitingEvent::Stay,
                "round {} 必须保持 waiting",
                round
            );
        }
    }

    #[test]
    fn waiting_stays_when_pid_zero() {
        // pid=0（窗口进程未知）：即便拓扑里有别人的播放流也绝不绑、绝不 monitor
        let t = topo(&[(30, "Stream/Output/Audio", 777, "someone"), (12, "Audio/Sink", 0, "s")]);
        assert_eq!(waiting_scan_once(&t, 0, |_| None, |_| Some("x".to_string())), WaitingEvent::Stay);
    }

    #[test]
    fn waiting_binds_when_window_app_starts_playing() {
        // 第一拍无节点 → Stay；应用出声（节点出现）→ 下一拍 Bind(level=Exact)
        let empty = topo(&[]);
        assert_eq!(waiting_scan_once(&empty, 1000, |_| None, |_| None), WaitingEvent::Stay);
        let appeared = topo(&[(80, "Stream/Output/Audio", 1000, "app.80")]);
        match waiting_scan_once(&appeared, 1000, |_| None, |_| None) {
            WaitingEvent::Bind(m) => {
                assert_eq!(m.level, MatchLevel::Exact);
                assert_eq!(m.node.0, 80);
            }
            WaitingEvent::Stay => panic!("节点出现后必须绑定，不得继续 waiting"),
        }
    }

    #[test]
    fn waiting_binds_via_tree_child_renderer() {
        // 多进程浏览器：窗口主进程无流、renderer 子进程有流 → 树级绑定
        let map = [(101u32, 100u32)];
        let t = topo(&[(70, "Stream/Output/Audio", 101, "chrome-renderer.70")]);
        match waiting_scan_once(&t, 100, fake_parents(&map), |_| None) {
            WaitingEvent::Bind(m) => assert_eq!(m.level, MatchLevel::Tree),
            WaitingEvent::Stay => panic!("树内节点出现必须绑定"),
        }
    }

    #[test]
    fn waiting_mode_never_monitor_string() {
        // 语义钉桩：CaptureMode 三态的对外字符串（Java 侧按这些精确匹配文案）
        assert_eq!(CaptureMode::Waiting.as_str(), "waiting");
        assert_eq!(CaptureMode::PerApp.as_str(), "per-app");
        assert_eq!(CaptureMode::MonitorFallback.as_str(), "monitor-fallback");
        assert_eq!(AudioCaptureState::new(42).mode, CaptureMode::Waiting);
    }

    // ── 候选摘要与 PPid 链（改动三：debug 可诊断"为什么没绑上"）──────────

    #[test]
    fn scan_summary_reports_candidates_and_conclusion() {
        let t = topo(&[
            (12, "Audio/Sink", 0, "alsa_output"),
            (30, "Stream/Output/Audio", 777, "other.30"),
            (31, "Stream/Output/Audio", 778, "other.31"),
        ]);
        let s = build_scan_summary(&t, 1000, Some("chrome"), None);
        assert!(s.contains("pid=1000"), "{s}");
        assert!(s.contains("comm=chrome"), "{s}");
        assert!(s.contains("candidates=2"), "只数播放流: {s}");
        assert!(s.contains("hit=none"), "{s}");
        assert!(s.contains("no exact/client/tree/name/appname match"), "{s}");
        // 命中时级别透出
        let m = find_app_tiered(&topo(&[(40, "Stream/Output/Audio", 1000, "hit.40")]), 1000).unwrap();
        let s2 = build_scan_summary(&t, 1000, Some("chrome"), Some(&m));
        assert!(s2.contains("hit level=exact") && s2.contains("node=40"), "{s2}");
        // pid=0 的可读原因
        let s3 = build_scan_summary(&t, 0, None, None);
        assert!(s3.contains("target pid unknown"), "{s3}");
    }

    #[test]
    fn ppid_chain_walks_up_and_guards_cycles() {
        let map = [(101u32, 100u32), (100, 99), (99, 1)];
        let c = ppid_chain(101, fake_parents(&map));
        assert_eq!(c, vec![101, 100, 99, 1]);
        // 回环防护：a→b→a
        let cyc = [(7u32, 8u32), (8, 7)];
        let c2 = ppid_chain(7, fake_parents(&cyc));
        assert_eq!(c2, vec![7, 8], "链上重复即止");
        // pid=0 → 空
        assert!(ppid_chain(0, |_| Some(1)).is_empty());
    }

    /// 回归护栏：共享状态不得再容纳 pw 对象（崩溃根因的编译期检查——
    /// AudioCaptureState 被多线程访问，任何非 Send/Sync 字段都会让本断言
    /// 编译失败；历史上 `_stream/_mainloop/_listener` + unsafe impl Send
    /// 正是崩溃载体）。
    #[test]
    fn shared_state_is_send_sync_by_construction() {
        fn assert_send_sync<T: Send + Sync>() {}
        assert_send_sync::<AudioCaptureState>();
    }

    // ── PCM 环形上限（poll 停摆防 OOM）───────────────────────────────

    #[test]
    fn pcm_ring_no_drop_below_cap() {
        let cap = 1000;
        assert_eq!(pcm_ring_drop_for(0, 400, cap), Some(0));
        // 恰好填满：不丢
        assert_eq!(pcm_ring_drop_for(600, 400, cap), Some(0));
    }

    #[test]
    fn pcm_ring_overflow_drops_oldest_keeps_newest() {
        let cap = 1000;
        // 800 + 400 = 1200 > cap → 丢最旧 200（append 后 len == cap）
        assert_eq!(pcm_ring_drop_for(800, 400, cap), Some(200));
        // 丢弃量永远不会吃掉"保住的新数据"：drop = buffered + incoming - cap < buffered
        assert_eq!(pcm_ring_drop_for(99, 98, 100), Some(97));
    }

    #[test]
    fn pcm_ring_oversized_chunk_dropped_whole() {
        // 单块 >= cap（正常 quantum 不可能的防御分支）：整块丢弃
        assert_eq!(pcm_ring_drop_for(10, 1000, 1000), None);
        assert_eq!(pcm_ring_drop_for(10, 2000, 1000), None);
    }

    #[test]
    fn push_pcm_caps_buffer_counts_drops_and_keeps_newest() {
        let mut s = AudioCaptureState::new(0);
        let half = PCM_BUFFER_CAP_BYTES / 2;
        let a = vec![0xAAu8; half];
        let b = vec![0xBBu8; half];
        let c = vec![0xCCu8; half];

        assert_eq!(s.push_pcm(&a), 0);
        assert_eq!(s.pcm.len(), half);
        assert_eq!(s.push_pcm(&b), 0);
        assert_eq!(s.pcm.len(), PCM_BUFFER_CAP_BYTES);
        assert_eq!(s.pcm_overflow_drops, 0);

        // 第三块触发溢出：丢最旧 half（整块 a），保留 b + c，缓冲钉在 cap
        assert_eq!(s.push_pcm(&c), half as u64);
        assert_eq!(s.pcm.len(), PCM_BUFFER_CAP_BYTES);
        assert_eq!(&s.pcm[..half], &b[..], "应保留中间块 b（丢最旧保最新）");
        assert_eq!(&s.pcm[half..], &c[..], "最新块 c 完整保留在尾部");
        assert_eq!(s.pcm_overflow_drops, half as u64);
    }

    #[test]
    fn push_pcm_steady_overflow_keeps_buffer_at_cap() {
        // 模拟 poll 长期停摆：连续小块写入 4x cap 的量，
        // 缓冲长度恒 <= cap，丢弃计数 = 超出部分，且后续仍持续接收新数据。
        let mut s = AudioCaptureState::new(0);
        let chunk = vec![0x7Fu8; 4096]; // 正常 PipeWire quantum 量级
        let chunks = (PCM_BUFFER_CAP_BYTES / 4096) * 4;
        let mut total_dropped = 0u64;
        for _ in 0..chunks {
            total_dropped += s.push_pcm(&chunk);
        }
        assert!(s.pcm.len() <= PCM_BUFFER_CAP_BYTES, "缓冲必须钉在 cap 内");
        assert_eq!(s.pcm.len(), PCM_BUFFER_CAP_BYTES);
        assert_eq!(
            s.pcm_overflow_drops,
            (chunks as usize * 4096 - PCM_BUFFER_CAP_BYTES) as u64
        );
        assert_eq!(total_dropped, s.pcm_overflow_drops);
        // 丢弃后仍能继续接收（不进入任何"拒收"死态）
        assert_eq!(s.push_pcm(&chunk), 4096);
    }

    #[test]
    fn push_pcm_oversized_chunk_counts_but_appends_nothing() {
        let mut s = AudioCaptureState::new(0);
        s.pcm.extend_from_slice(&[1u8; 100]);
        let huge = vec![0xDDu8; PCM_BUFFER_CAP_BYTES + 16];
        assert_eq!(s.push_pcm(&huge), huge.len() as u64);
        assert_eq!(s.pcm.len(), 100, "超大块不追加，旧数据原样保留");
        assert_eq!(s.pcm_overflow_drops, huge.len() as u64);
    }
}

#[cfg(test)]
mod repro_tests {
    use super::*;

    /// 生成 60s 440Hz 正弦 wav（48k stereo S16LE）到临时目录。
    /// 60s 而非 10s：live 用例观察窗最坏 >25s，且 Debian paplay 的 -r 是
    /// **录音不是循环**（pacat 陷阱，文件头取证）——旧 `paplay -r` 的
    /// "无限流"假设全部改为长音 + 跑完 kill。
    fn write_test_wav(path: &std::path::Path) -> std::io::Result<()> {
        const RATE: u32 = 48000;
        const CH: u16 = 2;
        const SECS: u32 = 60;
        let n_frames = RATE * SECS;
        let data_len = n_frames as usize * CH as usize * 2;
        let mut pcm = Vec::with_capacity(data_len);
        for i in 0..n_frames as usize {
            let v = (12000.0
                * (2.0 * std::f64::consts::PI * 440.0 * i as f64 / RATE as f64).sin())
                as i16;
            pcm.extend_from_slice(&v.to_le_bytes());
            pcm.extend_from_slice(&v.to_le_bytes());
        }
        let file_len = 36 + data_len as u32;
        let mut out: Vec<u8> = Vec::with_capacity(44 + data_len);
        out.extend_from_slice(b"RIFF");
        out.extend_from_slice(&file_len.to_le_bytes());
        out.extend_from_slice(b"WAVEfmt ");
        out.extend_from_slice(&16u32.to_le_bytes());
        out.extend_from_slice(&1u16.to_le_bytes()); // PCM
        out.extend_from_slice(&CH.to_le_bytes());
        out.extend_from_slice(&RATE.to_le_bytes());
        out.extend_from_slice(&(RATE * CH as u32 * 2).to_le_bytes()); // byte rate
        out.extend_from_slice(&(CH * 2).to_le_bytes()); // block align
        out.extend_from_slice(&16u16.to_le_bytes()); // bits
        out.extend_from_slice(b"data");
        out.extend_from_slice(&(data_len as u32).to_le_bytes());
        out.extend_from_slice(&pcm);
        std::fs::write(path, out)
    }

    /// 端到端 live 验证（本机 PipeWire）：
    /// paplay 起一条真实播放流 → start_audio_capture(该 pid) →
    /// 断言 mode=per-app 且 process 回调产出 PCM 字节；再验证未知 pid
    /// **进 waiting 且绝不进 monitor**（用户裁定 2026-11-30）。
    /// paplay 不存在时跳过（不误报）。
    ///
    /// 注意：验证的是"捕获管道拿到该应用流的字节"，不代表任何人听到了声音。
    /// 跑法：cargo test -- --ignored --test-threads=1 per_app_capture_live_e2e
    #[test]
    #[ignore = "需要运行中的 PipeWire 守护 + paplay"]
    fn per_app_capture_live_e2e() {
        if std::process::Command::new("paplay").arg("--version").output().is_err() {
            eprintln!("SKIP: paplay 不存在，无法制造真实播放流");
            return;
        }
        let wav = std::env::temp_dir().join("waylandcraft-audio-test-tone.wav");
        write_test_wav(&wav).expect("write wav");

        // 长音直播（勿加 -r：pacat 的 -r 是录音，见文件头取证）
        let mut child = std::process::Command::new("paplay")
            .arg(&wav)
            .stdin(std::process::Stdio::null())
            .spawn()
            .expect("spawn paplay");
        let pid = child.id();
        eprintln!("paplay pid={pid}");

        // 等 PipeWire 出现该 pid 的 Stream/Output/Audio 播放流节点（最多 5s）
        let deadline = std::time::Instant::now() + Duration::from_secs(5);
        let mut found = None;
        while std::time::Instant::now() < deadline {
            let topo = enumerate_topology(300).expect("enum");
            if let Some(n) = find_app_stream_node(&topo, pid) {
                found = Some(n);
                break;
            }
            std::thread::sleep(Duration::from_millis(400));
        }
        let (node_id, node_name, class) = found.expect("paplay 的 Stream/Output 播放流节点未出现");
        eprintln!("app node: id={node_id} class={class} name={node_name}");

        // per-app 捕获
        start_audio_capture(pid).expect("start per-app capture");
        let status0 = get_audio_capture_status();
        eprintln!("status@start: {status0}");
        assert!(status0.contains(r#""mode":"per-app""#), "应为 per-app: {status0}");
        let want_target = format!("\"target_node\":{},", node_id);
        assert!(status0.contains(&want_target), "target 应为应用节点: {status0}");

        // 等 process 回调产数据（最多 4s）
        let deadline = std::time::Instant::now() + Duration::from_secs(4);
        let mut got = 0usize;
        while std::time::Instant::now() < deadline {
            if let Some(p) = poll_audio_capture() {
                got += p.len().saturating_sub(8);
                if got > 4096 {
                    break;
                }
            }
            std::thread::sleep(Duration::from_millis(200));
        }
        let status1 = get_audio_capture_status();
        eprintln!("status@data: {status1}");
        stop_audio_capture();
        let _ = child.kill();
        let _ = child.wait();
        let _ = std::fs::remove_file(&wav);

        assert!(got > 0, "per-app 捕获 process 回调无数据（status: {status1}）");
        assert!(
            status1.contains(r#""mode":"per-app""#),
            "捕获中 mode 应稳定为 per-app: {status1}"
        );

        // 未知 pid → waiting（用户裁定 2026-11-30：绝不进 monitor 录整机）
        let bogus = u32::MAX;
        start_audio_capture(bogus).expect("start waiting capture");
        let status2 = get_audio_capture_status();
        eprintln!("status@waiting: {status2}");
        stop_audio_capture();
        assert!(
            status2.contains(r#""mode":"waiting""#) && status2.contains("fallback_reason")
                && !status2.contains(r#""mode":"monitor-fallback""#),
            "未知 pid 应进 waiting（带 reason），绝不允许 monitor-fallback: {status2}"
        );
    }

    /// watchdog 生命周期 live 验证（本机 PipeWire，全程 ~40s）：
    /// 1. per-app 捕获有数据；
    /// 2. 杀掉应用 → 节点消失 → 连续失败后自动退回 waiting（带 reason，
    ///    绝不进 monitor——用户裁定 2026-11-30）；
    /// 3. 会话启动时应用还没有节点（sh sleep→exec paplay，pid 不变）→
    ///    启动即 waiting，节点出现后 watchdog 自动绑定 per-app。
    /// 跑法：cargo test -- --ignored --test-threads=1 watchdog_fallback_promotion_live
    #[test]
    #[ignore = "需要运行中的 PipeWire 守护 + paplay；全程约 40s"]
    fn watchdog_fallback_promotion_live() {
        if std::process::Command::new("paplay").arg("--version").output().is_err() {
            eprintln!("SKIP: paplay 不存在");
            return;
        }
        let wav = std::env::temp_dir().join("waylandcraft-audio-test-tone.wav");
        write_test_wav(&wav).expect("write wav");

        // ── 1. per-app 有数据 ─────────────────────────────────
        let mut child = std::process::Command::new("paplay")
            .arg(&wav)
            .stdin(std::process::Stdio::null())
            .spawn()
            .expect("spawn paplay");
        let pid = child.id();
        let deadline = std::time::Instant::now() + Duration::from_secs(6);
        loop {
            if find_app_stream_node(&enumerate_topology(300).unwrap(), pid).is_some() {
                break;
            }
            assert!(std::time::Instant::now() < deadline, "paplay 节点未出现");
            std::thread::sleep(Duration::from_millis(400));
        }
        start_audio_capture(pid).expect("start");
        let st = get_audio_capture_status();
        assert!(st.contains(r#""mode":"per-app""#), "初始应 per-app: {st}");
        let deadline = std::time::Instant::now() + Duration::from_secs(4);
        loop {
            if poll_audio_capture().is_some() {
                break;
            }
            assert!(
                std::time::Instant::now() < deadline,
                "per-app 无数据: {}",
                get_audio_capture_status()
            );
            std::thread::sleep(Duration::from_millis(300));
        }
        eprintln!("[test] stage1 per-app streaming OK");

        // ── 2. 应用消失 → 自动退回 waiting（不再 monitor，裁定 2026-11-30）─
        let _ = child.kill();
        let _ = child.wait();
        let deadline = std::time::Instant::now() + Duration::from_secs(20);
        let mut degraded = String::new();
        while std::time::Instant::now() < deadline {
            let st = get_audio_capture_status();
            eprintln!("[test] stage2 poll: {st}");
            if st.contains(r#""mode":"monitor-fallback""#) {
                panic!("绝不允许自动进 monitor-fallback（录整机）: {st}");
            }
            if st.contains(r#""mode":"waiting""#) {
                degraded = st;
                break;
            }
            std::thread::sleep(Duration::from_millis(1000));
        }
        assert!(
            !degraded.is_empty() && degraded.contains("fallback_reason"),
            "应用消失后应退回 waiting（带 reason）: {degraded}"
        );
        eprintln!("[test] stage2 degraded-to-waiting OK: {degraded}");

        // ── 3. 节点后到 → waiting 自动绑定 per-app ─────────────
        stop_audio_capture();
        // sh 先 sleep 再起 paplay（exec 不换 pid）：捕获会话启动时该 pid
        // 必然还没有播放流节点 → 启动即 waiting，节点出现后 watchdog 绑定。
        let mut child2 = std::process::Command::new("sh")
            .arg("-c")
            .arg("sleep 2; exec paplay \"$1\"")
            .arg("wc-delayed")
            .arg(&wav)
            .stdin(std::process::Stdio::null())
            .spawn()
            .expect("spawn delayed paplay");
        let pid2 = child2.id();
        assert!(
            find_app_stream_node(&enumerate_topology(300).unwrap(), pid2).is_none(),
            "前置条件失败：sleep 期间不该已有 pid2 节点"
        );
        start_audio_capture(pid2).expect("start2");
        let st2 = get_audio_capture_status();
        eprintln!("[test] stage3 start status: {st2}");
        // 竞态说明：core.done 可能要 ~2s，而 sh sleep 2 后 exec paplay（pid 不变），
        // boot 扫描时节点可能恰好已出现 → 直接 per-app 也是合法路径（exact 绑定）。
        // 本阶段钉死的不变量：绝不进 monitor-fallback；若还没绑上则必须是 waiting。
        assert!(
            !st2.contains(r#""mode":"monitor-fallback""#)
                && (st2.contains(r#""mode":"per-app""#) || st2.contains(r#""mode":"waiting""#)),
            "启动只允许 per-app（已出声）或 waiting（等出声），裁定 2026-11-30: {st2}"
        );
        let deadline = std::time::Instant::now() + Duration::from_secs(25);
        let mut promoted = String::new();
        while std::time::Instant::now() < deadline {
            let st = get_audio_capture_status();
            if st.contains(r#""mode":"per-app""#) && st.contains(&format!("\"pid\":{},", pid2)) {
                promoted = st;
                break;
            }
            std::thread::sleep(Duration::from_millis(500));
        }
        stop_audio_capture();
        let _ = child2.kill();
        let _ = child2.wait();
        let _ = std::fs::remove_file(&wav);
        assert!(!promoted.is_empty(), "节点出现后应自动升级回 per-app: {promoted}");
        eprintln!("[test] stage3 promoted OK: {promoted}");
    }

    /// 事故回归压力测试（本机 PipeWire；64 主循环 + 16 并发 churn，
    /// 全程约 3-6 分钟）：复现用户实测崩溃场景——
    ///   多窗口共享期间：Java 侧（= 测试线程）快速 start/stop 切换窗口，
    ///   同时 owner 线程 watchdog 正在重验/重连/降级/升级，
    ///   同时目标应用节点（paplay）在会话中途消失/换流。
    /// 旧线程模型在此场景下"运行一段时间后 SIGSEGV@libspa-support"
    /// （hs_err_pid8053）；新模型要求全部跑完、进程存活、状态机始终合法。
    ///
    /// 跑法：
    ///   cargo test -- --ignored --test-threads=1 audio_threading_stress_live
    #[test]
    #[ignore = "事故回归压力测试：需要 PipeWire + paplay；全程约 3-6 分钟"]
    fn audio_threading_stress_live() {
        if std::process::Command::new("paplay").arg("--version").output().is_err() {
            eprintln!("SKIP: paplay 不存在");
            return;
        }
        let wav = std::env::temp_dir().join("waylandcraft-audio-stress-tone.wav");
        write_test_wav(&wav).expect("write wav");

        const CYCLES: usize = 64;
        let mut started_ok = 0usize;
        let mut started_err = 0usize;

        // ── 并发 churn 线程：模拟另一窗口开关，专门打旧实现
        //    "stop 线程 drop stream vs watchdog 重连" 的交错窗口。
        let churn_wav = wav.clone();
        let churn = std::thread::Builder::new()
            .name("stress-churn".to_string())
            .spawn(move || {
                let mut n = 0usize;
                while n < 16 {
                    // 每轮带一个真实 paplay，让 churn 也会命中 per-app 路径
                    let mut child = std::process::Command::new("paplay")
                        .arg(&churn_wav)
                        .stdin(std::process::Stdio::null())
                        .spawn()
                        .expect("spawn paplay (churn)");
                    let pid = child.id();
                    std::thread::sleep(Duration::from_millis(400));
                    if start_audio_capture(pid).is_ok() {
                        let _ = poll_audio_capture();
                        std::thread::sleep(Duration::from_millis(40));
                        n += 1;
                    }
                    stop_audio_capture();
                    let _ = child.kill();
                    let _ = child.wait();
                    std::thread::sleep(Duration::from_millis(200));
                }
                n
            })
            .expect("spawn churn");

        for i in 0..CYCLES {
            // 每轮起一条真实播放流
            let mut child = std::process::Command::new("paplay")
                .arg(&wav)
                .stdin(std::process::Stdio::null())
                .spawn()
                .expect("spawn paplay");
            let pid = child.id();

            // 等节点出现（最多 2s；允许"节点没出现"的竞态轮）
            let node_deadline = std::time::Instant::now() + Duration::from_millis(2000);
            while std::time::Instant::now() < node_deadline {
                let topo = enumerate_topology(250).expect("enum");
                if find_app_stream_node(&topo, pid).is_some() {
                    break;
                }
                std::thread::sleep(Duration::from_millis(150));
            }

            match start_audio_capture(pid) {
                Ok(()) => started_ok += 1,
                Err(e) => {
                    started_err += 1;
                    eprintln!("[stress] cycle {i}: start Err（允许：daemon 忙/节点竞态）: {e}");
                }
            }

            for _ in 0..3 {
                let _ = poll_audio_capture();
                std::thread::sleep(Duration::from_millis(80));
            }

            match i % 4 {
                0 => {
                    // 杀 app → watchdog 重验轮启动（失败计数/可能降级）→ 中途 stop
                    let _ = child.kill();
                    let _ = child.wait();
                    std::thread::sleep(Duration::from_millis(1400));
                    stop_audio_capture();
                }
                1 => {
                    // 干净停止 → 再杀 app
                    stop_audio_capture();
                    let _ = child.kill();
                    let _ = child.wait();
                    std::thread::sleep(Duration::from_millis(60));
                }
                2 => {
                    // 不 stop 直接换新会话（start 内部先 stop）——模拟切窗口
                    let mut child2 = std::process::Command::new("paplay")
                        .arg(&wav)
                        .stdin(std::process::Stdio::null())
                        .spawn()
                        .expect("spawn paplay 2");
                    let pid2 = child2.id();
                    std::thread::sleep(Duration::from_millis(600));
                    let _ = start_audio_capture(pid2);
                    let st = get_audio_capture_status();
                    assert!(st.contains("stage"), "status JSON 异常: {st}");
                    let _ = child.kill();
                    let _ = child.wait();
                    let _ = child2.kill();
                    let _ = child2.wait();
                    stop_audio_capture();
                }
                _ => {
                    // 会话存活期间让 watchdog 完整跑一轮重连（节点消失→
                    // 出现新节点 → per-app 重连与并发 stop 交错）：
                    // kill 后在同 pid 语义不可能；用"旧流停止→应用流消失→
                    // watchdog 失败计数→降级"路径，再在降级轮之后立即 stop。
                    std::thread::sleep(Duration::from_millis(2600));
                    let _ = child.kill();
                    let _ = child.wait();
                    std::thread::sleep(Duration::from_millis(400));
                    stop_audio_capture();
                }
            }

            if i % 16 == 15 {
                let st = get_audio_capture_status();
                assert!(st.contains("stage"), "status JSON 异常: {st}");
                eprintln!("[stress] cycle {i} done: ok={started_ok} err={started_err} {st}");
            }
        }

        let churn_done = churn.join().expect("churn 线程 panic（=捕获层线程模型缺陷）");
        assert_eq!(churn_done, 16, "churn 完成数异常");

        // 收尾：确保无残留会话 + 状态机回到 idle
        stop_audio_capture();
        let final_st = get_audio_capture_status();
        assert!(final_st.contains(r#""stage":"idle""#), "stop 后应为 idle: {final_st}");
        eprintln!(
            "[stress] ALL {} cycles + {} churn done, ok={} err={}",
            CYCLES, churn_done, started_ok, started_err
        );
        let _ = std::fs::remove_file(&wav);
    }

    /// 环境复现：在与 Minecraft 相同的桌面会话环境跑真实拓扑枚举，
    /// 打印全部节点（重点：所有 Stream/Output 播放流节点，验证 per-app
    /// 匹配逻辑面对真实 PipeWire 数据的行为）。
    /// CI（无 pipewire 守护）跳过；本机开发环境手动验证。
    #[test]
    #[ignore = "需要运行中的 PipeWire 守护"]
    fn enumerate_topology_live() {
        let topo = enumerate_topology(3000).expect("topology enum failed");
        eprintln!("nodes={}", topo.nodes.len());
        for (id, n) in &topo.nodes {
            eprintln!(
                "  id={id} class={} pid={} client={} name={} binary={} app_name={}",
                n.media_class, n.pid, n.client_id, n.name, n.binary, n.app_name
            );
        }
        eprintln!("--- Stream/Output（播放流）节点 ---");
        let outputs: Vec<&u32> = topo
            .nodes
            .iter()
            .filter(|(_, n)| n.media_class.starts_with("Stream/Output"))
            .map(|(id, _)| id)
            .collect();
        for id in &outputs {
            let n = &topo.nodes[id];
            eprintln!(
                "  PLAYBACK id={id} class={} pid={} client={} name={} binary={} app_name={}",
                n.media_class, n.pid, n.client_id, n.name, n.binary, n.app_name
            );
        }
        eprintln!("--- is_playback_stream_class 命中集 ---");
        for (id, n) in &topo.nodes {
            if is_playback_stream_class(&n.media_class) {
                eprintln!(
                    "  MATCH id={id} class={} pid={} client={} name={} binary={}",
                    n.media_class, n.pid, n.client_id, n.name, n.binary
                );
            }
        }
        eprintln!("--- clients (id→pid/binary) ---");
        for (cid, c) in &topo.clients {
            eprintln!("  client {cid} pid={} binary={}", c.pid, c.binary);
        }
        eprintln!("ports={}", topo.ports.len());
        let sink = find_default_sink(&topo);
        eprintln!("sink={sink:?}");
        assert!(!topo.nodes.is_empty(), "enumerate returned 0 nodes while pipewire running");
        assert!(sink.is_ok(), "no Audio/Sink while pipewire running: {:?}", sink);
    }

    /// v1.5.5 取证复跑（真机/本机 PipeWire，ignored）：验证反转后的判据
    /// 在**活拓扑**上看得见应用播放流——用户机器 pw-dump（2026-11-30）里
    /// node 82（Stream/Output/Audio, client→pipewire-pulse 190, binary=chrome）
    /// 与 node 85（Stream/Output/Audio, client→真 pid）这类节点必须进入候选
    /// （37d5e56～v1.5.4 期间候选恒 0 的反证）。本机无播放应用时降级为
    /// "无 Stream/Output/Audio 节点则跳过"，不误报。
    /// 跑法：cargo test -- --ignored --test-threads=1 playback_candidates_visible_live
    #[test]
    #[ignore = "需要运行中的 PipeWire 守护（有应用在出声时才有意义）"]
    fn playback_candidates_visible_live() {
        let topo = enumerate_topology(3000).expect("topology enum failed");
        let out_nodes: Vec<&u32> = topo
            .nodes
            .iter()
            .filter(|(_, n)| n.media_class.starts_with("Stream/Output"))
            .map(|(id, _)| id)
            .collect();
        if out_nodes.is_empty() {
            eprintln!("SKIP: 活拓扑没有 Stream/Output 节点（无应用在出声）");
            return;
        }
        let audio_out: Vec<&&u32> = out_nodes
            .iter()
            .filter(|id| topo.nodes[**id].media_class.contains("Audio"))
            .collect();
        for id in &audio_out {
            assert!(
                is_playback_stream_class(&topo.nodes[**id].media_class),
                "Stream/Output/Audio* 节点必须进候选（取证依据：pw-dump node 82/85 类）"
            );
        }
        if audio_out.is_empty() {
            eprintln!("NOTE: Stream/Output 里无 Audio 类（可能是视频流在跑）");
        }
        // v1.5.6 根因回归断言：info 完整合并后，播放流节点不应再全员
        // "binary/app_name 双空"（v1.5.5 事故形态——四级全 miss 的直接原因）。
        let with_name_evidence = audio_out
            .iter()
            .filter(|id| {
                let n = &topo.nodes[**id];
                !n.binary.is_empty() || !n.app_name.is_empty()
            })
            .count();
        eprintln!(
            "audio_out={} 其中带 binary/app_name 证据={}（v1.5.5 事故形态=0）",
            audio_out.len(),
            with_name_evidence
        );
        assert!(
            audio_out.is_empty() || with_name_evidence > 0,
            "info 合并未生效：全部 Stream/Output/Audio 节点证据槽恒空（v1.5.5 根因回归）"
        );
        // client 表与 node.client.id 对拍（node 85 场景的数据源）
        for id in &out_nodes {
            let n = &topo.nodes[*id];
            eprintln!(
                "  candidate id={id} class={} client={} name={} binary={} app_name={} pid={}",
                n.media_class, n.client_id, n.name, n.binary, n.app_name, n.pid
            );
            if n.client_id != 0 {
                eprintln!("    client {} → {:?}", n.client_id, topo.clients.get(&n.client_id));
            }
        }
        assert!(
            !topo.clients.is_empty(),
            "registry 应收录 Client global（client 级匹配的数据源）"
        );
        // client 级数据源回归：至少一个收录到的 client 有 pid
        // （v1.5.5 只从 global props 拿 pid——稀疏时表全 0，client 级恒空转）
        let clients_with_pid = topo.clients.values().filter(|c| c.pid != 0).count();
        eprintln!("clients={} 其中带 pid={}", topo.clients.len(), clients_with_pid);
        assert!(clients_with_pid > 0, "client info 合并未生效：无 client 拿到 pid");
    }

    /// v1.5.6 真机端到端取证（用户指定必跑，非 CI 用例）：
    /// 分别用 paplay（PulseAudio 代理形态）与 pw-play（直连 PipeWire 形态）
    /// 制造播放流，断言 v1.5.6 证据合并与五级匹配的 live 行为。
    ///
    /// **本机取证基线（2026-12-02，Debian pipewire 1.4.2-1，pw-dump 实测）**：
    /// - paplay 真实播放：class=Stream/Output/Audio、node 带**真 pid**
    ///   （exact 级命中）、binary="pacat"（Debian 符号链接名，name 级按设计
    ///   失配）、app.name="paplay"（appname 级语义素材）。**绝不可加 -r**
    ///   ——pacat 的 -r 是录音（会覆写传入文件、造出 Stream/Input 假象）。
    /// - pw-play（原生 pw）：class=Stream/Output/Audio、无 node pid/binary、
    ///   真 pid 只在 client info（client 级；v1.5.6 Client bind 修复的活体
    ///   证明）、app.name=pw-play。这是用户机 Chrome 形态（Stream/Output+
    ///   名字证据）在本机能构造的最接近替身。
    ///
    /// 断言：
    /// 1.（根因回归）目标节点证据槽（binary/app_name/真 pid/client pid）
    ///    在拓扑中非空——v1.5.5 这些槽恒空（info 到达即丢）；
    /// 2. Stream/Output 轮：五级匹配命中正确节点（level ∈
    ///    {exact, client, name, appname}），start 后 ≤6s 内 per-app 绑定
    ///    （本机 core.done 可超 1500ms 同步预算 → waiting 重扫接住，属
    ///    v1.5.4 设计的正常路径），随后 8s 窗（v1.7.0 端口级建链：等端口→
    ///    pw-link→Link 验证）bytes>0，
    ///    状态 JSON 透出 bind_level/link_method/link_verified/bytes 曲线；
    /// 3. 若某 daemon 把播放标成非候选 class：必须 waiting、绝不 monitor、
    ///    绝不绑 Stream/Input（防御分支，本机正常不触发）；
    /// 4. 全部取证 eprintln（候选表/绑定级/link_method/bytes/独立枚举对照）
    ///    供报告。
    /// 跑法：cargo test -- --ignored --test-threads=1 audio_evidence_bind_live
    /// 前置：XDG_RUNTIME_DIR 指向运行中的 PipeWire；paplay（或 pw-play）可用。
    #[test]
    #[ignore = "需要运行中的 PipeWire 守护 + paplay/pw-play（真机取证）"]
    fn audio_evidence_bind_live() {
        fn tool_exists(bin: &str) -> bool {
            std::process::Command::new(bin).arg("--version").output().is_ok()
                || std::process::Command::new(bin).arg("-h").output().is_ok()
        }
        /// 自含 30s 44.1k stereo S16LE 440Hz 音生成（pw-play 无 -r 循环参数；
        /// 观察窗最坏 6s 检测 + 1.5s 同步 + 6s 绑定轮询 + 8s 字节窗 > 10s，
        /// 10s 音会被"音源自尽"截胡——live2/3/4 三连败的真因就是复用了
        /// 上一轮 panic 后留下的残缺 wav 文件，非本 crate 缺陷。这里按
        /// pid 生成唯一文件、一次写全、跑完删除，杜绝跨轮残留复用）。
        fn write_long_wav(path: &std::path::Path) {
            const RATE: u32 = 44100;
            const SECS: usize = 30;
            let n = RATE as usize * SECS;
            let mut pcm = Vec::with_capacity(n * 4);
            for i in 0..n {
                let v = (12000.0
                    * (2.0 * std::f64::consts::PI * 440.0 * i as f64 / RATE as f64).sin())
                    as i16;
                pcm.extend_from_slice(&v.to_le_bytes());
                pcm.extend_from_slice(&v.to_le_bytes());
            }
            let dl = pcm.len() as u32;
            let mut out: Vec<u8> = Vec::with_capacity(44 + pcm.len());
            out.extend_from_slice(b"RIFF");
            out.extend_from_slice(&(36 + dl).to_le_bytes());
            out.extend_from_slice(b"WAVEfmt ");
            out.extend_from_slice(&16u32.to_le_bytes());
            out.extend_from_slice(&1u16.to_le_bytes());
            out.extend_from_slice(&2u16.to_le_bytes());
            out.extend_from_slice(&RATE.to_le_bytes());
            out.extend_from_slice(&(RATE * 4).to_le_bytes());
            out.extend_from_slice(&4u16.to_le_bytes());
            out.extend_from_slice(&16u16.to_le_bytes());
            out.extend_from_slice(b"data");
            out.extend_from_slice(&dl.to_le_bytes());
            out.extend_from_slice(&pcm);
            std::fs::write(path, out).expect("write long wav");
        }
        let wav = std::env::temp_dir().join(format!(
            "waylandcraft-evidence-{}.wav",
            std::process::id()
        ));
        write_long_wav(&wav);

        for comm in ["paplay", "pw-play"] {
            if !tool_exists(comm) {
                eprintln!("[live:{comm}] SKIP: {comm} 不存在");
                continue;
            }
            // 两工具都播 30s 长音（观察窗结束后 kill）。
            // paplay 严禁传 -r：Debian paplay=pacat 符号链接，pacat 的 -r 是
            // 录音模式（覆写参数文件 + 造出 Stream/Input 采集节点）——
            // live2~live5 四轮"绑定失败"全拜其所赐，2026-12-02 pw-dump 实证。
            let mut child = if comm == "paplay" {
                std::process::Command::new("paplay")
                    .arg("--property=media.name=wctest")
                    .arg(&wav)
                    .stdin(std::process::Stdio::null())
                    .spawn()
                    .expect("spawn paplay")
            } else {
                std::process::Command::new("pw-play")
                    .arg(&wav)
                    .stdin(std::process::Stdio::null())
                    .spawn()
                    .expect("spawn pw-play")
            };
            let pid = child.id();
            eprintln!("[live:{comm}] child pid={pid}");

            // ① 等"该 child 的流节点"出现且证据合并到位（最多 6s）。
            // 按 pid/app_name/node.name 定位——不经候选过滤器，本机 pulse
            // 形态（Stream/Input）也能拿到取证对象。
            let mut topo;
            let mut ev_id: Option<u32> = None;
            let deadline = std::time::Instant::now() + Duration::from_secs(6);
            loop {
                topo = enumerate_topology(400).expect("enum");
                // 定位本 child 的流节点：优先 node 真 pid 相等（pulse 代理在
                // 本机直接透出真 pid），退化才用名字证据（原生 pw-play 节点
                // 无 pid）——避免陈旧的同名节点顶包。
                let hit = topo
                    .nodes
                    .iter()
                    .find(|(_, n)| n.pid == pid)
                    .or_else(|| {
                        topo.nodes.iter().find(|(_, n)| {
                            n.media_class.starts_with("Stream")
                                && (n.app_name == comm || n.name == comm)
                        })
                    });
                if let Some((id, n)) = hit {
                    ev_id = Some(*id);
                    eprintln!(
                        "[live:{comm}] 流节点 id={id} class={} pid={} client={} name={} binary={} app_name={}",
                        n.media_class, n.pid, n.client_id, n.name, n.binary, n.app_name
                    );
                    let n = &topo.nodes[id];
                    // 根因回归证明：v1.5.5 里 binary/app_name 槽只有 global
                    // 一条路（本机实测 global 稀疏→恒空）；非空 = info 合并生效
                    let client_pid = topo
                        .clients
                        .get(&n.client_id)
                        .map(|c| c.pid)
                        .unwrap_or(0);
                    assert!(
                        n.pid != 0 || !n.binary.is_empty() || !n.app_name.is_empty() || client_pid != 0,
                        "[live:{comm}] 节点证据全空——info 合并未生效（v1.5.5 根因回归）"
                    );
                    // client info 合并取证（原生 pw 应用：真 pid 只在这条路上）
                    if n.pid == 0 && n.binary.is_empty() {
                        assert!(
                            !n.app_name.is_empty() || client_pid != 0,
                            "[live:{comm}] 无 pid/binary 节点必须至少带 app_name 或 client pid"
                        );
                    }
                    break;
                }
                if std::time::Instant::now() >= deadline {
                    break;
                }
                std::thread::sleep(Duration::from_millis(300));
            }
            let ev_id = ev_id.unwrap_or_else(|| {
                let s = build_scan_summary(
                    &topo,
                    pid,
                    crate::utils::read_proc_comm(pid).as_deref(),
                    None,
                );
                panic!("[live:{comm}] 6s 内未见到该进程的流节点；scan={s}");
            });
            let ev = &topo.nodes[&ev_id];
            let visible = is_playback_stream_class(&ev.media_class);
            eprintln!(
                "[live:{comm}] is_playback_stream_class({})={visible}",
                ev.media_class
            );

            let m = find_app_stream_tiered(
                &topo,
                pid,
                crate::utils::read_proc_ppid,
                crate::utils::read_proc_comm,
            );

            if !visible {
                // 防御分支：该 daemon 没把这条流标成候选 class（历史事故形态
                // 或 pacat -r 录音流误入）——红线优先：不可见即不绑。
                // 断言：不命中、会话进 waiting、绝不 monitor、绝不绑
                // Stream/Input。
                assert!(
                    m.as_ref().is_none_or(|mm| mm.node.0 != ev_id),
                    "[live:{comm}] Stream/Input 播放节点绝不可作绑定目标（红线条）"
                );
                start_audio_capture(pid).expect("start");
                let st = get_audio_capture_status();
                eprintln!("[live:{comm}] status@waiting: {st}");
                assert!(
                    !st.contains(r#""mode":"monitor-fallback""#)
                        && (st.contains(r#""mode":"waiting""#) || st.contains(r#""mode":"per-app""#)),
                    "[live:{comm}] 允许 waiting（本机形态）或 per-app（若该 daemon 真 pid 走通其它级），绝不允许 monitor: {st}"
                );
                if st.contains(r#""mode":"per-app""#) {
                    // 其它应用节点误绑防护：target 必须仍是本进程证据可解释的节点
                    let tn: u32 = st
                        .split("\"target_node\":")
                        .nth(1)
                        .and_then(|r| r.split(',').next())
                        .and_then(|s| s.parse().ok())
                        .unwrap_or(0);
                    assert_eq!(tn, ev_id, "[live:{comm}] per-app 却绑了非本进程节点 {tn}≠{ev_id}");
                }
                stop_audio_capture();
                let _ = child.kill();
                let _ = child.wait();
                eprintln!("[live:{comm}] 本机 pulse 形态（class=Stream/Input）按红线走 waiting OK");
                continue;
            }

            // ② Stream/Output 形态（pw-play / 用户机 Chrome 同型）：五级必须命中
            let m = m.unwrap_or_else(|| {
                let s = build_scan_summary(
                    &topo,
                    pid,
                    crate::utils::read_proc_comm(pid).as_deref(),
                    None,
                );
                panic!("[live:{comm}] Stream/Output 候选却五级全 miss（v1.5.5 事故复现）；scan={s}");
            });
            assert_eq!(m.node.0, ev_id, "[live:{comm}] 必须命中本进程流节点");
            eprintln!(
                "[live:{comm}] 匹配 level={} node={} \"{}\"（binary={} app_name={} client_pid={:?}）",
                m.level.as_str(), m.node.0, m.node.1, ev.binary, ev.app_name,
                topo.clients.get(&ev.client_id).map(|c| c.pid)
            );
            match m.level {
                MatchLevel::Name => assert_eq!(ev.binary.to_lowercase(), comm, "name 级要求 binary==comm"),
                MatchLevel::Appname => assert!(
                    appname_covers(&ev.app_name, &crate::utils::read_proc_comm(pid).unwrap_or_default()),
                    "appname 级要求 application.name 整 token 覆盖 comm"
                ),
                _ => {}
            }

            // ③ 绑定 + 字节观察。
            // 时序说明（本机实测 2026-12-02）：owner 会话的 core.done 可能超
            // 1500ms 同步预算 → boot 扫描走"尽力开始"（此刻候选可为 0），
            // 真正绑定由 waiting 重扫在 ~1s 拍内完成——v1.5.4 设计的正常
            // 路径。因此轮询等 per-app（上限 6s），不在 start 返回瞬间断言。
            start_audio_capture(pid).expect("start");
            let st0 = get_audio_capture_status();
            eprintln!("[live:{comm}] status@start: {st0}");
            let mut st_bound = st0.clone();
            let bind_deadline = std::time::Instant::now() + Duration::from_secs(6);
            let mut tick = 0u32;
            loop {
                if st_bound.contains(r#""mode":"per-app""#)
                    && st_bound.contains(&format!("\"target_node\":{ev_id},"))
                {
                    break;
                }
                assert!(
                    !st_bound.contains(r#""mode":"monitor-fallback""#),
                    "[live:{comm}] 绝不允许 monitor: {st_bound}"
                );
                if std::time::Instant::now() >= bind_deadline {
                    panic!(
                        "[live:{comm}] 6s 内未绑定 per-app node {ev_id}（start / 末次状态：{st0} / {st_bound}）"
                    );
                }
                std::thread::sleep(Duration::from_millis(500));
                st_bound = get_audio_capture_status();
                // 取证：会话饥饿 vs 守护端节点消失——同刻独立枚举对照
                tick += 1;
                if tick % 2 == 0 {
                    let chk = enumerate_topology(200).expect("enum check");
                    let alive = chk
                        .nodes
                        .iter()
                        .filter(|(_, n)| n.media_class.starts_with("Stream/Output"))
                        .map(|(i, n)| (*i, n.app_name.clone(), n.pid))
                        .collect::<Vec<_>>();
                    eprintln!("[live:{comm}] t+{}ms 独立枚举 Stream/Output={:?}", tick * 1000, alive);
                }
            }
            eprintln!("[live:{comm}] status@bound: {st_bound}");
            let t0 = std::time::Instant::now();
            let mut got: usize = 0;
            let mut curve: Vec<(u64, usize)> = Vec::new(); // (ms, 累计字节) 采样
            // 观察 8s：v1.7.0 端口级主链路——裸流 ~1s 内端口齐即 pw-link，
            // Link 验证随后；target.object 救援仅在 CLI/端口异常时兜底
            for _ in 0..40 {
                if let Some(p) = poll_audio_capture() {
                    got += p.len().saturating_sub(8);
                }
                if curve.last().is_none_or(|(_, g)| *g != got) {
                    curve.push((t0.elapsed().as_millis() as u64, got));
                }
                if got > 4096 || t0.elapsed() >= Duration::from_secs(8) {
                    break;
                }
                std::thread::sleep(Duration::from_millis(200));
            }
            let st1 = get_audio_capture_status();
            let bl = st1
                .split("\"bind_level\":\"")
                .nth(1)
                .and_then(|r| r.split('"').next())
                .unwrap_or("?")
                .to_string();
            let lm = st1
                .split("\"link_method\":\"")
                .nth(1)
                .and_then(|r| r.split('"').next())
                .unwrap_or("null(target.object)")
                .to_string();
            eprintln!(
                "[live:{comm}] 绑定后 bytes={got} bind_level={bl} link_method={lm} curve={curve:?}"
            );
            eprintln!("[live:{comm}] status@end: {st1}");
            stop_audio_capture();
            let _ = child.kill();
            let _ = child.wait();
            assert!(
                got > 0,
                "[live:{comm}] 8s 内无字节：pw-link 端口级主连接与 target.object 救援都没通（status: {st1}）"
            );
        }
        let _ = std::fs::remove_file(&wav);
    }
}
