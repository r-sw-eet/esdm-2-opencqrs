package app.todo.support;

import io.opentelemetry.api.trace.Span;
import io.opentelemetry.context.Scope;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.List;
import java.util.regex.Pattern;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/** The server span of every HTTP request, around everything the app does for it, the error mapping included. */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class TelemetryFilter extends OncePerRequestFilter {

    private static final List<String> CORRELATION_HEADERS = List.of("x-correlation-id", "x-request-id", "request-id");
    /** What a caller may put into headers, events and logs: up to 200 visible ASCII characters. */
    private static final Pattern PLAIN = Pattern.compile("[!-~]{1,200}");

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String correlationId = CORRELATION_HEADERS.stream().map(request::getHeader).filter(asked -> asked != null && PLAIN.matcher(asked).matches())
                .findFirst().orElseGet(Ulid::next);
        response.setHeader(CORRELATION_HEADERS.getFirst(), correlationId);
        Span span = Telemetry.serve(request.getMethod(), request.getRequestURI(), correlationId);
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
