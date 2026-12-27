package app.llmgateway.api;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * The request body, in the same shape the inference server accepts. Every
 * field except {@code prompt} is optional; the gateway fills the same defaults
 * the server uses.
 */
public record CompletionRequest(
        String prompt,
        @JsonProperty("max_tokens") Integer maxTokens,
        Double temperature,
        Boolean stream) {
}
