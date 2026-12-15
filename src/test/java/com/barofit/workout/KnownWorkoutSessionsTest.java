package com.barofit.workout;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class KnownWorkoutSessionsTest {
  @Test
  void hintIsScopedToOwnerAndSession() {
    var cache = new KnownWorkoutSessions();
    UUID user = UUID.randomUUID(), session = UUID.randomUUID();
    assertThat(cache.contains(user, session)).isFalse();
    cache.committed(user, session);
    assertThat(cache.contains(user, session)).isTrue();
    assertThat(cache.contains(UUID.randomUUID(), session)).isFalse();
    assertThat(cache.contains(user, UUID.randomUUID())).isFalse();
  }

  @Test
  void expiryAndSuccessfulCommitRefreshUseMonotonicTime() {
    var clock = new AtomicLong();
    var cache = new KnownWorkoutSessions(2, Duration.ofSeconds(30), clock::get);
    UUID user = UUID.randomUUID(), session = UUID.randomUUID();
    cache.committed(user, session);
    clock.set(Duration.ofSeconds(29).toNanos());
    assertThat(cache.contains(user, session)).isTrue();
    cache.committed(user, session);
    clock.set(Duration.ofSeconds(31).toNanos());
    assertThat(cache.contains(user, session)).isTrue();
    clock.set(Duration.ofSeconds(59).toNanos());
    assertThat(cache.contains(user, session)).isFalse();
  }

  @Test
  void capacityEvictsLeastRecentlyUsedHint() {
    var cache = new KnownWorkoutSessions(2, Duration.ofMinutes(1), System::nanoTime);
    UUID user = UUID.randomUUID(),
        first = UUID.randomUUID(),
        second = UUID.randomUUID(),
        third = UUID.randomUUID();
    cache.committed(user, first);
    cache.committed(user, second);
    assertThat(cache.contains(user, first)).isTrue();
    cache.committed(user, third);
    assertThat(cache.contains(user, second)).isFalse();
    assertThat(cache.contains(user, first)).isTrue();
    assertThat(cache.contains(user, third)).isTrue();
  }
}
