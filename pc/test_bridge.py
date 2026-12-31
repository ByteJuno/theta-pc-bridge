"""End-to-end tests for Theta PC Bridge server, TLS pinning, auth, multiplexing, and web status API."""
from __future__ import annotations

import asyncio
import hashlib
import importlib.util
import io
import json
import os
import secrets
import shlex
import ssl
import tempfile
import time
import unittest
from contextlib import redirect_stderr, redirect_stdout
from pathlib import Path
from unittest.mock import AsyncMock, patch

from bridge_server import BridgeServer, print_banner, pairing_qr
from config import decode_pairing_code, encode_pairing_code, load_or_create_config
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
    Frame,
    make_json_frame,
    make_ping_frame,
    parse_ping_pong,
    read_frame,
)


def _client_ssl_unverified() -> ssl.SSLContext:
    ctx = ssl.create_default_context()
    ctx.check_hostname = False
    ctx.verify_mode = ssl.CERT_NONE
    return ctx


class BridgeServerTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self) -> None:
        discovery = patch("bridge_server.discover_host_ips", return_value=[("Local", "127.0.0.1")])
        discovery.start()
        self.addCleanup(discovery.stop)
        self._tmp = tempfile.TemporaryDirectory()
        self.state_dir = Path(self._tmp.name)
        self.tunnel_port = 28584
        self.adb_port = 28583
        self.web_port = 28585
        self.config = load_or_create_config(
            state_dir=self.state_dir,
            tunnel_host="127.0.0.1",
            tunnel_port=self.tunnel_port,
            adb_local_port=self.adb_port,
            web_port=self.web_port,
        )
        self.server = BridgeServer(self.config, enable_adb_auto=False)
        await self.server.start()

    async def asyncTearDown(self) -> None:
        await self.server.stop()
        self._tmp.cleanup()

    async def _phone(self, mode="root_local", *, auto=False, configured=True, allowed=True):
        reader, writer = await asyncio.open_connection(
            "127.0.0.1", self.tunnel_port, ssl=_client_ssl_unverified()
        )
        self.addAsyncCleanup(writer.wait_closed)
        self.addCleanup(writer.close)
        self.assertEqual(writer.get_extra_info("ssl_object").version(), "TLSv1.3")
        info = {"v": 1, "token": self.config.token, "device": "Test phone"}
        if mode is not None:
            info.update(unlockMode=mode, unlockConfigured=configured,
                        allowRemoteUnlock=allowed, autoUnlockOnConnect=auto)
        writer.write(make_json_frame(FRAME_HELLO, info).encode())
        await writer.drain()
        self.assertEqual((await read_frame(reader)).frame_type, FRAME_HELLO_OK)
        return reader, writer

    async def _http(self, path, method="GET", headers=None):
        reader, writer = await asyncio.open_connection("127.0.0.1", self.web_port)
        try:
            request = f"{method} {path} HTTP/1.1\r\nHost: 127.0.0.1:{self.web_port}\r\n"
            request += "".join(f"{k}: {v}\r\n" for k, v in (headers or {}).items())
            writer.write((request + "\r\n").encode())
            await writer.drain()
            raw = await asyncio.wait_for(reader.read(), 5)
            head, body = raw.split(b"\r\n\r\n", 1)
            self.assertNotIn(b"access-control-allow-origin", head.lower())
            return int(head.split()[1]), body.decode()
        finally:
            writer.close()
            await writer.wait_closed()

    async def _action(self, phone, action, reply):
        reader, writer = phone
        request = asyncio.create_task(self._http("/api/device/" + action, "POST", {"X-Bridge-Client": "phone.py"}))
        frame = await asyncio.wait_for(read_frame(reader), 3)
        self.assertEqual(frame.frame_type, FRAME_CTRL_REQ)
        self.assertGreater(frame.stream_id, 0)
        self.assertEqual(frame.json_payload(), {"action": action})
        writer.write(make_json_frame(FRAME_CTRL_RES, reply, frame.stream_id).encode())
        await writer.drain()
        status, body = await request
        self.assertEqual(status, 200)
        result = json.loads(body)
        self.assertNotIn("credential", result)
        return result

    async def test_banner_hides_codes_and_oversized_payload_allows_manual_fallback(self):
        output = io.StringIO()
        with redirect_stdout(output):
            print_banner(self.server)
        self.assertNotIn("TBRIDGE1:", output.getvalue())
        self.assertIsNone(pairing_qr("x" * 5000))

    async def test_pairing_qr_is_local_explicit_and_uses_existing_multi_address_code(self):
        self.assertNotIn("pairingCodes", json.loads((await self._http("/api/status"))[1]))
        self.assertEqual((await self._http("/api/pairing", "POST", {}))[0], 403)
        with patch("bridge_server.discover_host_ips", return_value=[("LAN", "192.168.1.2"), ("VPN", "100.64.0.2")]):
            status, text = await self._http("/api/pairing", "POST", {"X-Bridge-CSRF": self.server.csrf_token})
        self.assertEqual(status, 200)
        data = json.loads(text)
        self.assertTrue(data["qr"].startswith("data:image/svg+xml;base64,"))
        self.assertEqual(len(data["pairingCodes"][0]["hosts"]), 2)
        self.assertTrue(data["pairingCodes"][0]["code"].startswith("TBRIDGE1:"))

    async def test_browser_csrf_for_all_posts_and_loopback_cli(self):
        token = self.server.csrf_token
        origin = f"http://127.0.0.1:{self.web_port}"
        header = {"x-bridge-csrf": token}
        status, html = await self._http("/")
        self.assertEqual(status, 200)
        self.assertIn(token, html)
        self.assertIn("X-Bridge-CSRF", html)
        self.assertNotIn("__BRIDGE_CSRF__", html)
        self.assertNotIn(token, (await self._http("/api/status"))[1])
        for path in ("/api/adb/reconnect", "/api/token/rotate", "/api/device/unlock", "/api/device/lock"):
            for headers in (
                {"Origin": "https://other.invalid", **header},
                {"Origin": origin, "Sec-Fetch-Site": "cross-site", **header},
                {"Sec-Fetch-Site": "same-site", **header},
                {"Origin": origin}, {"Sec-Fetch-Site": "same-origin"},
                {"Origin": origin, "X-Bridge-CSRF": "wrong"},
            ):
                self.assertEqual((await self._http(path, "POST", headers))[0], 403)
            for headers in (
                {"Origin": origin, "Sec-Fetch-Site": "same-origin", **header},
                {"Origin": f"http://localhost:{self.web_port}", **header},
                {"Sec-Fetch-Site": "none", **header}, {"X-Bridge-Client": "phone.py"}, {},
            ):
                self.assertEqual((await self._http(path, "POST", headers))[0], 200)

    async def test_legacy_hello_and_ping_capability_updates(self):
        reader, writer = await self._phone(None)
        self.assertEqual((await self.server.unlock_device())["code"], "UNSUPPORTED")
        self.assertEqual(self.server.status_snapshot()["unlockMode"], "disabled")
        caps = dict(unlockConfigured=True, allowRemoteUnlock=True, autoUnlockOnConnect=True, unlockMode="root_local")
        writer.write(make_ping_frame(123, caps).encode())
        await writer.drain()
        self.assertEqual((await read_frame(reader)).frame_type, FRAME_PONG)
        status = json.loads((await self._http("/api/status"))[1])
        self.assertEqual({k: status[k] for k in caps}, caps)

    async def test_control_correlation_timeout_late_reply_and_disconnect(self):
        reader, writer = await self._phone()
        session = self.server.active_session
        with self.assertRaises(asyncio.TimeoutError):
            await session.send_control({"action": "lock"}, timeout=0.02)
        stale = await read_frame(reader)
        writer.write(make_json_frame(FRAME_CTRL_RES, {"ok": False}, stale.stream_id).encode())
        tasks = [asyncio.create_task(session.send_control({"action": a})) for a in ("lock", "unlock")]
        frames = [await read_frame(reader), await read_frame(reader)]
        self.assertLess(stale.stream_id, frames[0].stream_id)
        self.assertLess(frames[0].stream_id, frames[1].stream_id)
        for frame in reversed(frames):
            writer.write(make_json_frame(FRAME_CTRL_RES, frame.json_payload(), frame.stream_id).encode())
        await writer.drain()
        self.assertEqual(await asyncio.gather(*tasks), [{"action": "lock"}, {"action": "unlock"}])
        pending = asyncio.create_task(session.send_control({"action": "lock"}))
        await read_frame(reader)
        writer.close()
        with self.assertRaises(ConnectionError):
            await asyncio.wait_for(pending, 2)
        self.assertFalse(session._controls)

    async def test_root_local_roundtrip_and_serialized_controls(self):
        phone = await self._phone()
        self.server._run_adb = AsyncMock()
        for action, state in (("unlock", "unlocked"), ("lock", "locked")):
            result = dict(ok=True, mode="root_local", state=state, message="完成")
            self.assertEqual(await self._action(phone, action, result), result)
        self.server._run_adb.assert_not_called()
        session = self.server.active_session
        entered, release = asyncio.Event(), asyncio.Event()

        async def blocked_control(payload):
            entered.set()
            await release.wait()
            return dict(ok=True, mode="root_local", state="already_unlocked")

        session.send_control = AsyncMock(side_effect=blocked_control)
        first = asyncio.create_task(self.server.unlock_device())
        await entered.wait()
        second = asyncio.create_task(self.server.unlock_device())
        await asyncio.sleep(0)
        self.assertEqual(session.send_control.await_count, 1)
        release.set()
        await asyncio.gather(first, second)
        self.assertEqual(session.send_control.await_count, 2)

    async def test_adb_forward_quoted_single_attempt_and_no_leak(self):
        phone = await self._phone("adb_forward")
        marker = secrets.token_hex(8)
        credential = marker + " ' $()&;`|\\\"~"
        reply = dict(ok=True, mode="adb_forward", credential=credential)
        commands = []
        states = iter(["mShowingLockscreen=true", "isStatusBarKeyguard=false",
                       "mDreamingLockscreen=true", "mDreamingLockscreen=true"])

        async def adb(*args):
            self.assertEqual(args[:3], ("-s", f"127.0.0.1:{self.adb_port}", "shell"))
            cmd = args[3]
            commands.append(cmd)
            if cmd.startswith("dumpsys window"):
                return next(states)
            if cmd == "wm size":
                return "Physical size: 1272x2772"
            return ""

        self.server._run_adb = adb
        stdout = io.StringIO()
        with redirect_stdout(stdout), patch("bridge_server.asyncio.sleep", new_callable=AsyncMock):
            success = await self._action(phone, "unlock", reply)
            failed = await self._action(phone, "unlock", reply)
            locked = await self._action(phone, "lock", dict(ok=True, mode="adb_forward"))
        self.assertEqual(success["state"], "unlocked")
        self.assertEqual(failed["code"], "UNLOCK_FAILED")
        self.assertEqual(locked["state"], "locked")
        self.assertEqual(commands[-1], "input keyevent KEYCODE_SLEEP")
        self.assertEqual(commands.count("input keyevent KEYCODE_ENTER"), 2)
        self.assertEqual(commands.count("input swipe 636 2273 636 887 220"), 2)
        entries = [x for x in commands if x.startswith("input text ")]
        self.assertEqual(len(entries), 2)
        for cmd in entries:
            self.assertEqual(shlex.split(cmd), ["input", "text", credential.replace(" ", "%s")])
        self.assertEqual(sum(x.startswith("dumpsys window") for x in commands), 4)
        for text in (stdout.getvalue(), (await self._http("/api/status"))[1], repr(self.server.events),
                     str(success), str(failed), str(locked)):
            self.assertNotIn(marker, text)

    async def test_literal_space_escape_survives_android_decoding_with_one_submission(self):
        phone = await self._phone("adb_forward")
        secret = secrets.token_hex(5) + "%s ' %s;"
        states = iter(["mDreamingLockscreen=true", "mDreamingLockscreen=false"])
        commands = []

        async def adb(*args):
            commands.append(args[-1])
            return next(states) if args[-1].startswith("dumpsys") else ""

        self.server._run_adb = adb
        with patch("bridge_server.asyncio.sleep", new_callable=AsyncMock):
            result = await self._action(phone, "unlock", dict(ok=True, mode="adb_forward", credential=secret))
        self.assertEqual(result["state"], "unlocked")
        self.assertEqual(commands.count("input keyevent KEYCODE_ENTER"), 1)
        typed = [shlex.split(cmd)[2] for cmd in commands if cmd.startswith("input text ")]
        self.assertEqual("".join(part.replace("%s", " ") for part in typed), secret)

    async def test_malformed_result_cannot_echo_private_fields(self):
        phone = await self._phone("root_local")
        secret = secrets.token_hex(12)
        for ok in (True, False):
            result = await self._action(phone, "unlock", dict(ok=ok, mode="root_local", credential=secret, message=secret))
            self.assertFalse(result["ok"])
            self.assertNotIn(secret, repr(result) + repr(self.server.events))

    async def test_forward_skips_typing_when_unlocked_unknown_or_invalid(self):
        phone = await self._phone("adb_forward")
        reply = dict(ok=True, mode="adb_forward", credential=secrets.token_hex(10))
        adb = self.server._run_adb = AsyncMock(side_effect=["mShowingLockscreen=false", "", "", OSError(reply["credential"])])
        self.assertEqual((await self._action(phone, "unlock", reply))["state"], "already_unlocked")
        self.assertEqual(adb.await_count, 2)
        self.assertEqual(adb.await_args.args[-1], "input keyevent KEYCODE_WAKEUP")
        for _ in range(2):
            result = await self._action(phone, "unlock", reply)
            self.assertFalse(result["ok"])
            self.assertNotIn(reply["credential"], repr(result) + repr(self.server.events))
        for invalid in (None, "", "bad\n", "\x7f", "非ASCII", "x" * 65, 12):
            result = await self._action(phone, "unlock", {**reply, "credential": invalid})
            self.assertEqual(result["code"], "INVALID_CREDENTIAL")
        self.assertEqual(adb.await_count, 4)
        self.assertFalse(any("input text" in call.args[-1] for call in adb.await_args_list))

    async def test_auto_unlock_once_on_ready_and_cooldown(self):
        self.server.adb_exe = "mock"
        self.server.unlock_device = AsyncMock(return_value={"ok": False})
        self.server._run_adb = AsyncMock(return_value="")
        for mode, auto, configured, allowed in (
            ("adb_forward", False, True, True), ("root_local", True, True, True),
            ("adb_forward", True, False, True), ("adb_forward", True, True, False),
            ("adb_forward", True, True, True), ("adb_forward", True, True, True),
        ):
            await self._phone(mode, auto=auto, configured=configured, allowed=allowed)
            ready = f"List of devices attached\n127.0.0.1:{self.adb_port} device model:Test"
            self.server._run_adb.side_effect = ["", "", "", ready, "", ready]
            before = self.server.unlock_device.await_count
            await self.server.trigger_adb_connect()
            await asyncio.sleep(0)
            self.assertEqual(self.server.unlock_device.await_count, before)
            await self.server.trigger_adb_connect()
            await self.server.trigger_adb_connect()
            await asyncio.sleep(0)
            if not (mode == "adb_forward" and auto and configured and allowed):
                self.server.unlock_device.assert_not_called()
        self.server.unlock_device.assert_awaited_once_with(trigger="auto")

    async def test_phone_cli_matches_loopback_port_and_prints_state_after_refusal(self):
        phone = load_phone_module()
        await self._phone("disabled", configured=False)
        serial = f"127.0.0.1:{self.adb_port}"
        status = {"serial": serial, "locked": True}
        self.server.unlock_device = AsyncMock(return_value={"ok": False, "message": "手机端尚未设置锁屏密码"})
        stdout, stderr = io.StringIO(), io.StringIO()
        with (patch.dict(os.environ, {"THETA_BRIDGE_URL": f"http://127.0.0.1:{self.web_port}", "PHONE_PIN": ""}),
              patch.object(phone, "state", return_value=status), patch.object(phone, "sh") as shell,
              redirect_stdout(stdout), redirect_stderr(stderr)):
            self.assertFalse(await asyncio.to_thread(phone.bridge_unlock, "127.0.0.1:1"))
            self.assertEqual(await asyncio.to_thread(phone.main, ["-s", serial, "unlock"]), 0)
        self.server.unlock_device.assert_awaited_once_with()
        shell.assert_not_called()
        self.assertEqual(json.loads(stdout.getvalue()), status)
        self.assertIn("手机端尚未设置锁屏密码", stderr.getvalue())

    async def test_session_replacement_aborts_before_typing(self):
        await self._phone("adb_forward")
        original = self.server.active_session
        original.send_control = AsyncMock(return_value=dict(ok=True, mode="adb_forward", credential=secrets.token_hex(8)))
        swipe = asyncio.Event()
        resume = asyncio.Event()
        commands = []

        async def adb(*args):
            cmd = args[-1]
            commands.append(cmd)
            if cmd.startswith("input swipe"):
                swipe.set()
                await resume.wait()
            return "mDreamingLockscreen=true"

        self.server._run_adb = adb
        with patch("bridge_server.asyncio.sleep", new_callable=AsyncMock):
            task = asyncio.create_task(self.server.unlock_device())
            await asyncio.wait_for(swipe.wait(), 2)
            await self._phone("adb_forward")
            resume.set()
            self.assertFalse((await task)["ok"])
        self.assertFalse(any(command.startswith("input text") for command in commands))

    def test_pairing_code_roundtrip(self) -> None:
        code = encode_pairing_code(
            host="100.64.0.12",
            port=18584,
            token=self.config.token,
            cert_sha256=self.config.cert_sha256,
            adb_port=5555,
            pc_name="MY-PC",
        )
        decoded = decode_pairing_code(code)
        self.assertEqual(decoded["host"], "100.64.0.12")
        self.assertEqual(decoded["port"], 18584)
        self.assertEqual(decoded["token"], self.config.token)
        self.assertEqual(decoded["sha256"], self.config.cert_sha256)
        self.assertEqual(decoded["adbPort"], 5555)
        self.assertEqual(decoded["pc"], "MY-PC")

    async def test_rejects_wrong_token(self) -> None:
        reader, writer = await asyncio.open_connection(
            "127.0.0.1", self.tunnel_port, ssl=_client_ssl_unverified()
        )
        try:
            # Verify certificate SHA-256 matches config
            ssl_obj = writer.get_extra_info("ssl_object")
            der = ssl_obj.getpeercert(binary_form=True)
            self.assertEqual(hashlib.sha256(der).hexdigest().lower(), self.config.cert_sha256)

            writer.write(
                make_json_frame(
                    FRAME_HELLO,
                    {"v": 1, "token": "wrong-token", "device": "PLK110", "adbPort": 5555},
                ).encode()
            )
            await writer.drain()
            resp = await read_frame(reader)
            self.assertIsNotNone(resp)
            assert resp is not None
            self.assertEqual(resp.frame_type, FRAME_HELLO_ERR)
            self.assertEqual(resp.json_payload()["code"], "AUTH_FAILED")
        finally:
            writer.close()
            await writer.wait_closed()

    async def test_multiplexed_adb_forwarding_and_ping_and_web_status(self) -> None:
        # Start a fake phone-side ADB echo server
        async def handle_fake_adb(r: asyncio.StreamReader, w: asyncio.StreamWriter) -> None:
            try:
                while True:
                    data = await r.read(4096)
                    if not data:
                        break
                    w.write(b"ADB:" + data)
                    await w.drain()
            finally:
                w.close()
                await w.wait_closed()

        fake_adb = await asyncio.start_server(handle_fake_adb, "127.0.0.1", 0)
        fake_adb_port = fake_adb.sockets[0].getsockname()[1]

        # Simulate phone plugin client
        t_reader, t_writer = await asyncio.open_connection(
            "127.0.0.1", self.tunnel_port, ssl=_client_ssl_unverified()
        )
        t_write_lock = asyncio.Lock()
        local_streams: dict[int, tuple[asyncio.StreamWriter, asyncio.Task[None]]] = {}

        async def send_t(frame: Frame) -> None:
            async with t_write_lock:
                t_writer.write(frame.encode())
                await t_writer.drain()

        async def phone_loop() -> None:
            while True:
                frame = await read_frame(t_reader)
                if frame is None:
                    break
                if frame.frame_type == FRAME_OPEN:
                    sid = frame.stream_id
                    try:
                        lr, lw = await asyncio.open_connection("127.0.0.1", fake_adb_port)

                        async def pump(s_id: int, r: asyncio.StreamReader) -> None:
                            try:
                                while True:
                                    chunk = await r.read(4096)
                                    if not chunk:
                                        break
                                    await send_t(Frame(FRAME_DATA, s_id, chunk))
                            finally:
                                await send_t(Frame(FRAME_CLOSE, s_id))

                        task = asyncio.create_task(pump(sid, lr))
                        local_streams[sid] = (lw, task)
                        await send_t(Frame(FRAME_OPEN_OK, sid))
                    except Exception as exc:
                        await send_t(Frame(FRAME_OPEN_ERR, sid, str(exc).encode("utf-8")))
                elif frame.frame_type == FRAME_DATA:
                    pair = local_streams.get(frame.stream_id)
                    if pair:
                        pair[0].write(frame.payload)
                        await pair[0].drain()
                elif frame.frame_type == FRAME_CLOSE:
                    pair = local_streams.pop(frame.stream_id, None)
                    if pair:
                        pair[0].close()
                        pair[1].cancel()
                elif frame.frame_type == FRAME_PONG:
                    ts_ms, extra = parse_ping_pong(frame.payload)
                    pong_received.set_result((ts_ms, extra))

        pong_received: asyncio.Future[tuple[int, dict[str, object]]] = asyncio.get_running_loop().create_future()

        try:
            await send_t(
                make_json_frame(
                    FRAME_HELLO,
                    {"v": 1, "token": self.config.token, "device": "PLK110", "adbPort": fake_adb_port},
                )
            )
            ok_frame = await read_frame(t_reader)
            self.assertIsNotNone(ok_frame)
            assert ok_frame is not None
            self.assertEqual(ok_frame.frame_type, FRAME_HELLO_OK)
            self.assertEqual(ok_frame.json_payload()["localAdbPort"], self.adb_port)

            loop_task = asyncio.create_task(phone_loop())

            # Test PING/PONG with live server status
            now_ms = int(time.time() * 1000)
            await send_t(make_ping_frame(now_ms))
            ts_echo, extra = await asyncio.wait_for(pong_received, timeout=3.0)
            self.assertEqual(ts_echo, now_ms)
            self.assertEqual(extra["localAdbPort"], self.adb_port)

            # Test 2 concurrent local ADB connections multiplexed through the single TLS tunnel
            async def echo_once(msg: bytes) -> bytes:
                r, w = await asyncio.open_connection("127.0.0.1", self.adb_port)
                try:
                    w.write(msg)
                    await w.drain()
                    return await asyncio.wait_for(r.readexactly(len(msg) + 4), timeout=3.0)
                finally:
                    w.close()
                    await w.wait_closed()

            res1, res2 = await asyncio.gather(echo_once(b"hello-stream-1"), echo_once(b"hello-stream-2"))
            self.assertEqual(res1, b"ADB:hello-stream-1")
            self.assertEqual(res2, b"ADB:hello-stream-2")

            # Verify local HTTP /api/status returns live telemetry
            wr, ww = await asyncio.open_connection("127.0.0.1", self.web_port)
            ww.write(b"GET /api/status HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n")
            await ww.drain()
            raw_http = await wr.read()
            ww.close()
            await ww.wait_closed()
            _, body = raw_http.split(b"\r\n\r\n", 1)
            status = json.loads(body.decode("utf-8"))
            self.assertTrue(status["connected"])
            self.assertEqual(status["phoneDevice"], "PLK110")
            self.assertGreaterEqual(status["totalStreams"], 2)
            self.assertGreater(status["bytesFromPhone"], 0)
            self.assertGreater(status["bytesToPhone"], 0)

            loop_task.cancel()
            try:
                await loop_task
            except asyncio.CancelledError:
                pass
        finally:
            t_writer.close()
            await t_writer.wait_closed()
            fake_adb.close()
            await fake_adb.wait_closed()

    async def test_disconnect_cleans_stale_adb_and_backoff_scales(self) -> None:
        self.server.enable_adb_auto = True
        self.server.adb_exe = "fake-adb"
        calls: list[tuple[str, ...]] = []

        async def fake_run_adb(*args: str, timeout: float = 8.0) -> str:
            calls.append(args)
            if args and args[0] == "devices":
                return "List of devices attached\n"
            return "failed to connect"

        self.server._run_adb = fake_run_adb  # type: ignore[method-assign]
        phone = await self._phone("root_local")
        await asyncio.sleep(0.05)
        self.assertEqual(self.server._adb_backoff_delay(1), 5.0)
        self.assertEqual(self.server._adb_backoff_delay(2), 10.0)
        self.assertEqual(self.server._adb_backoff_delay(3), 20.0)
        self.assertEqual(self.server._adb_backoff_delay(4), 30.0)
        self.assertEqual(self.server._adb_backoff_delay(9), 30.0)

        await self.server.trigger_adb_connect(reconnect=False)
        self.assertGreaterEqual(self.server._adb_retry_failures, 1)
        self.assertGreater(self.server._adb_next_retry_at, time.monotonic())

        calls.clear()
        _, writer = phone
        writer.close()
        await writer.wait_closed()
        for _ in range(40):
            if any(c[:2] == ("disconnect", f"127.0.0.1:{self.adb_port}") for c in calls):
                break
            await asyncio.sleep(0.05)
        self.assertTrue(
            any(c[:2] == ("disconnect", f"127.0.0.1:{self.adb_port}") for c in calls),
            f"Expected stale adb disconnect on tunnel close, got {calls}",
        )

    def test_multi_host_pairing_code_and_entries(self) -> None:
        code = encode_pairing_code(
            host="100.64.0.12",
            hosts=["100.64.0.12", "192.168.1.50", "100.64.0.12"],
            port=18584,
            token=self.config.token,
            cert_sha256=self.config.cert_sha256,
            adb_port=5555,
            pc_name="MY-PC",
        )
        decoded = decode_pairing_code(code)
        self.assertEqual(decoded["host"], "100.64.0.12")
        self.assertEqual(decoded["hosts"], ["100.64.0.12", "192.168.1.50"])

        entries = self.server.pairing_entries([
            ("Tailscale", "100.64.0.12"),
            ("LAN", "10.18.129.235"),
            ("Virtual", "198.18.0.1"),
        ])
        self.assertEqual(entries[0]["label"], "多地址自动切换")
        self.assertEqual(entries[0]["hosts"], ["100.64.0.12", "10.18.129.235"])
        top_decoded = decode_pairing_code(entries[0]["code"])
        self.assertEqual(top_decoded["hosts"], ["100.64.0.12", "10.18.129.235"])
        # Individual LAN entry prioritizes LAN first while keeping Tailscale as failover.
        lan_entry = next(e for e in entries if e["label"] == "LAN")
        self.assertEqual(decode_pairing_code(lan_entry["code"])["hosts"], ["10.18.129.235", "100.64.0.12"])


def load_phone_module():
    path = Path(__file__).resolve().parents[2] / "android-lab" / "phone.py"
    spec = importlib.util.spec_from_file_location("phone", path)
    phone = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(phone)
    return phone


class PhoneCliTest(unittest.TestCase):
    def test_cli_and_environment_precede_bridge_and_quote_printable_ascii(self):
        phone = load_phone_module()
        serial = "127.0.0.1:18583"
        numeric = str(secrets.randbelow(1000000)).zfill(6)
        password = secrets.token_hex(8) + " ' \"$()&;#"
        with (patch.dict(os.environ, {"PHONE_PIN": password}), patch.object(phone, "bridge_unlock") as bridge,
              patch.object(phone, "sh", return_value="") as shell, patch.object(phone.time, "sleep"),
              patch.object(phone, "state", return_value={"serial": serial}), redirect_stdout(io.StringIO()) as output):
            phone.main(["-s", serial, "unlock", "--pin", numeric])
            phone.main(["-s", serial, "unlock"])
            with self.assertRaises(SystemExit):
                phone.unlock(serial, "invalid\n")
        bridge.assert_not_called()
        typed = [call.args[1] for call in shell.call_args_list if call.args[1].startswith("input text ")]
        self.assertEqual(typed[0], "input text " + numeric)
        self.assertEqual(shlex.split(typed[1]), ["input", "text", password.replace(" ", "%s")])
        self.assertNotIn(numeric, output.getvalue())
        self.assertNotIn(password, output.getvalue())

    def test_emulator_usb_and_unreachable_bridge_keep_wake_and_swipe(self):
        phone = load_phone_module()
        with (patch.object(phone.http.client, "HTTPConnection", side_effect=ConnectionRefusedError) as http,
              patch.dict(os.environ, {"THETA_BRIDGE_URL": "http://127.0.0.1:18585"}),
              patch.object(phone, "sh", return_value="") as shell, patch.object(phone.time, "sleep"),
              patch.object(phone, "state", return_value={}), redirect_stdout(io.StringIO())):
            for serial in ("emulator-5582", "USB-device", "127.0.0.1:18583"):
                shell.reset_mock()
                phone.unlock(serial, None)
                self.assertEqual([call.args[1] for call in shell.call_args_list],
                                 ["input keyevent KEYCODE_WAKEUP", "wm size", "input swipe 540 1574 540 614 220"])
        http.assert_called_once()

    def test_uncertain_post_does_not_fall_back_to_device_input(self):
        phone = load_phone_module()
        with (patch.object(phone.http.client, "HTTPConnection") as http,
              patch.dict(os.environ, {"THETA_BRIDGE_URL": "http://127.0.0.1:18585"}),
              patch.object(phone, "state", return_value={}), patch.object(phone, "sh") as shell,
              redirect_stdout(io.StringIO()), redirect_stderr(io.StringIO())):
            response = io.BytesIO(b'{"adbLocalPort": 18583}')
            response.status = 200
            http.return_value.getresponse.side_effect = [response, TimeoutError()]
            phone.unlock("127.0.0.1:18583", None)
            self.assertEqual(http.call_args.kwargs["timeout"], 20)
            http.return_value.request.assert_called_with(
                "POST", "/api/device/unlock", headers={"X-Bridge-Client": "phone.py"})
            shell.assert_not_called()


if __name__ == "__main__":
    unittest.main()
