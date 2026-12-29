"""Serve made-up firmware images to the simulator on this host, until standard input closes.

/esphome.bin and /stock.bin are accepted, /bad.bin has a wrong checksum, /nolength sends no
Content-Length. Nothing here is real firmware, and the simulator never flashes anything.
"""
import http.server, struct, sys, threading, zlib

PORT, SIZE = 8739, 200_000


def image(project):
    body = b"\xe9" + bytes(79) + project.ljust(32, b"\0")
    body += bytes(i * 7 % 251 for i in range(SIZE - len(body) - 4))
    return body + struct.pack("<I", ~zlib.crc32(body, 0xFFFFFFFF) & 0xFFFFFFFF)


FILES = {"/esphome.bin": image(b"cgdn1"), "/stock.bin": image(b"miio_app"), "/bad.bin": image(b"cgdn1")[:-4] + b"nope"}


class Handler(http.server.BaseHTTPRequestHandler):
    def do_GET(self):
        body = FILES.get(self.path, b"not found")
        self.send_response(200 if self.path in FILES or self.path == "/nolength" else 404)
        if self.path != "/nolength":
            self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        try:
            self.wfile.write(body)
        except ConnectionError:
            pass

    def log_message(self, *_):
        pass


if __name__ == "__main__":
    server = http.server.ThreadingHTTPServer(("127.0.0.1", PORT), Handler)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    print("ready", flush=True)
    sys.stdin.read()
