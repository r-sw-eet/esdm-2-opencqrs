package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import static org.assertj.core.api.Assertions.assertThat;

import com.mongodb.MongoTimeoutException;
import java.net.ConnectException;
import java.nio.channels.UnresolvedAddressException;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** A store host name that does not resolve is a wrong configuration, so the process exits 78 instead of restarting forever. */
class BootMisconfigTest {

    private static InMemoryJava runtime;

    @BeforeAll
    static void compile() {
        runtime = RuntimeHarness.compile(false, Map.of());
    }

    private static boolean misconfigured(Throwable failure) {
        return (boolean) runtime.call("t.support.Failure", "misconfigured", failure);
    }

    private static Throwable cause(Throwable outer, Throwable inner) {
        outer.initCause(inner);
        return outer;
    }

    /** Catches an unresolved host read as an outage: the driver keeps only the text, or wraps the channel's exception. */
    @Test
    void anUnresolvedStoreHostIsMisconfigured() {
        assertThat(misconfigured(new MongoTimeoutException("Timed out while waiting for a server that matches "
                + "ReadPreferenceServerSelector{readPreference=primary}. Client view of cluster state is {type=UNKNOWN, "
                + "servers=[{address=w3-no-such-store:27017, type=UNKNOWN, state=CONNECTING, "
                + "exception={com.mongodb.MongoSocketException: w3-no-such-store}, "
                + "caused by {java.net.UnknownHostException: w3-no-such-store}}]")))
                .as("the Mongo driver's text only").isTrue();
        assertThat(misconfigured(cause(new ConnectException(), new UnresolvedAddressException()))).as("the HTTP client's form").isTrue();
        assertThat(misconfigured(new RuntimeException("boot failed", new java.net.UnknownHostException("w3-no-such-store")))).isTrue();
        assertThat(misconfigured(new IllegalStateException("w3-no-such-store: Temporary failure in name resolution"))).isTrue();
    }

    /** Catches every connection failure read as misconfigured: a store that is merely down must be waited for. */
    @Test
    void aStoreThatIsOnlyDownIsNoMisconfiguration() {
        for (Throwable down : List.of(new ConnectException("Connection refused"),
                new MongoTimeoutException("Timed out ... exception={com.mongodb.MongoSocketOpenException: Exception opening socket}, "
                        + "caused by {java.net.ConnectException: Connection refused}"),
                new RuntimeException("read timed out"))) {
            assertThat(misconfigured(down)).as(down.toString()).isFalse();
        }
    }

    /** The emitted main ends a misconfigured boot with 78 on both targets, which a restart policy can stop on. */
    @Test
    void theEmittedMainExitsWithTheConfigurationCode() throws ReflectiveOperationException {
        assertThat(runtime.type("t.support.Worker").getField("EXIT_CONFIG").get(null)).isEqualTo(78);
        for (OpenCqrsAdapter adapter : List.of(new OpenCqrsAdapter(), new OpenCqrsPostgresAdapter())) {
            assertThat(RuntimeHarness.generate(adapter, "todo").get("src/main/java/app/todo/Application.java")).as(adapter.name())
                    .contains("if (Failure.misconfigured(failed)) {\n                System.exit(Worker.EXIT_CONFIG);");
        }
    }
}
