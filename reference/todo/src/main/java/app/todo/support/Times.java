package app.todo.support;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;

/** Moments as the app stores and answers them: UTC with milliseconds, the rest cut off, so texts sort like times. */
public final class Times {

    private static final DateTimeFormatter MILLIS =
            DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);

    /** The clock of the statuses; a test replaces it. */
    public static volatile java.time.InstantSource clock = java.time.InstantSource.system();

    private Times() {}

    public static String now() {
        return text(clock.instant());
    }

    public static String text(Instant moment) {
        return MILLIS.format(moment);
    }

    /** The time of an event as its store writes it: any fraction, any offset. */
    public static Instant parse(String text) {
        return OffsetDateTime.parse(text).toInstant();
    }
}
