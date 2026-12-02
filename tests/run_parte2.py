import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import threading
import time
import urllib.error
import urllib.request
from collections import Counter

sys.path.insert(0, os.path.dirname(__file__))
import mocks

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
EVID = os.path.join(ROOT, "tests", "evidencias", "parte2")
os.makedirs(EVID, exist_ok=True)
CLASSES = os.environ.get("IMDTRAVEL_CLASSES", os.path.join(ROOT, "out"))
BASE = "http://127.0.0.1:18080"
FID_PORT = 19103
results = []

air = mocks.Airlines()
exc = mocks.Exchange()
fid = mocks.Fidelity()
srv = {
    "air": mocks.start(19101, air.routes()),
    "exc": mocks.start(19102, exc.routes()),
    "fid": mocks.start(FID_PORT, fid.routes()),
}
proc = None
tmpdir = None
logf = None


def call(method, path, body=None, headers=None):
    req = urllib.request.Request(BASE + path, method=method, headers=headers or {})
    data = None
    if body is not None:
        data = json.dumps(body).encode()
        req.add_header("Content-Type", "application/json")
    try:
        with urllib.request.urlopen(req, data, timeout=30) as r:
            return r.status, json.loads(r.read() or b"null")
    except urllib.error.HTTPError as e:
        return e.code, json.loads(e.read() or b"null")


def buy(user, flight="IMD100", day="2026-12-01", cid=None):
    t0 = time.time()
    st, b = call("POST", "/buyTicket", {"flight": flight, "day": day, "user": user},
                 {"X-Correlation-Id": cid} if cid else None)
    return st, b, time.time() - t0


def check(name, cond, detail=""):
    results.append((name, bool(cond), detail))
    print(("PASS " if cond else "FAIL ") + name + (" -- " + str(detail)[:300] if detail and not cond else ""), flush=True)


def reset_mocks():
    air.__init__()
    exc.__init__()
    fid.__init__()
    if srv["fid"] is None:
        srv["fid"] = mocks.start(FID_PORT, fid.routes())
    mocks.SEEN.clear()


def fresh(name, catalog=True, **over):
    global proc, tmpdir, logf
    stop_proc()
    reset_mocks()
    tmpdir = tempfile.mkdtemp()
    logf = open(os.path.join(EVID, name + ".log"), "w")
    env = dict(os.environ, PORT="18080", SALES_DIR=tmpdir,
               AIRLINESHUB_URL="http://127.0.0.1:19101", EXCHANGE_URL="http://127.0.0.1:19102",
               FIDELITY_URL="http://127.0.0.1:19103", BREAKER_OPEN_MS="3000", RATE_MAX_AGE_S="4",
               RATE_REFRESH_MS="1000", OUTBOX_INTERVAL_MS="500")
    if catalog:
        env.update(CATALOG_FLIGHTS="IMD100,IMD200,IMD300", CATALOG_START_DATE="2026-12-01", CATALOG_DAYS="7")
    env.update({k: str(v) for k, v in over.items()})
    proc = subprocess.Popen(["java", "-cp", CLASSES, "imdtravel.Main"], env=env, stdout=logf, stderr=subprocess.STDOUT)
    for _ in range(100):
        try:
            call("GET", "/health")
            break
        except Exception:
            time.sleep(0.1)
    time.sleep(1.6 if catalog else 0.6)


def stop_proc():
    global proc, tmpdir, logf
    if proc:
        proc.terminate()
        proc.wait()
        proc = None
    if logf:
        logf.close()
        logf = None
    if tmpdir:
        shutil.rmtree(tmpdir, ignore_errors=True)
        tmpdir = None


def log_events(name):
    out = []
    for line in open(os.path.join(EVID, name + ".log")):
        if line.startswith("{"):
            out.append(json.loads(line))
    return out


def wait_until(fn, limit):
    t0 = time.time()
    while time.time() - t0 < limit:
        if fn():
            return True
        time.sleep(0.2)
    return False


def degs(b):
    return b.get("degradations", []) if isinstance(b, dict) else []


try:
    fresh("s1-normal")
    st, b, t = buy("n1")
    check("normal: 201, degraded=false, degradations vazio", st == 201 and b["degraded"] is False and b["degradations"] == [], (st, b))
    check("normal: valores (350,50 x 5,50 = 1927,75; bônus 350)", b["valueBRL"] == 1927.75 and b["bonus"] == 350, b)
    time.sleep(0.2)
    check("normal: bônus creditado e venda registrada", len(fid.entries) == 1 and len(call("GET", "/sales")[1]) == 1)
    out = []
    ths = [threading.Thread(target=lambda i=i: out.append(buy("c%d" % i, flight="IMD200", day="2026-12-02")[0])) for i in range(20)]
    [x.start() for x in ths]
    [x.join() for x in ths]
    check("normal: 20 compras simultâneas, todas 201", out == [201] * 20, out)

    fresh("s2-p1-prazo")
    for name, setter in [("flight", lambda v: setattr(air, "hang_flight", v)),
                         ("convert", lambda v: setattr(exc, "hang", v)),
                         ("sell", lambda v: setattr(air, "hang_sell", v)),
                         ("bonus", lambda v: setattr(fid, "hang", v))]:
        setter(True)
        st, b, t = buy("h-" + name)
        setter(False)
        time.sleep(0.3)
        exp = 200 if name == "sell" else 201
        check("P1 %s pausado: status %d em %.2fs (< 5 s)" % (name, exp, t), st == exp and t < 5.0, (st, round(t, 2), b))
    air.hang_flight = exc.hang = air.hang_sell = fid.hang = True
    st, b, t = buy("h-todos")
    air.hang_flight = exc.hang = air.hang_sell = fid.hang = False
    check("P1 as quatro pausadas: responde em %.2fs (< 5 s)" % t, st in (200, 503) and t < 5.0, (st, b))

    fresh("s2b-p1-frio", catalog=False)
    air.hang_flight = True
    st, b, t = buy("frio")
    air.hang_flight = False
    check("P1 sem preço em cache e /flight pausado: 503 em %.2fs (< 5 s), sem vender" % t,
          st == 503 and t < 5.0 and air.consumed() == 0, (st, round(t, 2), b))

    fresh("s3-p2-resposta")
    exc.wrong_p = 1.0
    rs = []
    for i in range(14):
        rs.append(buy("r%d" % i))
        time.sleep(0.5)
    check("P2/P6 /convert sempre errado: todas as compras 201", all(r[0] == 201 for r in rs), [r[0] for r in rs])
    ok = all(5.0 <= r[1]["rate"] <= 6.0 and r[1]["valueUSD"] * 5 - 0.01 <= r[1]["valueBRL"] <= r[1]["valueUSD"] * 6 + 0.01 for r in rs if r[0] == 201)
    check("P2 nenhuma resposta com taxa fora de [5,6] nem valor derivado dela", ok)
    sl = call("GET", "/sales")[1]
    check("P2 nenhuma venda gravada fora de [5,6]", len(sl) == 14 and all(s["valueUSD"] * 5 - 0.01 <= s["valueBRL"] <= s["valueUSD"] * 6 + 0.01 for s in sl))
    seen_d = set(d for r in rs for d in degs(r[1]))
    check("P6 usa taxa do cache enquanto jovem e depois o padrão, sempre declarado",
          {"exchange-rate-from-cache", "exchange-rate-default"} <= seen_d and all(r[1]["degraded"] for r in rs), seen_d)
    ages = [e["ageS"] for e in log_events("s3-p2-resposta") if e["event"] == "rate_from_cache"]
    check("P6 idade máxima do dado em cache respeitada (RATE_MAX_AGE_S=4)", ages and max(ages) <= 4, ages)

    fresh("s4-omissao")
    air.sell_p, air.sell_ttl = 1.0, 4.0
    out = []
    ths = [threading.Thread(target=lambda i=i: out.append(buy("o%d" % i, cid="om-%d" % i))) for i in range(8)]
    [x.start() for x in ths]
    [x.join() for x in ths]
    check("P1 omissão: todas respondem em < 5 s (máx %.2fs)" % max(r[2] for r in out), all(r[2] < 5 for r in out))
    check("P4 omissão: nenhuma 201; respostas 200 declaram venda não confirmada",
          all(r[0] in (200, 503) for r in out) and all(r[0] != 200 or (r[1]["degraded"] and "sale-unconfirmed" in r[1]["degradations"]) for r in out),
          [(r[0], r[1]) for r in out])
    sells = Counter(s["cid"] for s in mocks.SEEN if s["path"] == "/sell")
    check("P3 no máximo um /sell por requisição de compra", sells and max(sells.values()) == 1, sells)
    check("P3 assentos consumidos <= compras", air.consumed() <= 8, air.consumed())
    n_sell = len([s for s in mocks.SEEN if s["path"] == "/sell"])
    st, b, t = buy("o-aberto")
    n_sell2 = len([s for s in mocks.SEEN if s["path"] == "/sell"])
    check("P7 disjuntor aberto: falha rápida (%.2fs) e sem novo /sell" % t, st == 503 and t < 0.6 and n_sell2 == n_sell, (st, round(t, 2), b))
    air.sell_p = 0
    time.sleep(4.5)
    st, b, t = buy("o-volta")
    check("P7 omissão termina: volta ao normal sozinho (201, sem degradação)", st == 201 and b["degraded"] is False, (st, b))
    check("P4 /sales só tem vendas confirmadas; as incertas ficam em /unconfirmed",
          len(call("GET", "/sales")[1]) == 1 and len(call("GET", "/unconfirmed")[1]) >= 1)

    fresh("s5-crash")
    mocks.stop(srv["fid"])
    srv["fid"] = None
    rs = []
    for i in range(5):
        rs.append(buy("k%d" % i, cid="cr-%d" % i))
    check("P5 Fidelity fora: todas as compras 201 com bonus-deferred",
          all(r[0] == 201 and "bonus-deferred" in r[1]["degradations"] and r[1]["degraded"] for r in rs), [(r[0], degs(r[1])) for r in rs])
    check("P1 Fidelity fora: compras em < 5 s", all(r[2] < 5 for r in rs))
    check("P5 bônus pendentes registrados", call("GET", "/health")[1]["bonusPending"] == 5)
    srv["fid"] = mocks.start(FID_PORT, fid.routes())
    ok = wait_until(lambda: call("GET", "/health")[1]["bonusPending"] == 0, 15)
    cids = Counter(e["cid"] for e in fid.entries)
    check("P5/P7 Fidelity volta: todos os bônus creditados sozinho, exatamente uma vez",
          ok and len(fid.entries) == 5 and set(cids.values()) == {1} and sum(e["bonus"] for e in fid.entries) == 5 * 350, (ok, cids))

    fresh("s5b-bonus-ambiguo")
    fid.drop_responses = 1
    st, b, t = buy("amb", cid="amb-1")
    ok = wait_until(lambda: call("GET", "/health")[1]["bonusPending"] == 0, 10)
    check("P5 resposta do /bonus perdida: compra 201 e bônus creditado exatamente uma vez (sem duplicar)",
          st == 201 and ok and [e["cid"] for e in fid.entries] == ["amb-1"], (st, ok, fid.entries))

    fresh("s6-tempo")
    air.flight_p, air.flight_ttl = 1.0, 3.0
    rs = []
    for i in range(8):
        rs.append(buy("t%d" % i, cid="tp-%d" % i))
        time.sleep(0.3)
    check("P6 /flight lento: todas as compras 201 em < 5 s", all(r[0] == 201 and r[2] < 5 for r in rs), [(r[0], round(r[2], 2)) for r in rs])
    check("P6 compras com preço do cache declaram a degradação", any("flight-price-from-cache" in degs(r[1]) for r in rs))
    flights_by_cid = Counter(s["cid"] for s in mocks.SEEN if s["path"] == "/flight")
    check("P7 disjuntor do /flight aberto: compras seguintes nem chamam o AirlinesHub",
          any(flights_by_cid.get("tp-%d" % i, 0) == 0 for i in range(8)), flights_by_cid)
    air.flight_p = 0
    time.sleep(4.5)
    st, b, t = buy("t-volta")
    check("P7 /flight normaliza: volta ao preço ao vivo sozinho (sem degradação)", st == 201 and b["degraded"] is False, (st, b))

    fresh("s6b-tempo-frio", catalog=False)
    air.flight_p, air.flight_ttl = 1.0, 3.0
    st, b, t = buy("tf")
    check("P6 /flight lento sem cache: compra 201 em %.2fs (< 5 s)" % t, st == 201 and t < 5.0, (st, round(t, 2), b))
finally:
    stop_proc()
    for s in srv.values():
        if s:
            mocks.stop(s)

passed = sum(1 for _, ok, _ in results if ok)
resumo = "Resumo: %d passaram, %d falharam" % (passed, len(results) - passed)
print(resumo)
with open(os.path.join(EVID, "resultado.txt"), "w") as f:
    for n, ok, d in results:
        f.write(("PASS " if ok else "FAIL ") + n + "\n")
    f.write(resumo + "\n")
sys.exit(0 if passed == len(results) else 1)
