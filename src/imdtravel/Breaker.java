package imdtravel;

final class Breaker {
    private enum State { CLOSED, OPEN, HALF_OPEN }

    private final String name;
    private final int threshold;
    private final long openMs;
    private State state = State.CLOSED;
    private int fails;
    private long openedAt;
    private boolean probing;

    Breaker(String name, int threshold, long openMs) {
        this.name = name;
        this.threshold = threshold;
        this.openMs = openMs;
    }

    synchronized boolean allow() {
        if (state == State.CLOSED) return true;
        if (state == State.OPEN) {
            if (System.nanoTime() - openedAt < openMs * 1_000_000L) return false;
            state = State.HALF_OPEN;
            probing = true;
            Log.event("-", "breaker_half_open", 0, "dep", name);
            return true;
        }
        if (probing) return false;
        probing = true;
        return true;
    }

    synchronized void success() {
        fails = 0;
        probing = false;
        if (state != State.CLOSED) {
            state = State.CLOSED;
            Log.event("-", "breaker_closed", 0, "dep", name);
        }
    }

    synchronized void failure() {
        probing = false;
        if (state == State.HALF_OPEN || ++fails >= threshold) {
            if (state != State.OPEN) Log.event("-", "breaker_open", 0, "dep", name);
            state = State.OPEN;
            openedAt = System.nanoTime();
            fails = 0;
        }
    }

    synchronized void release() {
        probing = false;
    }

    synchronized String state() {
        return state.name().toLowerCase();
    }
}
