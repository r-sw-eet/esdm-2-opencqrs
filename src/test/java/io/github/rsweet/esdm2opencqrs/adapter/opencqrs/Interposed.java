package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/** The event store of a test behind a wire that notes the time of every append and runs something before it. */
final class Interposed implements AutoCloseable {

    final Map<String, String> env;
    /** When each append came, in nanoseconds. */
    final List<Long> appends = new CopyOnWriteArrayList<>();
    volatile Runnable beforeAppend = () -> {};
    private final AutoCloseable wire;

    Interposed(Stores stores) {
        env = stores.env();
        String url = env.get("POSTGRES_URL");
        if (url == null) {
            StandIn store = StandIn.before(env.get("ESDB_URL"));
            store.first = request -> {
                if (request.path().equals("/api/v2/data/write-events")) {
                    append();
                }
            };
            env.put("ESDB_URL", store.url());
            wire = store;
        } else {
            int port = Integer.parseInt(url.replaceAll(".*:(\\d+)/.*", "$1"));
            BrokenWire store = BrokenWire.postgres(port, "SELECT eventstore_append_batch_v1", List.of(), null);
            store.beforeQuery = this::append;
            // From its sixth use on the driver names a statement instead of sending its text, which the wire looks for.
            env.put("POSTGRES_URL", url.replace(":" + port, ":" + store.port()) + (url.contains("?") ? "&" : "?") + "prepareThreshold=0");
            wire = store;
        }
    }

    private void append() {
        appends.add(System.nanoTime());
        beforeAppend.run();
    }

    @Override
    public void close() {
        try {
            wire.close();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
