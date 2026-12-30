"""SyncBridge wire protocol, shared by the PC server and its tests.

Frame = 4-byte big-endian length + body.
  1. phone -> PC : Hello      (plain JSON, carries the phone's RSA public key, DER base64)
  2. PC -> phone : SessionKey (plain JSON, AES-256 key encrypted with RSA-OAEP SHA-256 / MGF1 SHA-256)
  3. everything after: AES-256-GCM, body = nonce(12) || ciphertext || tag(16)
     The phone's first encrypted message is Auth {"pin": "123456"}; the PC answers Ack or Error.
"""
import base64
import json
import os
import socket
import struct
import threading
import time

from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import padding
from cryptography.hazmat.primitives.ciphers.aead import AESGCM

MAX_FRAME = 16 * 1024 * 1024
DEFAULT_PORT = 37400
SERVICE_TYPE = "_syncbridge._tcp.local."

OAEP = padding.OAEP(mgf=padding.MGF1(algorithm=hashes.SHA256()), algorithm=hashes.SHA256(), label=None)


class ProtocolError(Exception):
    pass


def _recv_exact(sock: socket.socket, n: int) -> bytes:
    buf = bytearray()
    while len(buf) < n:
        chunk = sock.recv(n - len(buf))
        if not chunk:
            raise ConnectionError("connection closed")
        buf += chunk
    return bytes(buf)


def read_frame(sock: socket.socket) -> bytes:
    (length,) = struct.unpack(">i", _recv_exact(sock, 4))
    if length <= 0 or length > MAX_FRAME:
        raise ProtocolError(f"bad frame length {length}")
    return _recv_exact(sock, length)


def write_frame(sock: socket.socket, body: bytes) -> None:
    sock.sendall(struct.pack(">i", len(body)) + body)


def message(mtype: str, payload=None) -> dict:
    return {"type": mtype, "payload": payload, "ts": int(time.time() * 1000)}


def encrypt_session_key(public_key_der_b64: str, aes_key: bytes) -> str:
    pub = serialization.load_der_public_key(base64.b64decode(public_key_der_b64))
    return base64.b64encode(pub.encrypt(aes_key, OAEP)).decode()


class SecureChannel:
    """AES-GCM framed JSON channel over a socket. Thread-safe sends."""

    def __init__(self, sock: socket.socket, key: bytes):
        self.sock = sock
        self.aes = AESGCM(key)
        self._lock = threading.Lock()

    def send(self, mtype: str, payload=None) -> None:
        plain = json.dumps(message(mtype, payload)).encode()
        nonce = os.urandom(12)
        body = nonce + self.aes.encrypt(nonce, plain, None)
        with self._lock:
            write_frame(self.sock, body)

    def recv(self) -> dict:
        body = read_frame(self.sock)
        if len(body) < 12 + 16:
            raise ProtocolError("frame too short")
        plain = self.aes.decrypt(body[:12], body[12:], None)
        return json.loads(plain)
