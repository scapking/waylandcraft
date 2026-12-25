// 多人共享音频捕获 —— "只要共享窗口的声音，不是录音的声音"
//
// ── v1.6.2 根治"抓到了也发不出去/发出去的是混音"（用户 2026-12-03 实测
// v1.6.1 报障#2，waylandcraft-audio.log 04:02 段逐条对照取证）──────────────
// 五个要害与修法：
// A. pw-link CLI 连法废除。现场证据：BOUND 后 11.6s 才报
//    "pw-link failed: 无效的参数"，且这期间 watchdog 轮完全消失——
//    `Command::output()` 在 owner 线程**同步阻塞了整个 pw 事件循环**
//    （registry 事件/stream 回调全部停摆），CLI 自身还要另开连接做
//    registry 同步（用户机 core.done 本就 >2s），从"我方表查到端口"到
//    "CLI 用它的视角解析端口"再经瞬态节点竞态，EINVAL 无从归因也无法兜底。
//    改为**会话内库 API**：`core.create_object::<Link>("link-factory", …)`
//    （pipewire-rs 0.8 文档示例同款，本机 1.4.2 live 验证），非阻塞、
//    同连接同 registry 视角、四键全部来自我方实时收录的 Port 表；
//    端口对按 **channel 名配对**（output_FL→input_FL …，port.name 自
//    Port global props，本机 pw-dump 证实），不再猜单端口。
//    建链动作按 LINK_POLL 节拍幂等重发（≤MAX_LINK_ATTEMPTS 次），
//    彻底消除"发一次就不管"的窗口。
// B. 瞬态节点不再拆会话：应用静音即销毁 Stream/Output 节点（本机实测
//    ground truth），旧版 3/3 计数退回 waiting 重绑窗极差。现在目标节点
//    消失 → 保留会话与裸 capture 流（target.object 救援流除外——它可能
//    已被 router 接去 sink monitor，内容不安全，流拆会话留）、
//    link_verified 立即撤销（PCM 随之静默）、以 ≤1s 节拍重扫；节点以
//    **新 id** 再现 → 复用现有流直接重跑端口级建链。只有建链/连接真失败
//    才计入 reconnect_failures。
// C. 未验证内容不外流（硬裁决 1 的数据面落实）：per-app 会话里
//    link_verified!=yes 时 process 回调**丢弃 PCM**（计数、断流判据照记，
//    不交 Java 管道），验证通过当拍自动恢复——救援路径那几秒整机混音
//    外发的形态从此不可能。验证判据同时加严：Link 表存在"目标→我方"
//    有向边**且我方 input 端口无其它来源边**（外来源=router 把孤儿流接去
//    sink/别的节点，内容=混音）——脏边出现即降级 verified 并重建流净化。
// D. registry 收录本就是事件增量（global/global_remove 实时进表），超时
//    "尽力开始"后建链轮按拍消费最新表，不再一次性判定；同步预算
//    1500→2500ms 给慢 daemon 更多初始证据；我方 stream node id 不再依赖
//    可能迟到的 state_changed——watchdog 每拍从会话自有 stream 轮询刷新。
// E. 重扫命中新 id 的 name-tier 路径由 B 的重绑承接（同一
//    find_app_stream_tiered，无节点缓存，新 global 到达即候选）。
//
// ── v1.7.0（随 v1.6.1 发布）连法裁决：端口级直连是 per-app **首选**连法
//（用户真机取证 2026-12-02，logs/2026-12-02-3.log.gz）────────────────────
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
//    global 到齐（registry 实时收录）→ 会话内 link-factory 建**按 channel
//    名配对**的端口级直连（v1.6.2：pw-link CLI 已废除，见文头要害 A）。
//    建的是**定向单边**（fan-out）：应用→sink 原连线不动、本机照常外放，
//    我们只是旁路分一路——链路内容必为该节点自身，router 没有降级机会。
//    target.object+AUTOCONNECT 降为诊断/救援备选：link-factory 建链
//    重试耗尽或 Port 超 PORTS_WAIT_MS 未齐时重建；救援内容在 Link 表
//    验证通过前一律静默（要害 C），绝不作为未验证内容源。
//    target.object 同时仍是 monitor 手动通道（kept: unused）唯一连法。
//
// ② 验证：registry 增记 **Link 全局**（link.{output,input}.{node,port}，
//    缺键时经 Port 表反查节点归属）。绑定后确认存在一条"目标节点端口→
//    我方节点端口"的有向 Link **且我方 input 无其它来源边** =
//    link_verified=yes——进状态 JSON、BOUND/LINK INFO 与 brief。
//    v1.6.2 把验证升级为数据面硬闸（要害 C）：per-app 会话 link_verified
//    =no 期间 process 回调的 PCM 一律门控丢弃（计数照记、远程零交付），
//    验证当拍恢复——"字节在流"不再是外发理由；外来源边出现（router 把
//    孤儿流接去 sink monitor 等）则撤销 verified 并重建裸流净化。救援
//    路径若"字节在流但 Link 表没有 clean 的 目标→我方 边"→ 当场 WARN
//    router 改连 sink monitor（内容=整机混音），假阳性在真机日志里直接
//    可见，不再靠 bytes>0 自证。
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
// 断流自愈：per-app 目标节点会随应用重开流/退出而消失。**v1.6.2 分级**：
// 目标节点消失（应用静音，瞬态销毁）≠ 会话失败——保留会话与裸 capture 流、
// 撤销 link_verified（PCM 随之静默）、以 ≤1s 节拍重扫；节点以新 id 再现
// （同名 Chrome 也按新 global id 命中）→ 复用现有流直接重跑端口级建链。
// 只有建链/连接真失败（connect_capture Err、重扫/重绑异常）才计入
// reconnect_failures，连续达阈值才退回 waiting（不降级 monitor，应用重新
// 出声由 waiting 重扫自动绑定，重绑同样走端口级首选）。应用**换流**（同级
// 命中但 node id 变了）仍重连新节点，link 尝试/verified 计数随新绑定重置。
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
//   - start/stop 全程被 SESSION_LIFECYCLE 互斥量串行化：多个共享窗口各自
//     拥有独立的捕获会话/owner 线程/mainloop/PipeWire 连接（key=共享窗口
//     handle），互不干扰；仅 start/stop 元操作串行化，保证同 key 替换与
//     join 不发生交错。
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

/// 多窗口音频捕获会话表：key = 共享窗口 handle（0 = 兼容旧单会话测试入口）。
/// 每个 key 对应一条独立 owner 线程 + PipeWire mainloop/context/stream，可
/// 多窗口同时捕获；只在 SESSION_LIFECYCLE 锁内替换。
static AUDIO_CAPTURES: Mutex<Vec<(u64, Arc<RunningSession>)>> = Mutex::new(Vec::new());

/// start/stop 元操作串行化：保证同一 key 的 stop join 与下一次 start spawn
/// 之间不会交错（不同 key 的会话本身并存，旧实现靠 sleep 150ms 兜底）。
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

/// 数据面内容归属硬门（v1.6.2 要害 C，落实裁决"未证明归属的 PCM 绝不
/// 外发"）：per-app 会话里 Link 表验证通过（link_verified=yes，且验证
/// 时我方 input 无外来源边）之前，process 回调收到的字节**不进远程
/// 管道**——救援路径"出字节就发=整机混音外流"的形态从机制上不可能。
/// 计数与断流判据（capture_events/last_data_at）不受门控影响；verified
/// 置位当拍恢复投递。
/// - MonitorFallback：手动通道唯一可达、抓的本就是整机混音（用户显式
///   选择，语义如实）→ 放行；
/// - Waiting：无流无回调 → 恒放行（no-op）。
fn pcm_gate_open(mode: CaptureMode, link_verified: bool) -> bool {
    match mode {
        CaptureMode::PerApp => link_verified,
        CaptureMode::MonitorFallback | CaptureMode::Waiting => true,
    }
}

/// capture 流的建链方式（v1.7.0，见文件头连法裁决）。per-app 一律先走
/// PortLink；target.object 只剩两处可达：pw-link 救援降级 + monitor 手动通道。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum BindVia {
    /// 裸 input 流（无 target.object、无 AUTOCONNECT）+ watchdog 里
    /// 会话内 link-factory "目标output端口→我方input端口" 端口级直连
    /// （v1.6.2：非阻塞库 API 取代 pw-link CLI）。内容必为目标节点自身
    /// （fan-out，应用→sink 原连线不动）。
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
// ── v1.7.0 端口级首选连法时序（v1.6.2 起建链走会话内 link-factory）────
/// 裸流建立后等待双方 Port global 到齐（目标 output 端口 + 我方 input 端口）
/// 的上限：超时说明端口枚举异常（daemon/版本问题）→ target.object+AUTOCONNECT
/// 救援重建（见 perapp_link_round / BindVia）。
const PORTS_WAIT_MS: u64 = 6_000;
/// link-factory 建链请求发出后等待 Link 全局出现的重发间隔（幂等：已在
/// Link 表中的端口对不再重复 create）。v1.6.2 取代"CLI 打一次成败各安天命"。
const LINK_REISSUE_MS: u64 = 1_500;
/// 同一绑定内 link-factory 建链最多发起次数，耗尽后转 target.object 救援
/// （救援内容同样受 Link 表验证门控，见要害 C）。
const MAX_LINK_ATTEMPTS: u32 = 3;
/// 我方 capture 节点出现"非目标来源"的 input 边（router 把孤儿流接去
/// sink monitor 等）时允许的重建净化次数；超出转救援并如实报告。
const MAX_FOREIGN_REBUILDS: u32 = 2;
/// per-app 链路未验证完成（等端口 / 等 Link 全局）期间的 watchdog 节拍——
/// 建链动作与验证必须及时到达，不参与 stalled 指数退避。
const LINK_POLL_MS: u64 = 1_000;
/// 救援路径（target.object）改连嫌疑观察窗：出字节持续超过该窗、Link 表仍无
/// "目标→我方" 有向边 → WARN 一次（router 退化 sink monitor 假说的现场直证）。
const REROUTE_WARN_MS: u64 = 3_000;
/// 循环 timer 轮询周期（原 watchdog 线程的 500ms sleep 步长，行为一致）
const TICK_MS: u64 = 500;
/// start 后等待 registry 初始同步（core.done）的上限；超时用现有拓扑尽力开始
/// （v1.6.2：1500→2500——用户机 core.done 实测 >2s，"尽力开始"配残缺列表
///  判定 NOMATCH 的窗口更宽；拓扑收录本身是事件增量的，超时不冻结推进）
const START_SYNC_BUDGET_MS: u64 = 2_500;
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
    /// 端口级主连法：已对哪个目标节点发起过 link-factory 建链请求
    /// （重发节流/幂等基准；重绑/换节点由 connect_capture 重置为 0）
    pub link_issued_node: u32,
    /// 本次绑定内 link-factory 建链已发起次数（>=MAX_LINK_ATTEMPTS 转救援）
    pub link_attempts: u32,
    /// 最近一次建链发起时刻（LINK_REISSUE_MS 重发节拍基准）
    pub link_issued_at: Option<Instant>,
    /// 我方 capture 节点出现"非目标来源" input 边后的重建净化次数
    /// （跨 connect_capture 保留——同一绑定轮内累计，换目标/退回 waiting 清零）
    pub foreign_rebuilds: u32,
    /// "目标节点消失、等再现重绑"日志的去重位（绑定/重绑复位；防止每拍刷屏）
    pub gone_logged: bool,
    /// per-app 未验证期间被门控丢弃的 PCM 字节（要害 C：内容归属未证明前
    /// 一律不交远程；验证当拍恢复并清零重计，计数透出状态 JSON）
    pub gated_bytes: u64,
    /// "PCM 门控生效"日志一次性标记（每绑定一次，防高频回调刷屏）
    pub gate_logged: bool,
    /// **交付**给远程管道的累计字节（门控丢弃不计）——与 total_bytes
    /// （回调收到量）之差即"未验证而拦截"的量；FIRST delivered 判据用。
    pub delivered_bytes: u64,
    /// 本次绑定时的 delivered_bytes 基线（与 bind_events 同款：判断
    /// "本绑定窗内首次交付"，重绑不清零累计值）。
    pub bind_delivered: u64,
    /// 本次绑定时的 capture_events 基线（重连后旧字节不算本轮数据）
    pub bind_events: u64,
    /// 实际生效的连接方式（v1.7.0 语义，v1.6.2 主路径改库 API 建链）：
    /// None=端口级建链进行中（建链请求待发起/Link 全局未到齐）；
    /// Some("port-link")=端口级直连且 Link 表验证通过（内容必为目标节点）；
    /// Some("target.object")=救援/monitor 路径（router 建链，内容归属看
    /// link_verified，验证通过前 PCM 门控静默，不可默认信任）。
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
            link_issued_node: 0,
            link_attempts: 0,
            link_issued_at: None,
            foreign_rebuilds: 0,
            gone_logged: false,
            gated_bytes: 0,
            gate_logged: false,
            delivered_bytes: 0,
            bind_delivered: 0,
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

/// 已启动会话的线程安全句柄（存在 AUDIO_CAPTURES 全局表里；不含 pw 对象）。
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

/// Port global 条目（v1.6.2 起带 port.name——link-factory 四键需要 node id，
/// channel 名配对需要 port.name；本机 pw-dump + registry global props 实测
/// node.id / port.direction / port.name 三键在 global 阶段即可靠，无需 info）。
#[derive(Debug, Clone, PartialEq, Eq, Default)]
struct PortEntry {
    /// owner node global id
    node: u32,
    /// port.direction == "out"
    output: bool,
    /// port.name（"output_FL"/"input_FL"/"playback_FR"/"monitor_FL"…；空=未收录）
    name: String,
}

#[derive(Default, Clone)]
struct PwTopology {
    pub nodes: HashMap<u32, NodeEntry>,
    pub clients: HashMap<u32, ClientEntry>,
    /// port global id -> PortEntry：端口级直连的端口枚举源（v1.6.2：含
    /// port.name 用于按声道配对，取代旧"猜最小 id 单端口"）。
    pub ports: HashMap<u32, PortEntry>,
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

/// Port global props → PortEntry；node.id 缺失（0/非法）返回 None（该端口
/// 无法归属节点，不可参与配对，收录只会让 plan 误把孤儿端口当目标）。
fn port_entry_from_props(props: Option<&pw::spa::utils::dict::DictRef>) -> Option<PortEntry> {
    let node = prop_u32(props, "node.id");
    if node == 0 {
        return None;
    }
    Some(PortEntry {
        node,
        output: port_is_output(props),
        name: props
            .and_then(|p| p.get("port.name"))
            .unwrap_or("")
            .to_string(),
    })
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
    /// 本会话经 link-factory 发起的 Link proxy（保活 = 保链；drop 即向
    /// daemon 发 destroy 拆链）。只在本线程增删，随流销毁一并清空。
    /// 生命周期安全（2026-12-03 审查结论）：daemon 先行销毁链路（目标节点
    /// 死亡 → done 事件）后再 drop 这里的 proxy 是安全的——libpipewire
    /// 1.4.2 的 pw_proxy_destroy 按 proxy->flags（"本地已请求销毁"/"远端
    /// 已 done"两位）做双方握手：任一侧先到只置位，真正的对象释放推迟到
    /// 两位齐备；重复 destroy 幂等早退（本机反汇编 + proxy.h 文档
    /// "destroyed automatically when the server removes the resource"
    /// 证实）。与本模块 global_remove→bound.remove→drop 的既有用法同源，
    /// transient/stress live 用例反复打此路径无崩溃。
    created_links: Vec<pw::link::Link>,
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
        created_links: Vec::new(),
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
    //  - Port global（id→node.id+direction+name）供端口级建链枚举与声道配对
    //    （v1.6.2：port.name 一并收录；link-factory 四键需要 node id +
    //    port id），只记 props、不建 proxy（这些键 global 阶段即可靠，
    //    pw-dump + registry 事件本机 1.4.2 实证）。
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
                    if let Some(pe) = port_entry_from_props(global.props) {
                        topo_c.borrow_mut().topo.ports.insert(global.id, pe);
                    }
                    return;
                }
                // v1.6.2：link-factory 的 Factory 对象 bind+激活保活。
                // pw_core_create_object 按名字找**本地已绑**的 factory——
                // 若 factory 从未 bind，client 侧 create 路径会隐式等待
                // round-trip（正是 tick-30 停摆类风险）；bind 之后
                // create_object 纯异步入队，owner 线程永不被 daemon
                // 往返节奏劫持。
                pw::types::ObjectType::Factory => {
                    let is_link_factory = global
                        .props
                        .and_then(|p| p.get("factory.name"))
                        .is_some_and(|n| n == "link-factory");
                    // 先算好布尔再进体：if 条件里的 borrow() 临时量会活到整个
                    // if 体结束，body 里 borrow_mut() 会触发 RefCell 双重借用
                    // panic（发生在 pw FFI 回调 = UB，mainloop 静默停摆）。
                    let already_bound = topo_c.borrow().bound.contains_key(&global.id);
                    if is_link_factory && !already_bound {
                        let fid = global.id;
                        let Some(reg) = reg_weak.upgrade() else { return };
                        if let Ok(factory) = reg.bind::<pw::factory::Factory, _>(global) {
                            // 空回调 listener 仅用于保活 proxy（FactoryListener
                            // 事件表按回调可选填充，注册无回调安全）
                            let fl = factory.add_listener_local().register();
                            topo_c.borrow_mut().bound.insert(fid, (Box::new(factory), Box::new(fl)));
                        }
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
        // v1.6.2：link-factory create 等异步请求的 daemon 端拒绝（EEXIST/
        // 端口消失等）经 core error 事件回报——建链成败最终以 Link 表轮询
        // 为准，这里只留痕诊断（低频失败行，非热路径）。
        .error(|id, seq, res, msg| {
            audio_log!("[audio] core error 事件: id={} seq={} res={} msg={}", id, seq, res, msg);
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
        sess.created_links.clear();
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
                    try_begin_start(sess_rc, topo_rc, true);
                } else {
                    audio_log!(
                        "[audio] start 等待 registry 同步（core.done，上限 {}ms）",
                        START_SYNC_BUDGET_MS
                    );
                }
            }
            Command::Quit => {
                // 分级=里程碑（会话生命周期边界；含通道断开等价 Quit）
                audio_log!("[audio] handle_commands: Quit 收到（owner 线程收尾开始）");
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
        // 先拆本会话发起的 Link proxy（显式 destroy，避免孤儿链残留 sink
        // monitor 接线；节点销毁本也会带走挂在其上的 link，这里双保险）
        sess.created_links.clear();
        sess.cap_listener = None; // 再注销 process 回调
        sess.cap_stream = None; // 最后销毁 stream
        sess.shared.clone()
    };
    if let Ok(mut s) = shared.lock() {
        s.linked = false;
        // v1.6.2 要害 C：流已不存在，链路/门控账本一并作废——绝不允许
        // "旧 verified 真 + 新流未验证" 的组合放行未验证内容。
        s.link_verified = false;
        s.link_method = None;
        s.link_issued_node = 0;
        s.link_attempts = 0;
        s.link_issued_at = None;
        s.gate_logged = false;
        s.stream_node = 0; // 旧流的 node id 已失效，端口/链路查询对 0 恒拒
    }
}

/// start 请求 → 选目标 → 建 capture 会话。仅在循环线程、registry 同步后
/// （或同步预算超时后尽力）调用。`sync_complete=false`（超时尽力路径）时
/// stage 1 日志如实标注"可能不完整"——v1.6.2 要害 D：判定不是一次性的，
/// registry 事件仍在增量进表，boot NOMATCH 会由 waiting 重扫按拍补判，
/// boot 命中但端口未齐由建链轮 WaitPorts 按拍补做。
fn try_begin_start(
    sess_rc: &Rc<RefCell<Session>>,
    topo_rc: &Rc<RefCell<TopoState>>,
    sync_complete: bool,
) {
    let Some((pid, ack, _since)) = sess_rc.borrow_mut().pending_start.take() else {
        return;
    };
    let topo = topo_rc.borrow().topo.clone();
    audio_log!(
        "[audio] stage 1/4: {} — {} nodes",
        if sync_complete { "registry 同步完成" } else { "registry 同步未完成（尽力开始，拓扑增量补判）" },
        topo.nodes.len()
    );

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
            audio_log!("[audio] stage 3/4: 创建裸 capture stream（无 target.object/AUTOCONNECT，待端口级 link-factory 直连）...");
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
///     会话内 `link-factory` 定向建边（按 channel 名配对，非阻塞；
///     v1.6.2 取代 pw-link CLI），Link 表验证（有向边+无外来源边）后置
///     link_verified=yes——在此之前 per-app 的 PCM 一律门控丢弃（要害 C）。
///   - `BindVia::TargetObject`：target.object+AUTOCONNECT（建链重试耗尽/
///     端口超窗的救援备选与 monitor 手动通道）。router 建链后同样由 Link
///     表做有向验证，bytes>0 不再单独作为"绑定成功"的证据，更不再作为
///     交付 PCM 的理由。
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
        if via == BindVia::PortLink { "link-factory" } else { "target.object" },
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
                                    s.total_bytes += incoming as u64;
                                    s.capture_events += 1;
                                    // watchdog 的存活依据：收到数据的最新时刻
                                    // （门控与否都记——"链路活着"与"内容
                                    // 可信"是两回事，断流判据用前者）
                                    s.last_data_at = Instant::now();
                                    if pcm_gate_open(s.mode, s.link_verified) {
                                        let delivered_first = s.delivered_bytes == s.bind_delivered;
                                        s.delivered_bytes += incoming as u64;
                                        let dropped = s.push_pcm(src);
                                        if dropped > 0 && !s.pcm_overflow_logged {
                                            // 分级=失败行（poll 停摆丢数据）：每次
                                            // "溢出事件段"只报一行，poll 取空缓冲后复位。
                                            s.pcm_overflow_logged = true;
                                            log_line = Some(format!(
                                                "[audio] PCM buffer overflow: dropped {} bytes this event, {} total (cap={} bytes, Java poll 停摆？) — 后续丢弃仅累计 pcm_overflow_drops",
                                                dropped, s.pcm_overflow_drops, PCM_BUFFER_CAP_BYTES
                                            ));
                                        }
                                        if delivered_first {
                                            // 分级=里程碑（本绑定窗首个交付字节，
                                            // 每绑定一次）：内容已验证的 LIVE 证据。
                                            log_line = Some(format!(
                                                "[audio] FIRST delivered — {} bytes (mode={}, link_verified=yes)",
                                                incoming,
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
                                    } else {
                                        // 要害 C：per-app 未验证（含救援混音形态）
                                        // ——字节计数与断流判据照记，PCM **不进**
                                        // 远程管道；验证当拍自动恢复。
                                        s.gated_bytes += incoming as u64;
                                        if !s.gate_logged {
                                            s.gate_logged = true;
                                            // 分级=里程碑（每绑定一次，防刷屏）
                                            log_line = Some(format!(
                                                "[audio] PCM gated: mode={} link_verified=no — 内容归属未证明，本回调起字节丢弃（不交远程，绝不外发混音）；Link 表验证通过当拍恢复",
                                                s.mode.as_str()
                                            ));
                                        }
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
    // 杜绝"降级连 sink monitor"），入边只由 link 轮（会话内 link-factory）
    // 显式建立，且 Link 表按"有向边存在+无外来源边"双判据验证。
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

    // 我方 node id 要等 daemon 往返（state_changed/watchdog 轮询补齐）；
    // connect 刚返回时恒 u32::MAX——v1.6.2 用 0 作"未就位"哨兵（端口对/
    // Link 查询对 0 恒拒绝，绝不拿 MAX 当真实 id 用），不再依赖一次性
    // state_changed 回调送达（用户日志里 4294967295 停在状态里的形态）。
    let stream_node = match stream.node_id() {
        u32::MAX => 0,
        id => id,
    };
    audio_log!(
        "[audio] connect_capture: our capture node={}（{} target {}）",
        if stream_node == 0 { "pending".to_string() } else { stream_node.to_string() },
        if via == BindVia::PortLink { "裸 input 端口，待 link-factory →" } else { "AUTOCONNECT →" },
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
        s.link_issued_node = 0;
        s.link_attempts = 0;
        s.link_issued_at = None;
        // foreign_rebuilds 有意不在这里重置——Rebuild 动作本身经
        // connect_capture 重建净化，计数须跨重建累计（换目标/退回
        // waiting 处显式清零），否则"劫持→重建→劫持"会无限循环。
        s.gone_logged = false;
        s.gated_bytes = 0;
        s.gate_logged = false;
        s.bind_events = s.capture_events;
        s.bind_delivered = s.delivered_bytes;
        s.link_verified = false;
        s.via_target_object = via == BindVia::TargetObject;
        s.link_method = if via == BindVia::TargetObject {
            Some("target.object".to_string())
        } else {
            None // 端口级：Link 表验证通过前不宣称任何连接方式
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
        s.link_issued_node = 0;
        s.link_attempts = 0;
        s.link_issued_at = None;
        s.foreign_rebuilds = 0;
        s.gone_logged = false;
        s.gated_bytes = 0;
        s.gate_logged = false;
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
            if s.via_target_object { "target.object(rescue)" } else { "port-link(pending)" },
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

/// 从会话表按 key 取会话句柄（cloned Arc，锁外操作互不阻塞其它 key）。
fn find_audio_session(key: u64) -> Option<Arc<RunningSession>> {
    let guard = AUDIO_CAPTURES.lock().unwrap_or_else(|e| e.into_inner());
    guard.iter().find(|(k, _)| *k == key).map(|(_, s)| s.clone())
}

fn take_audio_session(key: u64) -> Option<Arc<RunningSession>> {
    let mut guard = AUDIO_CAPTURES.lock().unwrap_or_else(|e| e.into_inner());
    let pos = guard.iter().position(|(k, _)| *k == key)?;
    Some(guard.remove(pos).1)
}

fn deactivate_session(session: &Arc<RunningSession>) {
    let mut s = session.shared.lock().unwrap_or_else(|e| e.into_inner());
    s.active = false;
    s.pcm.clear();
    s.pcm_overflow_logged = false;
}

/// 启动指定窗口 key 的音频捕获：每个共享窗口独立一条 PipeWire 会话
/// （独立 owner 线程/mainloop/context/core/stream），多窗口互不抢占。
/// 只替换同 key 的旧会话；其它窗口的捕获继续运行。
/// 优先 per-app 直连共享窗口应用的播放流节点；找不到（应用没出声 / PID
/// 未知）→ mode=waiting 等出声即绑（用户裁定 2026-11-30：绝不自动退避
/// 整机录音）。start 对 waiting 返回 Ok——会话存活、watchdog 周期重扫，
/// 没有声音就是没有声音。
/// 全程被 SESSION_LIFECYCLE 串行化（同 key stop/下一次 start 不交错）。
pub fn start_audio_capture_keyed(key: u64, pid: u32) -> Result<(), String> {
    let _lifecycle = SESSION_LIFECYCLE
        .lock()
        .unwrap_or_else(|e| e.into_inner());

    // 只停同 key 的旧会话（join 完它的 owner 线程后才继续）；其它窗口会话保留。
    stop_locked_key(key);

    if key == 0 {
        audio_log!(
            "[audio] ===== start_audio_capture (per-app 优先; 未出声窗口 → waiting 重扫, 绝不整机录音; 窗口 pid={}) =====",
            pid
        );
    } else {
        audio_log!(
            "[audio] ===== start_audio_capture key=0x{:x} (per-app 优先; 未出声窗口 → waiting 重扫, 绝不整机录音; 窗口 pid={}) =====",
            key,
            pid
        );
    }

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
    let thread_name = if key == 0 {
        SESSION_THREAD_NAME.to_string()
    } else {
        // Linux pthread 名上限 15 字节；保留前缀便于 ps/hs_err 区分窗口。
        format!("wc-audio-{:x}", key)
            .chars()
            .take(15)
            .collect::<String>()
    };
    let join = std::thread::Builder::new()
        .name(thread_name)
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
            let mut guard = AUDIO_CAPTURES.lock().unwrap_or_else(|e| e.into_inner());
            if let Some(slot) = guard.iter_mut().find(|(k, _)| *k == key) {
                slot.1 = session.clone();
            } else {
                guard.push((key, session.clone()));
            }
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

/// 兼容旧单会话/测试入口（key=0）。
pub fn start_audio_capture(pid: u32) -> Result<(), String> {
    start_audio_capture_keyed(0, pid)
}

/// 停止指定窗口 key 的音频捕获（只停该窗口；其它共享窗口会话不受影响）。
pub fn stop_audio_capture_keyed(key: u64) {
    let _lifecycle = SESSION_LIFECYCLE
        .lock()
        .unwrap_or_else(|e| e.into_inner());
    stop_locked_key(key);
}

/// 兼容旧入口（key=0）。
pub fn stop_audio_capture() {
    stop_audio_capture_keyed(0);
}

/// 停止全部窗口的音频捕获（断线/退出清理）：逐个置 inactive + Quit + join。
pub fn stop_all_audio_captures() {
    let _lifecycle = SESSION_LIFECYCLE
        .lock()
        .unwrap_or_else(|e| e.into_inner());
    let sessions: Vec<(u64, Arc<RunningSession>)> = {
        let mut guard = AUDIO_CAPTURES.lock().unwrap_or_else(|e| e.into_inner());
        std::mem::take(&mut *guard)
    };
    if sessions.is_empty() {
        return;
    }
    for (key, session) in sessions {
        deactivate_session(&session);
        join_owner(&session);
        if key == 0 {
            audio_log!("[audio] capture stopped");
        } else {
            audio_log!("[audio] capture stopped (key=0x{:x})", key);
        }
    }
}

/// stop 主体（**必须持 SESSION_LIFECYCLE 调用**）：
/// 摘同 key 会话 → active=false/clear pcm → Quit 命令 → 唤醒 → join owner 线程。
fn stop_locked_key(key: u64) {
    let Some(session) = take_audio_session(key) else {
        return;
    };
    deactivate_session(&session);
    join_owner(&session);
    if key == 0 {
        audio_log!("[audio] capture stopped");
    } else {
        audio_log!("[audio] capture stopped (key=0x{:x})", key);
    }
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

/// 取走指定窗口累积的 PCM（返回 [sampleRate(4), channels(4), pcm...]）。
/// 与 process 回调的互斥只在 memcpy 级别——owner 线程回调等锁最长
/// 一个缓冲拷贝的时间，poll 调用方（Java 渲染线程）同理。
pub fn poll_audio_capture_keyed(key: u64) -> Option<Vec<u8>> {
    let session = find_audio_session(key)?;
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

/// 兼容旧入口（key=0）。
pub fn poll_audio_capture() -> Option<Vec<u8>> {
    poll_audio_capture_keyed(0)
}

/// 返回指定窗口音频捕获链路状态（JSON 字符串），供 Java /wl audio status 查询。
/// 覆盖全链路：是否有会话 → PID/mode → 目标节点 → 是否已 link → 回调/字节统计。
pub fn get_audio_capture_status_keyed(key: u64) -> String {
    let Some(session) = find_audio_session(key) else {
        return r#"{"active":false,"stage":"idle","mode":"none","note":"no capture session"}"#
            .to_string();
    };
    status_json_for_session(&session)
}

/// 兼容旧入口（key=0）。
pub fn get_audio_capture_status() -> String {
    get_audio_capture_status_keyed(0)
}

fn status_json_for_session(session: &Arc<RunningSession>) -> String {
    let s = match session.shared.lock() {
        Ok(s) => s,
        Err(e) => e.into_inner(),
    };

    let stage = if !s.active {
        "stopped"
    } else if s.mode == CaptureMode::Waiting {
        // 等待窗口应用出声：无流无 PCM，watchdog 周期重扫（用户裁定 2026-11-30）
        "waiting"
    } else if s.mode == CaptureMode::PerApp && s.target_node == 0 {
        // v1.6.2 要害 B：瞬态目标节点已消失，会话与裸流保留，≤1s 节拍等
        // 节点以新 id 再现（不计失败、不退避整机录音）
        "target_reacquire"
    } else if s.mode == CaptureMode::PerApp && !s.link_verified && s.capture_events > s.bind_events {
        // 要害 C：字节在流但 Link 表尚未验证归属——PCM 正被门控丢弃，
        // 远程侧此刻无声音（诚实态，v1.6.1 的混音外发形态）
        "gated_unverified"
    } else if s.mode == CaptureMode::PerApp && !s.link_verified {
        // v1.7.0：裸流已建，端口级建链/Link 表验证未完成——
        // 链路尚未成立，不冒充 "linked"
        "pending_link"
    } else if s.capture_events == 0 {
        "linked_waiting_for_callback"
    } else {
        "streaming"
    };
    // Java/UI 的 mode 态：per-app / waiting / monitor-fallback（仅手动）/ none
    let mode = if s.active { s.mode.as_str() } else { "none" };

    let awaiting_target = s.mode == CaptureMode::PerApp && s.target_node == 0;
    format!(
        concat!(
            r#"{{"active":{},"stage":"{}","mode":"{}","pid":{},"#,
            r#""target_node":{},"target_name":"{}","fallback_reason":{},"#,
            r#""last_scan":{},"bind_level":{},"link_method":{},"#,
            r#""link_verified":{},"via_target_object":{},"#,
            // v1.6.2 要害 B/C 观测字段：瞬态等再现窗标记、门控丢弃字节、建链发起次数
            r#""awaiting_target":{},"pcm_gated_bytes":{},"link_attempts":{},"#,
            r#""sink_node":{},"sink_name":"{}","stream_node":{},"linked":{},"#,
            r#""capture_events":{},"total_bytes":{},"delivered_bytes":{},"pcm_overflow_drops":{},"#,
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
        // v1.6.2：等再现窗标记 / 门控丢弃字节 / 建链发起次数
        awaiting_target,
        s.gated_bytes,
        s.link_attempts,
        s.sink_node,
        s.sink_name.replace('"', "'"),
        s.stream_node,
        s.linked,
        s.capture_events,
        s.total_bytes,
        s.delivered_bytes,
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
/// 锁忙按 idle 处理（下一次采集再报）。多窗口时汇总所有会话。
pub enum CaptureBrief {
    Idle(String),
    PerApp(String),
    /// kept: unused per user ruling 2026-11-30（自动路径不再进 monitor，仅手动可达）
    MonitorFallback(String),
    /// 等待窗口应用出声（无 PCM/无流，watchdog 重扫中）
    Waiting(String),
}

pub fn audio_capture_brief() -> CaptureBrief {
    let sessions: Vec<(u64, Arc<RunningSession>)> = {
        let Ok(guard) = AUDIO_CAPTURES.try_lock() else {
            return CaptureBrief::Idle("status busy".to_string());
        };
        guard.iter().map(|(k, s)| (*k, s.clone())).collect()
    };
    if sessions.is_empty() {
        return CaptureBrief::Idle("no capture session; see waylandcraft-audio.log".to_string());
    }
    let mut any_per = false;
    let mut any_wait = false;
    let mut any_mon = false;
    let mut busy = false;
    let mut parts: Vec<String> = Vec::new();
    for (key, session) in sessions {
        let Ok(s) = session.shared.try_lock() else {
            busy = true;
            continue;
        };
        let prefix = if key == 0 {
            String::new()
        } else {
            format!("[0x{:x}] ", key)
        };
        if !s.active {
            parts.push(format!(
                "{}stopped (mode was {}, bytes={})",
                prefix,
                s.mode.as_str(),
                s.total_bytes
            ));
            continue;
        }
        let common = format!(
            "{}node {} \"{}\" events={} bytes={} reconnects={}",
            prefix, s.target_node, s.target_name, s.capture_events, s.total_bytes, s.total_reconnects
        );
        match s.mode {
            // v1.7.0：per-app 摘要带链路证据（link=方式 verified=yes/no——
            // /wl audio status 一眼可辨"连的是不是窗口自己"）。v1.6.2：
            // 瞬态等再现窗与 PCM 门控态显式可见。
            CaptureMode::PerApp => {
                any_per = true;
                parts.push(format!(
                    "{} link={} verified={}{}{}",
                    common,
                    s.link_method.as_deref().unwrap_or("port-link(pending)"),
                    if s.link_verified { "yes" } else { "no" },
                    if s.target_node == 0 { " [目标流瞬态消失，等再现重绑]" } else { "" },
                    if !s.link_verified && s.gated_bytes > 0 {
                        format!(" [gated {}B 未验证不外发]", s.gated_bytes)
                    } else {
                        String::new()
                    }
                ));
            }
            // kept: unused per user ruling 2026-11-30——monitor 仅手动通道可达
            CaptureMode::MonitorFallback => {
                any_mon = true;
                parts.push(match &s.fallback_reason {
                    Some(r) => format!("{} reason={}", common, r),
                    None => common,
                });
            }
            CaptureMode::Waiting => {
                any_wait = true;
                parts.push(format!(
                    "{}pid {} waited={}s reason={} last_scan={}",
                    prefix,
                    s.pid,
                    s.waiting_since.map(|w| w.elapsed().as_secs()).unwrap_or(0),
                    s.fallback_reason.as_deref().unwrap_or("?"),
                    s.last_scan.as_deref().unwrap_or("(no scan yet)")
                ));
            }
        }
    }
    if parts.is_empty() {
        return if busy {
            CaptureBrief::Idle("status busy".to_string())
        } else {
            CaptureBrief::Idle("no capture session; see waylandcraft-audio.log".to_string())
        };
    }
    let joined = parts.join(" | ");
    if any_per {
        CaptureBrief::PerApp(joined)
    } else if any_wait {
        CaptureBrief::Waiting(joined)
    } else if any_mon {
        CaptureBrief::MonitorFallback(joined)
    } else {
        CaptureBrief::Idle(joined)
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
            // v1.6.2 措辞如实：core.done 未到不代表事件没到——registry 是
            // 事件增量的，boot 判定即便拿残缺列表，waiting/建链轮还会按拍
            // 消费新到 global，不是"尽力一次定终身"。
            audio_log!(
                "[audio] registry 同步等待超时（{}ms），用现有拓扑开始——拓扑收录是事件增量的，未齐部分由重扫/建链轮按拍补判",
                START_SYNC_BUDGET_MS
            );
        }
        try_begin_start(sess_rc, topo_rc, !timed_out);
    }

    // 2) 断流自愈轮次（锁的粒度：快照 + 计时推进；pw 操作全部在锁外/本线程）
    let snap = {
        // v1.6.2：我方 stream node id 每拍从会话自有 stream 轮询刷新——
        // 不再只依赖可能迟到/丢失的 state_changed（用户日志里 connect 时
        // 打印的 4294967295 之后无人兜底）。node_id() 是廉价 accessor，
        // 读的是自有 proxy，owner 线程内合法。
        let (shared, quit, stream_fresh) = {
            let sess = sess_rc.borrow();
            let fresh = sess.cap_stream.as_ref().and_then(|st| match st.node_id() {
                u32::MAX => None,
                id => Some(id),
            });
            (sess.shared.clone(), sess.quit, fresh)
        };
        if quit {
            return;
        }
        let Ok(mut shared) = shared.lock() else { return };
        if !shared.active {
            return;
        }
        if let Some(id) = stream_fresh {
            if shared.stream_node != id {
                shared.stream_node = id;
            }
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

/// "目标节点消失"的记账转换（纯函数，可单测，v1.6.2 要害 B）：
/// Stream/Output 节点是瞬态的——应用暂停播放即销毁、重新播放以**新 id**
/// 再现。这不是会话失败。转换：清 target 指向（进入"等再现"窗，由
/// watchdog_perapp 的 target_node==0 分支按 ≤1s 节拍重扫）、撤销
/// link_verified（目标没了，内容归属不再成立 → PCM 门控随之静默）、
/// 复位建链账本但**保留 capture 流与会话**。gone 返回值=本拍是否需要打
/// "已消失"日志（窗内只打一次）。
fn target_gone_apply(s: &mut AudioCaptureState) -> bool {
    let first = !s.gone_logged;
    s.gone_logged = true;
    s.target_node = 0;
    s.target_name.clear();
    s.link_verified = false;
    s.link_method = None;
    s.via_target_object = false;
    s.link_issued_node = 0;
    s.link_attempts = 0;
    s.link_issued_at = None;
    s.foreign_rebuilds = 0;
    s.monitor_reroute_warned = false;
    // target.object 救援流在目标死后可能被 daemon 续到 sink monitor 继续
    // 灌混音——救援流不可信到能"等再现"，拆掉它；裸流（无 link）留着。
    // （流的实际拆除在 owner 调用方做，这里只标记。bound_at 不动：等再现窗
    //  由 watchdog_perapp 的 target_node==0 分支短路建链轮。）
    first
}

/// "目标以新 id 再现 / 应用换流"的记账转换（纯函数，可单测，v1.6.2 要害 B/E）：
/// 复用现有 capture 流（裸 input 端口还在，直接对新目标端口重跑建链），
/// 建链账本整套归零重来；total_reconnects 计数、失败计数清零。
fn rebind_target_apply(s: &mut AudioCaptureState, node_id: u32, node_name: &str, level: MatchLevel, now: Instant) {
    s.target_node = node_id;
    s.target_name = node_name.to_string();
    s.bind_level = Some(level.as_str().to_string());
    s.bound_at = now;
    s.link_issued_node = 0;
    s.link_attempts = 0;
    s.link_issued_at = None;
    s.foreign_rebuilds = 0;
    s.link_verified = false;
    s.link_method = None;
    s.via_target_object = false;
    s.monitor_reroute_warned = false;
    s.gone_logged = false;
    s.gate_logged = false;
    s.bind_events = s.capture_events;
    s.bind_delivered = s.delivered_bytes;
    s.last_data_at = now;
    s.next_check_at = now + Duration::from_millis(LINK_POLL_MS);
    s.check_backoff = Duration::from_millis(CHECK_THROTTLE_MS);
    s.reconnect_failures = 0;
    s.total_reconnects += 1;
    s.silence_logged = false;
}

/// per-app 重验轮（v1.6.2 要害 B 重构）：
/// - target_node==0："等目标再现"窗（瞬态节点已消失）——**不拆会话、不拆
///   裸流、不计失败**，每拍（LINK_POLL≈1s）五级重扫；命中即复用现有流
///   重绑新 id、重跑端口级建链。
/// - 目标还在但 id 变了（应用换流）→ 同走重绑路径。
/// - 目标还在且 id 一致 → 静音判读（链路成立与否由 perapp_link_round 推进）。
/// - 目标刚消失（本拍从非 0 变 0）→ 记账进窗，不计 reconnect_failures。
/// 建链/验证轮（perapp_link_round）先于重验换节点判断执行。
fn watchdog_perapp(
    sess_rc: &Rc<RefCell<Session>>,
    topo: &PwTopology,
    snap: WatchdogSnapshot,
) {
    // 一次五级重扫拿全证据（node id + 命中级别）——find_app_stream_node
    // 只是它的薄包装，瞬态窗与换流分支都需要级别信息记 bind_level。
    let matched = find_app_stream_tiered(
        topo,
        snap.pid,
        crate::utils::read_proc_ppid,
        crate::utils::read_proc_comm,
    );

    if snap.target_node == 0 {
        // ── 瞬态节点"等再现"窗（用户日志 04:02:25.884 起形态的正确处理）──
        match matched {
            Some(m) => {
                audio_log!(
                    "[audio] watchdog: pid {} 播放流再现 node={}（新 id，level={}）— 重跑端口级建链",
                    snap.pid, m.node.0, m.level.as_str()
                );
                // 本拍新节点端口多半未到齐（global 事件在途），下一拍
                // link 轮按 WaitPorts→Link 节拍自然接力
                rebind_target(sess_rc, &m, "再现");
            }
            None => {
                audio_log_v!(
                    "[audio] watchdog: 等目标再现 pid={} playback_nodes={}",
                    snap.pid,
                    topo.nodes.values().filter(|n| is_playback_stream_class(&n.media_class)).count()
                );
            }
        }
        return;
    }

    // 节点本拍已不在表中：直接进"等再现"窗——不在本拍对（global_remove
    // 在途、随时可能被 daemon 回收的）旧端口再发一轮 link-factory 请求。
    if matched.is_none() {
        // v1.6.2 要害 B：目标节点消失 = 应用静音（瞬态销毁），**不是**
        // 会话失败——拆记账、进"等再现"窗，裸流与会话保留；只有救援
        // 流（内容可能被 daemon 续去 sink monitor）拆流。
        // 真失败（connect/link 异常）另走 note_reconnect_failure。
        let rescue_via = with_shared(sess_rc, |s| s.via_target_object);
        let first = with_shared(sess_rc, |s| target_gone_apply(s));
        if first {
            audio_log!(
                "[audio] watchdog: pid {} 播放流节点已消失（瞬态）— 保留会话{}，等节点以新 id 再现（≤1s 节拍重扫，不计失败、不退避整机录音）",
                snap.pid,
                if rescue_via { "并拆除不可信的救援流" } else { "与裸 capture 流" }
            );
        }
        if rescue_via {
            // 救援流的 target.object 指向已死节点，daemon 可能把它续到
            // sink monitor 上灌混音——拆流（窗内 verified 已清零，门控
            // 已静默，这里只是断源）
            release_captured_stream(sess_rc);
        } else {
            // 裸流保留：但目标节点已死，本会话为它发起的 Link proxy 全部
            // 随之失效（daemon 节点销毁带走挂在其上的 link）——就地丢弃
            // proxy，长会话高频瞬态下不留死对象累积。此刻在 owner 线程
            // 循环回调内，drop 合法。
            sess_rc.borrow_mut().created_links.clear();
        }
        return;
    }

    perapp_link_round(sess_rc, topo);

    match matched {
        Some(m) if m.node.0 != snap.target_node => {
            audio_log!(
                "[audio] watchdog: per-app 节点更新 {} → {}（应用重开流，level={}）",
                snap.target_node, m.node.0, m.level.as_str()
            );
            rebind_target(sess_rc, &m, "换流");
        }
        Some(_) => {
            // 节点还在、id 没变 → 重绑不必要。"应用静音"的结论只在链路已
            // 成立（Link 表验证过，或救援路径由 router 建链）时才允许播报——
            // 端口级建链未完成期间本来就不该有字节，不是静音。
            // 目标有效即清零失败计数；静音只播报一次。
            let silence_note = with_shared(sess_rc, |s| {
                s.reconnect_failures = 0;
                s.gone_logged = false;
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
        // None 分支已在前置块处理（本 match 到达时 matched 必为 Some）
        None => {}
    }
}

/// 目标重绑执行器（要害 B）：capture 流还活着 → 复用（只重记账，input
/// 端口集合没变，直接对新目标的 output 端口建链）；流没了（救援拆除/异常）
/// → connect_capture 重建裸流。换目标/退窗时 foreign_rebuilds 显式清零
/// （connect_capture 故意不清，见其注释）。
fn rebind_target(
    sess_rc: &Rc<RefCell<Session>>,
    m: &TieredMatch,
    why: &str,
) {
    let (node_id, node_name) = (m.node.0, m.node.1.clone());
    let stream_alive = sess_rc.borrow().cap_stream.is_some();
    if stream_alive {
        let shared = sess_rc.borrow().shared.clone();
        if let Ok(mut s) = shared.lock() {
            rebind_target_apply(&mut s, node_id, &node_name, m.level, Instant::now());
        }
        audio_log!(
            "[audio] watchdog: per-app 重绑 node={}（{}）— 复用现有 capture 流，建链账本重置",
            node_id, why
        );
        return;
    }
    match connect_capture(sess_rc, CaptureMode::PerApp, node_id, &node_name, None, BindVia::PortLink) {
        Ok(()) => {
            with_shared(sess_rc, |s| {
                s.foreign_rebuilds = 0;
                s.reconnect_failures = 0;
                s.total_reconnects += 1;
            });
            audio_log!(
                "[audio] watchdog: per-app 重绑 node={}（{}）— 重建裸 capture 流（端口级建链重启）",
                node_id, why
            );
        }
        Err(e) => note_reconnect_failure(sess_rc, format!("per-app rebind: {}", e)),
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
                    if let Some(pe) = port_entry_from_props(global.props) {
                        topo_ref.borrow_mut().topo.ports.insert(global.id, pe);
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

/// 端口声道键（纯函数，可单测）：从 port.name 提取声道标识。
/// PipeWire 惯例 `<direction>_<CHANNEL>`：output_FL / input_FR / playback_LFE /
/// monitor_FL / capture_MONO → "FL"/"FR"/"LFE"/"MONO"。无下划线或下划线后
/// 为空（"in"/"out"/Midi 长名）→ None（无法按声道配对，交给位置兜底）。
fn port_channel_key(name: &str) -> Option<&str> {
    let (_, rest) = name.split_once('_')?;
    (!rest.is_empty()).then_some(rest)
}

/// 端口级建链计划（纯函数，可单测；v1.6.2 取代旧 find_port_pair 的
/// "猜最小 id 单对"）：目标播放节点的 output 端口 × 我方 capture 节点的
/// input 端口，按 **channel 名配对**（output_FL→input_FL、output_FR→
/// input_FR…），保证多声道不错位（L 灌进 R 比缺一路更糟）。
///
/// 规则：
/// 1. 双方端口集按 port id 升序稳定；任一为空 → 空计划（WaitPorts）。
/// 2. 第一遍：声道键相等的配对（5.1 目标 → 我方 2ch 只取 FL/FR 两路，
///    其余目标端口不连——我方只有两个 input 端口）。
/// 3. 第二遍：双方各恰好剩一个未配对端口 → 直接配（单声道应用
///    output_MONO→input_FL 这类命名差异场景）。
/// 4. 兜底：第一遍产出为零（双方声道键全不同/缺失）→ 按位置顺序配
///    min(len) 对——最坏 L/R 错位，好过永远连不上；内容归属仍由
///    Link 表 + 外边审计把关（要害 C）。
fn port_link_plan(topo: &PwTopology, target_node: u32, our_node: u32) -> Vec<(u32, u32)> {
    if target_node == 0 || our_node == 0 {
        return Vec::new();
    }
    let mut touts: Vec<(u32, Option<&str>)> = Vec::new();
    let mut ums: Vec<(u32, Option<&str>)> = Vec::new();
    for (pid, p) in &topo.ports {
        if p.node == target_node && p.output {
            touts.push((*pid, port_channel_key(&p.name)));
        } else if p.node == our_node && !p.output {
            ums.push((*pid, port_channel_key(&p.name)));
        }
    }
    touts.sort_by_key(|(id, _)| *id);
    ums.sort_by_key(|(id, _)| *id);
    if touts.is_empty() || ums.is_empty() {
        return Vec::new();
    }
    let mut pairs: Vec<(u32, u32)> = Vec::new();
    let mut used_t = vec![false; touts.len()];
    let mut used_u = vec![false; ums.len()];
    // 第一遍：声道名配对
    for (ui, &(in_id, ik)) in ums.iter().enumerate() {
        let Some(k) = ik else { continue };
        for (ti, &(out_id, tk)) in touts.iter().enumerate() {
            if !used_t[ti] && tk == Some(k) {
                pairs.push((out_id, in_id));
                used_t[ti] = true;
                used_u[ui] = true;
                break;
            }
        }
    }
    // 第二遍：各剩一个 → 直接配（mono/命名差异兜底）
    let free_t: Vec<usize> = (0..touts.len()).filter(|i| !used_t[*i]).collect();
    let free_u: Vec<usize> = (0..ums.len()).filter(|i| !used_u[*i]).collect();
    if free_t.len() == 1 && free_u.len() == 1 {
        pairs.push((touts[free_t[0]].0, ums[free_u[0]].0));
    }
    // 兜底：一名未配（双方声道键体系完全不同）→ 按位置配对
    if pairs.is_empty() {
        for ti in 0..touts.len().min(ums.len()) {
            pairs.push((touts[ti].0, ums[ti].0));
        }
    }
    pairs.sort_by_key(|(o, i)| (*i, *o));
    pairs
}

/// 我方 capture 节点上的"非目标来源" input 边（纯函数，可单测，要害 C）：
/// 所有进入 our_node 的 Link 中，输出端不属于 target_node 的边。
/// 非空 = 我们的 input 端口还接着别人的 PCM（router 把孤儿流接去 sink
/// monitor / 别的节点），内容与"仅该应用"不再等价——verified 必须撤销，
/// link_verified 判据 = 有向目标边存在 **且** 外边数为 0。
/// our_node 未就位（0）→ 恒空（不误报，也无从审计）。
fn foreign_input_edges(topo: &PwTopology, our_node: u32, target_node: u32) -> Vec<u32> {
    if our_node == 0 {
        return Vec::new();
    }
    let mut out = Vec::new();
    for (id, l) in &topo.links {
        let in_node = link_side_node(topo, l.input_node, l.input_port);
        if in_node != our_node {
            continue;
        }
        let src = link_side_node(topo, l.output_node, l.output_port);
        if src != target_node {
            out.push(*id);
        }
    }
    out.sort_unstable();
    out
}

/// 该端口对（目标 output → 我方 input）是否已在 Link 表（幂等重发过滤：
/// 已在表中的对不重复 create_object，防 -EEXIST 错误事件刷屏；端口 id
/// 全局唯一，按两端 port id 匹配即可）。
fn link_pair_present(topo: &PwTopology, out_port: u32, in_port: u32) -> bool {
    topo.links
        .values()
        .any(|l| l.output_port == out_port && l.input_port == in_port)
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
    topo.ports.get(&port_id).map(|p| p.node).unwrap_or(0)
}

/// per-app 建链/验证轮决策（纯函数，可单测；v1.6.2 状态机：link-factory
/// 幂等重发 + verified 降级 + 外边净化 + 救援兜底）。执行动作（端口枚举/
/// create_object/重建流）由 perapp_link_round 完成。
#[derive(Debug, PartialEq, Eq)]
enum PwlinkStep {
    /// 不动作：已记账验证 / 救援路径等 router 建链（改连嫌疑 WARN 归调用方）
    Idle,
    /// 发起 link-factory 建链（首次或按 LINK_REISSUE_MS 幂等重发——
    /// 已在 Link 表中的端口对由调用方过滤，不重复 create）
    Link,
    /// 建链已发起、Link 全局未到齐且未到重发间隔 → 下一拍再看
    VerifyWait,
    /// Port 全局未到齐且窗口未超 → 下一拍重试（不消耗额度）
    WaitPorts,
    /// 我方 input 端口出现非目标来源边（或目标边脏化）→ 重建裸流净化，
    /// 不计入 reconnect_failures（不是"绑定失败"，是被 router 动过手脚）
    Rebuild,
    /// 建链重试耗尽 / 等端口超 PORTS_WAIT_MS → target.object+AUTOCONNECT
    /// 救援重建（救援内容在 Link 表验证通过前一律 PCM 门控静默）
    Fallback,
    /// Link 表"目标→我方"有向边存在且我方 input 无外来源边 → 记账
    /// link_verified=yes/link_method（成功 INFO + 门控恢复，本轮绑定一次）
    Verified,
}

/// 判据参数（v1.6.2 全部由 perapp_link_round 从实时拓扑算出）：
/// - `link_seen`：directed_link_present 命中——有向边存在即归属候选证据，
///   不论谁建（link-factory / 救援后 router / 外部手工 pw-link）；
/// - `foreign`：foreign_input_edges 计数——我方 input 还接着别的源，
///   有向边存在也不 clean（内容=目标+混音）；
/// - `verified`：link_verified 已记账（防成功 INFO 每拍重复）；
/// - `via_target_object`：当前流是救援/monitor 连法——不主动建链；
/// - `issued_ago_ms`：本目标节点已发起过建链请求 → Some(距上次发起 ms)；
///   None=本轮绑定还没发起；
/// - `attempts`：本轮绑定已发起次数（>=MAX_LINK_ATTEMPTS 耗尽 → Fallback）；
/// - `plan_len`：port_link_plan 端口对数（0=双边未齐）；
/// - `bound_ago_ms`：绑定后经过时长（PORTS_WAIT_MS 判据）；
/// - `rebuilds`：本轮绑定净化重建已用次数。
fn pwlink_step(
    link_seen: bool,
    foreign: usize,
    verified: bool,
    via_target_object: bool,
    issued_ago_ms: Option<u64>,
    attempts: u32,
    plan_len: usize,
    bound_ago_ms: u64,
    rebuilds: u32,
) -> PwlinkStep {
    let clean_edge = link_seen && foreign == 0;
    if clean_edge {
        // clean 有向边存在：首次 Verified，之后 Idle
        return if verified { PwlinkStep::Idle } else { PwlinkStep::Verified };
    }
    if link_seen || foreign > 0 {
        // 我方 input 端口有边但不 clean：有向目标边被外来源边污染（目标+
        // 混音求和），或裸流被 router 单方面接去别处（sink monitor）。
        // 内容归属被破坏 → 重建裸流净化重走端口级（不计失败）；救援流
        // 劫持也重建（给端口级再一次机会）；额度耗尽：主路径转救援
        // （仍过门控），救援流维持 Idle 诚实报告，绝不发未验证内容。
        if rebuilds >= MAX_FOREIGN_REBUILDS {
            return if via_target_object {
                PwlinkStep::Idle
            } else {
                PwlinkStep::Fallback
            };
        }
        return PwlinkStep::Rebuild;
    }
    if via_target_object {
        // 救援/monitor 且无边：建链交给 router——不主动叠边（叠了就是
        // 目标+混音求和，更糟）。"字节在流而无 clean 边"的嫌疑 WARN 与
        // PCM 门控归调用方（要害 C）。
        return PwlinkStep::Idle;
    }
    // verified 后 clean 边又消失（罕见：手工 unlink/端口重建竞态）：调用方
    // 已降级 link_verified=false 再来这里——无残留边时按未绑定流程重发建链。
    if let Some(ago) = issued_ago_ms {
        // 已发起过建链：等 Link 全局到达；超时未达按 LINK_REISSUE_MS 幂等
        // 重发（端口集可能已换新 id），次数耗尽转救援。
        if attempts >= MAX_LINK_ATTEMPTS {
            return PwlinkStep::Fallback;
        }
        return if ago >= LINK_REISSUE_MS {
            PwlinkStep::Link
        } else {
            PwlinkStep::VerifyWait
        };
    }
    if plan_len > 0 {
        return PwlinkStep::Link;
    }
    if bound_ago_ms >= PORTS_WAIT_MS {
        return PwlinkStep::Fallback;
    }
    PwlinkStep::WaitPorts
}

/// owner 线程内发起一次端口级定向建链（v1.6.2，取代 pw-link CLI——
/// CLI 同步 `Command::output()` 曾把整个 pw 事件循环冻 10s+ 且端口 id
/// 经第二条连接的视角解析，瞬态竞态直接 EINVAL，见文头要害 A）：
/// `core.create_object::<Link>("link-factory", 四键)`——pipewire-rs 0.8
/// 文档示例同款，pw-link 工具在 1.4 daemon 上走的也是 link-factory
/// （本机实测同形状边秒建）。
/// 返回的 Link proxy **必须保活**（调用方存入 Session.created_links）：
/// proxy drop = 向 daemon 发 destroy = 链路被拆。daemon 端的拒绝
/// （EEXIST/端口消失等）经 core 的 error 事件回报，由 link round 的
/// "Link 表未到齐 → 幂等重发 → 救援" 状态机兜底，不阻塞不等回执。
fn core_link_pair(
    core: &pw::core::Core,
    out_node: u32,
    out_port: u32,
    in_node: u32,
    in_port: u32,
) -> Result<pw::link::Link, String> {
    core.create_object::<pw::link::Link>(
        "link-factory",
        &pw::properties::properties! {
            "link.output.node" => out_node.to_string(),
            "link.output.port" => out_port.to_string(),
            "link.input.node" => in_node.to_string(),
            "link.input.port" => in_port.to_string(),
        },
    )
    .map_err(|e| format!("link-factory create: {}", e))
}

/// per-app 建链/验证轮（v1.6.2 主路径；watchdog_perapp 每拍调用）：
/// - Link：双方 Port 全局到齐（或 LINK_REISSUE_MS 到点幂等重发）→
///   会话内 link-factory 建"目标 output 端口 → 我方 input 端口"的定向边
///   （按声道名配对，已在 Link 表的端口对跳过）——非阻塞、同连接视角。
/// - VerifyWait：请求已发、Link 全局未到齐 → 下一拍核对。
/// - Verified：Link 表确认"目标→我方"有向边且我方 input 无外来源边 →
///   link_verified=yes + link_method 记账 + LINK INFO + **PCM 门控恢复**。
/// - Rebuild：我方 input 出现外来源边（router 劫持）→ 重建裸流净化，
///   不计入 reconnect_failures。
/// - WaitPorts：端口时序未到 → 下拍（watchdog_tick 建链期固定 ~1s 节拍）。
/// - Fallback：建链重试耗尽 / 等端口窗口超时 → target.object 救援重建
///   （救援内容在验证通过前一律门控）。
/// - 救援路径 Idle：字节在流、窗口超、Link 表仍无 clean 有向边 →
///   monitor 改连嫌疑 WARN 一行（每绑定一次）。
fn perapp_link_round(sess_rc: &Rc<RefCell<Session>>, topo: &PwTopology) {
    let (step, bind_level, demoted) = with_shared(sess_rc, |s| {
        // "等再现"窗（target=0）：建链轮无事可做，重绑分支接手
        if s.mode != CaptureMode::PerApp || s.target_node == 0 {
            return (PwlinkStep::Idle, s.bind_level.clone(), false);
        }
        let seen = directed_link_present(topo, s.target_node, s.stream_node).is_some();
        let foreign = foreign_input_edges(topo, s.stream_node, s.target_node).len();
        // verified 之后链路被改（边拆了/外来源边出现）：内容归属不再成立，
        // 立即撤销记账——PCM 门控当拍生效，绝不让"曾经验证过"放行后续混音。
        let demoted = if s.link_verified && !(seen && foreign == 0) {
            s.link_verified = false;
            s.link_method = None;
            s.link_issued_node = 0;
            s.link_attempts = 0;
            s.link_issued_at = None;
            true
        } else {
            false
        };
        let issued = s.link_issued_node != 0 && s.link_issued_node == s.target_node;
        let issued_ago = if issued { s.link_issued_at.map(|t| t.elapsed().as_millis() as u64) } else { None };
        let attempts = if issued { s.link_attempts } else { 0 };
        (
            pwlink_step(
                seen,
                foreign,
                s.link_verified,
                s.via_target_object,
                issued_ago,
                attempts,
                port_link_plan(topo, s.target_node, s.stream_node).len(),
                s.bound_at.elapsed().as_millis() as u64,
                s.foreign_rebuilds,
            ),
            s.bind_level.clone(),
            demoted,
        )
    });

    if demoted {
        let (target, our) = with_shared(sess_rc, |s| (s.target_node, s.stream_node));
        // 分级=失败行（内容归属被破坏）：保留。
        audio_log!(
            "[audio] WARN link 验证撤销：node {} → 我方 {} 的有向边消失或我方 input 出现外来源边（router 改连？）— 门控重新生效，重验链路",
            target, our
        );
    }

    match step {
        PwlinkStep::Idle => {
            // 救援路径的改连嫌疑：出字节（本轮基线后有 process 回调）且
            // 窗口已过，Link 表却没有 clean 的"目标→我方"边。
            let warn = with_shared(sess_rc, |s| {
                if s.mode != CaptureMode::PerApp
                    || !s.via_target_object
                    || s.link_verified
                    || s.monitor_reroute_warned
                    || s.target_node == 0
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
                // 分级=失败行（假阳性直证——v1.6.1 此形态曾把混音外发）：保留。
                audio_log!(
                    "[audio] WARN target.object 救援路径：字节在流但 Link 表无 node {} → 我方 capture 节点 {} 的 clean 有向边——router 很可能把流接去了 sink monitor（内容=整机混音）；link_verified=no，PCM 已门控不外发",
                    target, our
                );
            }
        }
        PwlinkStep::VerifyWait => {
            let (target, our, attempts) = with_shared(sess_rc, |s| (s.target_node, s.stream_node, s.link_attempts));
            audio_log_v!(
                "[audio] 建链请求已发（第 {} 次）：等 Link 全局 target={} our={} links_in_topo={}（{}ms 未达则幂等重发）",
                attempts, target, our, topo.links.len(), LINK_REISSUE_MS
            );
        }
        PwlinkStep::WaitPorts => {
            let (target, our) = with_shared(sess_rc, |s| (s.target_node, s.stream_node));
            audio_log_v!(
                "[audio] 等待端口枚举：target={} our_stream={} ports_in_topo={} links_in_topo={}（{}ms 后转 target.object 救援）",
                target, our, topo.ports.len(), topo.links.len(), PORTS_WAIT_MS
            );
        }
        PwlinkStep::Verified => {
            let (via_to, target, our, gated) = with_shared(sess_rc, |s| {
                s.link_verified = true;
                if s.link_method.is_none() {
                    s.link_method = Some(if s.link_issued_node == s.target_node {
                        "port-link".to_string()
                    } else {
                        // 我们没发过建链请求却出现有向边：外部工具/桌面策略
                        // 替我们连的——归属同样成立，但方式必须如实记
                        "external".to_string()
                    });
                }
                let gated = s.gated_bytes;
                s.gated_bytes = 0;
                (s.via_target_object, s.target_node, s.stream_node, gated)
            });
            let link_id = directed_link_present(topo, target, our).unwrap_or(0);
            // 分级=里程碑（内容归属验证，每轮绑定一次）：保留。
            audio_log!(
                "[audio] LINK verified: node {} -> 我方 capture 节点 {} 有向 Link（link global id={}，link={}，level={}）— link_verified=yes，PCM 门控恢复（本绑定窗已丢弃未验证 {} bytes，不交远程）",
                target, our, link_id,
                if via_to { "target.object" } else { "port-link" },
                bind_level.as_deref().unwrap_or("?"),
                gated
            );
        }
        PwlinkStep::Link => {
            let (target, our) = with_shared(sess_rc, |s| (s.target_node, s.stream_node));
            let plan = port_link_plan(topo, target, our);
            let total = plan.len();
            let pending: Vec<(u32, u32)> = plan
                .into_iter()
                .filter(|(o, i)| !link_pair_present(topo, *o, *i))
                .collect();
            if pending.is_empty() && total > 0 {
                // 端口对都已在 Link 表——clean 判定下一拍处理（seen 分支）
                return;
            }
            let Some(core) = sess_rc.borrow().core.clone() else {
                with_shared(sess_rc, |s| s.last_error = Some("link round: session core gone".to_string()));
                return;
            };
            let mut created = 0usize;
            let mut errs: Vec<String> = Vec::new();
            for (out_port, in_port) in &pending {
                let (out_node, in_node) = match (topo.ports.get(out_port), topo.ports.get(in_port)) {
                    (Some(o), Some(i)) => (o.node, i.node),
                    _ => continue, // 端口在 plan 后消失（瞬态竞态）：下拍重算
                };
                match core_link_pair(&core, out_node, *out_port, in_node, *in_port) {
                    Ok(link) => {
                        sess_rc.borrow_mut().created_links.push(link);
                        created += 1;
                    }
                    Err(e) => errs.push(format!("{}→{}: {}", out_port, in_port, e)),
                }
            }
            with_shared(sess_rc, |s| {
                s.link_issued_node = s.target_node;
                s.link_attempts += 1;
                s.link_issued_at = Some(Instant::now());
                if !errs.is_empty() {
                    s.last_error = Some(format!("link-factory: {}", errs.join("; ")));
                }
            });
            // 分级=里程碑（主连接动作，发起/重发各一次）：保留。
            audio_log!(
                "[audio] 端口级建链发起：link-factory 定向 {} 对（target {} 输出端口 → 我方 {} 输入端口，含声道名配对）— 等 Link 全局验证{}",
                created, target, our,
                if errs.is_empty() { String::new() } else { format!("，{} 对同步报错: {}", errs.len(), errs.join("; ")) }
            );
        }
        PwlinkStep::Rebuild => {
            let (target, our, name, rebuilds) = with_shared(sess_rc, |s| {
                s.foreign_rebuilds += 1;
                (s.target_node, s.stream_node, s.target_name.clone(), s.foreign_rebuilds)
            });
            let fids = foreign_input_edges(topo, our, target);
            // 分级=失败行（router 劫持实证，要害 C 的净化动作）：保留。
            audio_log!(
                "[audio] WARN 我方 capture 节点 {} 的 input 出现非目标来源边（link ids={:?}，目标 {}）— 内容=目标+混音求和，不可交付；重建裸流净化（第 {}/{} 次，不计失败）",
                our, fids, target, rebuilds, MAX_FOREIGN_REBUILDS
            );
            // 重建 = connect_capture 拆旧流+旧 links（release_captured_stream
            // 内做），新流新端口，建链账本由本函数重置（foreign_rebuilds
            // 已在上面 +1 且 connect_capture 有意不清零）
            if let Err(e) = connect_capture(sess_rc, CaptureMode::PerApp, target, &name, None, BindVia::PortLink) {
                note_reconnect_failure(sess_rc, format!("foreign purge rebuild: {}", e));
            }
        }
        PwlinkStep::Fallback => {
            let (target, our, attempts_exhausted, rebuild_exhausted) = with_shared(sess_rc, |s| {
                (
                    s.target_node,
                    s.stream_node,
                    s.link_issued_node == s.target_node && s.link_attempts >= MAX_LINK_ATTEMPTS,
                    s.foreign_rebuilds >= MAX_FOREIGN_REBUILDS,
                )
            });
            let why = if attempts_exhausted {
                format!("link-factory 建链 {} 次仍未在 Link 表得到 clean 有向边", MAX_LINK_ATTEMPTS)
            } else if rebuild_exhausted {
                format!("外来源边净化 {} 次仍未恢复 clean 链路", MAX_FOREIGN_REBUILDS)
            } else {
                format!("端口 {}ms 未齐", PORTS_WAIT_MS)
            };
            audio_log!(
                "[audio] {}（target={} our={} ports_in_topo={}）— 降级 target.object+AUTOCONNECT 救援（诊断/备选：PCM 在 Link 表验证通过前门控静默）",
                why, target, our, topo.ports.len()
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
        clients: &[(u32, (u32, u32))],           // node_id → (client_id, client pid)
        ports: &[(u32, (u32, bool, &str))],      // port_id → (node_id, is_output, port.name)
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
            ports: ports
                .iter()
                .map(|(id, (node, out, name))| (
                    *id,
                    PortEntry { node: *node, output: *out, name: (*name).to_string() },
                ))
                .collect(),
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
        // input 端口 (101,102)；其它节点/方向的端口不参与。
        // v1.6.2：按声道名配对——FL→FL、FR→FR（旧版"最小 id 单对"升级）。
        let t = topo_c(
            &[],
            &[],
            &[],
            &[],
            &[
                (97u32, (85u32, true, "output_FR")),  // target out
                (96u32, (85u32, true, "output_FL")),  // target out
                (98u32, (85u32, false, "input_X")),   // target in（播放流无 input 端口，不参与）
                (101u32, (100u32, false, "input_FL")), // our capture in
                (102u32, (100u32, false, "input_FR")), // our capture in
                (103u32, (100u32, true, "monitor_FL")), // our monitor out（不参与）
                (110u32, (70u32, true, "output_FL")),  // 别的节点（不参与）
            ],
        );
        assert_eq!(port_link_plan(&t, 85, 100), vec![(96, 101), (97, 102)]);
        // 目标/我方任一端口未收录 → 空计划（救援轮稍后重试，不消耗额度）
        assert!(port_link_plan(&t, 85, 0).is_empty());
        assert!(port_link_plan(&t, 85, 999).is_empty());
    }

    #[test]
    fn port_channel_key_semantics() {
        assert_eq!(port_channel_key("output_FL"), Some("FL"));
        assert_eq!(port_channel_key("input_FR"), Some("FR"));
        assert_eq!(port_channel_key("playback_LFE"), Some("LFE"));
        assert_eq!(port_channel_key("capture_MONO"), Some("MONO"));
        assert_eq!(port_channel_key("in"), None); // 无下划线
        assert_eq!(port_channel_key("output_"), None); // 下划线后为空
        assert_eq!(port_channel_key(""), None);
    }

    #[test]
    fn port_link_plan_pairs_by_channel_and_bounds() {
        // 5.1 目标 × 我方 2ch：只取 FL/FR 两路（目标多出的 LFE/SL/SR 不连——
        // 我方只有两个 input 端口，多连也无从谈起）
        let t = topo_c(
            &[],
            &[],
            &[],
            &[],
            &[
                (10u32, (5u32, true, "output_FL")),
                (11u32, (5u32, true, "output_FR")),
                (12u32, (5u32, true, "output_FC")),
                (13u32, (5u32, true, "output_LFE")),
                (14u32, (5u32, true, "output_SL")),
                (15u32, (5u32, true, "output_SR")),
                (20u32, (9u32, false, "input_FL")),
                (21u32, (9u32, false, "input_FR")),
            ],
        );
        assert_eq!(port_link_plan(&t, 5, 9), vec![(10, 20), (11, 21)]);

        // 单声道目标（output_MONO）× 我方 2ch：name 一级全 miss，第二遍
        // "各剩一个直接配"——MONO→FL 接住，FR 无源保持静默
        let t2 = topo_c(
            &[],
            &[],
            &[],
            &[],
            &[
                (10u32, (5u32, true, "output_MONO")),
                (20u32, (9u32, false, "input_FL")),
                (21u32, (9u32, false, "input_FR")),
            ],
        );
        assert_eq!(port_link_plan(&t2, 5, 9), vec![(10, 20)]);

        // 双方声道体系完全不同（目标 output_L/R vs 我方 FL/FR）：第一遍零
        // 配对 → 位置兜底 L→FL、R→FR（id 升序对齐），好过连不上
        let t3 = topo_c(
            &[],
            &[],
            &[],
            &[],
            &[
                (30u32, (5u32, true, "output_L")),
                (31u32, (5u32, true, "output_R")),
                (20u32, (9u32, false, "input_FL")),
                (21u32, (9u32, false, "input_FR")),
            ],
        );
        assert_eq!(port_link_plan(&t3, 5, 9), vec![(30, 20), (31, 21)]);

        // 端口名全缺失（异常 daemon 变体）：位置兜底仍给出配对
        let t4 = topo_c(
            &[],
            &[],
            &[],
            &[],
            &[
                (40u32, (5u32, true, "")),
                (41u32, (5u32, true, "")),
                (42u32, (9u32, false, "")),
                (43u32, (9u32, false, "")),
            ],
        );
        assert_eq!(port_link_plan(&t4, 5, 9), vec![(40, 42), (41, 43)]);

        // 声道错位红线：绝不把 L 灌进 R（同名优先压过位置）
        let t5 = topo_c(
            &[],
            &[],
            &[],
            &[],
            &[
                (50u32, (5u32, true, "output_FR")), // 只有 FR，且 id 更小
                (51u32, (5u32, true, "output_FL")),
                (60u32, (9u32, false, "input_FL")),
                (61u32, (9u32, false, "input_FR")),
            ],
        );
        assert_eq!(port_link_plan(&t5, 5, 9), vec![(51, 60), (50, 61)]);
    }

    #[test]
    fn foreign_input_edges_only_counts_other_sources() {
        // 我方 100 的 input 边：目标 85→我方 clean；40(sink)→我方 是外来源
        let mut t = topo_c(&[], &[], &[], &[], &[(96, (85, true, "output_FL")), (101, (100, false, "input_FL")), (41, (40, true, "monitor_FL"))]);
        t.links.insert(210, LinkEntry { output_node: 85, output_port: 96, input_node: 100, input_port: 101 });
        assert!(foreign_input_edges(&t, 100, 85).is_empty(), "clean 目标边不算外来源");
        t.links.insert(211, LinkEntry { output_node: 40, output_port: 41, input_node: 100, input_port: 101 });
        assert_eq!(foreign_input_edges(&t, 100, 85), vec![211], "sink monitor 边=外来源");
        // 出向边（我方→别处）不参与；our_node 未就位（0）恒空
        let mut t2 = topo_c(&[], &[], &[], &[], &[]);
        t2.links.insert(212, LinkEntry { output_node: 100, output_port: 101, input_node: 85, input_port: 96 });
        assert!(foreign_input_edges(&t2, 100, 85).is_empty());
        assert!(foreign_input_edges(&t2, 0, 85).is_empty());
    }

    #[test]
    fn link_pair_present_idempotency_filter() {
        let mut t = topo_c(&[], &[], &[], &[], &[]);
        t.links.insert(210, LinkEntry { output_node: 85, output_port: 96, input_node: 100, input_port: 101 });
        assert!(link_pair_present(&t, 96, 101));
        assert!(!link_pair_present(&t, 96, 102), "同 out 不同 in 不算");
        assert!(!link_pair_present(&t, 97, 101), "同 in 不同 out 不算");
        assert!(!link_pair_present(&t, 0, 0));
    }

    #[test]
    fn pcm_gate_matrix() {
        // 要害 C：per-app 未验证 = 关；验证后 = 开；monitor（手动通道）
        // 恒开（用户显式选择整机）；waiting 无流恒开（no-op）
        assert!(!pcm_gate_open(CaptureMode::PerApp, false));
        assert!(pcm_gate_open(CaptureMode::PerApp, true));
        assert!(pcm_gate_open(CaptureMode::MonitorFallback, false));
        assert!(pcm_gate_open(CaptureMode::Waiting, false));
    }

    #[test]
    fn pwlink_step_state_machine() {
        // 主路径（v1.6.2）：端口对一齐（plan_len>0）且未发起过 → Link
        assert_eq!(
            pwlink_step(false, 0, false, false, None, 0, 2, 10, 0),
            PwlinkStep::Link
        );
        // 端口未到齐、窗口未超 → WaitPorts（~1s 节拍重试，不消耗额度）
        assert_eq!(
            pwlink_step(false, 0, false, false, None, 0, 0, PORTS_WAIT_MS - 1, 0),
            PwlinkStep::WaitPorts
        );
        // 端口等待超 PORTS_WAIT_MS 窗口 → target.object 救援
        assert_eq!(
            pwlink_step(false, 0, false, false, None, 0, 0, PORTS_WAIT_MS, 0),
            PwlinkStep::Fallback
        );
        // 已发起、Link 全局未到齐、未到重发间隔 → VerifyWait（不空转 CLI）
        assert_eq!(
            pwlink_step(false, 0, false, false, Some(LINK_REISSUE_MS - 1), 1, 2, 3_000, 0),
            PwlinkStep::VerifyWait
        );
        // 已发起、到重发间隔、额度未耗尽 → Link 幂等重发
        assert_eq!(
            pwlink_step(false, 0, false, false, Some(LINK_REISSUE_MS), 1, 2, 4_000, 0),
            PwlinkStep::Link
        );
        // 重发额度耗尽 → 救援（要害 A 的"发起即完事"不再成立）
        assert_eq!(
            pwlink_step(false, 0, false, false, Some(30_000), MAX_LINK_ATTEMPTS, 2, 30_000, 0),
            PwlinkStep::Fallback
        );
        // Link 表出现 clean 有向边：首次 Verified（INFO 一次），之后 Idle
        assert_eq!(
            pwlink_step(true, 0, false, false, Some(100), 1, 0, 10_000, 0),
            PwlinkStep::Verified
        );
        assert_eq!(
            pwlink_step(true, 0, true, false, Some(100), 1, 0, 20_000, 0),
            PwlinkStep::Idle
        );
        // 有向边存在但被我方 input 的外来源边污染（目标+混音求和）→ 净化重建
        assert_eq!(
            pwlink_step(true, 1, false, false, Some(100), 1, 0, 10_000, 0),
            PwlinkStep::Rebuild
        );
        // verified 之后边被污染（调用方已先降级再进来）：同样 Rebuild
        assert_eq!(
            pwlink_step(true, 2, false, false, Some(100), 1, 0, 30_000, 1),
            PwlinkStep::Rebuild
        );
        // 重建额度耗尽（主路径流）→ 救援重建（内容仍过门控）
        assert_eq!(
            pwlink_step(true, 1, false, false, Some(100), 1, 0, 30_000, MAX_FOREIGN_REBUILDS),
            PwlinkStep::Fallback
        );
        // 救援路径（target.object）的 clean 边同样 Verified——内容归属看
        // Link 表，不看连法宣称
        assert_eq!(
            pwlink_step(true, 0, false, true, None, 0, 0, 10_000, 0),
            PwlinkStep::Verified
        );
        // 救援路径无干净边：不叠端口级动作（改连嫌疑 WARN + 门控归调用方）
        assert_eq!(
            pwlink_step(false, 0, false, true, None, 0, 2, 10_000, 0),
            PwlinkStep::Idle
        );
        // 救援流被劫持出现外来源边：额度内净化重建（v1.6.1 的混音形态
        // 正是这条都不做——门控之外再多一次找回真窗口的机会）
        assert_eq!(
            pwlink_step(false, 1, false, true, None, 0, 2, 10_000, 0),
            PwlinkStep::Rebuild
        );
        // 救援流劫持且额度耗尽 → Idle 诚实等待（门控保证不外发）
        assert_eq!(
            pwlink_step(false, 1, false, true, None, 0, 2, 10_000, MAX_FOREIGN_REBUILDS),
            PwlinkStep::Idle
        );
        // verified=true 但 clean 边又消失且无残留：按未绑定流程走重发逻辑
        assert_eq!(
            pwlink_step(false, 0, false, false, Some(LINK_REISSUE_MS + 1), 1, 2, 30_000, 0),
            PwlinkStep::Link
        );
    }

    #[test]
    fn target_gone_apply_marks_window_and_revokes_verification() {
        // 要害 B：瞬态节点消失 = 等再现窗（target 清零、账本重置、
        // verified 撤销），会话与裸流保留——不是失败
        let mut s = AudioCaptureState::new(100);
        s.mode = CaptureMode::PerApp;
        s.target_node = 86;
        s.target_name = "Google Chrome".to_string();
        s.stream_node = 100;
        s.link_verified = true;
        s.link_method = Some("port-link".to_string());
        s.link_issued_node = 86;
        s.link_attempts = 2;
        s.link_issued_at = Some(Instant::now());
        s.gated_bytes = 555;
        assert!(target_gone_apply(&mut s), "首次消失必须打日志");
        assert_eq!(s.target_node, 0, "等再现窗以 target=0 标记");
        assert!(!s.link_verified, "目标没了内容不再可证，verified 撤销（门控随之生效）");
        assert_eq!(s.link_method, None);
        assert_eq!(s.link_issued_node, 0);
        assert_eq!(s.link_attempts, 0);
        assert!(s.link_issued_at.is_none());
        // 窗内重复应用（防御：正常流不会到这，重验分支 target=0 先行）
        assert!(!target_gone_apply(&mut s), "窗内不重复打日志");
        // reconnect_failures 不受影响——消失不是失败
        assert_eq!(s.reconnect_failures, 0);
    }

    #[test]
    fn rebind_target_apply_reuses_stream_and_resets_ledger() {
        // 要害 B/E：节点以新 id 再现 → 复用流重绑，建链账本整套归零，
        // 失败计数清零、重连计数 +1、外边净化额度清零（新目标新账）
        let mut s = AudioCaptureState::new(100);
        s.mode = CaptureMode::PerApp;
        s.target_node = 0;
        s.link_issued_node = 86; // 旧目标残留
        s.link_attempts = 3;
        s.link_issued_at = Some(Instant::now());
        s.foreign_rebuilds = 1;
        s.reconnect_failures = 2;
        s.link_verified = false;
        s.total_bytes = 1234;
        s.capture_events = 42;
        s.gate_logged = true;
        let now = Instant::now();
        rebind_target_apply(&mut s, 99, "Google Chrome", MatchLevel::Name, now);
        assert_eq!(s.target_node, 99);
        assert_eq!(s.target_name, "Google Chrome");
        assert_eq!(s.bind_level.as_deref(), Some("name"));
        assert_eq!(s.link_issued_node, 0, "新目标重新发起");
        assert_eq!(s.link_attempts, 0);
        assert!(s.link_issued_at.is_none());
        assert_eq!(s.foreign_rebuilds, 0, "新目标净化额度重置");
        assert_eq!(s.reconnect_failures, 0);
        assert_eq!(s.total_reconnects, 1);
        assert_eq!(s.bind_events, 42, "交付基线跟到当前事件数");
        assert!(!s.gate_logged, "新的门控日志窗口");
        assert!(!s.link_verified);
    }

    #[test]
    fn new_state_fields_default_sane_for_gate_and_ledger() {
        let s = AudioCaptureState::new(7);
        assert_eq!(s.link_issued_node, 0);
        assert_eq!(s.link_attempts, 0);
        assert!(s.link_issued_at.is_none());
        assert_eq!(s.foreign_rebuilds, 0);
        assert!(!s.gone_logged);
        assert_eq!(s.gated_bytes, 0);
        assert!(!s.gate_logged);
    }

    #[test]
    fn directed_link_present_semantics() {
        // 正常有向边（link props 四键齐）：target 85 output → our 100 input
        let mut t = topo_c(&[], &[], &[], &[], &[(96, (85, true, "output_FL")), (101, (100, false, "input_FL"))]);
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
        let mut byport = topo_c(&[], &[], &[], &[], &[(96, (85, true, "output_FL")), (101, (100, false, "input_FL"))]);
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
        // → connect_capture(裸流, v1.7.0 主路径) → port_link_plan 必须给出
        // 主建链端口对（node 90 output × 我方 capture input）——
        // 端口级直连是首选连法，Link 表随后验证 link_verified。
        let t = topo_c(
            &[(90, "Stream/Output/Audio", 222, "Google Chrome")],
            &["chrome"],
            &["Google Chrome"],
            &[(90u32, (87u32, 222u32))],
            &[(93u32, (90u32, true, "output_FL")), (101u32, (777u32, false, "input_FL"))],
        );
        match waiting_scan_once(&t, 196793, |_| None, |p| {
            if p == 196793 { Some("chrome".to_string()) } else { None }
        }) {
            WaitingEvent::Bind(m) => {
                assert_eq!(m.level, MatchLevel::Name);
                assert_eq!(m.node.0, 90, "binary==comm 必须 name 级命中 node 90");
                assert_eq!(port_link_plan(&t, m.node.0, 777), vec![(93, 101)], "主建链端口对必须在");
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

        // 等"验证 + 交付"：v1.6.2 起 PCM 只在 Link 表验证通过后交付，
        // 观察窗放宽到 10s（等端口 global→建链→Link 全局三拍）。
        let deadline = std::time::Instant::now() + Duration::from_secs(10);
        let mut got = 0usize;
        let mut status1 = get_audio_capture_status();
        while std::time::Instant::now() < deadline {
            if let Some(p) = poll_audio_capture() {
                got += p.len().saturating_sub(8);
            }
            status1 = get_audio_capture_status();
            if got > 4096 && status1.contains(r#""link_verified":true"#) {
                break;
            }
            std::thread::sleep(Duration::from_millis(200));
        }
        eprintln!("status@data: {status1}");
        let verified = status1.contains(r#""link_verified":true"#);
        // 交付后独立枚举对拍：Link 表里必须真实存在"目标→我方"有向边
        // （会话状态自说自话不算数，daemon 视角为准——验收现场形态）
        let chk = enumerate_topology(400).expect("enum");
        let (target_n, our_n) = (
            status1
                .split("\"target_node\":")
                .nth(1)
                .and_then(|r| r.split(',').next())
                .and_then(|s| s.parse::<u32>().ok())
                .unwrap_or(0),
            status1
                .split("\"stream_node\":")
                .nth(1)
                .and_then(|r| r.split(',').next())
                .and_then(|s| s.parse::<u32>().ok())
                .unwrap_or(0),
        );
        let edge = directed_link_present(&chk, target_n, our_n);
        stop_audio_capture();
        let _ = child.kill();
        let _ = child.wait();
        let _ = std::fs::remove_file(&wav);

        assert!(verified, "per-app 交付时 link_verified 必须为 yes（门控契约）: {status1}");
        assert!(got > 0, "per-app 捕获无交付（status: {status1}）");
        assert!(
            edge.is_some(),
            "daemon 枚举须见 node {target_n} → 我方 {our_n} 有向 Link（独立对拍）: {status1}"
        );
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
    /// 1. per-app 捕获交付有数据（先过 Link 表验证，v1.6.2 门控）；
    /// 2. 杀掉应用 → 瞬态节点消失 → **会话保留**进 target_reacquire 等
    ///    再现窗，门控内零交付，绝不进 monitor（v1.6.2 要害 B/C；旧形态
    ///    "3 次失败退回 waiting"已按 2026-12-03 报障#2 修复）；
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

        // ── 2. 应用消失（瞬态节点销毁）→ **不拆会话**，进 target_reacquire 等
        //    再现窗（v1.6.2 要害 B）；绝不进 monitor。旧版此段等的是
        //    "3/3 失败退回 waiting"——正是要修的形态。
        let _ = child.kill();
        let _ = child.wait();
        let deadline = std::time::Instant::now() + Duration::from_secs(15);
        let mut reacquire = String::new();
        while std::time::Instant::now() < deadline {
            let st = get_audio_capture_status();
            eprintln!("[test] stage2 poll: {st}");
            assert!(
                !st.contains(r#""mode":"monitor-fallback""#),
                "绝不允许自动进 monitor-fallback（录整机）: {st}"
            );
            // 瞬态消失要么进等再现窗（stage=target_reacquire，会话存活），
            // 要么（极端 daemon 时序）短暂显示 gated/pending，都不得退 monitor。
            if st.contains(r#""stage":"target_reacquire""#) {
                reacquire = st;
                break;
            }
            std::thread::sleep(Duration::from_millis(500));
        }
        assert!(
            !reacquire.is_empty() && reacquire.contains(r#""mode":"per-app""#),
            "应用消失后应保留会话进 target_reacquire 等再现（mode 仍 per-app）: {reacquire}"
        );
        assert!(
            reacquire.contains(r#""awaiting_target":true"#),
            "awaiting_target 标记必须为 true: {reacquire}"
        );
        // 拆掉前段已交付缓冲后，确认瞬态窗内不再交付新 PCM（要害 C：无
        // clean 链路 = 门控静默）
        let _ = poll_audio_capture();
        let st_after_drain = get_audio_capture_status();
        let d0: u64 = st_after_drain
            .split("\"delivered_bytes\":")
            .nth(1)
            .and_then(|r| r.split(',').next())
            .and_then(|s| s.parse().ok())
            .unwrap_or(0);
        std::thread::sleep(Duration::from_millis(2500));
        let st_now = get_audio_capture_status();
        let d1: u64 = st_now
            .split("\"delivered_bytes\":")
            .nth(1)
            .and_then(|r| r.split(',').next())
            .and_then(|s| s.parse().ok())
            .unwrap_or(0);
        assert_eq!(d0, d1, "瞬态窗内不得有新 PCM 交付（门控）：d0={d0} d1={d1}");
        eprintln!("[test] stage2 target_reacquire-hold OK: {st_now}");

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
            let mut verified = false;
            // 观察 12s：v1.6.2 端口级主链路——裸流端口齐即 link-factory 建链
            // （非阻塞、按 ~1s 拍幂等推进），Link 表验证当拍门控开放才计交付；
            // target.object 救援仅在建链额度耗尽时兜底（交付同样过门控）。
            for _ in 0..60 {
                if let Some(p) = poll_audio_capture() {
                    got += p.len().saturating_sub(8);
                }
                let stw = get_audio_capture_status();
                verified = stw.contains(r#""link_verified":true"#);
                if curve.last().is_none_or(|(_, g)| *g != got) {
                    curve.push((t0.elapsed().as_millis() as u64, got));
                }
                if (got > 4096 && verified) || t0.elapsed() >= Duration::from_secs(12) {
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
                "[live:{comm}] 绑定后 delivered={got} verified={verified} bind_level={bl} link_method={lm} curve={curve:?}"
            );
            let st_end = get_audio_capture_status();
            eprintln!("[live:{comm}] status@end: {st_end}");
            stop_audio_capture();
            let _ = child.kill();
            let _ = child.wait();
            assert!(
                verified,
                "[live:{comm}] 12s 内 Link 表未验证出 clean 有向边（v1.6.2 门控契约：无验证必无交付）: {st_end}"
            );
            assert!(
                got > 0,
                "[live:{comm}] 已 verified 但无交付字节（异常：门控应已开）: {st_end}"
            );
        }
        let _ = std::fs::remove_file(&wav);
    }

    // ── v1.6.2 验收 live 用例：瞬态节点重绑 + 门控 ──────────────────────

    /// agent 命令（测试线程 → 声源线程）：Play=起一轮播放流，Quit=退出。
    #[derive(Clone, Copy, PartialEq, Eq, Debug)]
    enum AgentCmd {
        Play,
        Quit,
    }

    /// 瞬态声源 agent（agent 线程 own 全部 pw 对象，单所有者纪律同
    /// session_main）：由测试线程命令通道驱动，每轮 Play 建一条本进程
    /// （pid 恒定）的 Stream/Output/Audio 播放流；drop_flag/stop 置位即
    /// 拆流并停在原地，直到下一个 Play——**瞬态窗内节点确定缺席**（无
    /// 固定 gap 竞态），完全等价 Chrome 暂停/恢复播放（节点销毁、以新
    /// id 再现、进程 pid 不变）。
    /// phase 协议：1=本轮 Ready（已 connect），2=本轮 Gone（节点已拆）。
    /// 每轮节点名 wc-transient-src-{round}：即便 daemon 复用 global id，
    /// 测试仍能分辨"重绑到新节点"。
    fn transient_source_agent(
        cmd_rx: Receiver<AgentCmd>,
        phase_tx: Sender<u32>,
        drop_flag: Arc<std::sync::atomic::AtomicBool>,
        stop: Arc<std::sync::atomic::AtomicBool>,
    ) {
        pw::init();
        let mut round = 0u32;
        loop {
            match cmd_rx.recv() {
                Ok(AgentCmd::Play) => {}
                Ok(AgentCmd::Quit) | Err(_) => break,
            }
            if stop.load(std::sync::atomic::Ordering::SeqCst) {
                break;
            }
            let name = format!("wc-transient-src-{round}");
            match agent_round_play(&name, &phase_tx, &drop_flag, &stop) {
                Ok(()) => {
                    let _ = phase_tx.send(2);
                }
                Err(e) => {
                    eprintln!("[agent] 轮 {round} 异常: {e}");
                    let _ = phase_tx.send(9);
                    break;
                }
            }
            round += 1;
        }
    }

    /// 一轮播放：建流 → Ready → mainloop.run（quiter 线程轮询 drop/stop，
    /// 到点 quit）→ 拆流（listener/stream 显式先 drop，client 断开时 daemon
    /// 兜底清节点）→ Gone。全部 pw 对象只在本线程创建/销毁。
    fn agent_round_play(
        node_name: &str,
        phase_tx: &Sender<u32>,
        drop_flag: &Arc<std::sync::atomic::AtomicBool>,
        stop: &Arc<std::sync::atomic::AtomicBool>,
    ) -> Result<(), String> {
        let mainloop = pw::main_loop::MainLoop::new(None).map_err(|e| e.to_string())?;
        let context = pw::context::Context::new(&mainloop).map_err(|e| e.to_string())?;
        let core = context.connect(None).map_err(|e| e.to_string())?;
        // 声源内容无所谓（Link 归属验证与交付看拓扑/字节存在性）：推静音帧
        // 保持 graph 激活，我方 capture 才有真实 process 回调。
        let props = pw::properties::properties! {
            *pw::keys::MEDIA_TYPE => "Audio",
            *pw::keys::MEDIA_CATEGORY => "Playback",
            *pw::keys::MEDIA_ROLE => "Game",
            "node.name" => node_name,
        };
        let stream = pw::stream::Stream::new(&core, node_name, props).map_err(|e| e.to_string())?;
        let listener = stream
            .add_local_listener::<()>()
            .process(|s, _| {
                while let Some(mut b) = s.dequeue_buffer() {
                    let datas = b.datas_mut();
                    let Some(d) = datas.first_mut() else { break };
                    let n = {
                        let Some(buf) = d.data() else { break };
                        (1024usize * 4).min(buf.len())
                    };
                    {
                        let c = d.chunk_mut();
                        *c.size_mut() = n as u32;
                        *c.offset_mut() = 0;
                    }
                    if let Some(buf) = d.data() {
                        buf[..n].fill(0);
                    }
                }
            })
            .register()
            .map_err(|e| e.to_string())?;
        // S16LE / 48k / 2ch——与 connect_capture 的接收侧约定一致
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
        let values = pw::spa::pod::serialize::PodSerializer::serialize(
            std::io::Cursor::new(Vec::new()),
            &pw::spa::pod::Value::Object(format_obj),
        )
        .map_err(|e| e.to_string())?
        .0
        .into_inner();
        let mut params = [pw::spa::pod::Pod::from_bytes(&values).ok_or("pod from bytes")?];
        stream
            .connect(
                pw::spa::utils::Direction::Output,
                None,
                pw::stream::StreamFlags::MAP_BUFFERS | pw::stream::StreamFlags::AUTOCONNECT,
                &mut params,
            )
            .map_err(|e| e.to_string())?;
        let _ = phase_tx.send(1);
        let (q_tx, q_rx) = mpsc::channel();
        let ml = MainLoopPtr(mainloop.as_raw_ptr());
        let drop_w = drop_flag.clone();
        let stop_w = stop.clone();
        let quiter = std::thread::Builder::new()
            .name(format!("wc-agent-quit-{node_name}"))
            .spawn(move || agent_quit_watcher(ml, 60_000, drop_w, stop_w, q_tx))
            .map_err(|e| e.to_string())?;
        mainloop.run();
        let _ = q_rx.recv_timeout(Duration::from_secs(5));
        let _ = quiter.join();
        // run 已返回：本线程显式拆 stream（client 尚在，daemon 即时销毁
        // 节点并广播 global_remove——瞬态窗口的"销毁"事件源），context/
        // mainloop 随作用域逆序释放。
        drop(listener);
        drop(stream);
        Ok(())
    }

    /// drop/stop 看护线程：100ms 轮询，任一置位或到 max_ms 即 quit
    /// （跨线程 pw_main_loop_quit 为 libpipewire 文档保证的安全用法，
    /// 同 mainloop_quit_after）。
    fn agent_quit_watcher(
        ml: MainLoopPtr,
        max_ms: u64,
        drop_flag: Arc<std::sync::atomic::AtomicBool>,
        stop: Arc<std::sync::atomic::AtomicBool>,
        ack: Sender<()>,
    ) {
        use std::sync::atomic::Ordering;
        let t0 = Instant::now();
        while t0.elapsed() < Duration::from_millis(max_ms) {
            if drop_flag.load(Ordering::SeqCst) || stop.load(Ordering::SeqCst) {
                break;
            }
            std::thread::sleep(Duration::from_millis(100));
        }
        unsafe { pw::sys::pw_main_loop_quit(ml.0) };
        let _ = ack.send(());
    }

    fn json_num(st: &str, key: &str) -> u64 {
        st.split(&format!("\"{key}\":"))
            .nth(1)
            .and_then(|r| r.split(',').next())
            .map(|s| s.trim_end_matches('}').trim())
            .and_then(|s| s.parse::<u64>().ok())
            .unwrap_or(u64::MAX)
    }

    fn wait_status(pred: impl Fn(&str) -> bool, secs: u64) -> Option<String> {
        let dl = Instant::now() + Duration::from_secs(secs);
        while Instant::now() < dl {
            let st = get_audio_capture_status();
            if pred(&st) {
                return Some(st);
            }
            std::thread::sleep(Duration::from_millis(250));
        }
        None
    }

    /// 轮询枚举直到指定名字的播放流节点出现（≤6s），返回 node id。
    fn wait_src_node_named(want: &str) -> Option<u32> {
        let dl = Instant::now() + Duration::from_secs(6);
        while Instant::now() < dl {
            if let Ok(t) = enumerate_topology(300) {
                if let Some((id, _)) = t
                    .nodes
                    .iter()
                    .find(|(_, n)| n.name == want && is_playback_stream_class(&n.media_class))
                {
                    return Some(*id);
                }
            }
            std::thread::sleep(Duration::from_millis(300));
        }
        None
    }

    /// v1.6.2 验收 live 用例（对应用户 2026-12-03 报障#2 的现场形态逐项复现，
    /// 确定性协议：节点缺席窗内保持缺席直到显式再 Play）：
    /// 1. 绑定后 ≤14s link_verified=yes；独立枚举（pw-dump 同源）确认
    ///    Link 表存在"目标 output 端口 → 我方 input 端口"有向边、
    ///    我方节点 input 无外来源边；随后交付字节 >0
    ///    （门控契约：先验证后交付）；
    /// 2. 节点销毁（agent 拆流并驻留）→ 会话不拆：mode 仍 per-app、
    ///    stage=target_reacquire、awaiting_target=true；瞬态窗内
    ///    delivered_bytes 零增长（门控静默）、reconnects 不因消失增长、
    ///    绝不进 waiting/monitor；
    /// 3. 同 pid 新节点再现（新名字/新或复用 id）→ ≤14s 自动重绑并
    ///    重验证（端口级建链重跑），交付恢复。
    /// 全程 ~40-60s。跑法：
    ///   cargo test -- --ignored --test-threads=1 port_link_transient_rebind_live
    #[test]
    #[ignore = "需要运行中的 PipeWire 守护（agent 线程制造确定性瞬态播放流）"]
    fn port_link_transient_rebind_live() {
        use std::sync::atomic::{AtomicBool, Ordering};
        let stop = Arc::new(AtomicBool::new(false));
        let drop_flag = Arc::new(AtomicBool::new(false));
        let (cmd_tx, cmd_rx) = mpsc::channel::<AgentCmd>();
        let (phase_tx, phase_rx) = mpsc::channel::<u32>();
        let stop_a = stop.clone();
        let drop_a = drop_flag.clone();
        let agent = std::thread::Builder::new()
            .name("wc-transient-src".to_string())
            .spawn(move || transient_source_agent(cmd_rx, phase_tx, drop_a, stop_a))
            .expect("spawn agent");
        let my_pid = std::process::id();

        // ── 轮1：起流 → 绑定 → 验证（独立枚举对拍）→ 交付 ────────────────
        cmd_tx.send(AgentCmd::Play).expect("send Play r1");
        assert_eq!(
            phase_rx.recv_timeout(Duration::from_secs(10)).ok(),
            Some(1),
            "agent 轮1 未 Ready"
        );
        let id1 = wait_src_node_named("wc-transient-src-0").expect("轮1 节点未出现");
        eprintln!("[live] 轮1: src node={id1} pid={my_pid}（pid 恒定、node 瞬态——Chrome 等价形态）");
        start_audio_capture(my_pid).expect("start");
        let st1 = wait_status(|s| s.contains(r#""link_verified":true"#), 14)
            .unwrap_or_else(|| panic!("轮1 绑定后 14s 内未 link_verified: {}", get_audio_capture_status()));
        assert_eq!(json_num(&st1, "target_node"), id1 as u64, "target 应为轮1节点: {st1}");
        assert!(st1.contains(r#""mode":"per-app""#), "mode 应为 per-app: {st1}");
        let our1 = json_num(&st1, "stream_node") as u32;
        assert!(our1 != 0 && our1 != u32::MAX, "我方 stream node 应已就位: {st1}");
        let chk1 = enumerate_topology(400).expect("enum1");
        let edge1 = directed_link_present(&chk1, id1, our1);
        assert!(edge1.is_some(), "pw-dump 同源枚举必须见 {id1} → {our1} 有向 Link");
        let f1 = foreign_input_edges(&chk1, our1, id1);
        assert!(f1.is_empty(), "我方 capture 节点 input 不应有外来源边（混音入侵）: {f1:?}");
        let st1d = wait_status(|s| json_num(s, "delivered_bytes") > 0, 8)
            .expect("verified 后 8s 内交付仍为 0（门控未开？异常）");
        eprintln!("[live] 轮1 verified OK edge={:?} status={}", edge1, st1d);

        // ── 判别性（用户裁决 2026-12-03 第3条）：另一个**合成**声源 B
        //    （独立进程、440Hz 大音量正弦）起播后，我方交付字节里绝不能
        //    出现 B 的成分——我方目标 A 是 agent 的静音流，任何显著能量
        //    都意味着 router 把混音（sink monitor）灌了进来（要害 C 的
        //    内容级实证，拓扑断言之外的数据面防线）。
        let tone_b = std::env::temp_dir().join(format!("wc-noise-b-{}.wav", std::process::id()));
        write_test_wav(&tone_b).expect("write tone B");
        let mut loud_b = std::process::Command::new("pw-play")
            .arg(&tone_b)
            .stdin(std::process::Stdio::null())
            .spawn()
            .expect("spawn pw-play (synthetic source B)");
        let bid = (0..12)
            .find_map(|_| {
                enumerate_topology(300)
                    .ok()
                    .and_then(|t| {
                        t.nodes.iter().find(|(_, n)| {
                            n.name == "pw-play" && is_playback_stream_class(&n.media_class)
                        })
                        .map(|(id, _)| *id)
                    })
            })
            .expect("合成声源 B 的节点未出现");
        std::thread::sleep(Duration::from_millis(1500)); // 让 B 真正进入图
        let chk_b = enumerate_topology(400).expect("enumB");
        assert!(
            directed_link_present(&chk_b, bid, our1).is_none(),
            "B({bid}) 绝不允许被连到我方 capture({our1})——判别性拓扑红线"
        );
        assert!(
            foreign_input_edges(&chk_b, our1, id1).is_empty(),
            "B 起播后我方 input 仍不得出现外来源边"
        );
        // 能量检查：采集 2s 交付 PCM，S16LE 峰值必须远低于 440Hz 正弦的
        // 12000 量级（agent A 是静音源；若混音入侵此值会是数千量级）
        let mut peak: i32 = 0;
        let dl_e = Instant::now() + Duration::from_secs(2);
        let mut sampled = 0usize;
        while Instant::now() < dl_e {
            if let Some(pcm) = poll_audio_capture() {
                for chunk in pcm[8..].chunks_exact(2) {
                    // i32 域取绝对值：i16::MIN.abs() 在 debug 断言下会溢出 panic
                    let v = i16::from_le_bytes([chunk[0], chunk[1]]) as i32;
                    let av = if v < 0 { -v } else { v };
                    if av > peak {
                        peak = av;
                    }
                    sampled += 1;
                }
            }
            std::thread::sleep(Duration::from_millis(150));
        }
        let _ = loud_b.kill();
        let _ = loud_b.wait();
        let _ = std::fs::remove_file(&tone_b);
        eprintln!("[live] 判别性: B={bid} 起播 2s 采样 {} 帧，交付峰值={}", sampled, peak);
        assert!(
            peak < 512,
            "交付字节出现显著音频能量（peak={peak}）而目标 A 是静音流——疑似混音入侵，违反要害 C"
        );

        // ── 瞬态窗：显式拆流，节点保持缺席直到轮2 Play ───────────────────
        drop_flag.store(true, Ordering::SeqCst);
        assert_eq!(
            phase_rx.recv_timeout(Duration::from_secs(10)).ok(),
            Some(2),
            "agent 轮1 未按时 Gone"
        );
        let st2 = wait_status(|s| s.contains(r#""stage":"target_reacquire""#), 8)
            .expect("节点销毁后 8s 内未进 target_reacquire（会话不应拆！）");
        assert!(
            st2.contains(r#""mode":"per-app""#) && st2.contains(r#""awaiting_target":true"#),
            "瞬态窗应保留会话（mode=per-app + awaiting_target）: {st2}"
        );
        assert!(
            !st2.contains(r#""mode":"waiting""#) && !st2.contains("monitor-fallback"),
            "绝不该因瞬态消失退 waiting/monitor: {st2}"
        );
        let reconnects_at_gone = json_num(&st2, "reconnects");
        let delivered_at_gone = json_num(&st2, "delivered_bytes");
        let _ = poll_audio_capture(); // 排空已交付缓冲
        std::thread::sleep(Duration::from_millis(3000));
        let st3 = get_audio_capture_status();
        assert!(
            st3.contains(r#""stage":"target_reacquire""#),
            "3s 后应仍在等再现窗（agent 驻留，节点缺席是确定性的）: {st3}"
        );
        assert_eq!(
            json_num(&st3, "delivered_bytes"),
            delivered_at_gone,
            "瞬态窗内不得有新交付（要害 C 门控）"
        );
        assert_eq!(
            json_num(&st3, "reconnects"),
            reconnects_at_gone,
            "瞬态消失不应触发重连计数（要害 B）"
        );
        assert!(
            wait_src_node_named("wc-transient-src-0").is_none(),
            "前置校验：窗内轮1节点必须仍缺席"
        );
        eprintln!("[live] 瞬态窗 OK: {st3}");

        // ── 轮2：同 pid 新节点再现 → 自动重绑 + 重验证 + 恢复交付 ────────
        drop_flag.store(false, Ordering::SeqCst);
        cmd_tx.send(AgentCmd::Play).expect("send Play r2");
        assert_eq!(
            phase_rx.recv_timeout(Duration::from_secs(10)).ok(),
            Some(1),
            "agent 轮2 未 Ready"
        );
        let id2 = wait_src_node_named("wc-transient-src-1").expect("轮2 节点未出现");
        eprintln!("[live] 轮2: src node={id2}（轮1={id1}；id 可能被 daemon 复用——按新名字定位）");
        let st4 = wait_status(
            |s| s.contains(r#""link_verified":true"#) && json_num(s, "target_node") == id2 as u64,
            14,
        )
        .unwrap_or_else(|| panic!("轮2 再现后 14s 内未重绑+重验证: {}", get_audio_capture_status()));
        let our2 = json_num(&st4, "stream_node") as u32;
        let chk2 = enumerate_topology(400).expect("enum2");
        assert!(
            directed_link_present(&chk2, id2, our2).is_some(),
            "轮2 枚举必须见 {id2} → {our2} 有向 Link"
        );
        assert!(
            foreign_input_edges(&chk2, our2, id2).is_empty(),
            "轮2 我方 input 不应有外来源边"
        );
        let st5 = wait_status(|s| json_num(s, "delivered_bytes") > delivered_at_gone, 10)
            .expect("轮2 重绑后 10s 内交付未恢复（门控应已开）");
        eprintln!("[live] 轮2 rebound+verified OK: {st5}");

        // ── 收尾：停 agent、停会话 ─────────────────────────────────────
        stop.store(true, Ordering::SeqCst);
        let _ = cmd_tx.send(AgentCmd::Quit);
        if !join_timeout(agent, Duration::from_secs(15)) {
            eprintln!("[live] WARN: agent join 超时（仅诊断线程未收敛，不影响断言结论）");
        }
        stop_audio_capture();
        let final_st = get_audio_capture_status();
        assert!(final_st.contains(r#""stage":"idle""#), "stop 后应为 idle: {final_st}");

        // ── 用户裁决 2026-12-03 第2/4条：stop 必须真正销毁 capture 流与
        //    本测试创建的全部声源节点——pw-dump 同源枚举复查零残留
        //    （不留"隐身节点"，不在用户机器上留实验痕迹）。
        let dl_r = Instant::now() + Duration::from_secs(8);
        let mut residue: Vec<u32> = Vec::new();
        while Instant::now() < dl_r {
            let t = enumerate_topology(400).expect("enum residue");
            residue = t
                .nodes
                .iter()
                .filter(|(_, n)| {
                    n.name == "wc-audio-capture" || n.name.starts_with("wc-transient-src")
                })
                .map(|(id, _)| *id)
                .collect();
            if residue.is_empty() {
                break;
            }
            std::thread::sleep(Duration::from_millis(300));
        }
        assert!(residue.is_empty(), "stop 后仍有残留 capture/声源节点: {residue:?}");
        eprintln!("[live] 零残留复查 OK — port_link_transient_rebind_live 全部通过");
    }

}
