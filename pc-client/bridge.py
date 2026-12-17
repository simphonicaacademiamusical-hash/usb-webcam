import argparse
import io
import queue
import socket
import struct
import subprocess
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

import numpy as np
import pyvirtualcam
import sounddevice as sd
from PIL import Image

HOST, PORT = "127.0.0.1", 5000      # celular (via adb forward)
HTTP_PORT = 8080                    # vídeo para o OBS
WIDTH, HEIGHT, FPS = 1280, 720, 30  # só para --vcam
SAMPLE_RATE = 48000
AUDIO_DEVICE_NAME = "CABLE Input"

audio_q = queue.Queue(maxsize=10)


class Latest:
    """Guarda só o quadro mais recente."""

    def __init__(self):
        self.cond = threading.Condition()
        self.frame = None
        self.seq = 0

    def put(self, data):
        with self.cond:
            self.frame = data
            self.seq += 1
            self.cond.notify_all()

    def wait_new(self, last_seq, timeout=2.0):
        with self.cond:
            self.cond.wait_for(lambda: self.seq != last_seq, timeout)
            return self.frame, self.seq


latest = Latest()


def run_adb_forward(verbose):
    try:
        subprocess.run(
            ["adb", "forward", f"tcp:{PORT}", f"tcp:{PORT}"],
            check=True, capture_output=True,
        )
        if verbose:
            print("adb forward ok")
    except FileNotFoundError:
        if verbose:
            print("AVISO: adb não encontrado. Rode 'adb forward tcp:5000 tcp:5000' manualmente.")
    except subprocess.CalledProcessError as e:
        if verbose:
            print("AVISO: adb forward falhou:", e.stderr.decode(errors="ignore").strip())


def find_audio_device():
    for i, d in enumerate(sd.query_devices()):
        if AUDIO_DEVICE_NAME.lower() in d["name"].lower() and d["max_output_channels"] > 0:
            return i
    return None


def audio_worker(device):
    with sd.RawOutputStream(
        samplerate=SAMPLE_RATE, channels=1, dtype="int16", device=device, latency=0.05
    ) as stream:
        while True:
            stream.write(audio_q.get())


def push_audio(payload):
    try:
        audio_q.put_nowait(payload)
    except queue.Full:
        try:
            audio_q.get_nowait()
        except queue.Empty:
            pass
        audio_q.put_nowait(payload)


def recv_exact(sock, n):
    buf = bytearray(n)
    view = memoryview(buf)
    got = 0
    while got < n:
        r = sock.recv_into(view[got:], n - got)
        if r == 0:
            raise ConnectionError("conexão fechada")
        got += r
    return buf


def phone_reader():
    waiting = False
    last_adb = 0.0
    while True:
        try:
            sock = socket.create_connection((HOST, PORT), timeout=3)
            sock.settimeout(None)
            sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            first = True
            while True:
                header = recv_exact(sock, 5)
                ptype = header[0]
                length = struct.unpack(">I", header[1:5])[0]
                payload = recv_exact(sock, length)
                if first:
                    print("Conectado ao celular")
                    waiting = False
                    first = False
                if ptype == 1:
                    latest.put(bytes(payload))
                elif ptype == 2:
                    push_audio(bytes(payload))
        except (ConnectionError, OSError):
            if not waiting:
                print("Aguardando o celular (app transmitindo + cabo USB)...")
                waiting = True
            if time.time() - last_adb > 3:
                run_adb_forward(False)
                last_adb = time.time()
            time.sleep(1)


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_GET(self):
        if self.path != "/video":
            self.send_response(404)
            self.end_headers()
            return
        self.send_response(200)
        self.send_header("Content-Type", "multipart/x-mixed-replace; boundary=frame")
        self.send_header("Cache-Control", "no-cache")
        self.end_headers()
        seq = 0
        try:
            while True:
                frame, new_seq = latest.wait_new(seq)
                if frame is None or new_seq == seq:
                    continue
                seq = new_seq
                self.wfile.write(
                    b"--frame\r\nContent-Type: image/jpeg\r\nContent-Length: "
                    + str(len(frame)).encode()
                    + b"\r\n\r\n" + frame + b"\r\n"
                )
        except OSError:
            pass


def fit_frame(img):
    img = img.convert("RGB")
    w, h = img.size
    scale = min(WIDTH / w, HEIGHT / h)
    nw, nh = int(w * scale), int(h * scale)
    if (nw, nh) != (w, h):
        img = img.resize((nw, nh), Image.BILINEAR)
    if (nw, nh) == (WIDTH, HEIGHT):
        return np.array(img)
    canvas = Image.new("RGB", (WIDTH, HEIGHT))
    canvas.paste(img, ((WIDTH - nw) // 2, (HEIGHT - nh) // 2))
    return np.array(canvas)


def vcam_loop():
    with pyvirtualcam.Camera(WIDTH, HEIGHT, FPS, fmt=pyvirtualcam.PixelFormat.RGB) as cam:
        print("Câmera virtual:", cam.device)
        seq = 0
        while True:
            frame, new_seq = latest.wait_new(seq)
            if frame is None or new_seq == seq:
                continue
            seq = new_seq
            try:
                img = fit_frame(Image.open(io.BytesIO(frame)))
            except Exception:
                continue
            cam.send(img)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument(
        "--vcam", action="store_true",
        help="envia também para a OBS Virtual Camera (não use junto com o OBS aberto)",
    )
    args = ap.parse_args()

    run_adb_forward(True)

    dev = find_audio_device()
    if dev is None:
        print(f"AVISO: dispositivo '{AUDIO_DEVICE_NAME}' não encontrado. Sem áudio.")
    else:
        print("Áudio ->", sd.query_devices(dev)["name"])
        threading.Thread(target=audio_worker, args=(dev,), daemon=True).start()

    threading.Thread(target=phone_reader, daemon=True).start()

    server = ThreadingHTTPServer(("127.0.0.1", HTTP_PORT), Handler)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    print(f"Vídeo para o OBS: http://127.0.0.1:{HTTP_PORT}/video")

    try:
        if args.vcam:
            vcam_loop()
        else:
            while True:
                time.sleep(1)
    except KeyboardInterrupt:
        print("Encerrado.")


if __name__ == "__main__":
    main()