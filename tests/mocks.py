import json
import random
import threading
import time
from datetime import date, timedelta
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlparse

SEEN = []
SEEN_LOCK = threading.Lock()


def make_handler(routes):
    class H(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.0"

        def log_message(self, *a):
            pass

        def _reply(self, status, obj):
            data = json.dumps(obj).encode()
            self.send_response(status)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)

        def _dispatch(self, method):
            u = urlparse(self.path)
            length = int(self.headers.get("Content-Length") or 0)
            body = json.loads(self.rfile.read(length) or b"{}") if length else {}
            with SEEN_LOCK:
                SEEN.append({"path": u.path, "method": method, "cid": self.headers.get("X-Correlation-Id")})
            fn = routes.get((method, u.path))
            if not fn:
                return self._reply(404, {"error": "not-found"})
            status, obj = fn(parse_qs(u.query), body)
            self._reply(status, obj)

        def do_GET(self):
            self._dispatch("GET")

        def do_POST(self):
            self._dispatch("POST")

    return H


class Airlines:
    def __init__(self, seats=20):
        self.lock = threading.Lock()
        self.stock = {}
        self.sold = 0
        start = date(2026, 12, 1)
        for fi, (f, base) in enumerate([("IMD100", 350.50), ("IMD200", 420.50), ("IMD300", 510.50)]):
            for d in range(7):
                self.stock[(f, (start + timedelta(days=d)).isoformat())] = [seats, round(base + 12.25 * d, 2)]

    def routes(self):
        return {
            ("GET", "/health"): lambda q, b: (200, {"status": "ok", "uptimeS": 1}),
            ("GET", "/flight"): self.flight,
            ("POST", "/sell"): self.sell,
        }

    def flight(self, q, b):
        k = (q.get("flight", [""])[0], q.get("day", [""])[0])
        if k not in self.stock:
            return 404, {"error": "not-found"}
        seats, price = self.stock[k]
        return 200, {"flight": k[0], "day": k[1], "priceUSD": price, "seatsAvailable": seats}

    def sell(self, q, b):
        time.sleep(random.uniform(0.3, 0.9))
        k = (b.get("flight"), b.get("day"))
        with self.lock:
            if k not in self.stock:
                return 404, {"error": "not-found"}
            if self.stock[k][0] <= 0:
                return 409, {"error": "sold-out"}
            self.stock[k][0] -= 1
            self.sold += 1
            return 201, {"transactionId": "TX-%05d" % self.sold, "seatsRemaining": self.stock[k][0]}


class Exchange:
    def routes(self):
        return {
            ("GET", "/health"): lambda q, b: (200, {"status": "ok", "uptimeS": 1}),
            ("GET", "/convert"): lambda q, b: (200, {"rate": 5.5, "asOf": "2026-11-23T12:00:00Z"}),
        }


class Fidelity:
    def __init__(self):
        self.points = {}

    def routes(self):
        return {
            ("GET", "/health"): lambda q, b: (200, {"status": "ok", "uptimeS": 1}),
            ("POST", "/bonus"): self.bonus,
        }

    def bonus(self, q, b):
        u = b["user"]
        self.points[u] = self.points.get(u, 0) + int(b["bonus"])
        return 201, {"user": u, "totalPoints": self.points[u]}


def start(port, routes):
    srv = ThreadingHTTPServer(("127.0.0.1", port), make_handler(routes))
    srv.daemon_threads = True
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    return srv
