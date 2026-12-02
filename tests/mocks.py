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
                SEEN.append({"path": u.path, "method": method, "cid": self.headers.get("X-Correlation-Id"), "t": time.time()})
            fn = routes.get((method, u.path))
            if not fn:
                return self._reply(404, {"error": "not-found"})
            try:
                res = fn(parse_qs(u.query), body, self)
            except (BrokenPipeError, ConnectionResetError):
                return
            if res is None:
                self.close_connection = True
                return
            try:
                self._reply(*res)
            except (BrokenPipeError, ConnectionResetError):
                pass

        def do_GET(self):
            self._dispatch("GET")

        def do_POST(self):
            self._dispatch("POST")

    return H


def wait_flag(obj, name, limit=30):
    t0 = time.time()
    while getattr(obj, name) and time.time() - t0 < limit:
        time.sleep(0.05)


class Airlines:
    def __init__(self, seats=50):
        self.lock = threading.Lock()
        self.stock = {}
        self.sold = 0
        self.flight_p = 0.0
        self.flight_ttl = 0.0
        self.sell_p = 0.0
        self.sell_ttl = 0.0
        self.hang_flight = False
        self.hang_sell = False
        self._flight_end = 0.0
        self._sell_end = 0.0
        start = date(2026, 12, 1)
        for f, base in [("IMD100", 350.50), ("IMD200", 420.50), ("IMD300", 510.50)]:
            for d in range(7):
                self.stock[(f, (start + timedelta(days=d)).isoformat())] = [seats, round(base + 12.25 * d, 2)]

    def routes(self):
        return {
            ("GET", "/health"): lambda q, b, h: (200, {"status": "ok", "uptimeS": 1}),
            ("GET", "/flight"): self.flight,
            ("POST", "/sell"): self.sell,
        }

    def _window(self, p, ttl, attr):
        now = time.time()
        with self.lock:
            end = getattr(self, attr)
            if now >= end and p > 0 and random.random() < p:
                end = now + ttl
                setattr(self, attr, end)
            return end if end > now else None

    def flight(self, q, b, h):
        if self.hang_flight:
            wait_flag(self, "hang_flight")
        end = self._window(self.flight_p, self.flight_ttl, "_flight_end")
        if end:
            time.sleep(max(0, end - time.time()))
        k = (q.get("flight", [""])[0], q.get("day", [""])[0])
        if k not in self.stock:
            return 404, {"error": "not-found"}
        seats, price = self.stock[k]
        return 200, {"flight": k[0], "day": k[1], "priceUSD": price, "seatsAvailable": seats}

    def sell(self, q, b, h):
        if self.hang_sell:
            wait_flag(self, "hang_sell")
            return None
        time.sleep(random.uniform(0.3, 0.9))
        k = (b.get("flight"), b.get("day"))
        with self.lock:
            if k not in self.stock:
                return 404, {"error": "not-found"}
            if self.stock[k][0] <= 0:
                return 409, {"error": "sold-out"}
            self.stock[k][0] -= 1
            self.sold += 1
            res = (201, {"transactionId": "TX-%05d" % self.sold, "seatsRemaining": self.stock[k][0]})
        end = self._window(self.sell_p, self.sell_ttl, "_sell_end")
        if end:
            time.sleep(max(0, end - time.time()))
            return None
        return res

    def consumed(self):
        return sum(50 - v[0] for v in self.stock.values())


class Exchange:
    def __init__(self):
        self.wrong_p = 0.0
        self.hang = False

    def routes(self):
        return {
            ("GET", "/health"): lambda q, b, h: (200, {"status": "ok", "uptimeS": 1}),
            ("GET", "/convert"): self.convert,
        }

    def convert(self, q, b, h):
        if self.hang:
            wait_flag(self, "hang")
        from datetime import datetime, timezone
        asof = datetime.now(timezone.utc).isoformat()
        rate = 5.5
        if self.wrong_p > 0 and random.random() < self.wrong_p:
            rate = random.choice([0, -5.5, 5.5 * 10 ** random.randint(3, 9), "5,50", "NaN", "abc", ""])
        return 200, {"rate": rate, "asOf": asof}


class Fidelity:
    def __init__(self):
        self.entries = []
        self.lock = threading.Lock()
        self.hang = False
        self.drop_responses = 0

    def routes(self):
        return {
            ("GET", "/health"): lambda q, b, h: (200, {"status": "ok", "uptimeS": 1}),
            ("POST", "/bonus"): self.bonus,
            ("GET", "/points"): self.points,
        }

    def bonus(self, q, b, h):
        if self.hang:
            wait_flag(self, "hang")
        with self.lock:
            self.entries.append({"user": b["user"], "bonus": int(b["bonus"]), "cid": h.headers.get("X-Correlation-Id")})
            drop = self.drop_responses > 0
            if drop:
                self.drop_responses -= 1
        if drop:
            return None
        return 201, {"user": b["user"]}

    def points(self, q, b, h):
        if self.hang:
            wait_flag(self, "hang")
        u = q.get("user", [""])[0]
        with self.lock:
            es = [e for e in self.entries if e["user"] == u]
        return 200, {"user": u, "totalPoints": sum(e["bonus"] for e in es), "entries": es}


def start(port, routes):
    srv = ThreadingHTTPServer(("127.0.0.1", port), make_handler(routes))
    srv.daemon_threads = True
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    return srv


def stop(srv):
    srv.shutdown()
    srv.server_close()
