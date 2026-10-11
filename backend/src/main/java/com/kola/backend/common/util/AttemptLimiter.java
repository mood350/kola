package com.kola.backend.common.util;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Sliding-window counter: at most {@code max} recorded attempts per key over {@code window}.
 *
 * <p>shortcut: in memory, so per instance — two servers give a caller two budgets. Move it to a
 * shared store (Redis) before running more than one node.
 */
public final class AttemptLimiter {

    /** Past this many keys, idle ones are dropped so rotating keys cannot grow the map for ever. */
    private static final int SWEEP_THRESHOLD = 10_000;

    private final int max;
    private final Duration window;
    private final Map<String, Deque<Instant>> attempts = new ConcurrentHashMap<>();

    public AttemptLimiter(int max, Duration window) {
        this.max = max;
        this.window = window;
    }

    /** Whether this key has used up its budget. Does not count as an attempt. */
    public boolean exhausted(String key) {
        Deque<Instant> recent = attempts.get(key);
        if (recent == null) {
            return false;
        }
        synchronized (recent) {
            prune(recent, Instant.now().minus(window));
            return recent.size() >= max;
        }
    }

    /** Counts one attempt against this key. */
    public void record(String key) {
        if (attempts.size() > SWEEP_THRESHOLD) {
            Instant cutoff = Instant.now().minus(window);
            attempts.values().removeIf(recent -> {
                synchronized (recent) {
                    prune(recent, cutoff);
                    return recent.isEmpty();
                }
            });
        }
        Deque<Instant> recent = attempts.computeIfAbsent(key, k -> new ArrayDeque<>());
        synchronized (recent) {
            recent.addLast(Instant.now());
        }
    }

    /** {@link #exhausted} then {@link #record}: false, and nothing counted, when the budget is spent. */
    public boolean tryAcquire(String key) {
        if (exhausted(key)) {
            return false;
        }
        record(key);
        return true;
    }

    private static void prune(Deque<Instant> recent, Instant cutoff) {
        while (!recent.isEmpty() && recent.peekFirst().isBefore(cutoff)) {
            recent.pollFirst();
        }
    }
}
