#!/usr/bin/env python3
"""SyncBridge PC companion.

Run this on your Windows / macOS / Linux PC, then open SyncBridge on the phone
(same Wi-Fi) and enter the PIN printed here.

    pip install -r requirements.txt
    python syncbridge_server.py               # window + clipboard sync
    python syncbridge_server.py --allow-keyboard --virtual-cam

What works: clipboard both ways (text), phone camera and screen shown in the
window (and optionally as a virtual webcam), phone typing on the PC, a voice
link phone mic <-> PC speakers/mic. See README.md for the limits.
"""
import argparse
import base64
import hmac
import io
import json
import os
import queue
import secrets
import socket
import sys
import threading
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from protocol import (DEFAULT_PORT, SERVICE_TYPE, ProtocolError, SecureChannel,  # noqa: E402
                      encrypt_session_key, message, read_frame, write_frame)


def log(*a):
    print(time.strftime("[%H:%M:%S]"), *a, flush=True)


# ── Optional back-ends ──────────────────────────────────────────────────────

class Clipboard:
    """pyperclip when available; otherwise a callback pair set by the GUI; otherwise disabled."""

    def __init__(self):
        self.get = None
        self.set = None
        try:
            import pyperclip  # noqa: F401
            pyperclip.paste()
            self.get, self.set = pyperclip.paste, pyperclip.copy
            self.name = "pyperclip"
        except Exception:
            self.name = "none"

    @property
    def available(self):
        return self.get is not None


class Keyboard:
    def __init__(self, enabled: bool):
        self.ctl = None
        if not enabled:
            return
        try:
            from pynput.keyboard import Controller, Key
            self.ctl, self.Key = Controller(), Key
        except Exception as e:
            log("Keyboard input disabled (pip install pynput):", e)

    def handle(self, payload: dict):
        if not self.ctl:
            return
        text = payload.get("text")
        key = payload.get("key")
        if text:
            self.ctl.type(text[:2000])
        elif key in ("enter", "backspace", "tab", "space", "esc"):
            k = {"enter": self.Key.enter, "backspace": self.Key.backspace, "tab": self.Key.tab,
                 "space": self.Key.space, "esc": self.Key.esc}[key]
            self.ctl.press(k)
            self.ctl.release(k)


class Audio:
    """Plays phone mic audio; optionally sends the PC mic back. 16 kHz mono PCM16."""

    def __init__(self, send_mic: bool):
        self.out = None
        self.mic = None
        self.send_mic = send_mic
        self.sd = None
        try:
            import sounddevice as sd
            self.sd = sd
        except Exception:
            pass

    def start(self, channel_send, rate=16000):
        if not self.sd or self.out:
            if not self.sd:
                log("Audio link needs: pip install sounddevice numpy")
            return
        self.out = self.sd.RawOutputStream(samplerate=rate, channels=1, dtype="int16")
        self.out.start()
        if self.send_mic:
            def cb(indata, frames, t, status):
                channel_send("CallTransfer", {"action": "chunk",
                                              "data": base64.b64encode(bytes(indata)).decode(),
                                              "sampleRate": rate})
            self.mic = self.sd.RawInputStream(samplerate=rate, channels=1, dtype="int16",
                                              blocksize=rate // 10, callback=cb)
            self.mic.start()
        log("Audio link started")

    def play(self, b64: str):
        if self.out:
            try:
                self.out.write(base64.b64decode(b64))
            except Exception:
                pass

    def stop(self):
        for s in (self.mic, self.out):
            try:
                if s:
                    s.stop()
                    s.close()
            except Exception:
                pass
        self.mic = self.out = None


class VirtualCam:
    def __init__(self, enabled: bool):
        self.enabled = enabled
        self.cam = None
        self.size = None

    def push(self, jpeg: bytes):
        if not self.enabled:
            return
        try:
            import numpy as np
            import pyvirtualcam
            from PIL import Image
            img = Image.open(io.BytesIO(jpeg)).convert("RGB")
            if self.cam is None or self.size != img.size:
                if self.cam:
                    self.cam.close()
                self.cam = pyvirtualcam.Camera(width=img.width, height=img.height, fps=30)
                self.size = img.size
                log("Virtual webcam started:", self.cam.device)
            self.cam.send(np.asarray(img))
        except Exception as e:
            log("Virtual webcam disabled (pip install pyvirtualcam numpy Pillow; OBS on Windows):", e)
            self.enabled = False


# ── Server ──────────────────────────────────────────────────────────────────

class SyncBridgeServer:
    def __init__(self, port=DEFAULT_PORT, pin=None, host="0.0.0.0", clipboard=None,
                 keyboard=None, audio=None, vcam=None, on_frame=None, on_status=None):
        self.port = port
        self.host = host
        self.pin = pin or f"{secrets.randbelow(1_000_000):06d}"
        self.clipboard = clipboard or Clipboard()
        self.keyboard = keyboard or Keyboard(False)
        self.audio = audio or Audio(False)
        self.vcam = vcam or VirtualCam(False)
        self.on_frame = on_frame or (lambda kind, jpeg: None)
        self.on_status = on_status or (lambda text: None)
        self.channel = None
        self.phone_name = ""
        self._stop = threading.Event()
        self._last_clip = None
        self._failed = {}
        self.sock = None

    # public helpers for the GUI
    def send(self, mtype, payload=None):
        ch = self.channel
        if ch:
            try:
                ch.send(mtype, payload)
            except OSError:
                pass

    def start(self):
        self.sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        self.sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        self.sock.bind((self.host, self.port))
        self.port = self.sock.getsockname()[1]
        self.sock.listen(2)
        threading.Thread(target=self._accept_loop, daemon=True).start()
        threading.Thread(target=self._clipboard_loop, daemon=True).start()
        threading.Thread(target=self._ping_loop, daemon=True).start()
        return self

    def stop(self):
        self._stop.set()
        try:
            self.sock.close()
        except Exception:
            pass
        if self.channel:
            try:
                self.channel.sock.close()
            except Exception:
                pass

    def _accept_loop(self):
        while not self._stop.is_set():
            try:
                conn, addr = self.sock.accept()
            except OSError:
                break
            threading.Thread(target=self._handle, args=(conn, addr), daemon=True).start()

    def _too_many_failures(self, ip):
        now = time.time()
        recent = [t for t in self._failed.get(ip, []) if now - t < 60]
        self._failed[ip] = recent
        return len(recent) >= 5

    def _handle(self, conn: socket.socket, addr):
        ip = addr[0]
        conn.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        conn.settimeout(15)
        try:
            if self._too_many_failures(ip):
                log(f"{ip}: too many wrong PINs, try again in a minute")
                return
            hello = json.loads(read_frame(conn))
            if hello.get("type") != "Hello":
                raise ProtocolError("expected Hello")
            info = hello.get("payload") or {}
            key = os.urandom(32)
            write_frame(conn, json.dumps(message("SessionKey", {
                "key": encrypt_session_key(info["publicKeyDer"], key)})).encode())
            ch = SecureChannel(conn, key)
            auth = ch.recv()
            pin = str((auth.get("payload") or {}).get("pin", ""))
            if auth.get("type") != "Auth" or not hmac.compare_digest(pin.encode(), self.pin.encode()):
                self._failed.setdefault(ip, []).append(time.time())
                ch.send("Error", {"message": "Wrong PIN"})
                log(f"{ip}: wrong PIN")
                return
            if self.channel is not None:
                ch.send("Error", {"message": "Another phone is already connected"})
                return
            ch.send("Ack", {"pcName": socket.gethostname()})
            conn.settimeout(None)
            self.channel = ch
            self.phone_name = info.get("deviceName", "phone")
            log(f"Connected: {self.phone_name} ({ip})")
            self.on_status(f"Connected: {self.phone_name}")
            self._message_loop(ch)
        except (ConnectionError, OSError, ProtocolError, ValueError, KeyError) as e:
            log(f"{ip}: {e.__class__.__name__}: {e}")
        except Exception as e:  # cryptography InvalidTag etc.
            log(f"{ip}: {e.__class__.__name__}: {e}")
        finally:
            if self.channel is not None and self.channel.sock is conn:
                self.channel = None
                self.audio.stop()
                log("Phone disconnected")
                self.on_status("Waiting for phone…")
            try:
                conn.close()
            except Exception:
                pass

    def _message_loop(self, ch: SecureChannel):
        while not self._stop.is_set():
            msg = ch.recv()
            mtype = msg.get("type")
            p = msg.get("payload") or {}
            if mtype == "ClipboardSync" and p.get("type") == "text":
                text = p.get("content", "")
                self._last_clip = text
                if self.clipboard.available:
                    self.clipboard.set(text)
                log(f"Clipboard from phone ({len(text)} chars)")
            elif mtype == "CameraFrame" or mtype == "ScreenFrame":
                jpeg = base64.b64decode(p.get("data", ""))
                kind = "camera" if mtype == "CameraFrame" else "screen"
                self.on_frame(kind, jpeg)
                if kind == "camera":
                    self.vcam.push(jpeg)
            elif mtype == "KeyInput":
                self.keyboard.handle(p)
            elif mtype == "CallTransfer":
                action = p.get("action")
                if action == "start":
                    self.audio.start(self.send, int(p.get("sampleRate", 16000)))
                elif action == "chunk":
                    self.audio.play(p.get("data", ""))
                elif action == "stop":
                    self.audio.stop()
            elif mtype == "Ping":
                ch.send("Pong")
            elif mtype in ("Pong", "CameraStart", "ScreenAck"):
                pass
            else:
                log("Unhandled message:", mtype)

    def _clipboard_loop(self):
        while not self._stop.wait(0.7):
            if not self.channel or not self.clipboard.available:
                continue
            try:
                text = self.clipboard.get()
            except Exception:
                continue
            if self._last_clip is None:
                self._last_clip = text  # don't push whatever was there before connecting
                continue
            if text and text != self._last_clip:
                self._last_clip = text
                self.send("ClipboardSync", {"type": "text", "content": text})
                log(f"Clipboard to phone ({len(text)} chars)")

    def _ping_loop(self):
        while not self._stop.wait(15):
            self.send("Ping")


def local_ips():
    ips = set()
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(("10.255.255.255", 1))
        ips.add(s.getsockname()[0])
        s.close()
    except Exception:
        pass
    try:
        for info in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
            ips.add(info[4][0])
    except Exception:
        pass
    return sorted(ip for ip in ips if not ip.startswith("127."))


def advertise(port):
    try:
        from zeroconf import ServiceInfo, Zeroconf
    except Exception:
        log("Auto-discovery off (pip install zeroconf). Type the PC address on the phone instead.")
        return None
    ips = local_ips()
    name = socket.gethostname().split(".")[0][:40]
    info = ServiceInfo(SERVICE_TYPE, f"{name}.{SERVICE_TYPE}",
                       addresses=[socket.inet_aton(ip) for ip in ips], port=port,
                       properties={"v": "1.1"}, server=f"{name}.local.")
    zc = Zeroconf()
    zc.register_service(info)
    log("Advertising on the network as", name)
    return zc


# ── Window ──────────────────────────────────────────────────────────────────

def run_gui(server: SyncBridgeServer, header: str):
    import tkinter as tk
    try:
        from PIL import Image, ImageTk
    except Exception:
        Image = ImageTk = None

    root = tk.Tk()
    root.title("SyncBridge")
    root.geometry("720x560")
    frames: "queue.Queue[tuple[str, bytes]]" = queue.Queue(maxsize=2)
    status_q: "queue.Queue[str]" = queue.Queue()

    def on_frame(kind, jpeg):
        try:
            frames.put_nowait((kind, jpeg))
        except queue.Full:
            pass  # drop: the window shows the newest frame only

    server.on_frame = on_frame
    server.on_status = status_q.put

    # Without pyperclip, use Tk's clipboard (must be touched on the GUI thread).
    if not server.clipboard.available:
        clip_state = {"value": ""}

        def poll_clip():
            try:
                clip_state["value"] = root.clipboard_get()
            except tk.TclError:
                pass
            root.after(700, poll_clip)

        def set_clip(text):
            root.after(0, lambda: (root.clipboard_clear(), root.clipboard_append(text)))

        server.clipboard.get = lambda: clip_state["value"]
        server.clipboard.set = set_clip
        server.clipboard.name = "tk"
        poll_clip()

    tk.Label(root, text=header, justify="left", font=("Segoe UI", 11)).pack(anchor="w", padx=12, pady=8)
    status = tk.Label(root, text="Waiting for phone…", fg="#1E3A8A", font=("Segoe UI", 11, "bold"))
    status.pack(anchor="w", padx=12)

    bar = tk.Frame(root)
    bar.pack(anchor="w", padx=12, pady=6)
    tk.Button(bar, text="Start phone camera", command=lambda: server.send("CameraStart", {"front": False})).pack(side="left", padx=2)
    tk.Button(bar, text="Front camera", command=lambda: server.send("CameraStart", {"front": True})).pack(side="left", padx=2)
    tk.Button(bar, text="Stop camera", command=lambda: server.send("CameraStop")).pack(side="left", padx=2)
    tk.Button(bar, text="Ask for screen mirror", command=lambda: server.send("ScreenRequest", {"action": "startMirror"})).pack(side="left", padx=2)

    view = tk.Label(root, text="Camera or screen frames from the phone show here." +
                    ("" if Image else "\n(Install Pillow to see them: pip install Pillow)"), bg="#111", fg="#ddd")
    view.pack(fill="both", expand=True, padx=12, pady=12)

    def tick():
        while not status_q.empty():
            status.config(text=status_q.get_nowait())
        try:
            kind, jpeg = frames.get_nowait()
        except queue.Empty:
            jpeg = None
        if jpeg and Image:
            try:
                img = Image.open(io.BytesIO(jpeg))
                w, h = max(view.winfo_width(), 50), max(view.winfo_height(), 50)
                img.thumbnail((w, h))
                photo = ImageTk.PhotoImage(img)
                view.config(image=photo, text="")
                view.image = photo
            except Exception:
                pass
        root.after(15, tick)

    tick()
    root.protocol("WM_DELETE_WINDOW", lambda: (server.stop(), root.destroy()))
    root.mainloop()


def main(argv=None):
    ap = argparse.ArgumentParser(description="SyncBridge PC companion")
    ap.add_argument("--port", type=int, default=DEFAULT_PORT)
    ap.add_argument("--pin", help="fixed 6-digit PIN (default: a new random PIN each start)")
    ap.add_argument("--allow-keyboard", action="store_true", help="let the phone type on this PC")
    ap.add_argument("--mic", action="store_true", help="send this PC's microphone to the phone during the audio link")
    ap.add_argument("--virtual-cam", action="store_true", help="feed the phone camera into a virtual webcam")
    ap.add_argument("--no-gui", action="store_true", help="console only")
    ap.add_argument("--no-discovery", action="store_true", help="don't advertise on the network")
    args = ap.parse_args(argv)

    if args.pin and (len(args.pin) != 6 or not args.pin.isdigit()):
        ap.error("--pin must be 6 digits")

    server = SyncBridgeServer(port=args.port, pin=args.pin, keyboard=Keyboard(args.allow_keyboard),
                              audio=Audio(args.mic), vcam=VirtualCam(args.virtual_cam)).start()
    zc = None if args.no_discovery else advertise(server.port)
    ips = ", ".join(local_ips()) or "(unknown)"
    header = (f"PIN: {server.pin}\nPC address: {ips}  port {server.port}\n"
              f"Clipboard: {server.clipboard.name}   Keyboard from phone: {'on' if server.keyboard.ctl else 'off'}")
    log("SyncBridge PC companion running")
    for line in header.splitlines():
        log(line)

    try:
        if args.no_gui:
            while True:
                time.sleep(1)
        else:
            try:
                run_gui(server, header)
            except Exception as e:
                log("No window available, running in the console:", e)
                while True:
                    time.sleep(1)
    except KeyboardInterrupt:
        pass
    finally:
        server.stop()
        if zc:
            zc.unregister_all_services()
            zc.close()


if __name__ == "__main__":
    main()
