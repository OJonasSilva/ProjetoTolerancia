package imdtravel;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

final class Outbox {
    record Item(String id, String cid, String user, long bonus) {
    }

    private final Path file;
    private final Breaker breaker;
    private final Map<String, Item> pending = new LinkedHashMap<>();
    private final Set<String> ambiguous = ConcurrentHashMap.newKeySet();
    private final Set<String> busy = ConcurrentHashMap.newKeySet();

    Outbox(Path dir, Breaker breaker) throws IOException {
        Files.createDirectories(dir);
        this.file = dir.resolve("outbox.jsonl");
        this.breaker = breaker;
        if (Files.exists(file)) {
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                if (line.isBlank()) continue;
                Map<String, Object> m = Json.parseObject(line);
                String id = String.valueOf(m.get("id"));
                if ("enq".equals(m.get("t"))) {
                    pending.put(id, new Item(id, String.valueOf(m.get("cid")), String.valueOf(m.get("user")),
                            ((Number) m.get("bonus")).longValue()));
                    ambiguous.add(id);
                } else {
                    pending.remove(id);
                }
            }
        } else {
            Files.createFile(file);
        }
    }

    synchronized int size() {
        return pending.size();
    }

    synchronized List<Item> snapshot() {
        return new ArrayList<>(pending.values());
    }

    void enqueue(Item it) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("t", "enq");
        m.put("id", it.id());
        m.put("cid", it.cid());
        m.put("user", it.user());
        m.put("bonus", it.bonus());
        synchronized (this) {
            pending.put(it.id(), it);
            write(m);
        }
        Log.event(it.cid(), "bonus_enqueued", 0, "user", it.user(), "bonus", it.bonus());
    }

    boolean attempt(Item it, long timeoutMs) {
        if (!busy.add(it.id())) {
            breaker.release();
            return false;
        }
        long t0 = System.nanoTime();
        try {
            if (ambiguous.contains(it.id())) {
                Remote.Resp p = Remote.await(Remote.get("fidelity", it.cid(),
                        Config.FIDELITY + "/points?user=" + URLEncoder.encode(it.user(), StandardCharsets.UTF_8),
                        timeoutMs), timeoutMs);
                if (p.status() != 200) {
                    breaker.failure();
                    return false;
                }
                breaker.success();
                if (p.raw() != null && p.raw().contains(it.cid())) {
                    done(it, "found-in-points");
                    return true;
                }
                ambiguous.remove(it.id());
                long left = timeoutMs - Remote.ms(t0);
                if (left < 50) return false;
                timeoutMs = left;
            }
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("user", it.user());
            body.put("bonus", it.bonus());
            Remote.Resp r = Remote.await(Remote.post("fidelity", it.cid(), Config.FIDELITY + "/bonus", body,
                    timeoutMs), timeoutMs);
            if (r.status() == 201) {
                breaker.success();
                done(it, "credited");
                return true;
            }
            breaker.failure();
            if (r.status() >= 500) ambiguous.add(it.id());
            return false;
        } catch (IOException e) {
            breaker.failure();
            if (!Remote.neverSent(e)) ambiguous.add(it.id());
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            breaker.release();
            return false;
        } finally {
            busy.remove(it.id());
        }
    }

    void drain() {
        for (Item it : snapshot()) {
            if (busy.contains(it.id())) continue;
            if (!breaker.allow()) return;
            attempt(it, Config.OUTBOX_TIMEOUT_MS);
        }
    }

    private void done(Item it, String how) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("t", "done");
        m.put("id", it.id());
        synchronized (this) {
            pending.remove(it.id());
            write(m);
        }
        ambiguous.remove(it.id());
        Log.event(it.cid(), "bonus_done", 0, "user", it.user(), "how", how);
    }

    private void write(Map<String, Object> m) {
        try {
            Files.writeString(file, Json.write(m) + "\n", StandardCharsets.UTF_8, StandardOpenOption.APPEND);
        } catch (IOException e) {
            Log.event("-", "outbox_write_error", 0, "detail", String.valueOf(e.getMessage()));
        }
    }
}
