"""End-to-end test of the SyncBridge protocol: a fake phone talks to the real PC server.

Run:  python pc/test_protocol.py
"""
import base64
import json
import os
import socket
import sys
import threading
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from cryptography.hazmat.primitives import serialization  # noqa: E402
from cryptography.hazmat.primitives.asymmetric import rsa  # noqa: E402

from protocol import OAEP, SecureChannel, message, read_frame, write_frame  # noqa: E402
from syncbridge_server import Clipboard, SyncBridgeServer  # noqa: E402


class FakeClipboard(Clipboard):
    def __init__(self):
        self.value = "before-connect"
        self.get = lambda: self.value
        self.set = self._set
        self.name = "fake"

    def _set(self, v):
        self.value = v


class FakeKeyboard:
    ctl = True

    def __init__(self):
        self.events = []

    def handle(self, p):
        self.events.append(p)


def phone_connect(port, pin):
    key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
    der = key.public_key().public_bytes(serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo)
    s = socket.create_connection(("127.0.0.1", port), timeout=5)
    write_frame(s, json.dumps(message("Hello", {"deviceId": "t", "deviceName": "TestPhone",
                                                "platform": "android",
                                                "publicKeyDer": base64.b64encode(der).decode()})).encode())
    sk = json.loads(read_frame(s))
    assert sk["type"] == "SessionKey", sk
    aes = key.decrypt(base64.b64decode(sk["payload"]["key"]), OAEP)
    assert len(aes) == 32
    ch = SecureChannel(s, aes)
    ch.send("Auth", {"pin": pin})
    return ch, ch.recv()


def wait_for(cond, timeout=5):
    end = time.time() + timeout
    while time.time() < end:
        if cond():
            return True
        time.sleep(0.05)
    return False


def main():
    clip = FakeClipboard()
    kb = FakeKeyboard()
    frames = []
    server = SyncBridgeServer(port=0, pin="246810", host="127.0.0.1", clipboard=clip, keyboard=kb,
                              on_frame=lambda kind, jpeg: frames.append((kind, jpeg))).start()
    port = server.port

    # 1. Wrong PIN is refused
    ch, reply = phone_connect(port, "000000")
    assert reply["type"] == "Error" and "PIN" in reply["payload"]["message"], reply
    ch.sock.close()
    print("ok  wrong PIN refused")

    # 2. Right PIN connects
    ch, reply = phone_connect(port, "246810")
    assert reply["type"] == "Ack", reply
    assert wait_for(lambda: server.channel is not None)
    print("ok  paired with PIN")

    # 3. Phone -> PC clipboard
    ch.send("ClipboardSync", {"type": "text", "content": "नमस्ते from phone"})
    assert wait_for(lambda: clip.value == "नमस्ते from phone"), clip.value
    print("ok  phone -> PC clipboard")

    # 4. PC -> phone clipboard (the pre-connect value must not be pushed)
    time.sleep(1.0)
    clip.value = "copied on PC"
    got = None
    ch.sock.settimeout(5)
    while True:
        m = ch.recv()
        if m["type"] == "ClipboardSync":
            got = m["payload"]["content"]
            break
    assert got == "copied on PC", got
    print("ok  PC -> phone clipboard")

    # 5. Frames and keyboard
    ch.send("CameraFrame", {"data": base64.b64encode(b"\xff\xd8jpeg").decode(), "codec": "jpeg"})
    ch.send("KeyInput", {"text": "hi"})
    assert wait_for(lambda: frames and kb.events)
    assert frames[0] == ("camera", b"\xff\xd8jpeg") and kb.events[0] == {"text": "hi"}
    print("ok  camera frame + keyboard")

    # 6. Ping/Pong
    ch.send("Ping")
    while True:
        m = ch.recv()
        if m["type"] == "Pong":
            break
    print("ok  ping/pong")

    # 7. A second phone is turned away while one is connected
    ch2, reply2 = phone_connect(port, "246810")
    assert reply2["type"] == "Error", reply2
    ch2.sock.close()
    print("ok  second phone refused")

    ch.sock.close()
    assert wait_for(lambda: server.channel is None)
    print("ok  disconnect cleaned up")
    server.stop()
    print("ALL PROTOCOL TESTS PASSED")


if __name__ == "__main__":
    threading.excepthook = lambda a: print("thread error:", a.exc_value)
    main()
