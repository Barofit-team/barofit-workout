package com.barofit.workout;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

class AnalyticsOutboxDispatcherTest {
  private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
  private final AnalyticsOutboxDelivery delivery = mock(AnalyticsOutboxDelivery.class);
  private final AtomicLong clock = new AtomicLong();
  private final AnalyticsOutboxDispatcher dispatcher =
      new AnalyticsOutboxDispatcher(jdbc, delivery, clock::get);

  @Test
  void drainsMoreThanOldTwentyItemCeilingWithoutConcurrentDelivery() {
    when(delivery.configured()).thenReturn(true);
    List<UUID> ids = IntStream.range(0, 100).mapToObj(i -> UUID.randomUUID()).toList();
    when(jdbc.query(anyString(), any(RowMapper.class))).thenReturn(ids);
    dispatcher.dispatch();
    var ordered = inOrder(delivery);
    ordered.verify(delivery).configured();
    for (UUID id : ids) ordered.verify(delivery).deliver(id);
    verifyNoMoreInteractions(delivery);
  }

  @Test
  void slowProviderStopsSliceWithoutStartingEveryPendingCall() {
    when(delivery.configured()).thenReturn(true);
    List<UUID> ids = IntStream.range(0, 100).mapToObj(i -> UUID.randomUUID()).toList();
    when(jdbc.query(anyString(), any(RowMapper.class))).thenReturn(ids);
    doAnswer(
            invocation -> {
              clock.addAndGet(4_000_000_000L);
              return null;
            })
        .when(delivery)
        .deliver(any(UUID.class));
    dispatcher.dispatch();
    verify(delivery).deliver(ids.getFirst());
    verify(delivery, times(1)).deliver(any(UUID.class));
  }

  @Test
  void emptyQueueDoesNotInvokeDelivery() {
    when(delivery.configured()).thenReturn(true);
    when(jdbc.query(anyString(), any(RowMapper.class))).thenReturn(List.of());
    dispatcher.dispatch();
    verify(delivery, never()).deliver(any(UUID.class));
  }

  @Test
  void unconfiguredProviderDoesNotQueryDatabase() {
    dispatcher.dispatch();
    verifyNoInteractions(jdbc);
    verify(delivery, never()).deliver(any(UUID.class));
  }
}
