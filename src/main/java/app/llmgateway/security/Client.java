package app.llmgateway.security;

/** An authenticated caller, identified by the name configured for its API key. */
public record Client(String name, int requestsPerMinute) {
}
