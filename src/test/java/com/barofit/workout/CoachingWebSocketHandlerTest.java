package com.barofit.workout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.*;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import tools.jackson.databind.ObjectMapper;

class CoachingWebSocketHandlerTest {
  @Test
  void authOkIncludesServerFeedbackMessagesMap() throws Exception {
    var json = new ObjectMapper();
    var decoder = mock(JwtDecoder.class);
    var sessions = mock(WorkoutSessionService.class);
    var profiles = mock(CoachingProfileClient.class);
    var socket = mock(WebSocketSession.class);
    var user = UUID.randomUUID();
    var session = UUID.randomUUID();
    var jwt = mock(org.springframework.security.oauth2.jwt.Jwt.class);
    when(jwt.getSubject()).thenReturn(user.toString());
    when(decoder.decode("tok")).thenReturn(jwt);
    when(profiles.style(user, "tok")).thenReturn(CoachingStyle.CALM);
    when(socket.getAttributes()).thenReturn(new HashMap<>());
    var sent = new java.util.concurrent.atomic.AtomicReference<String>();
    doAnswer(
            invocation -> {
              sent.set(((TextMessage) invocation.getArgument(0)).getPayload());
              return null;
            })
        .when(socket)
        .sendMessage(any(TextMessage.class));
    var handler =
        new CoachingWebSocketHandler(
            decoder,
            sessions,
            mock(ElevenLabsClient.class),
            profiles,
            mock(OpenAiFeedbackClient.class),
            json,
            mock(AiTelemetry.class));
    try {
      handler.handleTextMessage(
          socket,
          new TextMessage(
              "{\"type\":\"AUTH\",\"accessToken\":\"tok\",\"sessionId\":\"" + session + "\"}"));
      var payload = json.readTree(sent.get());
      assertThat(payload.path("type").asText()).isEqualTo("AUTH_OK");
      assertThat(payload.path("feedbackMessages").path("HIP_DROP").asText()).isNotBlank();
      assertThat(payload.path("feedbackMessages").path("SQUAT_SHALLOW").asText()).isNotBlank();
      assertThat(payload.path("feedbackMessages").has("GOOD_FORM")).isFalse();
    } finally {
      handler.shutdown();
    }
  }

  @Test
  void echoesRequestIdWithAudio() throws Exception {
    verifyCorrelation(false);
  }

  @Test
  void echoesRequestIdWhenSynthesisFails() throws Exception {
    verifyCorrelation(true);
  }

  @Test
  void repFeedbackPassesEventToGenerator() throws Exception {
    var feedback = configuredFeedback();
    when(feedback.generate(
            eq("REP_FEEDBACK"),
            any(),
            eq("HIP_DROP"),
            anyString(),
            nullable(Integer.class),
            nullable(Integer.class),
            nullable(String.class),
            anyMap()))
        .thenReturn("골반을 조금 더 올려 주세요.");
    var payload =
        coach(
            "{\"type\":\"COACH_EVENT\",\"eventType\":\"REP_FEEDBACK\",\"feedbackCode\":\"HIP_DROP\",\"requestId\":\"rep-1\"}",
            feedback,
            false);
    assertThat(payload.path("type").asText()).isEqualTo("REP_FEEDBACK");
    assertThat(payload.path("text").asText()).isEqualTo("골반을 조금 더 올려 주세요.");
    assertThat(payload.path("requestId").asText()).isEqualTo("rep-1");
    verify(feedback)
        .generate(
            eq("REP_FEEDBACK"),
            eq(CoachingStyle.CALM),
            eq("HIP_DROP"),
            eq(CoachingMessageCatalog.finding("HIP_DROP")),
            isNull(),
            isNull(),
            isNull(),
            eq(Map.of()));
  }

  @Test
  void repFeedbackSupportsExpandedPoseCodes() throws Exception {
    var feedback = configuredFeedback();
    when(feedback.generate(
            eq("REP_FEEDBACK"),
            any(),
            eq("TRUNK_LEAN"),
            anyString(),
            nullable(Integer.class),
            nullable(Integer.class),
            nullable(String.class),
            anyMap()))
        .thenReturn("가슴을 펴고 상체를 세워 주세요.");
    var payload =
        coach(
            "{\"type\":\"COACH_EVENT\",\"eventType\":\"REP_FEEDBACK\",\"exerciseId\":\"squat\",\"feedbackCode\":\"TRUNK_LEAN\",\"requestId\":\"rep-trunk\"}",
            feedback,
            false);
    assertThat(payload.path("text").asText()).isEqualTo("가슴을 펴고 상체를 세워 주세요.");
    verify(feedback)
        .generate(
            eq("REP_FEEDBACK"),
            eq(CoachingStyle.CALM),
            eq("TRUNK_LEAN"),
            eq(CoachingMessageCatalog.finding("TRUNK_LEAN")),
            isNull(),
            isNull(),
            eq("스쿼트"),
            eq(Map.of()));
  }

  @Test
  void repFeedbackFallsBackToCatalogWhenGenerationFails() throws Exception {
    var feedback = configuredFeedback();
    when(feedback.generate(any(), any(), any(), any(), any(), any(), any(), anyMap()))
        .thenThrow(new java.io.IOException("unavailable"));
    var payload =
        coach(
            "{\"type\":\"COACH_EVENT\",\"eventType\":\"REP_FEEDBACK\",\"feedbackCode\":\"HIP_DROP\",\"requestId\":\"rep-2\"}",
            feedback,
            false);
    assertThat(payload.path("text").asText())
        .isEqualTo(
            CoachingMessageCatalog.text(
                CoachingStyle.CALM,
                "REP_FEEDBACK",
                new ObjectMapper().readTree("{\"feedbackCode\":\"HIP_DROP\"}"),
                new ObjectMapper().readTree("{}")));
    assertThat(payload.path("requestId").asText()).isEqualTo("rep-2");
  }

  @Test
  void setFeedbackSynthesizesMultipleErrorCountsAndExerciseName() throws Exception {
    var feedback = configuredFeedback();
    when(feedback.generate(any(), any(), any(), any(), any(), any(), any(), anyMap()))
        .thenReturn("스쿼트 10회 잘 마쳤어요. 깊이와 상체 균형을 함께 신경 써 보세요.");
    var payload =
        coach(
            """
            {"type":"COACH_EVENT","eventType":"SET_FEEDBACK","exerciseId":"squat","actualReps":10,"errorCounts":{"SQUAT_SHALLOW":4,"TRUNK_LEAN":2}}
            """,
            feedback,
            false);
    assertThat(payload.path("text").asText()).contains("스쿼트 10회");
    verify(feedback)
        .generate(
            eq("SET_FEEDBACK"),
            eq(CoachingStyle.CALM),
            eq("SQUAT_SHALLOW"),
            eq(CoachingMessageCatalog.finding("SQUAT_SHALLOW")),
            eq(10),
            isNull(),
            eq("스쿼트"),
            eq(Map.of("SQUAT_SHALLOW", 4, "TRUNK_LEAN", 2)));
  }

  @Test
  void setFeedbackWithoutErrorsDefaultsToGoodFormAndCallsGenerator() throws Exception {
    var feedback = configuredFeedback();
    when(feedback.generate(any(), any(), any(), any(), any(), any(), any(), anyMap()))
        .thenReturn("스쿼트 12회를 안정적인 자세로 완주했어요.");
    var payload =
        coach(
            "{\"type\":\"COACH_EVENT\",\"eventType\":\"SET_FEEDBACK\",\"exerciseId\":\"squat\",\"actualReps\":12}",
            feedback,
            false);
    assertThat(payload.path("text").asText()).isEqualTo("스쿼트 12회를 안정적인 자세로 완주했어요.");
    verify(feedback)
        .generate(
            eq("SET_FEEDBACK"),
            eq(CoachingStyle.CALM),
            eq("GOOD_FORM"),
            eq(CoachingMessageCatalog.finding("GOOD_FORM")),
            eq(12),
            isNull(),
            eq("스쿼트"),
            eq(Map.of()));
  }

  @Test
  void setFeedbackIsNotBlockedByInFlightRepFeedback() throws Exception {
    var feedback = configuredFeedback();
    when(feedback.generate(any(), any(), any(), any(), any(), any(), any(), anyMap()))
        .thenReturn("한 세트를 잘 마쳤어요.");
    var payload =
        coach(
            "{\"type\":\"COACH_EVENT\",\"eventType\":\"SET_FEEDBACK\",\"exerciseId\":\"squat\",\"feedbackCode\":\"SQUAT_SHALLOW\",\"actualReps\":10}",
            feedback,
            false,
            true);
    assertThat(payload.path("text").asText()).isEqualTo("한 세트를 잘 마쳤어요.");
    verify(feedback)
        .generate(
            eq("SET_FEEDBACK"),
            eq(CoachingStyle.CALM),
            eq("SQUAT_SHALLOW"),
            anyString(),
            eq(10),
            isNull(),
            eq("스쿼트"),
            eq(Map.of()));
  }

  private static OpenAiFeedbackClient configuredFeedback() {
    var feedback = mock(OpenAiFeedbackClient.class);
    when(feedback.configured()).thenReturn(true);
    return feedback;
  }

  private void verifyCorrelation(boolean failSynthesis) throws Exception {
    var payload =
        coach(
            "{\"type\":\"COACH_EVENT\",\"eventType\":\"WORKOUT_START\",\"requestId\":\"phase-2-request-7\"}",
            mock(OpenAiFeedbackClient.class),
            failSynthesis);
    assertThat(payload.path("requestId").asText()).isEqualTo("phase-2-request-7");
    assertThat(payload.path("type").asText()).isEqualTo("WORKOUT_START");
    assertThat(payload.path("text").asText()).isNotBlank();
    assertThat(payload.has("audioBase64")).isEqualTo(!failSynthesis);
  }

  /** 인증된 소켓에 COACH_EVENT 1건을 보내고 첫 응답 JSON을 돌려준다 */
  private tools.jackson.databind.JsonNode coach(
      String message, OpenAiFeedbackClient feedback, boolean failSynthesis) throws Exception {
    return coach(message, feedback, failSynthesis, false);
  }

  private tools.jackson.databind.JsonNode coach(
      String message,
      OpenAiFeedbackClient feedback,
      boolean failSynthesis,
      boolean repAlreadyInFlight)
      throws Exception {
    var json = new ObjectMapper();
    var sessions = mock(WorkoutSessionService.class);
    var audio = mock(ElevenLabsClient.class);
    var socket = mock(WebSocketSession.class);
    var user = UUID.randomUUID();
    var session = UUID.randomUUID();
    var attributes = new HashMap<String, Object>();
    attributes.put("userId", user);
    attributes.put("sessionId", session);
    attributes.put("coachingStyle", CoachingStyle.CALM);
    attributes.put("coachingSequence", new AtomicLong());
    attributes.put("repGptInFlight", new AtomicBoolean(repAlreadyInFlight));
    attributes.put("setGptInFlight", new AtomicBoolean(false));
    when(socket.getAttributes()).thenReturn(attributes);
    when(socket.isOpen()).thenReturn(true);
    when(sessions.get(user, session))
        .thenReturn(
            new WorkoutDtos.SessionResponse(
                session,
                UUID.randomUUID(),
                json.readTree("{\"exercises\":[{\"exerciseId\":\"squat\",\"name\":\"스쿼트\"}]}"),
                SessionStatus.ACTIVE,
                0,
                Instant.now(),
                null,
                0,
                List.of(),
                0));
    if (failSynthesis)
      when(audio.synthesize(anyString())).thenThrow(new IllegalStateException("unavailable"));
    else when(audio.synthesize(anyString())).thenReturn(new byte[] {1, 2});
    var received = new CountDownLatch(1);
    var response = new java.util.concurrent.atomic.AtomicReference<String>();
    doAnswer(
            invocation -> {
              response.set(((TextMessage) invocation.getArgument(0)).getPayload());
              received.countDown();
              return null;
            })
        .when(socket)
        .sendMessage(any(TextMessage.class));
    var handler =
        new CoachingWebSocketHandler(
            mock(JwtDecoder.class),
            sessions,
            audio,
            mock(CoachingProfileClient.class),
            feedback,
            json,
            mock(AiTelemetry.class));
    try {
      handler.handleTextMessage(socket, new TextMessage(message));
      assertThat(received.await(5, TimeUnit.SECONDS)).isTrue();
      return json.readTree(response.get());
    } finally {
      handler.shutdown();
    }
  }
}
