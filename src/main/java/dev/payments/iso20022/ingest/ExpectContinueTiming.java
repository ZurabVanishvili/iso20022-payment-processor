package dev.payments.iso20022.ingest;

import org.apache.coyote.ContinueResponseTiming;
import org.apache.coyote.http11.AbstractHttp11Protocol;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.stereotype.Component;

/**
 * Defers Tomcat's {@code 100 Continue} until the application actually reads the body, so an
 * oversized request can be refused before the client is invited to send it.
 *
 * <p>Tomcat's default is {@code continueResponseTiming=IMMEDIATELY}: it answers {@code 100 Continue}
 * as soon as it has parsed the request headers, before any application code runs. That makes the
 * {@code Content-Length} check in {@link PaymentInstructionController} useless for exactly the
 * clients that need it most - {@code curl} sets {@code Expect: 100-continue} by default for bodies
 * over 1 KiB, so the common case was: server sees a 2 MiB {@code Content-Length} it has already
 * decided to reject, says "go ahead", the client streams two megabytes, and only then does the
 * {@code 413} come back.
 *
 * <p>The cap exists to avoid reading a body this service does not want. Inviting that body and then
 * discarding it is the same work, done more politely.
 *
 * <p>With {@code ON_REQUEST_BODY_READ} the acknowledgement is sent when
 * {@code request.getInputStream().read()} is first called. The oversized path never gets that far -
 * it throws on the declared {@code Content-Length} - so the client's first answer is the
 * {@code 413} itself, and it never sends a byte of body. The under-cap path is unchanged: reading
 * the body is what triggers the acknowledgement, which is what the client is waiting for.
 *
 * <p>Not exposed as a {@code server.tomcat.*} property by Spring Boot, hence a connector customizer.
 */
@Component
public class ExpectContinueTiming implements WebServerFactoryCustomizer<TomcatServletWebServerFactory> {

    private static final Logger log = LoggerFactory.getLogger(ExpectContinueTiming.class);

    @Override
    public void customize(TomcatServletWebServerFactory factory) {
        factory.addConnectorCustomizers(connector -> {
            // Every connector this service runs is HTTP/1.1, but the cast is guarded rather than
            // assumed: a protocol handler that does not support the setting should leave the server
            // starting normally, not fail to boot over a 100-continue nicety.
            if (connector.getProtocolHandler() instanceof AbstractHttp11Protocol<?> http11) {
                http11.setContinueResponseTiming(ContinueResponseTiming.ON_REQUEST_BODY_READ.toString());
                log.info("Expect: 100-continue is acknowledged on first body read, not on header parse,"
                        + " so an oversized Content-Length is refused before the body is sent");
            }
        });
    }
}
