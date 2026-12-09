package app.todo.support;

import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Collection;
import java.util.Deque;
import java.util.Map;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.exc.StreamConstraintsException;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/** A request body as plain values: what is too large, no JSON, nested too deep or no text never reaches a command. */
public final class Body {

    /** Objects and lists of a body inside each other: below what every JSON parser and store takes. */
    public static final int MAX_BODY_DEPTH = 100;

    /** Bytes of a body, counted while it is read. */
    public static final int MAX_BODY_BYTES = 1_048_576;

    private static final JsonMapper MAPPER = JsonMapper.builder(JsonFactory.builder()
                    .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(MAX_BODY_DEPTH).build()).build())
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();

    private Body() {}

    /** The body is empty or no JSON, so no command was routed. */
    public static final class Unreadable extends RuntimeException {
        private static final long serialVersionUID = 1L;

        Unreadable() {
            super("The request body is not valid JSON");
        }
    }

    /** The body has more than {@link #MAX_BODY_BYTES}. */
    public static final class TooLarge extends RuntimeException {
        private static final long serialVersionUID = 1L;

        public TooLarge() {
            super("The request body has more than " + MAX_BODY_BYTES + " bytes");
        }
    }

    /** The bytes of a body as they were sent; a packed one is refused, since nothing here unpacks it. */
    public static byte[] read(HttpServletRequest request) {
        if (request.getContentLengthLong() > MAX_BODY_BYTES) {
            throw new TooLarge();
        }
        byte[] raw;
        try (InputStream in = request.getInputStream()) {
            raw = in.readNBytes(MAX_BODY_BYTES + 1);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        if (raw.length > MAX_BODY_BYTES) {
            throw new TooLarge();
        }
        return raw;
    }

    public static Object parse(HttpServletRequest request) {
        return parse(request, read(request));
    }

    public static Object parse(HttpServletRequest request, byte[] raw) {
        String encoding = request.getHeader("Content-Encoding");
        if (encoding != null && !encoding.isBlank() && !encoding.strip().equalsIgnoreCase("identity")) {
            throw new Unreadable();
        }
        return parse(raw);
    }

    public static Object parse(byte[] raw) {
        Object body;
        try {
            if (raw == null || raw.length == 0) {
                throw new Unreadable();
            }
            // Strict: the parser itself takes some byte sequences that are no UTF-8.
            String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(raw)).toString();
            if (text.startsWith("\ufeff")) {
                throw new Unreadable();
            }
            body = MAPPER.readValue(text, Object.class);
        } catch (CharacterCodingException e) {
            throw new Unreadable();
        } catch (StreamConstraintsException e) {
            throw new EventSchemas.InvalidInput("The request body is nested deeper than " + MAX_BODY_DEPTH + " levels");
        } catch (JacksonException e) {
            throw new Unreadable();
        }
        refuseTexts(body);
        return Numbers.plain(body);
    }

    private static void refuseTexts(Object body) {
        Deque<Object> open = new ArrayDeque<>();
        push(open, body);
        while (!open.isEmpty()) {
            Object value = open.pop();
            if (value instanceof String text) {
                if (text.indexOf('\0') >= 0) {
                    throw new EventSchemas.InvalidInput("A text of the request body holds a NUL character");
                }
                if (text.codePoints().anyMatch(point -> point >= Character.MIN_SURROGATE && point <= Character.MAX_SURROGATE)) {
                    throw new EventSchemas.InvalidInput("A text of the request body holds half a character");
                }
            }
            if (value instanceof Map<?, ?> map) {
                map.keySet().forEach(key -> push(open, key));
                map.values().forEach(held -> push(open, held));
            } else if (value instanceof Collection<?> items) {
                items.forEach(held -> push(open, held));
            }
        }
    }

    private static void push(Deque<Object> open, Object value) {
        if (value != null) {
            open.push(value);
        }
    }
}
