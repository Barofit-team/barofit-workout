package com.barofit.workout;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.UUID;
import java.util.function.LongSupplier;

/** Existence hint only. Every sync still locks and validates the persisted owner and revision. */
final class KnownWorkoutSessions {
  private record Key(UUID userId, UUID sessionId) {}

  private final LinkedHashMap<Key, Long> committed = new LinkedHashMap<>(16, .75f, true);
  private final int capacity;
  private final long ttlNanos;
  private final LongSupplier nanoTime;

  KnownWorkoutSessions() {
    this(2048, Duration.ofSeconds(30), System::nanoTime);
  }

  KnownWorkoutSessions(int capacity, Duration ttl, LongSupplier nanoTime) {
    if (capacity < 1 || ttl.isNegative() || ttl.isZero()) throw new IllegalArgumentException();
    this.capacity = capacity;
    this.ttlNanos = ttl.toNanos();
    this.nanoTime = nanoTime;
  }

  synchronized boolean contains(UUID userId, UUID sessionId) {
    Key key = new Key(userId, sessionId);
    Long storedAt = committed.get(key);
    if (storedAt == null) return false;
    long age = nanoTime.getAsLong() - storedAt;
    if (age < 0 || age >= ttlNanos) {
      committed.remove(key);
      return false;
    }
    return true;
  }

  synchronized void committed(UUID userId, UUID sessionId) {
    committed.put(new Key(userId, sessionId), nanoTime.getAsLong());
    if (committed.size() > capacity) {
      var entries = committed.entrySet().iterator();
      entries.next();
      entries.remove();
    }
  }
}
