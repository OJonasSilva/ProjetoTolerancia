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
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

public class Main {
    private static final long STARTED = System.nanoTime();
    private static final Breaker FLIGHT = new Breaker("airlineshub-flight", Config.BREAKER_FAILURES, Config.BREAKER_OPEN_MS);
    private static final Breaker CONVERT = new Breaker("exchange-convert", Config.BREAKER_FAILURES, Config.BREAKER_OPEN_MS);
    private static final Breaker SELL = new Breaker("airlineshub-sell", Config.BREAKER_FAILURES, Config.BREAKER_OPEN_MS);
    private static final Breaker BONUS = new Breaker("fidelity-bonus", Config.BREAKER_FAILURES, Config.BREAKER_OPEN_MS);
    private static Sales sales;
    private static Sales unconfirmed;
    private static Outbox outbox;

    private static final class Reply extends RuntimeException {
        private static final long serialVersionUID = 1L;
        final int status;
        final transient Map<String, Object> body;

        Reply(int status, Map<String, Object> body) {
            super(null, null, false, false);
            this.status = status;
            this.body = body;
        }
    }

    private static final class Ctx {
        final String cid;
        final long deadline;
        final List<String> deg = new ArrayList<>();

        Ctx(String cid, long arrival) {
            this.cid = cid;
            this.deadline = arrival + (Config.TOTAL_BUDGET_MS - Config.SAFETY_MARGIN_MS) * 1_000_000L;
        }

        long rem() {
            return (deadline - System.nanoTime()) / 1_000_000L;
        }
    }

    public static void main(String[] args) throws Exception {
        Path dir = Path.of(Config.DATA_DIR);
        sales = new Sales(dir, "sales.jsonl");
        unconfirmed = new Sales(dir, "unconfirmed.jsonl");
        outbox = new Outbox(dir, BONUS);

        ScheduledExecutorService bg = Executors.newScheduledThreadPool(3, r -> {
            Thread t = new Thread(r, "bg");
            t.setDaemon(true);
            return t;
        });
        bg.scheduleWithFixedDelay(guard(outbox::drain), 500, Config.OUTBOX_INTERVAL_MS, TimeUnit.MILLISECONDS);
        bg.scheduleWithFixedDelay(guard(Main::refreshRate), 0, Config.RATE_REFRESH_MS, TimeUnit.MILLISECONDS);
        bg.scheduleWithFixedDelay(guard(Main::prefetchPrices), 0, Config.PRICE_PREFETCH_S, TimeUnit.SECONDS);

        HttpServer server = HttpServer.create(new InetSocketAddress(Config.PORT), 0);
        server.setExecutor(Executors.newCachedThreadPool());
        server.createContext("/buyTicket", Main::handle);
        server.createContext("/sales", Main::handle);
        server.createContext("/unconfirmed", Main::handle);
        server.createContext("/health", Main::handle);
        server.start();
        Log.event("-", "started", 0, "port", Config.PORT);
    }

    private static Runnable guard(Runnable r) {
        return () -> {
            try {
                r.run();
            } catch (Throwable t) {
                Log.event("-", "bg_error", 0, "detail", String.valueOf(t));
            }
        };
    }

    private static void refreshRate() {
        try {
            Remote.Resp r = Remote.await(Remote.get("exchange", "-", Config.EXCHANGE + "/convert",
                    Config.CONVERT_TIMEOUT_MS), Config.CONVERT_TIMEOUT_MS);
            if (r.status() == 200 && r.body() != null) {
                BigDecimal v = Cache.validRate(r.body().get("rate"));
                if (v != null) Cache.putRate(v, r.body().get("asOf"));
            }
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
        }
    }

    private static void prefetchPrices() {
        if (Config.CATALOG_FLIGHTS.isBlank()) return;
        LocalDate start = LocalDate.parse(Config.CATALOG_START_DATE);
        for (String flight : Config.CATALOG_FLIGHTS.split(",")) {
            for (int d = 0; d < Config.CATALOG_DAYS; d++) {
                fetchPrice("-", flight.trim(), start.plusDays(d).toString());
            }
        }
    }

    private static CompletableFuture<Remote.Resp> fetchPrice(String cid, String flight, String day) {
        String url = Config.AIRLINES + "/flight?flight=" + enc(flight) + "&day=" + enc(day);
        CompletableFuture<Remote.Resp> f = Remote.get("airlineshub", cid, url, Config.FLIGHT_HARD_TIMEOUT_MS);
        f.thenAccept(r -> {
            BigDecimal p = priceOf(r);
            if (p != null) Cache.putPrice(Cache.key(flight, day), p);
        });
        return f;
    }

    private static BigDecimal priceOf(Remote.Resp r) {
        if (r.status() == 200 && r.body() != null && r.body().get("priceUSD") instanceof BigDecimal b && b.signum() > 0) {
            return b;
        }
        return null;
    }

    private static void handle(HttpExchange ex) throws IOException {
        String path = ex.getRequestURI().getPath();
        String method = ex.getRequestMethod();
        if (path.equals("/health") && method.equals("GET")) {
            health(ex);
        } else if (path.equals("/sales") && method.equals("GET")) {
            send(ex, 200, sales.asJsonArray());
        } else if (path.equals("/unconfirmed") && method.equals("GET")) {
            send(ex, 200, unconfirmed.asJsonArray());
        } else if (path.equals("/buyTicket") && method.equals("POST")) {
            buyTicket(ex);
        } else {
            send(ex, 404, Json.write(Map.of("error", "not-found")));
        }
    }

    private static void health(HttpExchange ex) throws IOException {
        boolean ok = sales.writable();
        Map<String, Object> breakers = new LinkedHashMap<>();
        breakers.put("flight", FLIGHT.state());
        breakers.put("convert", CONVERT.state());
        breakers.put("sell", SELL.state());
        breakers.put("bonus", BONUS.state());
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("status", ok ? "ok" : "unavailable");
        m.put("uptimeS", (System.nanoTime() - STARTED) / 1_000_000_000L);
        m.put("breakers", breakers);
        m.put("bonusPending", outbox.size());
        send(ex, ok ? 200 : 503, Json.write(m));
    }

    private static void buyTicket(HttpExchange ex) throws IOException {
        long t0 = System.nanoTime();
        String cid = ex.getRequestHeaders().getFirst("X-Correlation-Id");
        if (cid == null || cid.isBlank()) cid = UUID.randomUUID().toString();
        ex.getResponseHeaders().set("X-Correlation-Id", cid);
        Log.event(cid, "buy_in", 0);
        Ctx ctx = new Ctx(cid, t0);
        int status;
        Map<String, Object> body;
        try {
            body = process(ctx, new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            status = 201;
        } catch (Reply r) {
            status = r.status;
            body = r.body;
        } catch (RuntimeException e) {
            Log.event(cid, "internal_error", 0, "detail", String.valueOf(e));
            status = 500;
            body = error("internal-error");
        }
        Log.event(cid, "buy_out", Remote.ms(t0), "status", status, "degradations", String.join(",", ctx.deg));
        send(ex, status, Json.write(body));
    }

    private static Map<String, Object> process(Ctx ctx, String raw) {
        String cid = ctx.cid;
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

        long reserve = Config.SELL_TIMEOUT_MS + 100;
        BigDecimal priceUsd = price(ctx, flight, day, reserve);
        BigDecimal rate;
        Object rateAsOf = null;
        BigDecimal live = liveRate(ctx, reserve);
        if (live != null) {
            rate = live;
            Cache.Rate r = Cache.freshRate();
            if (r != null) rateAsOf = r.asOf();
        } else {
            Cache.Rate c = Cache.freshRate();
            if (c != null) {
                rate = c.value();
                rateAsOf = c.asOf();
                ctx.deg.add("exchange-rate-from-cache");
                Log.event(cid, "rate_from_cache", 0, "ageS", Cache.ageS(c));
            } else {
                rate = Config.RATE_FALLBACK;
                ctx.deg.add("exchange-rate-default");
                Log.event(cid, "rate_default", 0);
            }
        }
        if (rate.compareTo(Config.RATE_MIN) < 0 || rate.compareTo(Config.RATE_MAX) > 0) {
            throw new Reply(503, error("rate-unavailable"));
        }
        BigDecimal valueBrl = priceUsd.multiply(rate).setScale(2, RoundingMode.HALF_UP);

        String transactionId = sell(ctx, flight, day, user, priceUsd, valueBrl);

        long bonus = priceUsd.toBigInteger().longValue();
        Outbox.Item item = new Outbox.Item(UUID.randomUUID().toString(), cid, user, bonus);
        outbox.enqueue(item);
        boolean credited = false;
        if (BONUS.allow()) {
            long wait = Math.min(Config.BONUS_TIMEOUT_MS, ctx.rem() - 50);
            if (wait >= 50) credited = outbox.attempt(item, wait);
            else BONUS.release();
        }
        if (!credited) ctx.deg.add("bonus-deferred");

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
        out.put("degraded", !ctx.deg.isEmpty());
        out.put("degradations", new ArrayList<>(ctx.deg));

        Map<String, Object> rec = new LinkedHashMap<>();
        rec.put("correlationId", cid);
        rec.put("transactionId", transactionId);
        rec.put("flight", flight);
        rec.put("day", day);
        rec.put("user", user);
        rec.put("valueUSD", priceUsd);
        rec.put("valueBRL", valueBrl);
        rec.put("ts", Instant.now().toString());
        rec.put("degraded", !ctx.deg.isEmpty());
        rec.put("degradations", new ArrayList<>(ctx.deg));
        try {
            sales.append(rec);
        } catch (IOException e) {
            Log.event(cid, "sales_write_error", 0, "detail", String.valueOf(e.getMessage()));
        }
        return out;
    }

    private static BigDecimal price(Ctx ctx, String flight, String day, long reserve) {
        String key = Cache.key(flight, day);
        Cache.Price cached = Cache.price(key);
        if (cached == null) {
            long wait = ctx.rem() - reserve;
            if (wait <= 0) throw new Reply(503, error("deadline"));
            try {
                Remote.Resp f = Remote.await(fetchPrice(ctx.cid, flight, day), wait);
                if (f.status() == 404) throw new Reply(404, error("not-found"));
                BigDecimal p = priceOf(f);
                if (p == null) throw new Reply(503, error("price-unavailable"));
                return p;
            } catch (IOException | InterruptedException e) {
                if (e instanceof InterruptedException) Thread.currentThread().interrupt();
                throw new Reply(503, error("price-unavailable"));
            }
        }
        if (FLIGHT.allow()) {
            long wait = Math.min(Config.FLIGHT_TIMEOUT_MS, ctx.rem() - reserve);
            if (wait > 0) {
                try {
                    Remote.Resp f = Remote.await(fetchPrice(ctx.cid, flight, day), wait);
                    if (f.status() == 404) {
                        FLIGHT.success();
                        throw new Reply(404, error("not-found"));
                    }
                    BigDecimal p = priceOf(f);
                    if (p != null) {
                        FLIGHT.success();
                        return p;
                    }
                    FLIGHT.failure();
                } catch (IOException e) {
                    FLIGHT.failure();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    FLIGHT.release();
                }
            } else {
                FLIGHT.release();
            }
        }
        ctx.deg.add("flight-price-from-cache");
        Log.event(ctx.cid, "price_from_cache", 0, "ageS", (System.currentTimeMillis() - cached.atMs()) / 1000);
        return cached.usd();
    }

    private static BigDecimal liveRate(Ctx ctx, long reserve) {
        if (ctx.rem() <= reserve + 50 || !CONVERT.allow()) return null;
        boolean attempted = false;
        BigDecimal result = null;
        for (int a = 0; a < Config.CONVERT_ATTEMPTS && result == null; a++) {
            long wait = Math.min(Config.CONVERT_TIMEOUT_MS, ctx.rem() - reserve);
            if (wait <= 0) break;
            attempted = true;
            try {
                Remote.Resp x = Remote.await(Remote.get("exchange", ctx.cid, Config.EXCHANGE + "/convert", wait), wait);
                BigDecimal v = x.status() == 200 && x.body() != null ? Cache.validRate(x.body().get("rate")) : null;
                if (v != null) {
                    result = v;
                    Cache.putRate(v, x.body().get("asOf"));
                } else {
                    Log.event(ctx.cid, "rate_invalid", 0, "status", x.status(), "raw", String.valueOf(x.raw()));
                }
            } catch (IOException e) {
                break;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        if (!attempted) CONVERT.release();
        else if (result != null) CONVERT.success();
        else CONVERT.failure();
        return result;
    }

    private static String sell(Ctx ctx, String flight, String day, String user, BigDecimal priceUsd, BigDecimal valueBrl) {
        long wait = Math.min(Config.SELL_TIMEOUT_MS, ctx.rem());
        if (wait < 100) throw new Reply(503, error("deadline"));
        if (!SELL.allow()) {
            Log.event(ctx.cid, "sell_skipped_breaker_open", 0);
            throw new Reply(503, error("airlineshub-unavailable"));
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("flight", flight);
        body.put("day", day);
        Remote.Resp s;
        try {
            s = Remote.await(Remote.post("airlineshub", ctx.cid, Config.AIRLINES + "/sell", body, wait), wait);
        } catch (IOException e) {
            SELL.failure();
            if (Remote.neverSent(e)) throw new Reply(503, error("airlineshub-unavailable"));
            throw unconfirmed(ctx, flight, day, user, priceUsd, valueBrl, e.getClass().getSimpleName());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            SELL.release();
            throw unconfirmed(ctx, flight, day, user, priceUsd, valueBrl, "interrupted");
        }
        if (s.status() == 409) {
            SELL.success();
            throw new Reply(409, error("sold-out"));
        }
        if (s.status() == 404) {
            SELL.success();
            throw new Reply(404, error("not-found"));
        }
        if (s.status() != 201) {
            SELL.failure();
            throw unconfirmed(ctx, flight, day, user, priceUsd, valueBrl, "status-" + s.status());
        }
        SELL.success();
        Object id = s.body() == null ? null : s.body().get("transactionId");
        return id == null ? "unknown" : String.valueOf(id);
    }

    private static Reply unconfirmed(Ctx ctx, String flight, String day, String user, BigDecimal priceUsd,
                                     BigDecimal valueBrl, String reason) {
        ctx.deg.add("sale-unconfirmed");
        Log.event(ctx.cid, "sale_unconfirmed", 0, "reason", reason);
        Map<String, Object> rec = new LinkedHashMap<>();
        rec.put("correlationId", ctx.cid);
        rec.put("flight", flight);
        rec.put("day", day);
        rec.put("user", user);
        rec.put("valueUSD", priceUsd);
        rec.put("valueBRL", valueBrl);
        rec.put("reason", reason);
        rec.put("ts", Instant.now().toString());
        try {
            unconfirmed.append(rec);
        } catch (IOException e) {
            Log.event(ctx.cid, "unconfirmed_write_error", 0, "detail", String.valueOf(e.getMessage()));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", "unconfirmed");
        out.put("flight", flight);
        out.put("day", day);
        out.put("user", user);
        out.put("valueUSD", priceUsd);
        out.put("valueBRL", valueBrl);
        out.put("degraded", true);
        out.put("degradations", new ArrayList<>(ctx.deg));
        return new Reply(200, out);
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

    private static void send(HttpExchange ex, int status, String json) throws IOException {
        byte[] b = json.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(status, b.length);
        ex.getResponseBody().write(b);
        ex.close();
    }
}
