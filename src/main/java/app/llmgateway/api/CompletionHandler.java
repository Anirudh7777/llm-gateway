package app.llmgateway.api;

import app.llmgateway.config.GatewayProperties;
import app.llmgateway.security.ApiErrors;
import app.llmgateway.security.ApiKeyFilter;
import app.llmgateway.security.Client;
import app.llmgateway.usage.UsageTracker;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.BodyInserters;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientRequestException;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import org.springframework.web.server.ServerWebInputException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Validates a completion request, forwards it to the inference server, and
 * relays the answer. Handles both modes of the upstream API:
 *
 * <ul>
 *   <li>plain JSON, where usage (token counts) comes straight from the upstream body;</li>
 *   <li>server-sent events, relayed event by event as they arrive, so the first
 *       token reaches the caller as soon as the model produces it.</li>
 * </ul>
 */
@Component
public class CompletionHandler {

    private static final Logger log = LoggerFactory.getLogger(CompletionHandler.class);
    private static final int MAX_PROMPT_CHARS = 8_000;
    private static final ParameterizedTypeReference<ServerSentEvent<String>> SSE_TYPE =
            new ParameterizedTypeReference<>() {
            };

    private final WebClient upstream;
    private final GatewayProperties props;
    private final UsageTracker usage;
    private final ObjectMapper mapper;

    public CompletionHandler(WebClient upstream, GatewayProperties props,
                             UsageTracker usage, ObjectMapper mapper) {
        this.upstream = upstream;
        this.props = props;
        this.usage = usage;
        this.mapper = mapper;
    }

    public Mono<ServerResponse> complete(ServerRequest request) {
        Client client = request.exchange().getAttribute(ApiKeyFilter.CLIENT_ATTR);
        if (client == null) {
            return ApiErrors.response(HttpStatus.UNAUTHORIZED, "unauthorized", "Not authenticated");
        }
        return request.bodyToMono(CompletionRequest.class)
                .switchIfEmpty(Mono.error(new BadRequestException("Request body is required")))
                .flatMap(body -> {
                    validate(body);
                    return Boolean.TRUE.equals(body.stream())
                            ? stream(client, body)
                            : unary(client, body);
                })
                .onErrorResume(BadRequestException.class, e -> rejected(client, e.getMessage()))
                .onErrorResume(ServerWebInputException.class,
                        e -> rejected(client, "Request body is not valid JSON"));
    }

    public Mono<ServerResponse> usage(ServerRequest request) {
        Client client = request.exchange().getAttribute(ApiKeyFilter.CLIENT_ATTR);
        if (client == null) {
            return ApiErrors.response(HttpStatus.UNAUTHORIZED, "unauthorized", "Not authenticated");
        }
        return ServerResponse.ok()
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(usage.snapshot(client.name()));
    }

    // ---- plain JSON ------------------------------------------------------

    private Mono<ServerResponse> unary(Client client, CompletionRequest body) {
        return upstream.post()
                .uri("/v1/completions")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(forwardBody(body, false))
                .retrieve()
                .bodyToMono(JsonNode.class)
                .timeout(props.requestTimeout())
                .flatMap(node -> {
                    long prompt = node.path("usage").path("prompt_tokens").asLong(0);
                    long completion = node.path("usage").path("completion_tokens").asLong(0);
                    usage.record(client.name(), true, prompt, completion);
                    return ServerResponse.ok()
                            .contentType(MediaType.APPLICATION_JSON)
                            .bodyValue(node);
                })
                .onErrorResume(e -> {
                    Failure f = classify(e);
                    usage.record(client.name(), false, 0, 0);
                    return ApiErrors.response(f.status(), f.code(), f.message());
                });
    }

    // ---- streaming -------------------------------------------------------

    private Mono<ServerResponse> stream(Client client, CompletionRequest body) {
        AtomicLong tokens = new AtomicLong();
        AtomicBoolean failed = new AtomicBoolean();

        Flux<ServerSentEvent<String>> events = upstream.post()
                .uri("/v1/completions")
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.TEXT_EVENT_STREAM)
                .bodyValue(forwardBody(body, true))
                .retrieve()
                .bodyToFlux(SSE_TYPE)
                // For a stream this is the longest allowed silence between events.
                .timeout(props.requestTimeout())
                .doOnNext(event -> {
                    if (isTokenEvent(event.data())) {
                        tokens.incrementAndGet();
                    }
                })
                // Headers are already sent by the time a stream fails, so the
                // failure is reported as a final "error" event, then the stream ends.
                .onErrorResume(e -> {
                    failed.set(true);
                    Failure f = classify(e);
                    return Flux.just(ServerSentEvent.<String>builder()
                            .event("error")
                            .data(ApiErrors.json(f.code(), f.message()))
                            .build());
                })
                // Runs on completion, error, and when the caller disconnects early.
                .doFinally(signal -> usage.record(client.name(), !failed.get(), 0, tokens.get()));

        return ServerResponse.ok()
                .contentType(MediaType.TEXT_EVENT_STREAM)
                .body(BodyInserters.fromServerSentEvents(events));
    }

    /** A token event is any data event whose finish_reason is still null. */
    private boolean isTokenEvent(String data) {
        if (data == null || data.equals("[DONE]")) {
            return false;
        }
        try {
            JsonNode finish = mapper.readTree(data).path("choices").path(0).path("finish_reason");
            return finish.isMissingNode() || finish.isNull();
        } catch (JsonProcessingException e) {
            return false;
        }
    }

    // ---- shared ----------------------------------------------------------

    private void validate(CompletionRequest body) {
        String prompt = body.prompt();
        if (prompt == null || prompt.isBlank()) {
            throw new BadRequestException("prompt must not be empty");
        }
        if (prompt.length() > MAX_PROMPT_CHARS) {
            throw new BadRequestException("prompt must be at most " + MAX_PROMPT_CHARS + " characters");
        }
        Integer maxTokens = body.maxTokens();
        if (maxTokens != null && (maxTokens < 1 || maxTokens > props.maxTokensLimit())) {
            throw new BadRequestException(
                    "max_tokens must be between 1 and " + props.maxTokensLimit());
        }
        Double temperature = body.temperature();
        if (temperature != null && (temperature < 0.0 || temperature > 2.0)) {
            throw new BadRequestException("temperature must be between 0 and 2");
        }
    }

    private Map<String, Object> forwardBody(CompletionRequest body, boolean stream) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("prompt", body.prompt());
        out.put("max_tokens", body.maxTokens() == null ? 64 : body.maxTokens());
        out.put("temperature", body.temperature() == null ? 0.0 : body.temperature());
        out.put("stream", stream);
        return out;
    }

    private Mono<ServerResponse> rejected(Client client, String message) {
        usage.record(client.name(), false, 0, 0);
        return ApiErrors.response(HttpStatus.BAD_REQUEST, "invalid_request", message);
    }

    private record Failure(HttpStatus status, String code, String message) {
    }

    /** Turns whatever went wrong talking to the model server into a clear, honest error. */
    private Failure classify(Throwable e) {
        if (e instanceof WebClientResponseException w) {
            if (w.getStatusCode().is4xxClientError()) {
                return new Failure(HttpStatus.BAD_REQUEST, "upstream_rejected",
                        "The model server rejected the request: "
                                + abbreviate(w.getResponseBodyAsString()));
            }
            return new Failure(HttpStatus.BAD_GATEWAY, "upstream_error",
                    "The model server returned status " + w.getStatusCode().value());
        }
        if (e instanceof TimeoutException) {
            return new Failure(HttpStatus.GATEWAY_TIMEOUT, "upstream_timeout",
                    "The model server did not respond within " + props.requestTimeout().toSeconds() + "s");
        }
        if (e instanceof WebClientRequestException) {
            return new Failure(HttpStatus.SERVICE_UNAVAILABLE, "upstream_unavailable",
                    "Could not reach the model server");
        }
        log.error("Unexpected error while calling the model server", e);
        return new Failure(HttpStatus.INTERNAL_SERVER_ERROR, "internal_error", "Unexpected error");
    }

    private static String abbreviate(String s) {
        if (s == null) {
            return "";
        }
        return s.length() <= 200 ? s : s.substring(0, 200) + "...";
    }

    private static final class BadRequestException extends RuntimeException {
        BadRequestException(String message) {
            super(message);
        }
    }
}
