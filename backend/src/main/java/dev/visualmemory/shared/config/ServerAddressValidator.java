package dev.visualmemory.shared.config;

import java.net.InetAddress;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.web.server.autoconfigure.ServerProperties;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;

/**
 * Checks at the start on which address the backend will listen. It has no login, so by default
 * ({@code application.properties}) only this computer reaches it.
 *
 * <p>An empty {@code SERVER_ADDRESS} would silently open it to every network: Spring Boot reads an empty
 * value as "no address". That is refused. A network address is allowed, for example in a container,
 * but never goes unnoticed. Without a web server there is no address to check.
 */
@Component
@ConditionalOnWebApplication
@Lazy(false) // nothing asks for this class, so with lazy initialization it would never be created
class ServerAddressValidator {

    private static final Logger log = LoggerFactory.getLogger(ServerAddressValidator.class);

    ServerAddressValidator(ServerProperties server) {
        InetAddress address = server.getAddress();
        if (address == null) {
            throw new IllegalStateException("SERVER_ADDRESS (server.address) must not be empty: the backend would"
                    + " listen on every network. Remove the variable to listen only on this computer.");
        }
        if (!address.isLoopbackAddress()) {
            log.warn("The backend can be reached from the network, and it has no login (SERVER_ADDRESS)");
        }
    }
}
