"""
Identity, TLS certificate generation, pairing code encoding, and host IP discovery
for Theta PC Bridge.
"""
from __future__ import annotations

import base64
import datetime
import hashlib
import ipaddress
import json
import os
import secrets
import shutil
import socket
import ssl
import subprocess
from dataclasses import dataclass
from pathlib import Path
from typing import Any

from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.x509.oid import NameOID

PAIRING_PREFIX = "TBRIDGE1:"


@dataclass
class BridgeConfig:
    tunnel_host: str
    tunnel_port: int
    adb_local_port: int
    web_port: int
    token: str
    cert_path: Path
    key_path: Path
    cert_sha256: str
    pc_name: str
    state_dir: Path


def _cert_sha256_from_pem(cert_pem: bytes) -> str:
    cert = x509.load_pem_x509_certificate(cert_pem)
    der = cert.public_bytes(serialization.Encoding.DER)
    return hashlib.sha256(der).hexdigest().lower()


def _generate_self_signed_ec_cert(cert_path: Path, key_path: Path, pc_name: str) -> str:
    key = ec.generate_private_key(ec.SECP256R1())
    subject = issuer = x509.Name([
        x509.NameAttribute(NameOID.COMMON_NAME, f"theta-adb-bridge-{pc_name[:32]}"),
        x509.NameAttribute(NameOID.ORGANIZATION_NAME, "Theta PC Bridge"),
    ])
    now = datetime.datetime.now(datetime.timezone.utc)
    san_entries: list[x509.GeneralName] = [
        x509.DNSName("localhost"),
        x509.IPAddress(ipaddress.IPv4Address("127.0.0.1")),
    ]
    cert = (
        x509.CertificateBuilder()
        .subject_name(subject)
        .issuer_name(issuer)
        .public_key(key.public_key())
        .serial_number(x509.random_serial_number())
        .not_valid_before(now - datetime.timedelta(days=1))
        .not_valid_after(now + datetime.timedelta(days=3650))
        .add_extension(x509.BasicConstraints(ca=False, path_length=None), critical=True)
        .add_extension(x509.SubjectAlternativeName(san_entries), critical=False)
        .sign(key, hashes.SHA256())
    )
    cert_pem = cert.public_bytes(serialization.Encoding.PEM)
    key_pem = key.private_bytes(
        encoding=serialization.Encoding.PEM,
        format=serialization.PrivateFormat.PKCS8,
        encryption_algorithm=serialization.NoEncryption(),
    )
    cert_path.write_bytes(cert_pem)
    key_path.write_bytes(key_pem)
    try:
        os.chmod(key_path, 0o600)
    except OSError:
        pass
    return _cert_sha256_from_pem(cert_pem)


def load_or_create_config(
    state_dir: Path,
    tunnel_host: str = "0.0.0.0",
    tunnel_port: int = 18584,
    adb_local_port: int = 18583,
    web_port: int = 18585,
) -> BridgeConfig:
    state_dir.mkdir(parents=True, exist_ok=True)
    cert_path = state_dir / "bridge.crt"
    key_path = state_dir / "bridge.key"
    cfg_path = state_dir / "config.json"
    pc_name = socket.gethostname()

    stored: dict[str, Any] = {}
    if cfg_path.is_file():
        try:
            stored = json.loads(cfg_path.read_text(encoding="utf-8"))
        except Exception:
            stored = {}

    token = stored.get("token")
    if not isinstance(token, str) or len(token) < 24:
        token = secrets.token_urlsafe(32)
        stored["token"] = token
        cfg_path.write_text(json.dumps(stored, indent=2), encoding="utf-8")

    if cert_path.is_file() and key_path.is_file():
        cert_sha256 = _cert_sha256_from_pem(cert_path.read_bytes())
    else:
        cert_sha256 = _generate_self_signed_ec_cert(cert_path, key_path, pc_name)

    return BridgeConfig(
        tunnel_host=tunnel_host,
        tunnel_port=tunnel_port,
        adb_local_port=adb_local_port,
        web_port=web_port,
        token=token,
        cert_path=cert_path,
        key_path=key_path,
        cert_sha256=cert_sha256,
        pc_name=pc_name,
        state_dir=state_dir,
    )


def rotate_token(config: BridgeConfig) -> str:
    new_token = secrets.token_urlsafe(32)
    cfg_path = config.state_dir / "config.json"
    stored: dict[str, Any] = {}
    if cfg_path.is_file():
        try:
            stored = json.loads(cfg_path.read_text(encoding="utf-8"))
        except Exception:
            stored = {}
    stored["token"] = new_token
    cfg_path.write_text(json.dumps(stored, indent=2), encoding="utf-8")
    config.token = new_token
    return new_token


def build_server_ssl_context(config: BridgeConfig) -> ssl.SSLContext:
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    ctx.minimum_version = ssl.TLSVersion.TLSv1_2
    ctx.load_cert_chain(certfile=str(config.cert_path), keyfile=str(config.key_path))
    return ctx


def discover_host_ips() -> list[tuple[str, str]]:
    """Return candidate (label, ip) pairs ordered for fast failover: Tailscale -> primary LAN -> other LAN -> virtual/public."""
    candidates: list[tuple[int, str, str]] = []
    seen: set[str] = set()
    primary_lan_ip: str | None = None

    try:
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
            s.connect(("8.8.8.8", 80))
            primary_lan_ip = s.getsockname()[0]
    except OSError:
        pass

    def add(ip_str: str) -> None:
        if ip_str in seen or ip_str.startswith("127.") or ip_str.startswith("169.254."):
            return
        try:
            ip_obj = ipaddress.IPv4Address(ip_str)
        except ValueError:
            return
        seen.add(ip_str)
        if ip_obj in ipaddress.IPv4Network("100.64.0.0/10"):
            label, priority = "Tailscale", 0
        elif ip_str == primary_lan_ip:
            label, priority = "LAN", 1
        elif ip_obj in ipaddress.IPv4Network("198.18.0.0/15"):
            label, priority = "Virtual", 4
        elif ip_obj in ipaddress.IPv4Network("192.168.0.0/16") or ip_obj in ipaddress.IPv4Network("10.0.0.0/8"):
            label, priority = "LAN", 2
        elif ip_obj.is_private:
            label, priority = "LAN", 3
        else:
            label, priority = "Public", 5
        candidates.append((priority, label, ip_str))

    # Include Tailscale IPv4 directly if tailscale CLI is installed
    ts_exe = shutil.which("tailscale")
    if ts_exe:
        try:
            out = subprocess.check_output([ts_exe, "ip", "-4"], text=True, timeout=2.0)
            for line in out.splitlines():
                line = line.strip()
                if line:
                    add(line)
        except Exception:
            pass

    if primary_lan_ip:
        add(primary_lan_ip)

    try:
        for info in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
            add(info[4][0])
    except OSError:
        pass

    candidates.sort(key=lambda item: (item[0], item[2]))
    return [(label, ip_str) for _, label, ip_str in candidates]


def encode_pairing_code(
    host: str,
    port: int,
    token: str,
    cert_sha256: str,
    adb_port: int = 5555,
    pc_name: str = "",
    hosts: list[str] | None = None,
) -> str:
    deduped_hosts: list[str] = []
    for candidate in [host, *(hosts or [])]:
        clean = candidate.strip()
        if clean and clean not in deduped_hosts:
            deduped_hosts.append(clean)
    payload: dict[str, Any] = {
        "v": 1,
        "host": deduped_hosts[0] if deduped_hosts else host,
        "port": port,
        "token": token,
        "sha256": cert_sha256,
        "adbPort": adb_port,
        "pc": pc_name,
    }
    if len(deduped_hosts) > 1:
        payload["hosts"] = deduped_hosts
    raw = json.dumps(payload, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
    encoded = base64.urlsafe_b64encode(raw).decode("ascii").rstrip("=")
    return PAIRING_PREFIX + encoded


def decode_pairing_code(code: str) -> dict[str, Any]:
    text = code.strip()
    if not text.startswith(PAIRING_PREFIX):
        raise ValueError("Pairing code must start with TBRIDGE1:")
    b64 = text[len(PAIRING_PREFIX):]
    pad = "=" * ((4 - len(b64) % 4) % 4)
    raw = base64.urlsafe_b64decode(b64 + pad)
    obj = json.loads(raw.decode("utf-8"))
    if not isinstance(obj, dict):
        raise ValueError("Invalid pairing payload")
    return obj
