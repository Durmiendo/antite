"""Save an already rendered image in Gecko. The page server refuses to serve the image twice."""

import argparse
import base64
import io
import os
import shlex
import sys
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

from PIL import Image

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from device import PACKAGE, Device  # noqa: E402


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--serial", required=True)
    ap.add_argument("--out", default="build/e2e")
    args = ap.parse_args()
    d = Device(args.serial, args.out)
    stem = f"image-test-{int(time.time())}"
    visits = {}
    jpeg = io.BytesIO()
    size = 800, 700
    Image.new("RGB", size, (55, 125, 176)).save(jpeg, format="JPEG")
    original = jpeg.getvalue()
    noise = io.BytesIO()
    Image.effect_noise((1100, 900), 75).save(noise, format="PNG")
    data_image = noise.getvalue()
    inline = base64.b64encode(data_image).decode()

    class Handler(BaseHTTPRequestHandler):
        def do_GET(self):
            path = self.path
            if path == "/-data":
                self.send_bytes(f'<meta name=viewport content="width=device-width"><img style="width:100%" src="data:image/png;base64,{inline}">'.encode(),
                                "text/html", "no-store")
                return
            if path == "/-revoked":
                encoded = base64.b64encode(original).decode()
                self.send_bytes(f"""<meta name=viewport content="width=device-width">
<img style="width:100%" id="picture"><script>
const bytes = Uint8Array.from(atob("{encoded}"), c => c.charCodeAt(0));
const url = URL.createObjectURL(new Blob([bytes], {{type: "image/jpeg"}}));
picture.onload = () => URL.revokeObjectURL(url);
picture.src = url;
</script>""".encode(), "text/html", "no-store")
                return
            if path.endswith(".jpg"):
                visits[path] = visits.get(path, 0) + 1
                if visits[path] > 1:
                    self.send_error(403)
                    return
                content, kind = original, "image/jpeg"
            else:
                url = f"/{stem}{path.removeprefix('/')}.jpg"
                self.send_bytes(f'<meta name=viewport content="width=device-width"><img style="width:100%;height:auto" src="{url}">'.encode(), "text/html", "no-store")
                return
            self.send_bytes(content, kind, "no-store" if "no-store" in path else "public, max-age=3600")

        def send_bytes(self, content, kind, cache):
            self.send_response(200)
            self.send_header("Content-Type", kind)
            self.send_header("Content-Length", str(len(content)))
            self.send_header("Cache-Control", cache)
            self.end_headers()
            self.wfile.write(content)

        def log_message(self, *args):
            pass

    server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    port = server.server_address[1]
    threading.Thread(target=server.serve_forever, daemon=True).start()
    d.adb("reverse", f"tcp:{port}", f"tcp:{port}")
    d.shell(f"pm grant {PACKAGE} android.permission.POST_NOTIFICATIONS", check=False)
    try:
        for case in ("cached", "no-store"):
            # The cache policy is selected by the filename on the server.
            page = f"/-{case}"
            basename = stem + page.removeprefix("/")
            image = f"/{basename}.jpg"
            d.launch(f"http://localhost:{port}{page}")
            d.wait("Меню", timeout=60, exact=True)
            end = time.time() + 15
            while image not in visits and time.time() < end:
                time.sleep(0.25)
            if image not in visits:
                d.fail("test image did not load")
            time.sleep(1)
            d.shell("input swipe 480 480 480 480 1000")
            d.tap("Скачать изображение", exact=True, timeout=15)
            end = time.time() + 35
            while time.time() < end:
                for ext in ("jpg", "png"):
                    filename = f"{basename}.{ext}"
                    data = d.adb("exec-out", "cat", f"/sdcard/Download/{filename}", binary=True, check=False)
                    if data.startswith(b"\x89PNG\r\n\x1a\n") or data == original:
                        break
                else:
                    time.sleep(0.5)
                    continue
                break
            else:
                d.fail(f"saved image is missing: {basename}")
            if data != original:
                assert case != "cached", "cached original was changed"
                saved = Image.open(io.BytesIO(data))
                assert saved.format == "PNG" and saved.size == size
            assert visits[image] == 1, "saving the image fetched it again"
            d.delete_media(filename)
            print(f"{case}: saved with one server request")

        def inline_files():
            return set(d.shell("find /sdcard/Download -maxdepth 1 -name 'download*.png'", check=False).splitlines())

        for case in ("revoked", "data"):
            before = inline_files()
            d.launch(f"http://localhost:{port}/-{case}")
            d.wait("Меню", timeout=60, exact=True)
            time.sleep(2)
            d.shell("input swipe 480 480 480 480 1000")
            d.tap("Скачать изображение", exact=True, timeout=15)
            end = time.time() + 35
            while time.time() < end:
                for path in inline_files() - before:
                    data = d.adb("shell", "-T", "cat " + shlex.quote(path), binary=True, check=False)
                    if not data.startswith(b"\x89PNG\r\n\x1a\n"):
                        continue
                    if case == "data":
                        assert data == data_image, "the long data image changed"
                    else:
                        saved = Image.open(io.BytesIO(data))
                        saved.load()
                        assert saved.format == "PNG" and saved.size == size
                    d.delete_media(os.path.basename(path))
                    print(f"{case}: saved {len(data)} bytes")
                    break
                else:
                    time.sleep(0.5)
                    continue
                break
            else:
                d.fail(f"{case}: PNG was not saved")
    finally:
        server.shutdown()
        d.adb("reverse", "--remove", f"tcp:{port}", check=False)


if __name__ == "__main__":
    main()
