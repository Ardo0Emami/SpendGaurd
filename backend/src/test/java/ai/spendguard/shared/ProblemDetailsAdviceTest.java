package ai.spendguard.shared;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import ai.spendguard.shared.web.ApiException;
import ai.spendguard.shared.web.CorrelationIdFilter;
import ai.spendguard.shared.web.ErrorCode;
import ai.spendguard.shared.web.ProblemDetailsAdvice;
import ai.spendguard.shared.web.Problems;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

class ProblemDetailsAdviceTest {

    record Body(@NotBlank String reason) {}

    @RestController
    static class Probe {
        @GetMapping("/stale")
        void stale() {
            throw new ApiException(ErrorCode.STALE_VERSION, "The expected version is no longer current.", List.of(),
                    Map.of("currentVersion", "AAAAAAAAB9E="));
        }

        @GetMapping("/boom")
        void boom() {
            throw new IllegalStateException("select * from secret_table failed");
        }

        @PostMapping("/validated")
        void validated(@Valid @RequestBody Body body) {}
    }

    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        Problems problems = new Problems(Clock.fixed(Instant.parse("2026-11-25T14:03:11.482Z"), ZoneOffset.UTC));
        mvc = MockMvcBuilders.standaloneSetup(new Probe())
                .setControllerAdvice(new ProblemDetailsAdvice(problems))
                .addFilters(new CorrelationIdFilter())
                .build();
    }

    @Test
    void businessErrorUsesCatalogueCodeStatusAndExtraMembers() throws Exception {
        mvc.perform(get("/stale").header("X-Correlation-Id", "corr-12345678"))
                .andExpect(status().isConflict())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("STALE_VERSION"))
                .andExpect(jsonPath("$.type").value("https://spendguard.example/problems/stale-version"))
                .andExpect(jsonPath("$.currentVersion").value("AAAAAAAAB9E="))
                .andExpect(jsonPath("$.correlationId").value("corr-12345678"))
                .andExpect(jsonPath("$.timestamp").value("2026-11-25T14:03:11.482Z"))
                .andExpect(jsonPath("$.instance").value("/stale"))
                .andExpect(header().string("X-Correlation-Id", "corr-12345678"));
    }

    @Test
    void validationFailureIs422WithFieldErrors() throws Exception {
        mvc.perform(post("/validated").contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\" \"}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.errors[0].field").value("reason"))
                .andExpect(jsonPath("$.errors[0].code").value("REQUIRED"));
    }

    @Test
    void malformedJsonIs400() throws Exception {
        mvc.perform(post("/validated").contentType(MediaType.APPLICATION_JSON).content("{not json"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("MALFORMED_REQUEST"));
    }

    @Test
    void unsupportedMediaTypeIs415AndUnknownPathIs404() throws Exception {
        mvc.perform(post("/validated").contentType(MediaType.TEXT_PLAIN).content("x"))
                .andExpect(status().isUnsupportedMediaType())
                .andExpect(jsonPath("$.code").value("UNSUPPORTED_MEDIA_TYPE"));
        mvc.perform(get("/nope")).andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("RESOURCE_NOT_FOUND"));
    }

    @Test
    void unexpectedExceptionLeaksNothing() throws Exception {
        String body = mvc.perform(get("/boom"))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.code").value("INTERNAL_ERROR"))
                .andExpect(jsonPath("$.correlationId").exists())
                .andReturn().getResponse().getContentAsString();
        assertThat(body).doesNotContain("secret_table").doesNotContain("detail").doesNotContain("Exception");
    }

    @Test
    void everyCodeHasUniqueTypeUriAndAStatus() {
        assertThat(java.util.Arrays.stream(ErrorCode.values()).map(ErrorCode::typeUri).distinct().count())
                .isEqualTo(ErrorCode.values().length);
        assertThat(ErrorCode.BOOTSTRAP_BUSY.status().value()).isEqualTo(503);
        assertThat(ErrorCode.IDEMPOTENCY_KEY_REUSED.status().value()).isEqualTo(422);
    }
}
