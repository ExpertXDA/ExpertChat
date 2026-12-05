package ru.expertchat.voice;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.LongSupplier;

/** Server-thread token buckets for voice-provider group allocations. */
final class CallAllocationLimiter {
    private final LongSupplier nanoTime;
    private final Map<UUID, Bucket> players = new HashMap<>();
    private int playerCapacity;
    private long playerRefillNanos;
    private int globalCapacity;
    private long globalRefillNanos;
    private Bucket global;

    CallAllocationLimiter(CallSettings settings) {
        this(settings, System::nanoTime);
    }

    CallAllocationLimiter(CallSettings settings, LongSupplier nanoTime) {
        this.nanoTime = Objects.requireNonNull(nanoTime, "nanoTime");
        configure(settings);
    }

    void configure(CallSettings settings) {
        Objects.requireNonNull(settings, "settings");
        playerCapacity = settings.playerAllocationCapacity();
        playerRefillNanos = refillNanos(settings.playerAllocationRefillSeconds());
        globalCapacity = settings.globalAllocationCapacity();
        globalRefillNanos = refillNanos(settings.globalAllocationRefillSeconds());
        long now = nanoTime.getAsLong();
        players.clear();
        global = new Bucket(globalCapacity, now);
    }

    boolean tryAcquire(UUID player) {
        Objects.requireNonNull(player, "player");
        long now = nanoTime.getAsLong();
        Bucket individual = players.computeIfAbsent(player, ignored -> new Bucket(playerCapacity, now));
        individual.refill(now, playerCapacity, playerRefillNanos);
        global.refill(now, globalCapacity, globalRefillNanos);
        if (!individual.available() || !global.available()) {
            return false;
        }
        individual.acquire();
        global.acquire();
        return true;
    }

    void trim() {
        long now = nanoTime.getAsLong();
        players.values().removeIf(bucket -> {
            bucket.refill(now, playerCapacity, playerRefillNanos);
            return bucket.full(playerCapacity);
        });
    }

    private static long refillNanos(int seconds) {
        if (seconds < 1) {
            throw new IllegalArgumentException("allocation refill must be positive");
        }
        return Duration.ofSeconds(seconds).toNanos();
    }

    private static final class Bucket {
        private int tokens;
        private long lastRefill;

        private Bucket(int capacity, long now) {
            if (capacity < 1) {
                throw new IllegalArgumentException("allocation capacity must be positive");
            }
            tokens = capacity;
            lastRefill = now;
        }

        private void refill(long now, int capacity, long interval) {
            if (tokens == capacity) {
                lastRefill = now;
                return;
            }
            long elapsed = now - lastRefill;
            if (elapsed < interval) {
                return;
            }
            long restored = elapsed / interval;
            tokens = (int) Math.min(capacity, tokens + restored);
            lastRefill = tokens == capacity ? now : lastRefill + restored * interval;
        }

        private boolean available() {
            return tokens > 0;
        }

        private boolean full(int capacity) {
            return tokens == capacity;
        }

        private void acquire() {
            tokens--;
        }
    }
}
