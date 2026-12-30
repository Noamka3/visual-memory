package dev.visualmemory.shared.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.InetAddress;
import java.net.UnknownHostException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.web.server.autoconfigure.ServerProperties;

/** Where the packaged backend really answers is tested in ai-service/tests/e2e/test_backend_network_e2e.py. */
@ExtendWith(OutputCaptureExtension.class)
class ServerAddressValidatorTest {

    private static final String WARNING = "The backend can be reached from the network, and it has no login";

    @Test
    void aMissingAddressIsRefusedBecauseItWouldMeanEveryNetwork() {
        ServerProperties withoutAddress = new ServerProperties();

        assertThatThrownBy(() -> new ServerAddressValidator(withoutAddress))
                .isExactlyInstanceOf(IllegalStateException.class)
                .hasMessage("SERVER_ADDRESS (server.address) must not be empty: the backend would listen on every"
                        + " network. Remove the variable to listen only on this computer.");
    }

    @ParameterizedTest
    @ValueSource(strings = {"127.0.0.1", "::1"})
    void anAddressOfThisComputerIsAcceptedQuietly(String address, CapturedOutput output) throws UnknownHostException {
        new ServerAddressValidator(listeningOn(address));

        assertThat(output).doesNotContain(WARNING);
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.0.0.0", "192.0.2.10"})
    void anAddressOfTheNetworkIsAcceptedWithAWarning(String address, CapturedOutput output) throws UnknownHostException {
        new ServerAddressValidator(listeningOn(address));

        assertThat(output).contains(WARNING);
    }

    private static ServerProperties listeningOn(String address) throws UnknownHostException {
        ServerProperties server = new ServerProperties();
        server.setAddress(InetAddress.getByName(address));
        return server;
    }
}
