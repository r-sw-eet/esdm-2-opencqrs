package app.todo.support;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.annotation.Order;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.json.JsonMapper;

/** Answers {@code /health/ready} and refuses requests until the worker has upgraded the rows, and commands until every subscription has its start position. */
@Component
@Order(0)
public class Starting extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(Starting.class);

    private final Upgrade upgrade;
    private final Cursor cursor;
    private volatile boolean upgraded;
    private volatile boolean positioned;

    public Starting(MongoTemplate mongo, Cursor cursor) {
        this.upgrade = new Upgrade(mongo.getDb());
        this.cursor = cursor;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return request.getRequestURI().equals("/health") || request.getRequestURI().equals("/health/subscriptions")
                || request.getMethod().equals("OPTIONS");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (Stop.underWay()) {
            response.setHeader("Connection", "close");
            answer(response, 503, ApiError.UNAVAILABLE);
            return;
        }
        boolean ready = request.getRequestURI().equals("/health/ready") && List.of("GET", "HEAD").contains(request.getMethod());
        String missing;
        try {
            upgraded = upgraded || upgrade.done(ReadModels.ALL);
            boolean command = ready || request.getMethod().equals("POST");
            positioned = positioned || (command && upgraded && cursor.ensured(SubscriptionIds.ALL));
            missing = !upgraded ? "the worker has not upgraded the read models yet"
                    : command && !positioned ? "the subscriptions have no start positions yet" : null;
        } catch (RuntimeException unavailable) {
            log.warn("a store is away while the app starts: {}", Failure.describe(unavailable));
            answer(response, 503, ApiError.UNAVAILABLE);
            return;
        }
        if (missing != null) {
            response.setHeader("Retry-After", "1");
            answer(response, 503, new ApiError("SERVICE_UNAVAILABLE", missing, ApiError.details("errorCode", "STARTING")));
            return;
        }
        if (ready) {
            answer(response, 200, Map.of("ready", true));
            return;
        }
        chain.doFilter(request, response);
    }

    private static void answer(HttpServletResponse response, int status, Object body) throws IOException {
        response.setStatus(status);
        response.setContentType("application/json");
        JsonMapper.shared().writeValue(response.getOutputStream(), body);
    }
}
