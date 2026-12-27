package app.llmgateway.api;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerResponse;

@Configuration
public class Routes {

    @Bean
    RouterFunction<ServerResponse> gatewayRoutes(CompletionHandler handler) {
        return RouterFunctions.route()
                .POST("/v1/completions", handler::complete)
                .GET("/v1/usage", handler::usage)
                .build();
    }
}
