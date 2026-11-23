package imdtravel;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Map;

final class Remote {
    record Resp(int status, Map<String, Object> body) {
    }

    private static final HttpClient CLIENT = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .build();

    private Remote() {
    }

    static Resp get(String dep, String cid, String url) throws IOException, InterruptedException {
        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .header("X-Correlation-Id", cid)
                .header("Accept", "application/json")
                .GET()
                .build();
        return send(dep, cid, "GET", url, req);
    }

    static Resp post(String dep, String cid, String url, Map<String, Object> body)
            throws IOException, InterruptedException {
        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .header("X-Correlation-Id", cid)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(Json.write(body)))
                .build();
        return send(dep, cid, "POST", url, req);
    }

    private static Resp send(String dep, String cid, String method, String url, HttpRequest req)
            throws IOException, InterruptedException {
        long t0 = System.nanoTime();
        Log.event(cid, "dep_call", 0, "dep", dep, "method", method, "url", url);
        try {
            HttpResponse<String> r = CLIENT.send(req, HttpResponse.BodyHandlers.ofString());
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
            return new Resp(r.statusCode(), parsed);
        } catch (IOException | InterruptedException e) {
            Log.event(cid, "dep_error", ms(t0), "dep", dep, "error", e.getClass().getSimpleName(),
                    "detail", String.valueOf(e.getMessage()));
            throw e;
        }
    }

    static long ms(long t0) {
        return (System.nanoTime() - t0) / 1_000_000;
    }
}
