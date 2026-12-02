use smithay::utils::SERIAL_COUNTER;
use std::time::{SystemTime, UNIX_EPOCH};

pub fn new_serial() -> u32 {
    SERIAL_COUNTER.next_serial().into()
}

/// 进程祖先链上溯深度上限（A1 音频进程树匹配 / A4 收养窗口归属判定共用）。
/// Chrome 类进程树常见深度：browser→zygote→renderer ≈ 2-3；16 覆盖极端嵌套，
/// 同时防 /proc 异常回环（PID 1 的 PPid 恒为 0，read_proc_ppid 已过滤）。
pub const PID_TREE_MAX_DEPTH: usize = 16;

/// 从 `/proc/<pid>/stat` 原文解析 PPid。**纯函数**（不触文件系统，可单测）。
/// 格式：`pid (comm) state ppid ...` —— comm 可以含空格甚至括号，必须按
/// **最后一个 ')'** 切分；')' 之后的字段序列为 state、ppid、pgrp …
pub fn parse_ppid_from_stat(stat: &str) -> Option<u32> {
    let after = stat.rsplit(')').next()?;
    let mut fields = after.split_whitespace();
    fields.next()?; // state（R/S/D/Z…）
    fields.next()?.parse().ok() // ppid
}

/// 读 /proc/<pid>/stat 取父进程 pid；不存在/无权限/pid 0 返回 None。
pub fn read_proc_ppid(pid: u32) -> Option<u32> {
    if pid == 0 {
        return None;
    }
    let stat = std::fs::read_to_string(format!("/proc/{pid}/stat")).ok()?;
    parse_ppid_from_stat(&stat)
}

/// 读 /proc/<pid>/comm（进程可执行文件名，内核截断到 15 字符 + 换行）。
pub fn read_proc_comm(pid: u32) -> Option<String> {
    if pid == 0 {
        return None;
    }
    let comm = std::fs::read_to_string(format!("/proc/{pid}/comm")).ok()?;
    let comm = comm.trim().to_string();
    (!comm.is_empty()).then_some(comm)
}

/// 进程 pid 是否落在 target 的进程树里（相等，或互为祖先/后代）。
/// parent_of 注入以便单测；两条上溯链各自深度上限 PID_TREE_MAX_DEPTH，
/// 绝不横向扩链（否则同 systemd --user 下的两个无关应用会误判同树）。
pub fn pid_tree_related<F: Fn(u32) -> Option<u32>>(
    node_pid: u32,
    target: u32,
    parent_of: F,
) -> bool {
    if node_pid == 0 || target == 0 {
        return false;
    }
    if node_pid == target {
        return true;
    }
    ancestors_of(node_pid, &parent_of).contains(&target)
        || ancestors_of(target, &parent_of).contains(&node_pid)
}

/// pid 的祖先链（不含自身，最多 PID_TREE_MAX_DEPTH 级；防回环）。
fn ancestors_of<F: Fn(u32) -> Option<u32>>(pid: u32, parent_of: &F) -> Vec<u32> {
    let mut chain = Vec::new();
    let mut cur = pid;
    while chain.len() < PID_TREE_MAX_DEPTH {
        match parent_of(cur) {
            Some(p) if p != 0 && p != cur && !chain.contains(&p) => {
                chain.push(p);
                cur = p;
            }
            _ => break,
        }
    }
    chain
}

/// 按生产环境读 /proc 的 pid_tree_related（音频匹配、收养诊断共用）。
pub fn pid_tree_related_real(node_pid: u32, target: u32) -> bool {
    pid_tree_related(node_pid, target, read_proc_ppid)
}

/// 截断到 max 个**字符**（char 边界安全——错误原因常含中文，字节切片会 panic）。
/// 截断时补省略号。用于 JNI 异常消息/日志行限长。
pub fn truncate_chars(s: &str, max: usize) -> String {
    if s.chars().count() <= max {
        return s.to_string();
    }
    let cut = s.char_indices().nth(max).map(|(i, _)| i).unwrap_or(s.len());
    format!("{}…", &s[..cut])
}

pub fn get_time() -> u32 {
    // v1.6.2：系统时钟被改到 epoch 之前（NTP/手工）时 duration_since 返回
    // Err——此函数是全 crate 日志时间戳/节流的公共底座，旧版 .unwrap() 会让
    // 任何一条日志调用 panic=abort。取 0 兜底（时钟回拨期间节流窗短暂失真，
    // 远好于全宿主崩溃）。
    let time: u128 = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_millis();
    time as u32
}

pub fn to_fixed(v: f64) -> i32 {
    (v * 256.0) as i32
}

pub fn to_fixed2(v1: f64, v2: f64) -> (i32, i32) {
    (to_fixed(v1), to_fixed(v2))
}

#[cfg(test)]
mod proc_tests {
    use super::*;
    use std::collections::HashMap;

    /// 假 PPid 映射注入（单测不触 /proc）。
    fn fake(map: &[(u32, u32)]) -> impl Fn(u32) -> Option<u32> + '_ {
        move |p| map.iter().find(|(c, _)| *c == p).map(|(_, pp)| *pp)
    }

    #[test]
    fn parse_ppid_handles_paren_and_space_in_comm() {
        // comm 可含空格/括号：必须按最后一个 ')' 切分
        assert_eq!(
            parse_ppid_from_stat("4437 (Xwayland) S 4400 4437 4437 0 -1"),
            Some(4400)
        );
        assert_eq!(
            parse_ppid_from_stat("9 (weird (name)) R 12 9 9"),
            Some(12)
        );
        assert_eq!(parse_ppid_from_stat("no closing paren"), None);
        assert_eq!(parse_ppid_from_stat("1 (a) S"), None); // 缺 ppid 字段
        assert_eq!(parse_ppid_from_stat("1 (a) S notanum"), None);
    }

    #[test]
    fn pid_tree_matches_descendants_and_ancestors() {
        // 主 100 → 子 101 → 孙 102；100 的父亲 99
        let map = [(101u32, 100u32), (102, 101), (100, 99)];
        assert!(pid_tree_related(100, 100, fake(&map)), "相等必须命中");
        assert!(pid_tree_related(101, 100, fake(&map)), "子（后代）命中");
        assert!(pid_tree_related(102, 100, fake(&map)), "孙（后代）命中");
        assert!(pid_tree_related(99, 100, fake(&map)), "父（祖先）命中");
        assert!(!pid_tree_related(200, 100, fake(&map)), "无关进程不命中");
    }

    #[test]
    fn pid_tree_no_horizontal_common_ancestor_leak() {
        // 两个应用同挂在 systemd --user（900）下：共同祖先 ≠ 同树，
        // 若横向扩链就会把 firefox 的渲染进程误判为 chrome 的——绝不允许。
        let map = [(101u32, 100u32), (100, 900u32), (501, 500u32), (500, 900)];
        assert!(!pid_tree_related(501, 100, fake(&map)));
        assert!(!pid_tree_related(500, 100, fake(&map)));
    }

    #[test]
    fn pid_tree_depth_capped_and_zero_rejected() {
        // 链长 20：第 17 级祖先（超出 PID_TREE_MAX_DEPTH=16）不再命中
        let mut map = Vec::new();
        for i in 1..20u32 {
            map.push((i + 1, i));
        }
        assert!(pid_tree_related(17, 1, fake(&map)), "深度 16 内命中");
        assert!(!pid_tree_related(18, 1, fake(&map)), "深度 17 截断");
        assert!(!pid_tree_related(0, 1, fake(&map)), "pid 0 视为未知");
        assert!(!pid_tree_related(1, 0, fake(&map)));
    }

    #[test]
    fn pid_tree_survives_parent_loop() {
        // 病态回环（A 的父是 B、B 的父是 A）：不得死循环
        let map = [(5u32, 6u32), (6, 5)];
        assert!(!pid_tree_related(7, 5, fake(&map)));
    }

    #[test]
    fn truncate_chars_respects_char_boundary() {
        assert_eq!(truncate_chars("abc", 10), "abc");
        assert_eq!(truncate_chars("abcde", 3), "abc…");
        // 中文字符按 char 计，切片绝不落在多字节内部
        assert_eq!(truncate_chars("捕获失败原因很长", 4), "捕获失败…");
        assert_eq!(truncate_chars("", 5), "");
    }

    /// 真机验证（#[ignore]，Linux 本机跑）：/proc 读取器在活进程上的正确性——
    /// 假映射单测证明了解析逻辑，这条证明"真文件+真格式"。对照 /proc/self/status
    /// 的 PPid 字段与 read_proc_ppid(/proc/self) 的结果。
    /// 跑法：cargo test --lib -- --ignored proc_helpers_read_real_proc
    #[test]
    #[ignore = "需要 /proc（Linux 真机；macOS 无 /proc）"]
    fn proc_helpers_read_real_proc() {
        let me = std::process::id();
        let comm = read_proc_comm(me).expect("own comm readable");
        assert!(!comm.is_empty());
        let status = std::fs::read_to_string(format!("/proc/{me}/status")).expect("own status");
        let real_ppid: u32 = status
            .lines()
            .find_map(|l| l.strip_prefix("PPid:"))
            .and_then(|v| v.trim().parse().ok())
            .expect("PPid field");
        assert_eq!(read_proc_ppid(me), Some(real_ppid), "stat 解析与 status.PPid 必须一致");
        // 自己在自己的进程树里
        assert!(pid_tree_related_real(me, me));
        assert!(pid_tree_related_real(real_ppid, me), "父进程应判定同树");
        assert!(!pid_tree_related_real(me, 0), "pid 0 视为未知");
    }
}
