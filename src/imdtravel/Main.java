package imdtravel;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.InetSocketAddress;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;

public class Main {
    private static final long STARTED = System.nanoTime();
    private static final String AIRLINES = env("AIRLINESHUB_URL", "http://airlineshub:8080");
    private static final String EXCHANGE = env("EXCHANGE_URL", "http://exchange:8080");
    private static final String FIDELITY = env("FIDELITY_URL", "http://fidelity:8080");
    private static Sales sales;

    private static final class Reply extends RuntimeException {
        final int status;
        final Map<String, Object> body;

        Reply(int status, Map<String, Object> body) {
            super(null, null, false, false);
            this.status = status;
            this.body = body;
        }
    }

    public static void main(String[] args) throws Exception {
        int port = Integer.parseInt(env("PORT", "8080"));
        sales = new Sales(Path.of(env("SALES_DIR", "/data")));
        HttpServer server = HttpServer.create(new InetSocketAddress(port), 0);
        server.setExecutor(Executors.newCachedThreadPool());
        server.createContext("/buyTicket", Main::handle);
        server.createContext("/sales", Main::handle);
        server.createContext("/health", Main::handle);
        server.start();
        Log.event("-", "started", 0, "port", port);
    }

    private static void handle(HttpExchange ex) throws IOException {
        String path = ex.getRequestURI().getPath();
        String method = ex.getRequestMethod();
        if (path.equals("/health") && method.equals("GET")) {
            health(ex);
        } else if (path.equals("/sales") && method.equals("GET")) {
            send(ex, 200, sales.asJsonArray());
        } else if (path.equals("/buyTicket") && method.equals("POST")) {
            buyTicket(ex);
        } else {
            send(ex, 404, Json.write(Map.of("error", "not-found")));
        }
    }

    private static void health(HttpExchange ex) throws IOException {
        boolean ok = sales.writable();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("status", ok ? "ok" : "unavailable");
        m.put("uptimeS", (System.nanoTime() - STARTED) / 1_000_000_000L);
        send(ex, ok ? 200 : 503, Json.write(m));
    }

    private static void buyTicket(HttpExchange ex) throws IOException {
        long t0 = System.nanoTime();
        String cid = ex.getRequestHeaders().getFirst("X-Correlation-Id");
        if (cid == null || cid.isBlank()) cid = UUID.randomUUID().toString();
        ex.getResponseHeaders().set("X-Correlation-Id", cid);
        Log.event(cid, "buy_in", 0);
        int status;
        Map<String, Object> body;
        try {
            body = process(cid, new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            status = 201;
        } catch (Reply r) {
            status = r.status;
            body = r.body;
        } catch (IOException | InterruptedException e) {
            status = 500;
            body = error("dependency-failure");
        }
        Log.event(cid, "buy_out", Remote.ms(t0), "status", status);
        send(ex, status, Json.write(body));
    }

    private static Map<String, Object> process(String cid, String raw) throws IOException, InterruptedException {
        Map<String, Object> in;
        try {
            in = Json.parseObject(raw);
        } catch (RuntimeException e) {
            throw new Reply(400, error("invalid-request"));
        }
        String flight = text(in.get("flight"));
        String day = text(in.get("day"));
        String user = text(in.get("user"));
        if (flight == null || day == null || user == null) throw new Reply(400, error("invalid-request"));

        String q = "?flight=" + enc(flight) + "&day=" + enc(day);
        Remote.Resp f = Remote.get("airlineshub", cid, AIRLINES + "/flight" + q);
        if (f.status() == 404) throw new Reply(404, error("not-found"));
        if (f.status() != 200 || f.body() == null || !(f.body().get("priceUSD") instanceof BigDecimal)) {
            throw new Reply(500, error("airlineshub-flight-failed"));
        }
        BigDecimal priceUsd = (BigDecimal) f.body().get("priceUSD");

        Remote.Resp x = Remote.get("exchange", cid, EXCHANGE + "/convert");
        if (x.status() != 200 || x.body() == null || !(x.body().get("rate") instanceof BigDecimal)) {
            throw new Reply(500, error("exchange-failed"));
        }
        BigDecimal rate = (BigDecimal) x.body().get("rate");
        Object rateAsOf = x.body().get("asOf");

        Map<String, Object> sellBody = new LinkedHashMap<>();
        sellBody.put("flight", flight);
        sellBody.put("day", day);
        Remote.Resp s = Remote.post("airlineshub", cid, AIRLINES + "/sell", sellBody);
        if (s.status() == 409) throw new Reply(409, error("sold-out"));
        if (s.status() != 201 || s.body() == null || s.body().get("transactionId") == null) {
            throw new Reply(500, error("airlineshub-sell-failed"));
        }
        String transactionId = String.valueOf(s.body().get("transactionId"));

        long bonus = priceUsd.toBigInteger().longValue();
        Map<String, Object> bonusBody = new LinkedHashMap<>();
        bonusBody.put("user", user);
        bonusBody.put("bonus", bonus);
        Remote.Resp b = Remote.post("fidelity", cid, FIDELITY + "/bonus", bonusBody);
        if (b.status() != 201) throw new Reply(500, error("fidelity-failed"));

        BigDecimal valueBrl = priceUsd.multiply(rate).setScale(2, RoundingMode.HALF_UP);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("transactionId", transactionId);
        out.put("flight", flight);
        out.put("day", day);
        out.put("user", user);
        out.put("valueUSD", priceUsd);
        out.put("valueBRL", valueBrl);
        out.put("rate", rate);
        out.put("rateAsOf", rateAsOf);
        out.put("bonus", bonus);

        Map<String, Object> rec = new LinkedHashMap<>();
        rec.put("correlationId", cid);
        rec.put("transactionId", transactionId);
        rec.put("flight", flight);
        rec.put("day", day);
        rec.put("user", user);
        rec.put("valueUSD", priceUsd);
        rec.put("valueBRL", valueBrl);
        rec.put("ts", Instant.now().toString());
        sales.append(rec);
        return out;
    }

    private static String text(Object o) {
        if (o == null) return null;
        String s = String.valueOf(o);
        return s.isBlank() ? null : s;
    }

    private static Map<String, Object> error(String code) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("error", code);
        return m;
    }

    private static String enc(String v) {
        return URLEncoder.encode(v, StandardCharsets.UTF_8);
    }

    private static String env(String k, String d) {
        String v = System.getenv(k);
        return v == null || v.isBlank() ? d : v;
    }

    private static void send(HttpExchange ex, int status, String json) throws IOException {
        byte[] b = json.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(status, b.length);
        ex.getResponseBody().write(b);
        ex.close();
    }
}
