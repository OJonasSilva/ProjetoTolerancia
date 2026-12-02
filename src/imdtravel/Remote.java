package imdtravel;

import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

final class Remote {
    record Resp(int status, Map<String, Object> body, String raw) {
    }

    private static final HttpClient CLIENT = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofMillis(Config.CONNECT_TIMEOUT_MS))
            .build();

    private Remote() {
    }

    static CompletableFuture<Resp> get(String dep, String cid, String url, long timeoutMs) {
        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .header("X-Correlation-Id", cid)
                .header("Accept", "application/json")
                .timeout(Duration.ofMillis(Math.max(1, timeoutMs)))
                .GET()
                .build();
        return send(dep, cid, "GET", url, req);
    }

    static CompletableFuture<Resp> post(String dep, String cid, String url, Map<String, Object> body, long timeoutMs) {
        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .header("X-Correlation-Id", cid)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .timeout(Duration.ofMillis(Math.max(1, timeoutMs)))
                .POST(HttpRequest.BodyPublishers.ofString(Json.write(body)))
                .build();
        return send(dep, cid, "POST", url, req);
    }

    static Resp await(CompletableFuture<Resp> f, long waitMs) throws IOException, InterruptedException {
        try {
            return f.get(Math.max(1, waitMs), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            throw new HttpTimeoutException("espera esgotada");
        } catch (ExecutionException e) {
            Throwable c = e.getCause();
            if (c instanceof IOException io) throw io;
            throw new IOException(c);
        }
    }

    static boolean neverSent(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof ConnectException || t instanceof HttpConnectTimeoutException
                    || t instanceof UnknownHostException) {
                return true;
            }
        }
        return false;
    }

    private static CompletableFuture<Resp> send(String dep, String cid, String method, String url, HttpRequest req) {
        long t0 = System.nanoTime();
        Log.event(cid, "dep_call", 0, "dep", dep, "method", method, "url", url);
        return CLIENT.sendAsync(req, HttpResponse.BodyHandlers.ofString()).handle((r, err) -> {
            if (err != null) {
                Throwable c = err.getCause() != null && err instanceof java.util.concurrent.CompletionException
                        ? err.getCause() : err;
                Log.event(cid, "dep_error", ms(t0), "dep", dep, "error", c.getClass().getSimpleName(),
                        "detail", String.valueOf(c.getMessage()));
                throw new java.util.concurrent.CompletionException(c);
            }
            Map<String, Object> parsed = null;
            String txt = r.body();
            if (txt != null && !txt.isBlank()) {
                try {
                    parsed = Json.parseObject(txt);
                } catch (RuntimeException e) {
                    parsed = null;
                }
            }
            Log.event(cid, "dep_done", ms(t0), "dep", dep, "status", r.statusCode());
            return new Resp(r.statusCode(), parsed, txt);
        });
    }

    static long ms(long t0) {
        return (System.nanoTime() - t0) / 1_000_000;
    }
}
