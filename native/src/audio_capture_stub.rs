//! audio_capture 的非 Linux/Android 平台替身。
//!
//! 全部入口早退：start 返回 Err、poll 返回 None、status/brief 如实报"本平台不支持"。
//! 绝不假成功，也绝不启动任何线程。多窗口 keyed 入口与 audio_capture.rs 对齐。

pub fn start_audio_capture_keyed(_key: u64, _pid: u32) -> Result<(), String> {
    Err("audio capture is only supported on Linux/Android".to_string())
}

pub fn start_audio_capture(pid: u32) -> Result<(), String> {
    start_audio_capture_keyed(0, pid)
}

pub fn stop_audio_capture_keyed(_key: u64) {}

pub fn stop_audio_capture() {
    stop_audio_capture_keyed(0);
}

pub fn stop_all_audio_captures() {}

pub fn poll_audio_capture_keyed(_key: u64) -> Option<Vec<u8>> {
    None
}

pub fn poll_audio_capture() -> Option<Vec<u8>> {
    poll_audio_capture_keyed(0)
}

pub fn get_audio_capture_status_keyed(_key: u64) -> String {
    "unsupported platform".to_string()
}

pub fn get_audio_capture_status() -> String {
    get_audio_capture_status_keyed(0)
}

pub enum CaptureBrief {
    Idle(String),
    PerApp(String),
    /// kept: unused per user ruling 2026-11-30（与 audio_capture.rs 同名变体对齐）
    MonitorFallback(String),
    /// 等待窗口应用出声（与 audio_capture.rs 同名变体对齐，match 穷尽性）
    Waiting(String),
}

pub fn audio_capture_brief() -> CaptureBrief {
    CaptureBrief::Idle("audio capture unsupported on this platform".to_string())
}
