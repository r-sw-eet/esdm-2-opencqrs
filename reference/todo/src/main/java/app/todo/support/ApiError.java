package app.todo.support;

import java.util.LinkedHashMap;
import java.util.Map;

/** The family's error body: {@code { error, message, details }}. */
public record ApiError(String error, String message, Map<String, Object> details) {

    public static final ApiError NOT_FOUND =
            new ApiError("NOT_FOUND", "There is nothing at this path", Map.of("errorCode", "NOT_FOUND"));
    /** The address of the store is for the log only. */
    public static final ApiError UNAVAILABLE =
            new ApiError("SERVICE_UNAVAILABLE", "A store gave no answer in time", Map.of("errorCode", "STORE_UNAVAILABLE"));

    public static Map<String, Object> details(Object... keysAndValues) {
        Map<String, Object> details = new LinkedHashMap<>();
        for (int i = 0; i < keysAndValues.length; i += 2) {
            details.put((String) keysAndValues[i], keysAndValues[i + 1]);
        }
        return details;
    }
}
