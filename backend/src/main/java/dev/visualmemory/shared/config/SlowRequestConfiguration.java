package dev.visualmemory.shared.config;

import jakarta.servlet.ServletException;
import java.io.IOException;
import org.apache.catalina.connector.Request;
import org.apache.catalina.connector.Response;
import org.apache.catalina.valves.ValveBase;
import org.apache.coyote.ActionCode;
import org.apache.coyote.InputBuffer;
import org.apache.coyote.http11.AbstractHttp11Protocol;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;

/**
 * Ends requests whose body arrives too slowly (ARCHITECTURE §10.6). Each request keeps one of Tomcat's
 * threads until it has arrived, so a few hundred slow ones would block the whole backend.
 *
 * <p>Tomcat itself can only limit the pause between two pieces. A client that sends one byte from time to time
 * passes that, so {@link WatchedBody} also checks the speed. It has to be put in front of Tomcat's own reading,
 * because Tomcat receives the parts of an upload without asking any filter.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(SlowRequestProperties.class)
class SlowRequestConfiguration {

    @Bean
    WebServerFactoryCustomizer<TomcatServletWebServerFactory> slowRequestLimits(SlowRequestProperties limits) {
        int maxPauseMillis = Math.toIntExact(limits.maxPause().toMillis());
        return tomcat -> {
            tomcat.addConnectorCustomizers(connector -> {
                AbstractHttp11Protocol<?> http = (AbstractHttp11Protocol<?>) connector.getProtocolHandler();
                http.setDisableUploadTimeout(false);
                http.setConnectionUploadTimeout(maxPauseMillis);
                // A client that asks before it sends the body gets its refusal, and no "go on" before it.
                http.setContinueResponseTiming("onRead");
            });
            tomcat.addEngineValves(new WatchBodies(limits));
        };
    }

    /** Puts a {@link WatchedBody} in front of the body of every request. */
    private static final class WatchBodies extends ValveBase {

        private static final boolean SUPPORTS_ASYNC = true;
        private final SlowRequestProperties limits;

        WatchBodies(SlowRequestProperties limits) {
            super(SUPPORTS_ASYNC);
            this.limits = limits;
        }

        @Override
        public void invoke(Request request, Response response) throws IOException, ServletException {
            org.apache.coyote.Request rawRequest = request.getCoyoteRequest();
            InputBuffer body = rawRequest.getInputBuffer();
            rawRequest.setInputBuffer(new WatchedBody(body, limits, System::nanoTime));
            try {
                getNext().invoke(request, response);
            } finally {
                // Tomcat uses the same object again for the next request of this connection.
                rawRequest.setInputBuffer(body);
                if (!rawRequest.isFinished()) {
                    answerAndClose(request, response);
                }
            }
        }

        /**
         * Nobody wanted all of the body, for example after a refusal. Tomcat would otherwise wait for more of it,
         * to keep the connection usable, and the client could keep the thread by not sending it.
         *
         * <p>The answer has to be complete first: Tomcat would turn one that is not into an error.
         */
        private static void answerAndClose(Request request, Response response) throws IOException {
            if (!response.isCommitted()) {
                response.setHeader(HttpHeaders.CONNECTION, "close");
            }
            try {
                response.finishResponse();
            } finally {
                request.getCoyoteRequest().action(ActionCode.DISABLE_SWALLOW_INPUT, null);
            }
        }
    }
}
