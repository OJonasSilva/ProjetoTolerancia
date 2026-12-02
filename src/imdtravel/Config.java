package imdtravel;

import java.math.BigDecimal;

final class Config {
    static final int PORT = i("PORT", 8080);
    static final String AIRLINES = s("AIRLINESHUB_URL", "http://airlineshub:8080");
    static final String EXCHANGE = s("EXCHANGE_URL", "http://exchange:8080");
    static final String FIDELITY = s("FIDELITY_URL", "http://fidelity:8080");
    static final String DATA_DIR = s("SALES_DIR", "/data");

    static final long TOTAL_BUDGET_MS = l("TOTAL_BUDGET_MS", 5000);
    static final long SAFETY_MARGIN_MS = l("SAFETY_MARGIN_MS", 300);
    static final long CONNECT_TIMEOUT_MS = l("CONNECT_TIMEOUT_MS", 500);

    static final long FLIGHT_TIMEOUT_MS = l("FLIGHT_TIMEOUT_MS", 700);
    static final long FLIGHT_HARD_TIMEOUT_MS = l("FLIGHT_HARD_TIMEOUT_MS", 15000);
    static final long CONVERT_TIMEOUT_MS = l("CONVERT_TIMEOUT_MS", 400);
    static final int CONVERT_ATTEMPTS = i("CONVERT_ATTEMPTS", 2);
    static final long SELL_TIMEOUT_MS = l("SELL_TIMEOUT_MS", 1400);
    static final long BONUS_TIMEOUT_MS = l("BONUS_TIMEOUT_MS", 700);
    static final long OUTBOX_TIMEOUT_MS = l("OUTBOX_TIMEOUT_MS", 3000);
    static final long OUTBOX_INTERVAL_MS = l("OUTBOX_INTERVAL_MS", 1000);

    static final int BREAKER_FAILURES = i("BREAKER_FAILURES", 3);
    static final long BREAKER_OPEN_MS = l("BREAKER_OPEN_MS", 5000);

    static final BigDecimal RATE_MIN = new BigDecimal(s("RATE_MIN", "5.00"));
    static final BigDecimal RATE_MAX = new BigDecimal(s("RATE_MAX", "6.00"));
    static final BigDecimal RATE_FALLBACK = new BigDecimal(s("RATE_FALLBACK", "5.50"));
    static final long RATE_MAX_AGE_S = l("RATE_MAX_AGE_S", 120);
    static final long RATE_REFRESH_MS = l("RATE_REFRESH_MS", 5000);
    static final long PRICE_MAX_AGE_S = l("PRICE_MAX_AGE_S", 3600);
    static final long PRICE_PREFETCH_S = l("PRICE_PREFETCH_S", 300);

    static final String CATALOG_FLIGHTS = s("CATALOG_FLIGHTS", "");
    static final String CATALOG_START_DATE = s("CATALOG_START_DATE", "2026-12-01");
    static final int CATALOG_DAYS = i("CATALOG_DAYS", 7);

    private Config() {
    }

    private static String s(String k, String d) {
        String v = System.getenv(k);
        return v == null || v.isBlank() ? d : v.trim();
    }

    private static int i(String k, int d) {
        return Integer.parseInt(s(k, String.valueOf(d)));
    }

    private static long l(String k, long d) {
        return Long.parseLong(s(k, String.valueOf(d)));
    }
}
