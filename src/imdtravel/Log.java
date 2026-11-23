package imdtravel;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

final class Log {
    private static final Object LOCK = new Object();

    private Log() {
    }

    static void event(String cid, String event, long ms, Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ts", Instant.now().toString());
        m.put("svc", "imdtravel");
        m.put("cid", cid);
        m.put("event", event);
        m.put("ms", ms);
        for (int k = 0; k + 1 < kv.length; k += 2) m.put(String.valueOf(kv[k]), kv[k + 1]);
        synchronized (LOCK) {
            System.out.println(Json.write(m));
            System.out.flush();
        }
    }
}
