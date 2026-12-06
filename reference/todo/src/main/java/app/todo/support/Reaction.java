package app.todo.support;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.UUID;

/** What makes a reaction take effect once: the id of the command it sends, and the ids it mints from that. */
public final class Reaction {

    private Reaction() {}

    /** The causation of the {@code index}th command a subscription sends for one event: {@code <subscription>:<event id>:<index>}. */
    public static String causationId(String subscription, String eventId, int index) {
        return subscription + ":" + eventId + ":" + index;
    }

    // The RFC 4122 namespace for URLs: ids minted here are names, not random.
    private static final UUID MINT_NAMESPACE = UUID.fromString("6ba7b811-9dad-11d1-80b4-00c04fd430c8");

    /** The identity a reaction mints for the aggregate it creates: a version 5 UUID of its causation. */
    public static String mintedId(String causation) {
        try {
            MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
            sha1.update(ByteBuffer.allocate(16)
                    .putLong(MINT_NAMESPACE.getMostSignificantBits())
                    .putLong(MINT_NAMESPACE.getLeastSignificantBits())
                    .array());
            byte[] hash = sha1.digest(causation.getBytes(StandardCharsets.UTF_8));
            hash[6] = (byte) ((hash[6] & 0x0f) | 0x50);
            hash[8] = (byte) ((hash[8] & 0x3f) | 0x80);
            ByteBuffer bytes = ByteBuffer.wrap(hash, 0, 16);
            return new UUID(bytes.getLong(), bytes.getLong()).toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

}
