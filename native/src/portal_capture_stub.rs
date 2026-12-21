//! portal_capture 的非 Linux/Android 平台替身。
//!
//! 背景：XDG Desktop Portal + PipeWire 只在 Linux/Android 存在；为让
//! `cargo check --target *-apple-darwin`（以及后续任何 mac native 构建）
//! 不把 pipewire 相关模块编进 macOS 产物，lib.rs 按 target_os 在
//! `portal_capture.rs` 与本文件之间二选一（bridge.rs 调用点因此零改动）。
//!
//! 语义：本平台上没有任何 portal 会话可启动——start/list 一律返回 Err，
//! get_frame 一律 None，stop 空操作。绝不假成功。

use std::sync::Arc;

pub struct FrameData {
    pub data: Vec<u8>,
    pub width: u32,
    pub height: u32,
}

pub fn start_portal_capture(_spec: &str) -> Result<u32, String> {
    Err("portal capture is only supported on Linux/Android".to_string())
}

pub fn list_portal_monitors() -> Result<String, String> {
    Err("portal capture is only supported on Linux/Android".to_string())
}

pub fn start_pw_stream(_node_id: u32) -> Result<(), String> {
    Err("portal capture is only supported on Linux/Android".to_string())
}

pub fn stop_portal_capture() {}

pub fn get_frame() -> Option<Arc<FrameData>> {
    None
}

/// 零分配 direct-buffer 帧读取的平台替身：无 portal 会话 → 始终 0（无新帧）。
/// 与 Linux/Android 实现保持同签名，保证 bridge.rs 的 JNI 注册跨平台可编译。
///
/// # Safety
/// 本平台实现不解引用指针；契约同真实实现（调用方保证 ptr/capacity 有效）。
pub unsafe fn frame_into_raw(_ptr: *mut u8, _capacity: i32) -> i32 {
    0
}
