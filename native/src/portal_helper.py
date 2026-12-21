#!/usr/bin/env python3
"""WaylandCraft 桌面捕获 helper（PyGObject Gio 持久 D-Bus 连接）。

为什么要有这个 helper（v1.6.5 重写）：
  旧实现用一次性 `gdbus call` 子进程走 XDG portal 流程。CreateSession 拿到
  request path 后 gdbus 进程立即退出，portal 认为调用方断开 → 取消请求、
  **不发 Response 信号**，于是 SelectSources/Start 永远等不到应答，弹窗
  从未出现，Minecraft 命令线程被同步阻塞约 28s 卡死。
  这里改为**单进程持有一条持久 Gio D-Bus 连接**：先 signal_subscribe 再调用
  portal/Mutter 方法，收到应答后打印 `OK <node_id>` 并保持连接存活（直到被
  Rust 侧 kill 掉），连接关闭时 portal/Mutter 自动撤销会话与录屏指示。

stdout 逐行协议（全部 flush，UTF-8）：
  PROGRESS <中文进度>
  OK <node_id>                       （随后进程不退出，保活直到被杀）
  ERR <简短中文原因>                 （随后 exit 非 0）
  MON <connector> <W>x<H>            （仅 list 模式，每显示器一行，然后 exit 0）

模式（sys.argv[1:]）：
  portal                             XDG portal ScreenCast 全流程（弹窗选窗口）
  monitor <connector>                GNOME Mutter ScreenCast 直连录制显示器
  area <x> <y> <w> <h>               GNOME Mutter ScreenCast 直连录制区域
  list                               列出 GNOME 显示器 connector 与当前分辨率

注意：`python3 -c <script> <mode...>` 与 `python3 <file> <mode...>` 的
`sys.argv[1:]` 都是 `<mode...>`，两种调用方式一致。
"""

import os
import signal
import sys
import time

try:
    import gi
    gi.require_version('GLib', '2.0')
    gi.require_version('Gio', '2.0')
    from gi.repository import Gio, GLib
except Exception as exc:  # noqa: BLE001
    sys.stderr.write("failed to import PyGObject Gio/GLib: %s\n" % (exc,))
    sys.stdout.write("ERR 缺少 Python3 Gio 绑定（python3-gi）: %s\n" % (exc,))
    sys.stdout.flush()
    sys.exit(1)

try:
    sys.stdout.reconfigure(encoding='utf-8', errors='replace', line_buffering=True)
    sys.stderr.reconfigure(encoding='utf-8', errors='replace')
except Exception:  # noqa: BLE001
    pass

TOKEN_SEQ = 0

PORTAL_DEST = 'org.freedesktop.portal.Desktop'
PORTAL_PATH = '/org/freedesktop/portal/desktop'
PORTAL_REQUEST_IFACE = 'org.freedesktop.portal.Request'
PORTAL_SCREENCAST_IFACE = 'org.freedesktop.portal.ScreenCast'

SHELL_DEST = 'org.gnome.Shell'
MUTTER_SCREENCAST_PATH = '/org/gnome/Mutter/ScreenCast'
MUTTER_SCREENCAST_IFACE = 'org.gnome.Mutter.ScreenCast'
MUTTER_SESSION_IFACE = 'org.gnome.Mutter.ScreenCast.Session'
MUTTER_STREAM_IFACE = 'org.gnome.Mutter.ScreenCast.Stream'

DISPLAY_CONFIG_PATH = '/org/gnome/Mutter/DisplayConfig'
DISPLAY_CONFIG_IFACE = 'org.gnome.Mutter.DisplayConfig'


def next_token(prefix):
    """生成合法 D-Bus object path 元素（仅 [A-Za-z0-9_]）。"""
    global TOKEN_SEQ
    TOKEN_SEQ += 1
    return "%s_%d_%d" % (prefix, os.getpid(), TOKEN_SEQ)


def emit(line):
    sys.stdout.write(line + "\n")
    sys.stdout.flush()


def progress(msg):
    emit("PROGRESS " + str(msg).replace("\n", " "))


def fail(msg, code=1):
    text = str(msg).replace("\n", " ").strip()
    if len(text) > 400:
        text = text[:400] + "…"
    emit("ERR " + text)
    sys.exit(code)


def err_text(exc):
    msg = getattr(exc, 'message', None)
    if not msg:
        msg = str(exc)
    return msg.strip()


def keep_alive():
    """持有 D-Bus 连接（调用栈上的 bus 局部变量保持引用）直到进程被杀。

    SIGTERM/SIGINT 正常退出 → 连接关闭 → portal/Mutter 自动撤销会话与
    录屏指示；Rust 侧 stop 通过 kill()+wait() 触发该路径。
    """
    def _exit(_signum, _frame):
        sys.exit(0)
    for sig in (signal.SIGTERM, signal.SIGINT, signal.SIGHUP):
        try:
            signal.signal(sig, _exit)
        except Exception:  # noqa: BLE001
            pass
    try:
        while True:
            time.sleep(1)
    except (KeyboardInterrupt, SystemExit):
        pass


def call_sync(bus, dest, path, iface, method, params, timeout_ms=15000):
    return bus.call_sync(
        dest, path, iface, method, params, None,
        Gio.DBusCallFlags.NONE, timeout_ms, None,
    )


def wait_for(predicate, timeout_s):
    """轮询主上下文直到 predicate 返回非 None 或超时（返回 None）。"""
    deadline = time.monotonic() + timeout_s
    ctx = GLib.MainContext.default()
    while True:
        hit = predicate()
        if hit is not None:
            return hit
        if time.monotonic() >= deadline:
            return None
        try:
            ctx.iteration(False)
            while ctx.pending():
                ctx.iteration(False)
        except Exception:  # noqa: BLE001
            pass
        time.sleep(0.01)


# ═══════════════════════ portal 模式 ═══════════════════════

def portal_sender_token(bus):
    name = bus.get_unique_name() or ':1.0'
    return name.lstrip(':').replace('.', '_')


def default_request_path(bus, handle_token):
    return '%s/request/%s/%s' % (
        PORTAL_PATH, portal_sender_token(bus), handle_token)


def subscribe_portal_responses(bus, responses):
    """在所有 portal 调用**之前**订阅 Request.Response（一次性信号）。"""
    def on_response(_conn, _sender, object_path, _iface, _signal, params):
        try:
            unpacked = params.unpack()
            code = int(unpacked[0])
            results = unpacked[1] if len(unpacked) > 1 else {}
            if not isinstance(results, dict):
                results = {}
        except Exception as exc:  # noqa: BLE001
            sys.stderr.write("portal Response parse error: %s\n" % (exc,))
            return
        responses.append((object_path, code, results))

    return bus.signal_subscribe(
        None, PORTAL_REQUEST_IFACE, 'Response', None, None,
        Gio.DBusSignalFlags.NONE, on_response)


def wait_portal_response(responses, req_path, timeout_s):
    def find():
        for i, item in enumerate(responses):
            if item[0] == req_path:
                return responses.pop(i)
        return None

    hit = wait_for(find, timeout_s)
    if hit is None:
        raise TimeoutError("等待 Response 信号超时（%ds, request=%s）" % (timeout_s, req_path))
    return hit[1], hit[2]


def parse_request_path(reply, fallback_token):
    try:
        path = str(reply.unpack()[0])
        if path.startswith('/'):
            return path
    except Exception:  # noqa: BLE001
        pass
    return None


def create_portal_session(bus):
    last_err = None
    for attempt in range(3):
        tok_session = next_token('wcs')
        tok_request = next_token('wcr')
        if attempt == 0:
            progress("step 1/4 CreateSession (session_token=%s request_token=%s)..." % (tok_session, tok_request))
        else:
            progress("step 1/4 CreateSession 重试 %d/2 ..." % attempt)
            time.sleep(0.7)

        responses = []
        sub = subscribe_portal_responses(bus, responses)
        try:
            try:
                opts = ({
                    'session_handle_token': GLib.Variant('s', tok_session),
                    'handle_token': GLib.Variant('s', tok_request),
                },)
                reply = call_sync(
                    bus, PORTAL_DEST, PORTAL_PATH, PORTAL_SCREENCAST_IFACE,
                    'CreateSession', GLib.Variant('(a{sv})', opts), 15000)
            except GLib.Error as exc:
                msg = err_text(exc)
                last_err = msg
                if 'NoReply' in msg and attempt < 2:
                    progress("CreateSession NoReply（portal 可能正在重启），准备重试...")
                    continue
                fail("CreateSession 调用失败: %s" % msg)

            req_path = parse_request_path(reply, tok_request)
            if not req_path:
                req_path = default_request_path(bus, tok_request)
            try:
                code, results = wait_portal_response(responses, req_path, 15)
            except TimeoutError as exc:
                fail("CreateSession 等待应答超时: %s" % err_text(exc))
            if code != 0:
                fail("CreateSession 被拒绝 (portal code=%d)" % code)
            session = results.get('session_handle')
            if isinstance(session, GLib.Variant):
                session = session.unpack()
            if not session:
                fail("CreateSession 应答缺少 session_handle")
            progress("step 1/4 OK — session=%s" % session)
            return str(session)
        except SystemExit:
            raise
        except Exception as exc:  # noqa: BLE001
            fail("CreateSession 异常: %s" % err_text(exc))
        finally:
            try:
                bus.signal_unsubscribe(sub)
            except Exception:  # noqa: BLE001
                pass
    fail("CreateSession 重试耗尽: %s" % (last_err or "unknown"))


def portal_request(bus, method, build_params, timeout_s):
    responses = []
    sub = subscribe_portal_responses(bus, responses)
    tok = next_token('wcr')
    try:
        try:
            reply = call_sync(
                bus, PORTAL_DEST, PORTAL_PATH, PORTAL_SCREENCAST_IFACE,
                method, build_params(tok), 15000)
        except GLib.Error as exc:
            fail("%s 调用失败: %s" % (method, err_text(exc)))
        req_path = parse_request_path(reply, tok)
        if not req_path:
            req_path = default_request_path(bus, tok)
        try:
            code, results = wait_portal_response(responses, req_path, timeout_s)
        except TimeoutError as exc:
            fail("%s 等待应答超时: %s" % (method, err_text(exc)))
        if code != 0:
            if code == 1:
                fail("%s 被取消（用户取消了弹窗）" % method)
            fail("%s 失败 (portal code=%d)" % (method, code))
        return results
    finally:
        try:
            bus.signal_unsubscribe(sub)
        except Exception:  # noqa: BLE001
            pass


def cmd_portal():
    try:
        bus = Gio.bus_get_sync(Gio.BusType.SESSION, None)
    except GLib.Error as exc:
        fail("无法连接会话 D-Bus（DBUS_SESSION_BUS_ADDRESS 无效）: %s" % err_text(exc))

    session = create_portal_session(bus)

    progress("step 2/4 SelectSources...")
    portal_request(
        bus, 'SelectSources',
        lambda tok: GLib.Variant('(oa{sv})', (session, {
            'handle_token': GLib.Variant('s', tok),
            'types': GLib.Variant('u', 2),       # 2 = WINDOW（让 GNOME 弹选窗弹窗）
            'multiple': GLib.Variant('b', False),
        })),
        15,
    )
    progress("step 2/4 OK")

    progress("step 3/4 Start — 请在系统弹窗中选择窗口并点击共享（最长等待 180 秒）...")
    start_results = portal_request(
        bus, 'Start',
        lambda tok: GLib.Variant('(osa{sv})', (session, '', {
            'handle_token': GLib.Variant('s', tok),
        })),
        180,
    )
    progress("step 3/4 OK — 用户已确认")

    streams = start_results.get('streams')
    if isinstance(streams, GLib.Variant):
        streams = streams.unpack()
    node_id = None
    if streams:
        try:
            first = streams[0]
            if isinstance(first, (tuple, list)) and len(first) >= 1:
                node_id = int(first[0])
            elif isinstance(first, dict):
                node_id = int(first.get('node.id'))
        except Exception as exc:  # noqa: BLE001
            sys.stderr.write("streams parse error: %r (%s)\n" % (streams, exc))
    if node_id is None or node_id <= 0:
        fail("Start 应答中没有可用的 streams/node id")
    progress("step 4/4 OK — PipeWire node: %d" % node_id)
    emit("OK %d" % node_id)
    keep_alive()


# ═══════════════════════ GNOME Mutter 直连模式 ═══════════════════════

def mutter_create_session():
    try:
        bus = Gio.bus_get_sync(Gio.BusType.SESSION, None)
    except GLib.Error as exc:
        fail("无法连接会话 D-Bus（DBUS_SESSION_BUS_ADDRESS 无效）: %s" % err_text(exc))
    progress("连接 GNOME Mutter ScreenCast...")
    try:
        reply = call_sync(
            bus, SHELL_DEST, MUTTER_SCREENCAST_PATH, MUTTER_SCREENCAST_IFACE,
            'CreateSession',
            GLib.Variant('(a{sv})', ({
                'session_handle_token': GLib.Variant('s', next_token('wcs')),
            },)),
            5000,
        )
    except GLib.Error as exc:
        fail("此模式仅支持 GNOME（Mutter ScreenCast 接口不可用，或服务未运行）: %s" % err_text(exc))
    try:
        session = str(reply.unpack()[0])
    except Exception as exc:  # noqa: BLE001
        fail("Mutter CreateSession 返回无法解析: %s" % err_text(exc))
    if not session.startswith('/'):
        fail("Mutter CreateSession 返回非法 session path: %s" % session)
    progress("会话已创建: %s" % session)
    return bus, session


def mutter_record_and_start(bus, session, record_method, record_params, timeout_s=30):
    stream_events = []

    def on_stream(_conn, _sender, object_path, _iface, _signal, params):
        try:
            node = int(params.unpack()[0])
        except Exception as exc:  # noqa: BLE001
            sys.stderr.write("PipeWireStreamAdded parse error: %s\n" % (exc,))
            return
        stream_events.append((object_path, node))

    # 必须在 Session.Start 之前订阅 PipeWireStreamAdded（信号可能立即发出）。
    sub = bus.signal_subscribe(
        None, MUTTER_STREAM_IFACE, 'PipeWireStreamAdded', None, None,
        Gio.DBusSignalFlags.NONE, on_stream)
    try:
        progress("请求录制流（%s）..." % record_method)
        try:
            reply = call_sync(
                bus, SHELL_DEST, session, MUTTER_SESSION_IFACE,
                record_method, record_params, 5000)
            stream_path = str(reply.unpack()[0])
        except GLib.Error as exc:
            fail("%s 调用失败（显示器名称/区域参数是否有效？）: %s" % (record_method, err_text(exc)))
        progress("启动会话（stream=%s）..." % stream_path)
        try:
            call_sync(
                bus, SHELL_DEST, session, MUTTER_SESSION_IFACE,
                'Start', None, 5000)
        except GLib.Error as exc:
            fail("Session.Start 调用失败: %s" % err_text(exc))

        def find():
            for i, item in enumerate(stream_events):
                if item[0] == stream_path:
                    return stream_events.pop(i)
            return None

        hit = wait_for(find, timeout_s)
        if hit is None:
            fail("等待 PipeWireStreamAdded 信号超时（%ds）" % timeout_s)
        node_id = hit[1]
        if node_id <= 0:
            fail("PipeWireStreamAdded 返回非法 node id: %d" % node_id)
        progress("PipeWire node: %d" % node_id)
        return node_id
    finally:
        try:
            bus.signal_unsubscribe(sub)
        except Exception:  # noqa: BLE001
            pass


def cmd_monitor(connector):
    if not connector:
        fail("缺少显示器名称（用法: monitor <connector>）")
    bus, session = mutter_create_session()
    params = GLib.Variant('(sa{sv})', (connector, {
        'cursor-mode': GLib.Variant('u', 1),
    }))
    node_id = mutter_record_and_start(bus, session, 'RecordMonitor', params, 30)
    emit("OK %d" % node_id)
    keep_alive()


def cmd_area(argv):
    if len(argv) != 4:
        fail("区域参数需 4 个整数: x y w h")
    try:
        x, y, w, h = [int(v) for v in argv]
    except ValueError:
        fail("区域参数必须是整数")
    if w <= 0 or h <= 0:
        fail("区域宽高必须大于 0")
    if x < -100000 or y < -100000 or x > 100000 or y > 100000 or w > 16384 or h > 16384:
        fail("区域参数超出范围")
    bus, session = mutter_create_session()
    params = GLib.Variant('(iiiia{sv})', (x, y, w, h, {
        'cursor-mode': GLib.Variant('u', 1),
    }))
    node_id = mutter_record_and_start(bus, session, 'RecordArea', params, 30)
    emit("OK %d" % node_id)
    keep_alive()


# ═══════════════════════ list 模式 ═══════════════════════

def list_via_display_config():
    bus = Gio.bus_get_sync(Gio.BusType.SESSION, None)
    reply = call_sync(
        bus, 'org.gnome.Mutter.DisplayConfig', DISPLAY_CONFIG_PATH,
        DISPLAY_CONFIG_IFACE, 'GetCurrentState', None, 5000)
    state = reply.unpack()
    monitors = state[1]
    found = 0
    for mon in monitors:
        try:
            head = mon[0]
            connector = str(head[0])
            modes = mon[1]
            size = None
            for mode in modes:
                props = mode[-1]
                if isinstance(props, dict) and props.get('is-current'):
                    size = (int(mode[1]), int(mode[2]))
                    break
            if size is None and modes:
                size = (int(modes[0][1]), int(modes[0][2]))
            if size is None:
                continue
            emit("MON %s %dx%d" % (connector, size[0], size[1]))
            found += 1
        except Exception as exc:  # noqa: BLE001
            sys.stderr.write("DisplayConfig monitor parse error: %s\n" % (exc,))
    return found


def list_via_sysfs():
    import glob
    found = 0
    for status_path in sorted(glob.glob('/sys/class/drm/card*-*/status')):
        try:
            with open(status_path, 'r', encoding='utf-8') as fh:
                if fh.read().strip() not in ('connected', 'enabled'):
                    continue
            base = os.path.basename(os.path.dirname(status_path))
            parts = base.split('-', 1)
            connector = parts[1] if len(parts) > 1 else parts[0]
            width = height = None
            modes_path = os.path.join(os.path.dirname(status_path), 'modes')
            with open(modes_path, 'r', encoding='utf-8') as fh:
                first = fh.readline().strip()
            if 'x' in first:
                w_s, h_s = first.split('x', 1)
                width, height = int(w_s), int(h_s)
            if width and height:
                emit("MON %s %dx%d" % (connector, width, height))
                found += 1
        except Exception:  # noqa: BLE001
            continue
    return found


def cmd_list():
    found = 0
    try:
        found = list_via_display_config()
    except Exception as exc:  # noqa: BLE001
        sys.stderr.write("DisplayConfig list failed: %s\n" % err_text(exc))
    if found == 0:
        found = list_via_sysfs()
    if found == 0:
        fail("无法枚举显示器（GNOME DisplayConfig 与 DRM sysfs 均不可用）")
    sys.exit(0)


def main(argv):
    if not argv:
        fail("缺少模式（portal|monitor <connector>|area <x> <y> <w> <h>|list）")
    mode = argv[0]
    if mode == 'portal':
        cmd_portal()
    elif mode == 'monitor':
        if len(argv) < 2:
            fail("用法: monitor <connector>")
        cmd_monitor(argv[1])
    elif mode == 'area':
        cmd_area(argv[1:])
    elif mode == 'list':
        cmd_list()
    else:
        fail("未知模式: %s" % mode)


if __name__ == '__main__':
    try:
        main(sys.argv[1:])
    except SystemExit:
        raise
    except Exception as exc:  # noqa: BLE001
        import traceback
        traceback.print_exc()
        fail("未预期错误: %s" % err_text(exc))
