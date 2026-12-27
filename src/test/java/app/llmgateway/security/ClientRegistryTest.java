package app.llmgateway.security;

import app.llmgateway.config.GatewayProperties;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ClientRegistryTest {

    private final ClientRegistry registry = new ClientRegistry(new GatewayProperties(
            "http://localhost:8000", Duration.ofSeconds(5), 100,
            List.of(new GatewayProperties.ClientKey("alice", "alice-key", 10),
                    new GatewayProperties.ClientKey("bob", "bob-key", 20))));

    @Test
    void knownKeyResolvesToItsClient() {
        assertThat(registry.authenticate("bob-key"))
                .contains(new Client("bob", 20));
    }

    @Test
    void unknownKeyIsRejected() {
        assertThat(registry.authenticate("nope")).isEmpty();
    }

    @Test
    void missingOrBlankKeyIsRejected() {
        assertThat(registry.authenticate(null)).isEmpty();
        assertThat(registry.authenticate("  ")).isEmpty();
    }

    @Test
    void aKeyThatIsOnlyAPrefixDoesNotMatch() {
        assertThat(registry.authenticate("alice")).isEmpty();
        assertThat(registry.authenticate("alice-key-extra")).isEmpty();
    }
}
