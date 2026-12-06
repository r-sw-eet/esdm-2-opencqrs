package app.todo.support;

import io.opentelemetry.api.trace.Span;
import io.opentelemetry.context.Scope;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/** The server span of every HTTP request, around everything the app does for it, the error mapping included. */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class TelemetryFilter extends OncePerRequestFilter {

    public static final String CORRELATION_HEADER = "X-Correlation-ID";

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String asked = request.getHeader(CORRELATION_HEADER);
        String correlationId = asked == null || asked.isBlank() ? Write.newId() : asked;
        String query = request.getQueryString();
        String target = request.getRequestURL() + (query == null ? "" : "?" + query);
        Span span = Telemetry.serve(request.getMethod(), request.getRequestURI(), target, correlationId);
        Throwable failure = null;
        Scope scope = span.makeCurrent();
        try {
            chain.doFilter(request, response);
        } catch (IOException | ServletException | RuntimeException | Error e) {
            failure = e;
            throw e;
        } finally {
            scope.close();
            Telemetry.served(span, failure != null && response.getStatus() < 400 ? 500 : response.getStatus(), failure);
        }
    }
}
