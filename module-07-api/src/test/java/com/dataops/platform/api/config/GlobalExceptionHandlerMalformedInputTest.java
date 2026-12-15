package com.dataops.platform.api.config;

import com.dataops.platform.common.exception.RecordValidationException;
import com.dataops.platform.common.exception.ValidationIssue;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@DisplayName("GlobalExceptionHandler malformed-body and validation mappings")
class GlobalExceptionHandlerMalformedInputTest {

    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders.standaloneSetup(new StubController())
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    @Test
    @DisplayName("Malformed JSON body returns the uniform 400 envelope, not a framework ProblemDetail")
    void malformedJsonBodyReturnsUniformEnvelope() throws Exception {
        mockMvc.perform(post("/api/test/echo")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"id\": 42, \"name\":}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.error").value("Bad Request"))
                .andExpect(jsonPath("$.message").value("Malformed request body"))
                .andExpect(jsonPath("$.timestamp").exists());
    }

    @Test
    @DisplayName("RecordValidationException maps to 400 with an errors array")
    void recordValidationMapsTo400WithErrors() throws Exception {
        mockMvc.perform(get("/api/test/record-validation"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.error").value("Validation Failed"))
                .andExpect(jsonPath("$.message").value("Ingestion rejected: 1 of 5 records failed validation"))
                .andExpect(jsonPath("$.errors[0]").value("csv.row: expected 3 columns, got 2"))
                .andExpect(jsonPath("$.timestamp").exists());
    }

    @Test
    @DisplayName("Single-record validation issues use a readable location label")
    void singleRecordValidationUsesRecordLabel() throws Exception {
        mockMvc.perform(get("/api/test/record-validation-single"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors[0]").value("record: payload is required"));
    }

    @RestController
    @RequestMapping("/api/test")
    static class StubController {

        @PostMapping(value = "/echo", consumes = MediaType.APPLICATION_JSON_VALUE)
        public String echo(@RequestBody Map<String, Object> body) {
            return "ok";
        }

        @GetMapping("/record-validation")
        public String recordValidation() {
            throw new RecordValidationException(
                    List.of(ValidationIssue.of(2, "csv.row", "expected 3 columns, got 2")), 5);
        }

        @GetMapping("/record-validation-single")
        public String recordValidationSingle() {
            throw new RecordValidationException("payload is required");
        }
    }
}
