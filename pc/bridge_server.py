"""
Theta PC Bridge Server — Encrypted TLS reverse ADB tunnel + local ADB forwarder + Status Dashboard.

Usage:
    python bridge_server.py
    python bridge_server.py --tunnel-port 18584 --adb-port 18583 --web-port 18585
"""
from __future__ import annotations

import argparse
import asyncio
import collections
import base64
import io
import datetime
import hmac
import json
import re
import secrets
import shlex
import shutil
import ssl
import sys
import time
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any

from config import (
    BridgeConfig,
    build_server_ssl_context,
    discover_host_ips,
    encode_pairing_code,
    load_or_create_config,
    rotate_token,
)
from dashboard_html import DASHBOARD_HTML
from protocol import (
    FRAME_CLOSE,
    FRAME_CTRL_REQ,
    FRAME_CTRL_RES,
    FRAME_DATA,
    FRAME_HELLO,
    FRAME_HELLO_ERR,
    FRAME_HELLO_OK,
    FRAME_OPEN,
    FRAME_OPEN_ERR,
    FRAME_OPEN_OK,
    FRAME_PING,
    FRAME_PONG,
    MAX_PAYLOAD_LEN,
    PROTOCOL_VERSION,
    Frame,
    ProtocolError,
    make_json_frame,
    make_pong_frame,
    parse_ping_pong,
    read_frame,
)

SERVER_VERSION = "1.5.0"
KEYGUARD_COMMAND = (
    "dumpsys window 2>/dev/null | grep -m1 -E "
    "'mDreamingLockscreen=|isStatusBarKeyguard=|mShowingLockscreen='"
)
KEYGUARD_FIELD = re.compile(r"\b(?:mDreamingLockscreen|isStatusBarKeyguard|mShowingLockscreen)=(true|false)\b")
DEFAULT_ADB_PATHS = (
    r"D:\Android\Sdk\platform-tools\adb.exe",
    r"C:\Android\Sdk\platform-tools\adb.exe",
)


def find_adb_executable() -> str | None:
    found = shutil.which("adb")
    if found:
        return found
    for candidate in DEFAULT_ADB_PATHS:
        if Path(candidate).is_file():
            return candidate
    return None


@dataclass
class StreamEntry:
    stream_id: int
    open_future: asyncio.Future[tuple[bool, str]]
    inbound_queue: asyncio.Queue[bytes | None] = field(default_factory=lambda: asyncio.Queue(maxsize=128))
    closed: bool = False


class PhoneTunnelSession:
    """One authenticated TLS tunnel session initiated by the phone plugin."""

    def __init__(
        self,
        bridge: "BridgeServer",
        reader: asyncio.StreamReader,
        writer: asyncio.StreamWriter,
        remote_addr: str,
        device: str,
        phone_adb_port: int,
    ) -> None:
        self.bridge = bridge
        self.reader = reader
        self.writer = writer
        self.remote_addr = remote_addr
        self.device = device
        self.phone_adb_port = phone_adb_port
        self.connected_at = time.time()
        self.last_seen_at = self.connected_at
        self.rtt_ms: int | None = None
        self.closed = False
        self._write_lock = asyncio.Lock()
        self._next_stream_id = 1
        self.streams: dict[int, StreamEntry] = {}
        self._next_request_id = 1
        self._controls: dict[int, asyncio.Future[dict]] = {}
        self.supports_controls = False
        self.unlock_configured = False
        self.allow_remote_unlock = False
        self.auto_unlock_on_connect = False
        self.unlock_mode = "disabled"
        self.auto_unlock_attempted = False

    def update_capabilities(self, info: dict) -> None:
        if "unlockMode" in info:
            self.supports_controls = True
            mode = info["unlockMode"]
            self.unlock_mode = mode if mode in ("root_local", "adb_forward") else "disabled"
        self.unlock_configured = info.get("unlockConfigured", self.unlock_configured) is True
        self.allow_remote_unlock = info.get("allowRemoteUnlock", self.allow_remote_unlock) is True
        self.auto_unlock_on_connect = info.get("autoUnlockOnConnect", self.auto_unlock_on_connect) is True

    async def send_control(self, payload: dict, timeout: float = 15.0) -> dict:
        if self.closed or self._next_request_id > 0xFFFFFFFF:
            raise ConnectionError("Control channel unavailable")
        req_id = self._next_request_id
        self._next_request_id += 1
        reply = asyncio.get_running_loop().create_future()
        self._controls[req_id] = reply

        async def exchange() -> dict:
            await self.send_frame(make_json_frame(FRAME_CTRL_REQ, payload, req_id))
            return await reply

        try:
            return await asyncio.wait_for(exchange(), timeout)
        finally:
            self._controls.pop(req_id, None)
            if not reply.done():
                reply.cancel()

    async def send_frame(self, frame: Frame) -> None:
        if self.closed:
            raise ConnectionError("Tunnel session is closed")
        encoded = frame.encode()
        async with self._write_lock:
            if self.closed:
                raise ConnectionError("Tunnel session is closed")
            self.writer.write(encoded)
            await self.writer.drain()

    async def open_stream(self, timeout: float = 8.0) -> StreamEntry:
        stream_id = self._next_stream_id
        self._next_stream_id += 1
        loop = asyncio.get_running_loop()
        entry = StreamEntry(stream_id=stream_id, open_future=loop.create_future())
        self.streams[stream_id] = entry
        try:
            await self.send_frame(Frame(FRAME_OPEN, stream_id))
            ok, message = await asyncio.wait_for(entry.open_future, timeout=timeout)
            if not ok:
                self.streams.pop(stream_id, None)
                raise ConnectionError(message or "Phone rejected ADB stream open")
            return entry
        except Exception:
            self.streams.pop(stream_id, None)
            raise

    async def close_stream(self, stream_id: int, notify_peer: bool = True) -> None:
        entry = self.streams.pop(stream_id, None)
        if entry is not None and not entry.closed:
            entry.closed = True
            if not entry.open_future.done():
                entry.open_future.set_result((False, "Stream closed"))
            try:
                entry.inbound_queue.put_nowait(None)
            except asyncio.QueueFull:
                pass
        if notify_peer and not self.closed:
            try:
                await self.send_frame(Frame(FRAME_CLOSE, stream_id))
            except Exception:
                pass

    async def close(self) -> None:
        if self.closed:
            return
        self.closed = True
        for reply in self._controls.values():
            if not reply.done():
                reply.set_exception(ConnectionError("Tunnel session closed"))
        self._controls.clear()
        for sid in list(self.streams.keys()):
            await self.close_stream(sid, notify_peer=False)
        try:
            self.writer.close()
            await self.writer.wait_closed()
        except Exception:
            pass

    async def read_loop(self) -> None:
        try:
            while not self.closed:
                frame = await read_frame(self.reader)
                if frame is None:
                    break
                self.last_seen_at = time.time()
                await self._dispatch(frame)
                del frame  # Do not retain a control payload while waiting for the next read.
        except (asyncio.CancelledError, ConnectionError, OSError, ProtocolError) as exc:
            if not isinstance(exc, asyncio.CancelledError) and not self.closed:
                self.bridge.log(f"隧道读取中断 ({self.device}): {exc}", level="error")
        finally:
            await self.close()

    async def _dispatch(self, frame: Frame) -> None:
        ft = frame.frame_type
        sid = frame.stream_id
        if ft == FRAME_CTRL_RES:
            reply = self._controls.get(sid)
            if reply is not None and not reply.done():
                try:
                    reply.set_result(frame.json_payload())
                except (ValueError, ProtocolError, RecursionError):
                    reply.set_exception(ProtocolError("Invalid control response"))
        elif ft == FRAME_OPEN_OK:
            entry = self.streams.get(sid)
            if entry and not entry.open_future.done():
                entry.open_future.set_result((True, ""))
        elif ft == FRAME_OPEN_ERR:
            reason = frame.payload.decode("utf-8", "replace") if frame.payload else "无法连接手机本地 ADB"
            self.bridge.last_error = reason
            now = time.time()
            if now - self.bridge._last_open_err_log_at >= 10.0:
                self.bridge._last_open_err_log_at = now
                self.bridge.log(f"手机打开本地 ADB 失败 (stream #{sid}): {reason}", level="error")
            entry = self.streams.get(sid)
            if entry and not entry.open_future.done():
                entry.open_future.set_result((False, reason))
        elif ft == FRAME_DATA:
            entry = self.streams.get(sid)
            if entry and not entry.closed:
                self.bridge.bytes_from_phone += len(frame.payload)
                await entry.inbound_queue.put(frame.payload)
            else:
                await self.send_frame(Frame(FRAME_CLOSE, sid))
        elif ft == FRAME_CLOSE:
            await self.close_stream(sid, notify_peer=False)
        elif ft == FRAME_PING:
            ts_ms, client_info = parse_ping_pong(frame.payload)
            self.update_capabilities(client_info)
            if isinstance(client_info.get("rttMs"), (int, float)):
                self.rtt_ms = int(client_info["rttMs"])
            status = {
                "adbState": self.bridge.adb_state,
                "adbModel": self.bridge.adb_model,
                "activeStreams": len(self.streams),
                "pcName": self.bridge.config.pc_name,
                "localAdbPort": self.bridge.config.adb_local_port,
            }
            await self.send_frame(make_pong_frame(ts_ms, status))
        elif ft == FRAME_PONG:
            ts_ms, _ = parse_ping_pong(frame.payload)
            now_ms = int(time.time() * 1000)
            self.rtt_ms = max(0, now_ms - ts_ms)


def pairing_qr(code: str) -> str | None:
    """Return a local SVG data URL. A missing optional encoder never disables manual pairing."""
    try:
        import qrcode
        from qrcode.image.svg import SvgPathImage
        from qrcode.exceptions import DataOverflowError
    except ImportError:
        return None
    try:
        image = qrcode.make(code, image_factory=SvgPathImage, border=4, box_size=6)
        data = io.BytesIO()
        image.save(data)
        # Keep edges square even when the dashboard scales a dense multi-host code.
        svg = data.getvalue().replace(b"<svg ", b'<svg shape-rendering="crispEdges" ', 1)
        return "data:image/svg+xml;base64," + base64.b64encode(svg).decode("ascii")
    except (ValueError, OverflowError, DataOverflowError):
        return None


class BridgeServer:
    def __init__(self, config: BridgeConfig, enable_adb_auto: bool = True) -> None:
        self.config = config
        self.enable_adb_auto = enable_adb_auto
        self.csrf_token = secrets.token_urlsafe(24)
        self._device_lock = asyncio.Lock()
        self._last_auto_unlock = float("-inf")
        self._auto_task: asyncio.Task | None = None
        self.adb_exe = find_adb_executable() if enable_adb_auto else None
        self.ssl_ctx: ssl.SSLContext = build_server_ssl_context(config)

        self.active_session: PhoneTunnelSession | None = None
        self.bytes_from_phone = 0
        self.bytes_to_phone = 0
        self.total_streams = 0
        self.adb_state = "disconnected"
        self.adb_model = ""
        self._adb_retry_failures = 0
        self._adb_next_retry_at = 0.0
        self.last_error: str | None = None
        self._last_open_err_log_at: float = 0.0
        self.events: collections.deque[dict[str, str]] = collections.deque(maxlen=60)

        self._tunnel_server: asyncio.AbstractServer | None = None
        self._adb_server: asyncio.AbstractServer | None = None
        self._web_server: asyncio.AbstractServer | None = None
        self._adb_poll_task: asyncio.Task[None] | None = None

    def log(self, message: str, level: str = "info") -> None:
        ts = datetime.datetime.now().strftime("%H:%M:%S")
        self.events.append({"time": ts, "level": level, "message": message})
        print(f"[{ts}] [{level.upper()}] {message}", flush=True)

    async def start(self) -> None:
        self._tunnel_server = await asyncio.start_server(
            self._handle_tunnel_client,
            host=self.config.tunnel_host,
            port=self.config.tunnel_port,
            ssl=self.ssl_ctx,
        )
        self._adb_server = await asyncio.start_server(
            self._handle_local_adb_client,
            host="127.0.0.1",
            port=self.config.adb_local_port,
        )
        if self.config.web_port > 0:
            self._web_server = await asyncio.start_server(
                self._handle_web_client,
                host="127.0.0.1",
                port=self.config.web_port,
            )
        if self.enable_adb_auto:
            self._adb_poll_task = asyncio.create_task(self._adb_monitor_loop())

        self.log(
            f"桥接服务已启动 · TLS 隧道 {self.config.tunnel_host}:{self.config.tunnel_port} · "
            f"本地 ADB 127.0.0.1:{self.config.adb_local_port}",
            level="ok",
        )
        if self.config.web_port > 0:
            self.log(f"状态面板已就绪: http://127.0.0.1:{self.config.web_port}", level="ok")

    async def stop(self) -> None:
        if self._adb_poll_task:
            self._adb_poll_task.cancel()
            try:
                await self._adb_poll_task
            except asyncio.CancelledError:
                pass
        if self._auto_task and not self._auto_task.done():
            self._auto_task.cancel()
            await asyncio.gather(self._auto_task, return_exceptions=True)
        if self.active_session:
            await self.active_session.close()
            self.active_session = None
        for srv in (self._web_server, self._adb_server, self._tunnel_server):
            if srv:
                srv.close()
                await srv.wait_closed()

    def pairing_entries(self, ips: list[tuple[str, str]] | None = None) -> list[dict[str, Any]]:
        if ips is None:
            ips = discover_host_ips()
        if not ips:
            ips = [("Local", "127.0.0.1")]
        routable_ips = [ip for label, ip in ips if label != "Virtual" and ip != "127.0.0.1"]
        entries: list[dict[str, Any]] = []
        if len(routable_ips) >= 2:
            entries.append(
                {
                    "label": "多地址自动切换",
                    "host": " / ".join(routable_ips[:3]) + (" ..." if len(routable_ips) > 3 else ""),
                    "hosts": routable_ips,
                    "code": encode_pairing_code(
                        host=routable_ips[0],
                        hosts=routable_ips,
                        port=self.config.tunnel_port,
                        token=self.config.token,
                        cert_sha256=self.config.cert_sha256,
                        adb_port=5555,
                        pc_name=self.config.pc_name,
                    ),
                }
            )
        for label, ip in ips:
            fallback_hosts = [ip, *[other for other in routable_ips if other != ip]] if label != "Virtual" else [ip]
            entries.append(
                {
                    "label": label,
                    "host": ip,
                    "hosts": fallback_hosts,
                    "code": encode_pairing_code(
                        host=ip,
                        hosts=fallback_hosts,
                        port=self.config.tunnel_port,
                        token=self.config.token,
                        cert_sha256=self.config.cert_sha256,
                        adb_port=5555,
                        pc_name=self.config.pc_name,
                    ),
                }
            )
        return entries

    def status_snapshot(self, ips: list[tuple[str, str]] | None = None) -> dict[str, Any]:
        sess = self.active_session if (self.active_session and not self.active_session.closed) else None
        now = time.time()
        return {
            "serverVersion": SERVER_VERSION,
            "pcName": self.config.pc_name,
            "tunnelHost": self.config.tunnel_host,
            "tunnelPort": self.config.tunnel_port,
            "adbLocalPort": self.config.adb_local_port,
            "webPort": self.config.web_port,
            "certSha256": self.config.cert_sha256,
            "connected": sess is not None,
            "unlockConfigured": sess.unlock_configured if sess else False,
            "allowRemoteUnlock": sess.allow_remote_unlock if sess else False,
            "autoUnlockOnConnect": sess.auto_unlock_on_connect if sess else False,
            "unlockMode": sess.unlock_mode if sess else "disabled",
            "phoneDevice": sess.device if sess else None,
            "phoneRemoteAddr": sess.remote_addr if sess else None,
            "phoneAdbPort": sess.phone_adb_port if sess else None,
            "uptimeSec": int(now - sess.connected_at) if sess else 0,
            "rttMs": sess.rtt_ms if sess else None,
            "activeStreams": len(sess.streams) if sess else 0,
            "totalStreams": self.total_streams,
            "bytesFromPhone": self.bytes_from_phone,
            "bytesToPhone": self.bytes_to_phone,
            "adbState": self.adb_state,
            "adbModel": self.adb_model,
            "lastError": self.last_error,
            "events": list(self.events),
        }

    async def _handle_tunnel_client(
        self,
        reader: asyncio.StreamReader,
        writer: asyncio.StreamWriter,
    ) -> None:
        peer = writer.get_extra_info("peername")
        remote_addr = f"{peer[0]}:{peer[1]}" if isinstance(peer, tuple) and len(peer) >= 2 else str(peer)
        try:
            hello = await asyncio.wait_for(read_frame(reader), timeout=10.0)
            if hello is None or hello.frame_type != FRAME_HELLO:
                self.log(f"拒绝无效握手（来自 {remote_addr}）", level="error")
                writer.close()
                await writer.wait_closed()
                return
            info = hello.json_payload()
            token = str(info.get("token", ""))
            device = str(info.get("device", "Android")).strip()[:64] or "Android"
            phone_adb_port = int(info.get("adbPort", 5555))
            if not hmac.compare_digest(token.encode("utf-8"), self.config.token.encode("utf-8")):
                err_msg = "令牌不匹配，请从电脑端面板重新复制配对码"
                self.last_error = f"鉴权拒绝 ({remote_addr}): {err_msg}"
                self.log(self.last_error, level="error")
                writer.write(make_json_frame(FRAME_HELLO_ERR, {"code": "AUTH_FAILED", "message": err_msg}).encode())
                await writer.drain()
                writer.close()
                await writer.wait_closed()
                return

            session = PhoneTunnelSession(self, reader, writer, remote_addr, device, phone_adb_port)
            session.update_capabilities(info)
            old = self.active_session
            self.active_session = session
            self.adb_state = "disconnected"
            self.adb_model = ""
            self._adb_retry_failures = 0
            self._adb_next_retry_at = 0.0
            # Queue HELLO_OK before yielding to a control request or a local ADB client.
            self.last_error = None
            await session.send_frame(
                make_json_frame(
                    FRAME_HELLO_OK,
                    {
                        "v": PROTOCOL_VERSION,
                        "pcName": self.config.pc_name,
                        "localAdbPort": self.config.adb_local_port,
                        "serverVersion": SERVER_VERSION,
                    },
                )
            )
            if old and not old.closed:
                self.log(f"新会话接管隧道，关闭旧连接 ({old.remote_addr})")
                await old.close()
            self.log(f"手机已连接: {device} ({remote_addr}) → 本地暴露 127.0.0.1:{self.config.adb_local_port}", level="ok")
            if self.enable_adb_auto:
                asyncio.create_task(self.trigger_adb_connect(reconnect=True))

            await session.read_loop()
            if self.active_session is session:
                self.active_session = None
                self.adb_state = "disconnected"
                self.adb_model = ""
                self._adb_retry_failures = 0
                self._adb_next_retry_at = 0.0
                self.log(f"手机隧道已断开: {device} ({remote_addr})", level="error")
                if self.enable_adb_auto and self.adb_exe:
                    asyncio.create_task(self._disconnect_stale_adb())
        except Exception as exc:
            self.last_error = str(exc)
            self.log(f"隧道会话异常 ({remote_addr}): {exc}", level="error")
            try:
                writer.close()
                await writer.wait_closed()
            except Exception:
                pass

    async def _handle_local_adb_client(
        self,
        local_reader: asyncio.StreamReader,
        local_writer: asyncio.StreamWriter,
    ) -> None:
        session = self.active_session
        if session is None or session.closed:
            local_writer.close()
            await local_writer.wait_closed()
            return

        self.total_streams += 1
        entry: StreamEntry | None = None
        try:
            entry = await session.open_stream(timeout=8.0)
            stream_id = entry.stream_id

            async def local_to_tunnel() -> None:
                while not session.closed and not entry.closed:
                    chunk = await local_reader.read(min(32768, MAX_PAYLOAD_LEN))
                    if not chunk:
                        break
                    self.bytes_to_phone += len(chunk)
                    await session.send_frame(Frame(FRAME_DATA, stream_id, chunk))

            async def tunnel_to_local() -> None:
                while True:
                    chunk = await entry.inbound_queue.get()
                    if chunk is None:
                        break
                    local_writer.write(chunk)
                    await local_writer.drain()

            t1 = asyncio.create_task(local_to_tunnel())
            t2 = asyncio.create_task(tunnel_to_local())
            done, pending = await asyncio.wait({t1, t2}, return_when=asyncio.FIRST_COMPLETED)
            for task in pending:
                task.cancel()
                try:
                    await task
                except (asyncio.CancelledError, Exception):
                    pass
            for task in done:
                try:
                    task.result()
                except Exception:
                    pass
        except Exception:
            pass
        finally:
            if entry is not None:
                await session.close_stream(entry.stream_id, notify_peer=True)
            try:
                local_writer.close()
                await local_writer.wait_closed()
            except Exception:
                pass

    async def _run_adb(self, *args: str, timeout: float = 8.0) -> str:
        if not self.adb_exe:
            raise OSError("ADB unavailable")
        proc = await asyncio.create_subprocess_exec(
            self.adb_exe,
            *args,
            stdout=asyncio.subprocess.PIPE,
            stderr=asyncio.subprocess.STDOUT,
        )
        try:
            out, _ = await asyncio.wait_for(proc.communicate(), timeout=timeout)
            if proc.returncode and "shell" in args:
                raise OSError("ADB shell failed")
            return out.decode("utf-8", "replace").strip()
        except (asyncio.TimeoutError, asyncio.CancelledError) as exc:
            if proc.returncode is None:
                proc.kill()
            await proc.wait()
            if isinstance(exc, asyncio.TimeoutError) and "shell" not in args:
                return "timeout"
            raise

    async def _disconnect_stale_adb(self) -> None:
        if not self.adb_exe:
            return
        target = f"127.0.0.1:{self.config.adb_local_port}"
        try:
            await self._run_adb("disconnect", target, timeout=4.0)
        except Exception:
            pass

    def _adb_backoff_delay(self, failures: int) -> float:
        return min(30.0, 5.0 * (2 ** max(0, min(failures - 1, 3))))

    async def trigger_adb_connect(self, reconnect: bool = False) -> str:
        if not self.adb_exe:
            return "未找到 adb 可执行文件"
        target = f"127.0.0.1:{self.config.adb_local_port}"
        session = self.active_session
        if reconnect:
            await self._run_adb("disconnect", target, timeout=4.0)
        out = await self._run_adb("connect", target, timeout=8.0)
        await self._refresh_adb_state()
        if self.adb_state == "device":
            self._adb_retry_failures = 0
            self._adb_next_retry_at = 0.0
        else:
            self._adb_retry_failures += 1
            self._adb_next_retry_at = time.monotonic() + self._adb_backoff_delay(self._adb_retry_failures)
        self._maybe_auto_unlock(session)
        if out:
            level = "ok" if "connected to" in out.lower() else "info"
            self.log(f"adb connect {target}: {out}", level=level)
        return out

    async def _refresh_adb_state(self) -> None:
        if not self.adb_exe:
            return
        target = f"127.0.0.1:{self.config.adb_local_port}"
        out = await self._run_adb("devices", "-l", timeout=5.0)
        state = "disconnected"
        model = ""
        for line in out.splitlines()[1:]:
            parts = line.strip().split()
            if len(parts) >= 2 and parts[0] == target:
                state = parts[1]
                for p in parts[2:]:
                    if p.startswith("model:"):
                        model = p.split(":", 1)[1]
                break
        self.adb_state = state
        self.adb_model = model

    async def _adb_monitor_loop(self) -> None:
        last_session: PhoneTunnelSession | None = None
        while True:
            try:
                await asyncio.sleep(5.0)
                session = self.active_session
                if session is not last_session:
                    last_session = session
                    self._adb_retry_failures = 0
                    self._adb_next_retry_at = 0.0
                await self._refresh_adb_state()
                if self.adb_state == "device":
                    self._adb_retry_failures = 0
                    self._adb_next_retry_at = 0.0
                # adb connect may return before the transport changes to 'device'.
                self._maybe_auto_unlock(session)
                if (
                    self.active_session is not None
                    and not self.active_session.closed
                    and self.adb_state in ("disconnected", "offline")
                    and time.monotonic() >= self._adb_next_retry_at
                ):
                    await self.trigger_adb_connect(reconnect=(self.adb_state == "offline"))
            except asyncio.CancelledError:
                raise
            except Exception:
                pass

    def _maybe_auto_unlock(self, session: PhoneTunnelSession | None) -> None:
        if (not session or session is not self.active_session or session.closed
                or self.adb_state != "device" or session.auto_unlock_attempted):
            return
        # Decide once at ADB readiness. Polling must never retry a failure or a skipped reconnect.
        session.auto_unlock_attempted = True
        if not (session.auto_unlock_on_connect and session.allow_remote_unlock
                and session.unlock_configured and session.unlock_mode == "adb_forward"):
            return
        now = time.monotonic()
        if now - self._last_auto_unlock < 15 or (self._auto_task and not self._auto_task.done()):
            return
        self._last_auto_unlock = now

        async def run() -> None:
            if self.active_session is session and not session.closed:
                await self.unlock_device(trigger="auto")

        self._auto_task = asyncio.create_task(run())

    async def unlock_device(self, trigger: str = "manual") -> dict:
        return await self._device_action("unlock", trigger)

    async def lock_device(self) -> dict:
        return await self._device_action("lock", "manual")

    async def _device_action(self, action: str, trigger: str) -> dict:
        session = self.active_session
        async with self._device_lock:
            if not session or session.closed or self.active_session is not session:
                return {"ok": False, "code": "NO_TUNNEL", "message": "手机隧道未连接"}
            if not session.supports_controls:
                return {"ok": False, "code": "UNSUPPORTED", "message": "请更新手机插件及 Root 守护"}
            tls = session.writer.get_extra_info("ssl_object")
            if tls is None or tls.version() != "TLSv1.3":
                return {"ok": False, "code": "TLS_REQUIRED", "message": "设备控制需要 TLS 1.3"}
            if trigger == "auto" and not (session.auto_unlock_on_connect and session.allow_remote_unlock
                                          and session.unlock_configured and session.unlock_mode == "adb_forward"):
                return {"ok": False, "code": "AUTO_CANCELLED", "message": "已取消自动解锁"}
            try:
                response = await session.send_control({"action": action})
                mode = response.get("mode")
                if response.get("ok") is True and mode == "adb_forward":
                    if action == "unlock" and session.unlock_mode != mode:
                        raise ProtocolError("Unexpected unlock mode")
                    result = await self._forward_action(session, action, response)
                else:
                    # Never relay a malformed response that mixes private and public fields.
                    if ("credential" in response or "unlockCredential" in response
                            or not isinstance(response.get("ok"), bool)
                            or (response["ok"] and mode != "root_local")):
                        raise ProtocolError("Invalid control result")
                    result = {k: response[k] for k in ("ok", "mode", "state", "code", "message")
                              if isinstance(response.get(k), (bool, str))}
            except asyncio.TimeoutError:
                result = {"ok": False, "code": "CONTROL_TIMEOUT", "message": "设备操作超时，已停止尝试"}
            except Exception:
                # Subprocess exceptions and tunnel payloads may contain private arguments.
                result = {"ok": False, "code": "CONTROL_FAILED", "message": "设备操作失败，请检查隧道和 ADB 状态"}
            label = "锁屏" if action == "lock" else ("自动解锁" if trigger == "auto" else "手动解锁")
            ok = result.get("ok") is True
            self.log(label + ("成功" if ok else "失败"), level="ok" if ok else "error")
            return result

    async def _forward_action(self, session: PhoneTunnelSession, action: str, response: dict) -> dict:
        target = f"127.0.0.1:{self.config.adb_local_port}"

        async def shell(command: str) -> str:
            if self.active_session is not session or session.closed or not session.allow_remote_unlock:
                raise ConnectionError("Phone session changed")
            return await self._run_adb("-s", target, "shell", command)

        async def locked() -> bool:
            fields = KEYGUARD_FIELD.findall(await shell(KEYGUARD_COMMAND))
            if not fields:
                raise OSError("Unknown keyguard state")
            return "true" in fields

        success = {"ok": True, "mode": "adb_forward"}
        if action == "lock":
            await shell("input keyevent KEYCODE_SLEEP")
            return {**success, "state": "locked", "message": "已熄屏锁屏"}

        credential = response.pop("credential", None)
        try:
            if not isinstance(credential, str) or not re.fullmatch(r"[ -~]{1,64}", credential):
                return {"ok": False, "code": "INVALID_CREDENTIAL", "message": "手机端锁屏密码格式无效"}
            was_locked = await locked()
            await shell("input keyevent KEYCODE_WAKEUP")
            if not was_locked:
                return {**success, "state": "already_unlocked", "message": "设备已处于解锁状态"}
            await asyncio.sleep(0.4)
            size = re.search(r"(\d+)x(\d+)", await shell("wm size"))
            w, h = map(int, size.groups()) if size else (1080, 1920)
            await shell(f"input swipe {w // 2} {int(h * 0.82)} {w // 2} {int(h * 0.32)} 220")
            await asyncio.sleep(0.8)
            # Separate literal %s before Android decodes space escapes. Submit once below.
            for part in re.split(r"(?<=%)(?=s)", credential):
                await shell("input text " + shlex.quote(part.replace(" ", "%s")))
        finally:
            credential = part = None
        await asyncio.sleep(0.3)
        await shell("input keyevent KEYCODE_ENTER")
        await asyncio.sleep(1.2)
        if await locked():
            return {"ok": False, "code": "UNLOCK_FAILED", "state": "locked",
                    "message": "解锁未成功，已停止重试以避免触发锁屏冷却"}
        return {**success, "state": "unlocked", "message": "已通过 ADB 转发解锁"}

    def _post_allowed(self, headers: dict[str, str], peer: tuple) -> bool:
        if not peer or peer[0] != "127.0.0.1":
            return False
        site = headers.get("sec-fetch-site")
        origin = headers.get("origin")
        if site is None and origin is None:
            return True
        if site is not None and site not in ("same-origin", "none"):
            return False
        port = self.config.web_port
        if origin is not None and origin not in (f"http://127.0.0.1:{port}", f"http://localhost:{port}"):
            return False
        return hmac.compare_digest(headers.get("x-bridge-csrf", "").encode(), self.csrf_token.encode())

    async def _handle_web_client(
        self,
        reader: asyncio.StreamReader,
        writer: asyncio.StreamWriter,
    ) -> None:
        try:
            raw = await asyncio.wait_for(reader.readuntil(b"\r\n\r\n"), timeout=5.0)
            first, *lines = raw[:-4].decode("iso-8859-1").split("\r\n")
            method, target, _ = first.split()
            path = target.split("?", 1)[0]
            headers: dict[str, str] = {}
            for line in lines:
                key, sep, value = line.partition(":")
                key = key.lower()
                if not sep or not key or key != key.strip() or key in headers:
                    await self._send_http(writer, "400 Bad Request", "text/plain", b"Invalid header")
                    return
                headers[key] = value.strip()

            if method == "POST" and not self._post_allowed(headers, writer.get_extra_info("peername")):
                await self._send_http(writer, "403 Forbidden", "text/plain", b"Forbidden")
                return
            if method == "GET" and path == "/":
                page = DASHBOARD_HTML.replace("__BRIDGE_CSRF__", self.csrf_token)
                await self._send_http(writer, "200 OK", "text/html; charset=utf-8", page.encode("utf-8"))
                return
            if method == "GET" and path == "/api/status":
                result = self.status_snapshot()
            elif method == "POST" and path == "/api/pairing":
                if not hmac.compare_digest(headers.get("x-bridge-csrf", "").encode(), self.csrf_token.encode()):
                    await self._send_http(writer, "403 Forbidden", "text/plain", b"Forbidden")
                    return
                entries = self.pairing_entries(await asyncio.to_thread(discover_host_ips))
                qr = await asyncio.to_thread(pairing_qr, entries[0]["code"]) if entries else None
                result = {"pairingCodes": entries, "qr": qr}
            elif method == "POST" and path == "/api/adb/reconnect":
                result = {"ok": True, "message": await self.trigger_adb_connect(reconnect=True)}
            elif method == "POST" and path == "/api/token/rotate":
                rotate_token(self.config)
                if self.active_session and not self.active_session.closed:
                    await self.active_session.close()
                    self.active_session = None
                self.log("配对令牌已重置，请重新配对手机", level="info")
                result = {"ok": True}
            elif method == "POST" and path == "/api/device/unlock":
                result = await self.unlock_device()
            elif method == "POST" and path == "/api/device/lock":
                result = await self.lock_device()
            else:
                await self._send_http(writer, "404 Not Found", "text/plain; charset=utf-8", b"Not Found")
                return
            body = json.dumps(result, ensure_ascii=False).encode("utf-8")
            await self._send_http(writer, "200 OK", "application/json; charset=utf-8", body)
        except Exception:
            pass
        finally:
            try:
                writer.close()
                await writer.wait_closed()
            except Exception:
                pass

    @staticmethod
    async def _send_http(
        writer: asyncio.StreamWriter,
        status: str,
        content_type: str,
        body: bytes,
    ) -> None:
        header = (
            f"HTTP/1.1 {status}\r\n"
            f"Content-Type: {content_type}\r\n"
            f"Content-Length: {len(body)}\r\n"
            f"Cache-Control: no-store\r\n"
            f"Connection: close\r\n\r\n"
        ).encode("ascii")
        writer.write(header + body)
        await writer.drain()


def print_banner(server: BridgeServer, show_pairing_code: bool = False) -> None:
    print("=" * 72)
    print(f"  Theta PC Bridge v{SERVER_VERSION}  ({server.config.pc_name})")
    print(f"  TLS 隧道监听 : {server.config.tunnel_host}:{server.config.tunnel_port}")
    print(f"  本地 ADB 端口: 127.0.0.1:{server.config.adb_local_port}")
    if server.config.web_port > 0:
        print(f"  状态面板地址 : http://127.0.0.1:{server.config.web_port}")
    print(f"  证书 SHA-256 : {server.config.cert_sha256}")
    print("-" * 72)
    if show_pairing_code:
        print("  手机 Theta → 扩展 → 电脑桥接 → 粘贴以下任意一条配对码：")
        for item in server.pairing_entries():
            print(f"  [{item['label']} {item['host']}]")
            print(f"    {item['code']}")
    elif server.config.web_port > 0:
        print("  在本机面板点击「显示二维码」，用 Theta → 电脑桥接 → 扫码连接。")
    else:
        print("  使用 --show-pairing-code 可在可信终端输出配对码。")
    print("=" * 72, flush=True)


async def run_cli(args: argparse.Namespace) -> None:
    state_dir = Path(args.state_dir).resolve()
    config = load_or_create_config(
        state_dir=state_dir,
        tunnel_host=args.tunnel_host,
        tunnel_port=args.tunnel_port,
        adb_local_port=args.adb_port,
        web_port=args.web_port,
    )
    if args.rotate_token:
        rotate_token(config)
    server = BridgeServer(config=config, enable_adb_auto=not args.no_adb)
    await server.start()
    print_banner(server, args.show_pairing_code)
    try:
        while True:
            await asyncio.sleep(3600)
    except (KeyboardInterrupt, asyncio.CancelledError):
        pass
    finally:
        await server.stop()


def main(argv: list[str] | None = None) -> None:
    default_state = Path(__file__).resolve().parent / ".state"
    parser = argparse.ArgumentParser(description="Theta PC Bridge encrypted reverse ADB server")
    parser.add_argument("--tunnel-host", default="0.0.0.0", help="Bind address for TLS tunnel (default: 0.0.0.0)")
    parser.add_argument("--tunnel-port", type=int, default=18584, help="TLS tunnel port (default: 18584)")
    parser.add_argument("--adb-port", type=int, default=18583, help="Local ADB port on 127.0.0.1 (default: 18583)")
    parser.add_argument("--web-port", type=int, default=18585, help="Local status web dashboard port (default: 18585)")
    parser.add_argument("--state-dir", default=str(default_state), help="Directory for cert/key/token")
    parser.add_argument("--show-pairing-code", action="store_true", help="Print private pairing codes to this terminal")
    parser.add_argument("--rotate-token", action="store_true", help="Generate a fresh pairing token before starting")
    parser.add_argument("--no-adb", action="store_true", help="Disable automatic adb connect polling")
    args = parser.parse_args(argv)
    try:
        asyncio.run(run_cli(args))
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
