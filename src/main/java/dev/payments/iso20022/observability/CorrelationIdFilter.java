package dev.payments.iso20022.observability;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.UUID;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Puts a correlation id on every request, echoes it, and takes it off again. Ordered first so the id
 * exists before anything else can log: a rejected request is the one an operator most wants to
 * trace, and running after admission control would leave exactly those lines uncorrelated.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class CorrelationIdFilter extends OncePerRequestFilter {

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {

        UUID correlationId = CorrelationId.parseOrRandom(request.getHeader(CorrelationId.HEADER));
        CorrelationId.set(correlationId);
        // Set before the chain runs, not after: the response may already be committed by the time
        // the chain returns, and a header added then is silently dropped.
        response.setHeader(CorrelationId.HEADER, correlationId.toString());

        try {
            chain.doFilter(request, response);
        } finally {
            // Threads are pooled. Leaving the id behind would stamp the next request with the
            // previous one's, which is worse than none: two unrelated requests look like one.
            CorrelationId.clear();
        }
    }
}
