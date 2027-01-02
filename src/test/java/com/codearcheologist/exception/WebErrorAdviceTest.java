package com.codearcheologist.exception;

import jakarta.validation.ConstraintViolation;
import jakarta.validation.ConstraintViolationException;
import jakarta.validation.Valid;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.constraints.NotBlank;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(WebErrorAdviceTest.ProbeController.class)
@Import({WebErrorAdviceTest.ProbeController.class, WebErrorAdvice.class})
@ActiveProfiles("test")
class WebErrorAdviceTest {

    @Autowired
    private MockMvc mockMvc;

    @RestController
    static class ProbeController {

        record ProbePayload(@NotBlank(message = "must match github.com/owner/repo") String repositoryUrl) {
        }

        @PostMapping("/probe/validate")
        void validate(@Valid @RequestBody ProbePayload payload) {
        }

        @GetMapping("/probe/api-exception")
        void apiException() {
            throw new ApiException(
                    ErrorCode.INVALID_REPOSITORY_URL,
                    "Only valid public GitHub repository URLs (github.com/owner/repo) are supported.",
                    Map.of("repositoryUrl", "must match github.com/owner/repo")
            );
        }

        @GetMapping("/probe/api-exception-conflict")
        void apiExceptionConflict() {
            throw new ApiException(
                    ErrorCode.REPOSITORY_NOT_INDEXED,
                    "Repository must be indexed before asking questions."
            );
        }

        @GetMapping("/probe/constraint-violation")
        void constraintViolation() {
            try (var factory = Validation.buildDefaultValidatorFactory()) {
                Validator validator = factory.getValidator();
                Set<ConstraintViolation<ProbePayload>> violations = validator.validate(new ProbePayload("  "));
                throw new ConstraintViolationException(violations);
            }
        }

        @GetMapping("/probe/param")
        void param(@RequestParam String repositoryUrl) {
        }

        @GetMapping("/probe/uuid/{id}")
        void uuid(@PathVariable UUID id) {
        }

        @GetMapping("/probe/response-status")
        void responseStatus() {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Conversation not found");
        }

        @GetMapping("/probe/illegal-arg")
        void illegalArg() {
            throw new IllegalArgumentException("Only GitHub repository URLs are supported.");
        }

        @GetMapping("/probe/boom")
        void boom() {
            throw new RuntimeException("Secret DB connection string jdbc:postgresql://internal/prod");
        }
    }

    @Test
    void formatsApiExceptionWithStandardEnvelope() throws Exception {
        mockMvc.perform(get("/probe/api-exception"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.timestamp").isNotEmpty())
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.code").value("INVALID_REPOSITORY_URL"))
                .andExpect(jsonPath("$.message")
                        .value("Only valid public GitHub repository URLs (github.com/owner/repo) are supported."))
                .andExpect(jsonPath("$.path").value("/probe/api-exception"))
                .andExpect(jsonPath("$.fieldErrors.repositoryUrl").value("must match github.com/owner/repo"));
    }

    @Test
    void formatsValidationFailureWithFieldErrors() throws Exception {
        mockMvc.perform(post("/probe/validate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"repositoryUrl\":\"   \"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.timestamp").isNotEmpty())
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.message").value("Request validation failed."))
                .andExpect(jsonPath("$.path").value("/probe/validate"))
                .andExpect(jsonPath("$.fieldErrors.repositoryUrl").value("must match github.com/owner/repo"));
    }

    @Test
    void formatsMalformedJsonWithoutLeakingParserDetails() throws Exception {
        mockMvc.perform(post("/probe/validate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{not-json"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.message").value("Malformed JSON request body."))
                .andExpect(jsonPath("$.path").value("/probe/validate"))
                .andExpect(content().string(not(containsString("jackson"))))
                .andExpect(content().string(not(containsString("JsonParseException"))));
    }

    @Test
    void formatsMissingQueryParamAndTypeMismatch() throws Exception {
        mockMvc.perform(get("/probe/param"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.fieldErrors.repositoryUrl").value("is required"));

        mockMvc.perform(get("/probe/uuid/not-a-uuid"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.fieldErrors.id").value("has invalid format"));
    }

    @Test
    void formatsMissingResourceAndMethodNotAllowed() throws Exception {
        mockMvc.perform(get("/probe/does-not-exist"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.status").value(404))
                .andExpect(jsonPath("$.code").value("RESOURCE_NOT_FOUND"))
                .andExpect(jsonPath("$.path").value("/probe/does-not-exist"));

        mockMvc.perform(delete("/probe/param"))
                .andExpect(status().isMethodNotAllowed())
                .andExpect(jsonPath("$.status").value(405))
                .andExpect(jsonPath("$.code").value("METHOD_NOT_ALLOWED"))
                .andExpect(jsonPath("$.path").value("/probe/param"));
    }

    @Test
    void formatsApiExceptionConflictWith409Status() throws Exception {
        mockMvc.perform(get("/probe/api-exception-conflict"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.timestamp").isNotEmpty())
                .andExpect(jsonPath("$.status").value(409))
                .andExpect(jsonPath("$.code").value("REPOSITORY_NOT_INDEXED"))
                .andExpect(jsonPath("$.message").value("Repository must be indexed before asking questions."))
                .andExpect(jsonPath("$.path").value("/probe/api-exception-conflict"))
                .andExpect(jsonPath("$.fieldErrors").doesNotExist());
    }

    @Test
    void formatsConstraintViolationWithLeafFieldErrors() throws Exception {
        mockMvc.perform(get("/probe/constraint-violation"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.message").value("Request validation failed."))
                .andExpect(jsonPath("$.path").value("/probe/constraint-violation"))
                .andExpect(jsonPath("$.fieldErrors.repositoryUrl").value("must match github.com/owner/repo"));
    }

    @Test
    void formatsUnsupportedMediaTypeAs415() throws Exception {
        mockMvc.perform(post("/probe/validate")
                        .contentType(MediaType.TEXT_PLAIN)
                        .content("not json"))
                .andExpect(status().isUnsupportedMediaType())
                .andExpect(jsonPath("$.status").value(415))
                .andExpect(jsonPath("$.code").value("UNSUPPORTED_MEDIA_TYPE"))
                .andExpect(jsonPath("$.path").value("/probe/validate"));
    }

    @Test
    void formatsResponseStatusAndIllegalArgumentExceptions() throws Exception {
        mockMvc.perform(get("/probe/response-status"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.status").value(404))
                .andExpect(jsonPath("$.code").value("RESOURCE_NOT_FOUND"))
                .andExpect(jsonPath("$.message").value("Conversation not found"));

        mockMvc.perform(get("/probe/illegal-arg"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.message").value("Only GitHub repository URLs are supported."));
    }

    @Test
    void hidesUnexpectedExceptionMessageAndStackTrace() throws Exception {
        mockMvc.perform(get("/probe/boom"))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.timestamp").isNotEmpty())
                .andExpect(jsonPath("$.status").value(500))
                .andExpect(jsonPath("$.code").value("INTERNAL_ERROR"))
                .andExpect(jsonPath("$.message").value("An unexpected error occurred."))
                .andExpect(jsonPath("$.path").value("/probe/boom"))
                .andExpect(jsonPath("$.fieldErrors").doesNotExist())
                .andExpect(content().string(not(containsString("jdbc:postgresql"))))
                .andExpect(content().string(not(containsString("RuntimeException"))));
    }
}
