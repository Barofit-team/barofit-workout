package com.barofit.workout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.*;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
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
            nullable(Integer.class)))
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
            isNull());
  }

  @Test
  void repFeedbackFallsBackToCatalogWhenGenerationFails() throws Exception {
    var feedback = configuredFeedback();
    when(feedback.generate(any(), any(), any(), any(), any(), any()))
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
  void setFeedbackPassesItsOwnEvent() throws Exception {
    var feedback = configuredFeedback();
    when(feedback.generate(any(), any(), any(), any(), any(), any())).thenReturn("한 세트를 잘 마쳤어요.");
    coach(
        "{\"type\":\"COACH_EVENT\",\"eventType\":\"SET_FEEDBACK\",\"feedbackCode\":\"HIP_DROP\",\"actualReps\":10}",
        feedback,
        false);
    verify(feedback)
        .generate(
            eq("SET_FEEDBACK"),
            eq(CoachingStyle.CALM),
            eq("HIP_DROP"),
            anyString(),
            eq(10),
            isNull());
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
    attributes.put("gptInFlight", new AtomicBoolean());
    when(socket.getAttributes()).thenReturn(attributes);
    when(socket.isOpen()).thenReturn(true);
    when(sessions.get(user, session))
        .thenReturn(
            new WorkoutDtos.SessionResponse(
                session,
                UUID.randomUUID(),
                json.readTree("{}"),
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
