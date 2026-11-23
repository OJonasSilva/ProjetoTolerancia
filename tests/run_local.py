import json
import os
import shutil
import subprocess
import sys
import tempfile
import threading
import time
import urllib.error
import urllib.request

sys.path.insert(0, os.path.dirname(__file__))
import mocks

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
EVID = os.path.join(ROOT, "tests", "evidencias")
os.makedirs(EVID, exist_ok=True)
CLASSES = os.environ.get("IMDTRAVEL_CLASSES", os.path.join(ROOT, "out"))
BASE = "http://127.0.0.1:18080"
results = []


def call(method, path, body=None, headers=None):
    req = urllib.request.Request(BASE + path, method=method, headers=headers or {})
    data = None
    if body is not None:
        data = json.dumps(body).encode()
        req.add_header("Content-Type", "application/json")
    try:
        with urllib.request.urlopen(req, data, timeout=30) as r:
            return r.status, json.loads(r.read() or b"null"), dict(r.headers)
    except urllib.error.HTTPError as e:
        return e.code, json.loads(e.read() or b"null"), dict(e.headers)


def check(name, cond, detail=""):
    results.append((name, bool(cond), detail))
    print(("PASS " if cond else "FAIL ") + name + (" -- " + str(detail) if detail and not cond else ""))


def buy(flight="IMD100", day="2026-12-01", user="ana", headers=None):
    return call("POST", "/buyTicket", {"flight": flight, "day": day, "user": user}, headers)


air = mocks.Airlines(seats=3)
fid = mocks.Fidelity()
s_air = mocks.start(19101, air.routes())
s_exc = mocks.start(19102, mocks.Exchange().routes())
s_fid = mocks.start(19103, fid.routes())

tmp = tempfile.mkdtemp()
logf = open(os.path.join(EVID, "imdtravel.log"), "w")
env = dict(os.environ, PORT="18080", SALES_DIR=tmp,
           AIRLINESHUB_URL="http://127.0.0.1:19101", EXCHANGE_URL="http://127.0.0.1:19102",
           FIDELITY_URL="http://127.0.0.1:19103")
proc = subprocess.Popen(["java", "-cp", CLASSES, "imdtravel.Main"], env=env, stdout=logf, stderr=subprocess.STDOUT)

for _ in range(50):
    try:
        call("GET", "/health")
        break
    except Exception:
        time.sleep(0.2)

try:
    st, b, _ = call("GET", "/health")
    check("health 200 com status e uptimeS", st == 200 and b["status"] == "ok" and "uptimeS" in b, b)

    st, b, h = buy(headers={"X-Correlation-Id": "cid-teste-1"})
    check("compra 201", st == 201, (st, b))
    check("valores corretos (USD 350.50 x 5.50 = BRL 1927.75, bonus 350)",
          b.get("valueUSD") == 350.5 and b.get("valueBRL") == 1927.75 and b.get("rate") == 5.5 and b.get("bonus") == 350, b)
    check("resposta traz transactionId e rateAsOf", b.get("transactionId") and b.get("rateAsOf"), b)
    check("X-Correlation-Id devolvido igual ao enviado", h.get("X-correlation-id") == "cid-teste-1", h)
    seen = [s for s in mocks.SEEN if s["cid"] == "cid-teste-1" and s["path"] != "/health"]
    check("cid propagado nas 4 chamadas, na ordem /flight /convert /sell /bonus",
          [s["path"] for s in seen] == ["/flight", "/convert", "/sell", "/bonus"], seen)

    st, sl, _ = call("GET", "/sales")
    check("GET /sales contém a compra com correlationId e transactionId",
          st == 200 and any(r["correlationId"] == "cid-teste-1" and r["transactionId"] == b["transactionId"] for r in sl), sl)

    st, b, h = buy()
    check("sem cid de entrada, um é gerado", st == 201 and h.get("X-correlation-id"), h)

    st, b, _ = buy(flight="XXX999")
    check("voo inexistente -> 404", st == 404, (st, b))
    st, b, _ = call("POST", "/buyTicket", {"flight": "IMD100"})
    check("campos ausentes -> 400", st == 400, (st, b))

    n_before = len(call("GET", "/sales")[1])
    codes = [buy(flight="IMD200", day="2026-12-02", user="bia")[0] for _ in range(4)]
    check("3 assentos: 201,201,201 e a 4a compra 409", codes == [201, 201, 201, 409], codes)
    check("compra com 409 não é registrada em /sales", len(call("GET", "/sales")[1]) == n_before + 3)

    out = []
    ths = [threading.Thread(target=lambda: out.append(buy(flight="IMD300", day="2026-12-03", user="u%d" % i)[0])) for i in range(6)]
    t0 = time.time()
    [t.start() for t in ths]
    [t.join() for t in ths]
    el = time.time() - t0
    check("6 compras simultâneas: exatamente 3 vendidas e 3 esgotadas, sem fila na entrada",
          sorted(out) == [201, 201, 201, 409, 409, 409] and el < 3.0, (out, round(el, 2)))

    before = air.stock[("IMD100", "2026-12-04")][0]
    n_before = len(call("GET", "/sales")[1])
    s_fid.shutdown()
    s_fid.server_close()
    t0 = time.time()
    st, b, _ = buy(day="2026-12-04", user="caio")
    check("Fidelity fora -> 500", st == 500, (st, b))
    after = air.stock[("IMD100", "2026-12-04")][0]
    check("divergência: assento consumido no AirlinesHub mas compra não registrada (defeito de projeto)",
          after == before - 1 and len(call("GET", "/sales")[1]) == n_before, (before, after))

    s_exc.shutdown()
    s_exc.server_close()
    st, b, _ = buy(day="2026-12-05")
    check("Exchange fora -> 500", st == 500, (st, b))
    check("com Exchange fora, o assento não é consumido (ordem das chamadas)",
          air.stock[("IMD100", "2026-12-05")][0] == 3)

    logs = [json.loads(l) for l in open(os.path.join(EVID, "imdtravel.log")) if l.strip().startswith("{")]
    check("logs: JSON por linha com ts, svc, cid, event, ms",
          logs and all({"ts", "svc", "cid", "event", "ms"} <= set(l) for l in logs))
    check("logs contêm dep_call, dep_done, dep_error e buy_out",
          {"dep_call", "dep_done", "dep_error", "buy_out"} <= {l["event"] for l in logs})
finally:
    proc.terminate()
    proc.wait()
    logf.close()
    shutil.rmtree(tmp, ignore_errors=True)

passed = sum(1 for _, ok, _ in results if ok)
resumo = "Resumo: %d passaram, %d falharam" % (passed, len(results) - passed)
print(resumo)
with open(os.path.join(EVID, "resultado.txt"), "w") as f:
    for n, ok, d in results:
        f.write(("PASS " if ok else "FAIL ") + n + "\n")
    f.write(resumo + "\n")
sys.exit(0 if passed == len(results) else 1)
