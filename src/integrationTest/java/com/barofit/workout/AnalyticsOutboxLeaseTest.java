package com.barofit.workout;

import static org.assertj.core.api.Assertions.assertThat;

import com.barofit.WorkoutApplication;
import com.barofit.testsupport.BarofitJwtKeyTestSupport;
import com.barofit.testsupport.BarofitPostgresTestSupport;
import com.sun.net.httpserver.HttpServer;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.net.InetSocketAddress;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest(classes = WorkoutApplication.class)
@Import({BarofitPostgresTestSupport.class, BarofitJwtKeyTestSupport.class})
class AnalyticsOutboxLeaseTest {
  @Autowired JdbcTemplate applicationJdbc;
  private JdbcTemplate jdbc;
  private HikariDataSource isolatedPool;

  @BeforeEach
  void singleConnectionPool() {
    HikariConfig config = new HikariConfig();
    ((HikariDataSource) applicationJdbc.getDataSource()).copyStateTo(config);
    config.setPoolName("OutboxLeaseTest-" + UUID.randomUUID());
    config.setMaximumPoolSize(1);
    config.setMinimumIdle(1);
    config.setConnectionTimeout(500);
    isolatedPool = new HikariDataSource(config);
    jdbc = new JdbcTemplate(isolatedPool);
  }

  @AfterEach
  void closePool() {
    if (isolatedPool != null) isolatedPool.close();
  }

  @Autowired ObjectMapper json;

  private UUID seed() {
    UUID id = UUID.randomUUID();
    jdbc.update(
        """
        INSERT INTO workout.workout_session(id,user_id,routine_id,routine_snapshot,status,revision,
          payload_hash,started_at,ended_at,active_duration_seconds)
        VALUES (?,?,?,'{}'::jsonb,'COMPLETED',0,'test',now()-interval '1 minute',now(),60)
        """,
        id,
        UUID.randomUUID(),
        UUID.randomUUID());
    jdbc.update("INSERT INTO workout.analytics_completion_outbox(session_id) VALUES (?)", id);
    return id;
  }

  private AnalyticsOutboxDelivery client(HttpServer server) {
    return new AnalyticsOutboxDelivery(
        jdbc, json, "http://127.0.0.1:" + server.getAddress().getPort(), "test-internal-token");
  }

  @Test
  void releasesOnlyConnectionDuringHttpAndDoesNotDoubleClaim() throws Exception {
    UUID id = seed();
    var arrived = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    AtomicInteger calls = new AtomicInteger();
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/",
        e -> {
          calls.incrementAndGet();
          arrived.countDown();
          try {
            release.await(3, TimeUnit.SECONDS);
          } catch (InterruptedException x) {
            Thread.currentThread().interrupt();
          }
          e.sendResponseHeaders(204, -1);
          e.close();
        });
    server.start();
    try (var executor = Executors.newSingleThreadExecutor()) {
      var delivery = client(server);
      var future = executor.submit(() -> delivery.deliver(id));
      try {
        assertThat(arrived.await(3, TimeUnit.SECONDS)).isTrue();
        // Pool has only one connection: this would time out if HTTP held a DB transaction.
        assertThat(jdbc.queryForObject("SELECT 1", Integer.class)).isEqualTo(1);
        delivery.deliver(id);
        assertThat(calls.get()).isEqualTo(1);
      } finally {
        release.countDown();
      }
      future.get(5, TimeUnit.SECONDS);
      delivery.deliver(id);
      assertThat(calls.get()).isEqualTo(1);
      assertThat(
              jdbc.queryForObject(
                  "SELECT delivered_at IS NOT NULL FROM workout.analytics_completion_outbox WHERE session_id=?",
                  Boolean.class,
                  id))
          .isTrue();
    } finally {
      release.countDown();
      server.stop(0);
    }
  }

  @Test
  void failureBackoffAndExpiredLeaseCanBeRecovered() throws Exception {
    UUID id = seed();
    AtomicInteger calls = new AtomicInteger();
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/",
        e -> {
          int call = calls.incrementAndGet();
          e.sendResponseHeaders(call == 1 ? 503 : 204, -1);
          e.close();
        });
    server.start();
    try {
      var delivery = client(server);
      delivery.deliver(id);
      delivery.deliver(id);
      assertThat(calls.get()).isEqualTo(1);
      assertThat(
              jdbc.queryForObject(
                  "SELECT attempts FROM workout.analytics_completion_outbox WHERE session_id=?",
                  Integer.class,
                  id))
          .isEqualTo(1);
      assertThat(
              jdbc.queryForObject(
                  "SELECT delivered_at IS NULL AND next_attempt_at>now() FROM workout.analytics_completion_outbox WHERE session_id=?",
                  Boolean.class,
                  id))
          .isTrue();
      // Simulate a crashed worker's lease/retry becoming due, without sleeping 30s.
      jdbc.update(
          "UPDATE workout.analytics_completion_outbox SET next_attempt_at=now()-interval '1 second' WHERE session_id=?",
          id);
      delivery.deliver(id);
      assertThat(calls.get()).isEqualTo(2);
      assertThat(
              jdbc.queryForObject(
                  "SELECT delivered_at IS NOT NULL FROM workout.analytics_completion_outbox WHERE session_id=?",
                  Boolean.class,
                  id))
          .isTrue();
    } finally {
      server.stop(0);
    }
  }

  @Test
  void lateResponseCannotAcknowledgeNewerLease() throws Exception {
    UUID id = seed();
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/",
        e -> {
          jdbc.update(
              "UPDATE workout.analytics_completion_outbox SET next_attempt_at=next_attempt_at+interval '30 seconds' WHERE session_id=?",
              id);
          e.sendResponseHeaders(204, -1);
          e.close();
        });
    server.start();
    try {
      client(server).deliver(id);
      assertThat(
              jdbc.queryForObject(
                  "SELECT delivered_at IS NULL FROM workout.analytics_completion_outbox WHERE session_id=?",
                  Boolean.class,
                  id))
          .isTrue();
    } finally {
      server.stop(0);
    }
  }
}
