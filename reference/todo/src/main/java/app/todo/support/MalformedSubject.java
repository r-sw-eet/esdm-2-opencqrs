package app.todo.support;

import com.opencqrs.esdb.client.ClientException;

/** The store's refusal of a subject it cannot hold: EventSourcingDB answers 400 "subject is malformed". */
public final class MalformedSubject {

    private MalformedSubject() {}

    /** True only for that refusal anywhere in the cause chain; every other store failure stays an error. */
    public static boolean refused(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause() == cause ? null : cause.getCause()) {
            if (cause instanceof ClientException.HttpException http
                    && http.getStatusCode() == 400
                    && String.valueOf(http.getMessage()).contains("subject is malformed")) {
                return true;
            }
        }
        // The same answer to the app's own reads of the store (a reaction reading its target).
        return Store.malformedSubject(failure);
    }
}
