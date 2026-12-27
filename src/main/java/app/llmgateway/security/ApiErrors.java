package app.llmgateway.security;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.web.reactive.function.server.ServerResponse;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.util.Map;

/** One error shape for every failure: {"error": {"code": "...", "message": "..."}}. */
public final class ApiErrors {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private ApiErrors() {
    }

    public static Map<String, Object> body(String code, String message) {
        return Map.of("error", Map.of("code", code, "message", message));
    }

    public static String json(String code, String message) {
        try {
            return MAPPER.writeValueAsString(body(code, message));
        } catch (JsonProcessingException e) {
            return "{\"error\":{\"code\":\"internal_error\",\"message\":\"error\"}}";
        }
    }

    /** For functional handlers. */
    public static Mono<ServerResponse> response(HttpStatus status, String code, String message) {
        return ServerResponse.status(status)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(body(code, message));
    }

    /** For filters, which write to the exchange directly. */
    public static Mono<Void> write(ServerWebExchange exchange, HttpStatus status,
                                   String code, String message) {
        ServerHttpResponse response = exchange.getResponse();
        response.setStatusCode(status);
        response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
        byte[] bytes = json(code, message).getBytes(StandardCharsets.UTF_8);
        return response.writeWith(Mono.just(response.bufferFactory().wrap(bytes)));
    }
}
