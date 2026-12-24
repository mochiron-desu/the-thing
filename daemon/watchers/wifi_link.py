from __future__ import annotations

import hashlib
import json
import logging
import os
import secrets
import socket
import ssl
import subprocess
import time
from pathlib import Path
from typing import Any, Dict, List, Optional

from daemon.events import CollectorHealth

log = logging.getLogger("the_thing.wifi_link")

DEFAULT_STATE_PATH = Path("~/.config/the-thing/wifi-link.json").expanduser()
DEFAULT_TLS_DIR = Path("~/.config/the-thing/tls").expanduser()


def _sha256_hex(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest().upper()


def _token_hash(token: str) -> str:
    return hashlib.sha256(token.encode("utf-8")).hexdigest()


def local_hosts() -> List[str]:
    """Best-effort list of this computer's LAN addresses."""
    hosts: List[str] = ["127.0.0.1"]
    try:
        host = socket.gethostname()
        if host and host not in hosts:
            hosts.append(host)
    except Exception:
        pass
    try:
        # No packet is sent for UDP connect; it only picks the outbound interface address.
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        try:
            s.connect(("8.8.8.8", 80))
            ip = s.getsockname()[0]
            if ip and not ip.startswith("127.") and ip not in hosts:
                hosts.append(ip)
        finally:
            s.close()
    except Exception:
        pass
    try:
        for info in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
            ip = info[4][0]
            if ip and not ip.startswith("127.") and ip not in hosts:
                hosts.append(ip)
    except Exception:
        pass
    return hosts


class WifiLinkServer:
    """Optional TLS WebSocket link for the phone, paired with a one-time code."""

    def __init__(
        self,
        host: str = "0.0.0.0",
        port: int = 27193,
        code_ttl_sec: float = 300.0,
        state_path: Path = DEFAULT_STATE_PATH,
        tls_dir: Path = DEFAULT_TLS_DIR,
        health: Optional[CollectorHealth] = None,
    ) -> None:
        self.host = host
        self.port = int(port)
        self.code_ttl_sec = max(30.0, min(3600.0, float(code_ttl_sec)))
        self.state_path = Path(state_path).expanduser()
        self.tls_dir = Path(tls_dir).expanduser()
        self.health = health
        self._code: Optional[str] = None
        self._code_expires: float = 0.0
        self._failures: int = 0
        self._tokens: Dict[str, Dict[str, Any]] = {}
        self.fingerprint: str = ""
        self._load_state()

    # ----- files -----

    def _ensure_cert(self) -> None:
        cert = self.tls_dir / "cert.pem"
        key = self.tls_dir / "key.pem"
        if cert.is_file() and key.is_file():
            return
        self.tls_dir.mkdir(parents=True, exist_ok=True)
        os.chmod(self.tls_dir, 0o700)
        subprocess.run(
            [
                "openssl",
                "req",
                "-x509",
                "-newkey",
                "rsa:2048",
                "-nodes",
                "-days",
                "3650",
                "-subj",
                "/CN=the-thing",
                "-addext",
                "subjectAltName=DNS:the-thing,DNS:localhost,IP:127.0.0.1",
                "-keyout",
                str(key),
                "-out",
                str(cert),
            ],
            check=True,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
            timeout=30,
        )
        try:
            os.chmod(key, 0o600)
            os.chmod(cert, 0o644)
        except OSError:
            pass

    def ssl_context(self) -> ssl.SSLContext:
        self._ensure_cert()
        cert = self.tls_dir / "cert.pem"
        key = self.tls_dir / "key.pem"
        # Fingerprint is the SHA-256 of the DER certificate.
        der = ssl.PEM_cert_to_DER_cert(cert.read_text(encoding="utf-8"))
        self.fingerprint = _sha256_hex(der)
        ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        ctx.minimum_version = ssl.TLSVersion.TLSv1_2
        ctx.load_cert_chain(certfile=str(cert), keyfile=str(key))
        return ctx

    def _load_state(self) -> None:
        try:
            raw = json.loads(self.state_path.read_text(encoding="utf-8"))
            tokens = raw.get("tokens") if isinstance(raw, dict) else None
            if isinstance(tokens, dict):
                self._tokens = {str(k): v for k, v in tokens.items() if isinstance(v, dict)}
        except Exception:
            self._tokens = {}

    def _save_state(self) -> None:
        try:
            self.state_path.parent.mkdir(parents=True, exist_ok=True)
            tmp = self.state_path.with_name(self.state_path.name + ".tmp")
            tmp.write_text(json.dumps({"tokens": self._tokens}, indent=2) + "\n", encoding="utf-8")
            os.chmod(tmp, 0o600)
            os.replace(tmp, self.state_path)
        except Exception as exc:
            log.warning("Could not save Wi-Fi link state: %s", exc)

    # ----- pairing -----

    def pairing_link(self, code: str, pc: Optional[str] = None, hosts: Optional[List[str]] = None, fingerprint: Optional[str] = None) -> str:
        pc_name = pc or socket.gethostname() or "the-thing"
        host_list = hosts or local_hosts()
        fp = fingerprint or self.fingerprint
        return (
            "thething://pair?v=1"
            f"&pc={_quote(pc_name)}"
            f"&fp={_quote(fp)}"
            f"&port={self.port}"
            f"&h={','.join(_quote(h) for h in host_list)}"
            f"&c={_quote(code)}"
        )

    def create_pairing(self, now: Optional[float] = None) -> Dict[str, Any]:
        ts = time.time() if now is None else now
        if not self.fingerprint:
            self.ssl_context()
        code = f"{secrets.randbelow(900000) + 100000}"
        self._code = code
        self._code_expires = ts + self.code_ttl_sec
        self._failures = 0
        hosts = local_hosts()
        return {
            "code": code,
            "expires_at": round(self._code_expires, 2),
            "ttl_sec": self.code_ttl_sec,
            "fingerprint": self.fingerprint,
            "check": self.fingerprint[:4] + " " + self.fingerprint[4:8] if len(self.fingerprint) >= 8 else self.fingerprint,
            "port": self.port,
            "hosts": hosts,
            "link": self.pairing_link(code, hosts=hosts),
        }

    def claim_code(self, code: str, now: Optional[float] = None) -> Optional[str]:
        ts = time.time() if now is None else now
        if not self._code or not isinstance(code, str):
            return None
        if ts > self._code_expires:
            self._code = None
            return None
        if not secrets.compare_digest(code.strip(), self._code):
            self._failures += 1
            if self._failures >= 5:
                self._code = None
            return None
        self._code = None  # one phone per code
        token = secrets.token_hex(32)
        self._tokens[_token_hash(token)] = {"created_ts": round(ts, 2)}
        self._save_state()
        if self.health:
            self.health.event_count += 1
            self.health.record_ok(0.1, "phone paired")
        return token

    def verify_token(self, token: str) -> bool:
        if not isinstance(token, str) or not token:
            return False
        return _token_hash(token) in self._tokens

    def revoke_all(self) -> None:
        self._tokens = {}
        self._save_state()

    def paired_count(self) -> int:
        return len(self._tokens)


def _quote(value: str) -> str:
    from urllib.parse import quote

    return quote(str(value), safe="")


def parse_pairing_link(link: str) -> Dict[str, Any]:
    """Parse a thething://pair link (used by scripts and tests)."""
    from urllib.parse import parse_qs, urlparse

    raw = (link or "").strip()
    if raw.startswith("thething:") and "://" not in raw:
        parsed = urlparse(raw.replace("thething:", "thething://", 1))
    else:
        parsed = urlparse(raw)
    if parsed.scheme != "thething":
        raise ValueError("not a thething pairing link")
    params = parse_qs(parsed.query)
    hosts_raw = (params.get("h") or [""])[0]
    out = {
        "v": (params.get("v") or ["1"])[0],
        "pc": (params.get("pc") or [""])[0],
        "fp": (params.get("fp") or [""])[0].upper().replace(" ", "").replace(":", ""),
        "port": int((params.get("port") or ["27193"])[0]),
        "hosts": [h for h in hosts_raw.split(",") if h],
        "code": (params.get("c") or [""])[0],
    }
    if not out["fp"] or not out["hosts"] or not out["code"]:
        raise ValueError("pairing link is missing a field")
    return out
