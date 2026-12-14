"""
Binary framing protocol for Theta PC Bridge encrypted reverse ADB tunnel.

Wire format (big-endian):
    [1 byte: frame_type][4 bytes: stream_id (uint32)][4 bytes: payload_len (uint32)][payload]

Max payload length per frame: 65536 bytes (64 KiB).
"""
from __future__ import annotations

import asyncio
import json
import struct
from dataclasses import dataclass
from typing import Any

HEADER_STRUCT = struct.Struct("!BII")
HEADER_SIZE = HEADER_STRUCT.size  # 9 bytes
MAX_PAYLOAD_LEN = 65536
PROTOCOL_VERSION = 1

# Frame types
FRAME_HELLO = 0x01       # client -> server: JSON {v, token, device, adbPort, ...capabilities}
FRAME_HELLO_OK = 0x02    # server -> client: JSON {v, pcName, localAdbPort, serverVersion}
FRAME_HELLO_ERR = 0x03   # server -> client: JSON {code, message}
FRAME_OPEN = 0x04        # server -> client: stream_id -> connect to phone 127.0.0.1:<adbPort>
FRAME_OPEN_OK = 0x05     # client -> server: stream_id -> local ADB socket connected
FRAME_OPEN_ERR = 0x06    # client -> server: stream_id -> UTF-8 error message
FRAME_DATA = 0x07        # bidirectional:    stream_id -> raw TCP bytes
FRAME_CLOSE = 0x08       # bidirectional:    stream_id -> clean EOF / teardown
FRAME_PING = 0x09        # bidirectional:    stream_id=0 -> 8-byte int64 timestamp_ms + optional UTF-8 JSON status
FRAME_PONG = 0x0A        # bidirectional:    stream_id=0 -> 8-byte int64 timestamp_ms + optional UTF-8 JSON status
FRAME_CTRL_REQ = 0x0B    # server -> client: stream_id=request ID, JSON {action}
FRAME_CTRL_RES = 0x0C    # client -> server: matching request ID, JSON result


class ProtocolError(Exception):
    """Raised when a malformed or oversized frame is received."""


@dataclass(frozen=True)
class Frame:
    frame_type: int
    stream_id: int
    payload: bytes = b""

    def encode(self) -> bytes:
        if len(self.payload) > MAX_PAYLOAD_LEN:
            raise ProtocolError(f"Frame payload too large: {len(self.payload)} > {MAX_PAYLOAD_LEN}")
        return HEADER_STRUCT.pack(self.frame_type, self.stream_id, len(self.payload)) + self.payload

    def json_payload(self) -> dict[str, Any]:
        if not self.payload:
            return {}
        obj = json.loads(self.payload.decode("utf-8"))
        if not isinstance(obj, dict):
            raise ProtocolError("Expected JSON object payload")
        return obj


def make_json_frame(frame_type: int, data: dict[str, Any], stream_id: int = 0) -> Frame:
    raw = json.dumps(data, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
    return Frame(frame_type=frame_type, stream_id=stream_id, payload=raw)


def _heartbeat_payload(timestamp_ms: int, status: dict[str, Any] | None) -> bytes:
    body = struct.pack("!q", timestamp_ms)
    if status is not None:
        body += json.dumps(status, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
    return body


def make_ping_frame(timestamp_ms: int, status: dict[str, Any] | None = None) -> Frame:
    return Frame(FRAME_PING, 0, _heartbeat_payload(timestamp_ms, status))


def make_pong_frame(timestamp_ms: int, status: dict[str, Any] | None = None) -> Frame:
    return Frame(FRAME_PONG, 0, _heartbeat_payload(timestamp_ms, status))


def parse_ping_pong(payload: bytes) -> tuple[int, dict[str, Any]]:
    if len(payload) < 8:
        raise ProtocolError("PING/PONG payload shorter than 8 bytes")
    (ts_ms,) = struct.unpack("!q", payload[:8])
    extra: dict[str, Any] = {}
    if len(payload) > 8:
        decoded = json.loads(payload[8:].decode("utf-8"))
        if isinstance(decoded, dict):
            extra = decoded
    return ts_ms, extra


async def read_frame(reader: asyncio.StreamReader) -> Frame | None:
    """Read one framed packet from an asyncio StreamReader. Returns None on clean EOF."""
    try:
        header = await reader.readexactly(HEADER_SIZE)
    except asyncio.IncompleteReadError as exc:
        if not exc.partial:
            return None
        raise ProtocolError(f"Truncated frame header ({len(exc.partial)} bytes)") from exc
    frame_type, stream_id, length = HEADER_STRUCT.unpack(header)
    if length > MAX_PAYLOAD_LEN:
        raise ProtocolError(f"Oversized frame payload: {length} > {MAX_PAYLOAD_LEN}")
    if length == 0:
        return Frame(frame_type=frame_type, stream_id=stream_id, payload=b"")
    try:
        payload = await reader.readexactly(length)
    except asyncio.IncompleteReadError as exc:
        raise ProtocolError(
            f"Truncated frame payload ({len(exc.partial)}/{length} bytes)"
        ) from exc
    return Frame(frame_type=frame_type, stream_id=stream_id, payload=payload)
