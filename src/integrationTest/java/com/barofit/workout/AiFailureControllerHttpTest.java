package com.barofit.workout;

import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.barofit.WorkoutApplication;
import com.barofit.testsupport.BarofitJwtKeyTestSupport;
import com.barofit.testsupport.BarofitPostgresTestSupport;
import com.barofit.testsupport.BarofitTestTokens;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(classes = WorkoutApplication.class)
@AutoConfigureMockMvc
@Import({BarofitPostgresTestSupport.class, BarofitJwtKeyTestSupport.class})
class AiFailureControllerHttpTest {
  private static final String PATH = "/api/v1/workout-sessions/telemetry/ai-failures";
  @Autowired MockMvc mvc;

  private String token() {
    return "Bearer " + BarofitTestTokens.accessToken(UUID.randomUUID(), Instant.now());
  }

  private String body() {
    return "{\"events\":[{\"code\":\"INFERENCE_FAILED\",\"platform\":\"IOS\",\"appVersion\":\"1.0\",\"osVersion\":\"27.2\",\"modelVersion\":\"model-sha\",\"analyzerVersion\":\"pose-sha\",\"occurredAt\":\""
        + Instant.now()
        + "\",\"occurrences\":1}]}";
  }

  @Test
  void requiresAuthenticationAndAcceptsAuthenticatedMetadataOnly() throws Exception {
    mvc.perform(post(PATH).contentType(APPLICATION_JSON).content(body()))
        .andExpect(status().isUnauthorized());
    mvc.perform(
            post(PATH)
                .header("Authorization", token())
                .contentType(APPLICATION_JSON)
                .content(body()))
        .andExpect(status().isAccepted());
  }

  @Test
  void rejectsNormalEventsInvalidVersionsAndOversizedCounts() throws Exception {
    for (String invalid :
        new String[] {
          body().replace("INFERENCE_FAILED", "PERSON_NOT_VISIBLE"),
          body().replace("model-sha", "model with spaces"),
          body().replace("\"occurrences\":1", "\"occurrences\":101"),
          "{\"events\":[]}"
        }) {
      mvc.perform(
              post(PATH)
                  .header("Authorization", token())
                  .contentType(APPLICATION_JSON)
                  .content(invalid))
          .andExpect(status().isBadRequest());
    }
  }

  @Test
  void repeatedRequestsAreRateLimited() throws Exception {
    String token = token();
    for (int i = 0; i < 6; i++)
      mvc.perform(
              post(PATH)
                  .header("Authorization", token)
                  .contentType(APPLICATION_JSON)
                  .content(body()))
          .andExpect(status().isAccepted());
    mvc.perform(
            post(PATH).header("Authorization", token).contentType(APPLICATION_JSON).content(body()))
        .andExpect(status().isTooManyRequests());
  }
}
