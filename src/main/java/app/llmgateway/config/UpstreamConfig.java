package app.llmgateway.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.reactive.function.client.WebClient;

@Configuration
public class UpstreamConfig {

    /** The client used to talk to the inference server. */
    @Bean
    WebClient upstreamClient(GatewayProperties props, WebClient.Builder builder) {
        return builder.baseUrl(props.upstreamUrl()).build();
    }
}
