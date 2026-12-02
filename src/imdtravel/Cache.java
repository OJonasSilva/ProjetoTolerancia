package imdtravel;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.concurrent.ConcurrentHashMap;

final class Cache {
    record Price(BigDecimal usd, long atMs) {
    }

    record Rate(BigDecimal value, Object asOf, long atMs) {
    }

    private static final ConcurrentHashMap<String, Price> PRICES = new ConcurrentHashMap<>();
    private static volatile Rate rate;

    private Cache() {
    }

    static String key(String flight, String day) {
        return flight + "|" + day;
    }

    static void putPrice(String key, BigDecimal usd) {
        PRICES.put(key, new Price(usd, System.currentTimeMillis()));
    }

    static Price price(String key) {
        Price p = PRICES.get(key);
        if (p == null) return null;
        return (System.currentTimeMillis() - p.atMs()) / 1000 <= Config.PRICE_MAX_AGE_S ? p : null;
    }

    static BigDecimal validRate(Object o) {
        if (!(o instanceof BigDecimal b)) return null;
        if (b.compareTo(Config.RATE_MIN) < 0 || b.compareTo(Config.RATE_MAX) > 0) return null;
        return b;
    }

    static void putRate(BigDecimal v, Object asOf) {
        rate = new Rate(v, asOf, System.currentTimeMillis());
    }

    static Rate freshRate() {
        Rate r = rate;
        if (r == null) return null;
        return ageS(r) <= Config.RATE_MAX_AGE_S ? r : null;
    }

    static long ageS(Rate r) {
        long ref = r.atMs();
        if (r.asOf() instanceof String s) {
            try {
                ref = Math.min(ref, Instant.parse(s).toEpochMilli());
            } catch (RuntimeException e) {
                ref = r.atMs();
            }
        }
        return Math.max(0, (System.currentTimeMillis() - ref) / 1000);
    }
}
