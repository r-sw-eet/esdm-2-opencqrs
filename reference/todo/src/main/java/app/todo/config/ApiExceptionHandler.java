package app.todo.config;

import static app.todo.support.ApiError.details;

import app.todo.support.ApiError;
import app.todo.support.EventSchemas;
import app.todo.support.Failure;
import app.todo.support.Write;
import app.todo.support.GuardViolationException;
import app.todo.support.IllegalTransitionException;
import com.opencqrs.framework.client.ConcurrencyException;
import com.opencqrs.framework.command.CommandSubjectAlreadyExistsException;
import java.util.Map;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

/** Maps domain and framework failures onto the family's HTTP contract: 409 on a rejected rule or an unknown subject. */
@RestControllerAdvice
public class ApiExceptionHandler extends ResponseEntityExceptionHandler {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(ApiExceptionHandler.class);

    // What the web framework refuses itself (an unreadable body, an unknown route) gets the family body too.
    @Override
    protected ResponseEntity<Object> handleExceptionInternal(Exception exception, Object body, HttpHeaders headers,
            HttpStatusCode statusCode, WebRequest request) {
        HttpStatus status = HttpStatus.resolve(statusCode.value());
        String kind = statusCode.value() == 400 ? "INVALID_INPUT"
                : status != null ? status.name() : "HTTP_" + statusCode.value();
        // A body that is not JSON never reaches the router; every other input check is the routed command's.
        if (exception instanceof org.springframework.http.converter.HttpMessageNotReadableException) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST).headers(headers)
                    .body(new ApiError("INVALID_INPUT", "The request body is not valid JSON", details("errorCode", "INVALID_BODY")));
        }
        return ResponseEntity.status(statusCode).headers(headers)
                .body(new ApiError(kind, String.valueOf(exception.getMessage()), details("errorCode", kind)));
    }

    @ExceptionHandler(IllegalTransitionException.class)
    public ResponseEntity<ApiError> onIllegalTransition(IllegalTransitionException exception) {
        return conflict(
                exception.getMessage(),
                details("errorCode", "ILLEGAL_TRANSITION", "command", exception.command()));
    }

    @ExceptionHandler(GuardViolationException.class)
    public ResponseEntity<ApiError> onGuardViolation(GuardViolationException exception) {
        return conflict(
                exception.getMessage(),
                details("errorCode", "GUARD_VIOLATION", "command", exception.command()));
    }

    // A create racing another one re-decides and lands here too, so every loser gets this body.
    @ExceptionHandler(CommandSubjectAlreadyExistsException.class)
    public ResponseEntity<ApiError> onSubjectAlreadyExists(CommandSubjectAlreadyExistsException exception) {
        return conflict(
                "Subject " + exception.getCommand().getSubject() + " already has events",
                details("errorCode", "SUBJECT_NOT_PRISTINE"));
    }

    @ExceptionHandler(Write.ConcurrencyConflictException.class)
    public ResponseEntity<ApiError> onConcurrencyConflict(Write.ConcurrencyConflictException exception) {
        if (exception.boundary() != null) {
            return conflict(
                    exception.getMessage(),
                    details("errorCode", "CONCURRENT_WRITE", "command", exception.command(),
                            "boundary", exception.boundary()));
        }
        return conflict(
                exception.getMessage(),
                details("errorCode", "CONCURRENCY_CONFLICT", "command", exception.command()));
    }

    @ExceptionHandler(Write.InvalidIdException.class)
    public ResponseEntity<ApiError> onInvalidId(Write.InvalidIdException exception) {
        return toHttp(HttpStatus.BAD_REQUEST, "INVALID_INPUT", exception.getMessage(), details("errorCode", "INVALID_ID"));
    }

    @ExceptionHandler(EventSchemas.InvalidInput.class)
    public ResponseEntity<ApiError> onInvalidInput(EventSchemas.InvalidInput exception) {
        return toHttp(HttpStatus.BAD_REQUEST, "INVALID_INPUT", exception.getMessage(), details("errorCode", "INVALID_INPUT"));
    }

    @ExceptionHandler(EventSchemas.Mismatch.class)
    public ResponseEntity<ApiError> onSchemaMismatch(EventSchemas.Mismatch exception) {
        return toHttp(HttpStatus.BAD_REQUEST, "INVALID_INPUT", exception.getMessage(), details("errorCode", "SCHEMA_MISMATCH"));
    }

    // The store answers 409 also when it refuses the data itself; only a lost race is a conflict.
    @ExceptionHandler(ConcurrencyException.class)
    public ResponseEntity<ApiError> onConcurrency(ConcurrencyException exception) {
        if (!Write.lostRace(exception)) {
            return internal(exception);
        }
        return conflict("concurrent modification", details("errorCode", "CONCURRENCY_CONFLICT"));
    }

    // Anything else: a store out of reach is 503 STORE_UNAVAILABLE, the rest one fixed 500 body.
    // Bare annotation: the fallback is no refusal, so the reaction rule does not read it as one.
    @ExceptionHandler
    public ResponseEntity<ApiError> onUnexpected(Exception exception) {
        if (!Failure.misconfigured(exception) && Failure.classify(exception) == Failure.Kind.TRANSIENT) {
            return toHttp(HttpStatus.SERVICE_UNAVAILABLE, "SERVICE_UNAVAILABLE", Failure.describe(exception),
                    details("errorCode", "STORE_UNAVAILABLE"));
        }
        return internal(exception);
    }

    // The cause goes to the log only, never into the body.
    private static ResponseEntity<ApiError> internal(Exception exception) {
        log.error("CRITICAL: request failed", exception);
        return toHttp(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_SERVER_ERROR", "Internal server error",
                details("errorCode", "INTERNAL_SERVER_ERROR"));
    }

    private static ResponseEntity<ApiError> conflict(String message, Map<String, Object> details) {
        return toHttp(HttpStatus.CONFLICT, "CONFLICT", message, details);
    }

    /** The family error body under its HTTP status. */
    static ResponseEntity<ApiError> toHttp(HttpStatus status, String error, String message, Map<String, Object> details) {
        return ResponseEntity.status(status).body(new ApiError(error, message, details));
    }
}
