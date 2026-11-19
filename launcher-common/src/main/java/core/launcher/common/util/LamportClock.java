package core.launcher.common.util;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Thread-safe logical clock implementation for causal ordering of distributed events.
 */
public final class LamportClock {

    private final AtomicLong counter = new AtomicLong(0L);

    public long tick() {
        return counter.incrementAndGet();
    }

    public long onReceive(long remoteClock) {
        return counter.updateAndGet(local -> Math.max(local, remoteClock) + 1L);
    }

    public long current() {
        return counter.get();
    }
}
