package app.llmgateway.security;

import app.llmgateway.config.GatewayProperties;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Optional;

/** Looks up which client, if any, an API key belongs to. */
@Component
public class ClientRegistry {

    private final GatewayProperties props;

    public ClientRegistry(GatewayProperties props) {
        this.props = props;
    }

    public Optional<Client> authenticate(String apiKey) {
        if (apiKey == null || apiKey.isBlank()) {
            return Optional.empty();
        }
        byte[] given = apiKey.getBytes(StandardCharsets.UTF_8);
        Client found = null;
        // Compare against every key, in constant time per comparison, so the
        // response time does not reveal how much of a key was correct.
        for (GatewayProperties.ClientKey k : props.keys()) {
            if (k.key() != null
                    && MessageDigest.isEqual(given, k.key().getBytes(StandardCharsets.UTF_8))) {
                found = new Client(k.name(), k.requestsPerMinute());
            }
        }
        return Optional.ofNullable(found);
    }
}
