package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import java.util.Map;
import java.util.concurrent.Callable;
import org.junit.jupiter.api.Test;

/** Two carriers run every virtual thread of a container: work that must end may not depend on a free one, nor block it. */
class StallTest {

    private static void both(String example, String expected, String body, String... kits) {
        for (boolean postgres : VectorsTest.TARGETS) {
            on(postgres, example, expected, body, kits);
        }
    }

    private static void on(boolean postgres, String example, String expected, String body, String... kits) {
        Callable<AutoCloseable> occupy = Carriers::occupyAll;
        Callable<Boolean> free = () -> Carriers.runWithin(2_000);
        try (Stores stores = Stores.fresh(postgres)) {
            Drivers.answers(GeneratedApp.of(example, postgres), stores.env(), Map.of("occupy", occupy, "free", free), expected, body, kits);
        }
    }

    /** Catches a drain on a virtual thread: it took the append lock, got no carrier to commit on, and stopped every process. */
    @Test
    void anAppendCommitsWhileEveryCarrierIsOccupied() {
        on(true, "library", "[true, 2]", """
                append("/carrier/1", "test.carrier", map("n", 1));
                long start = System.nanoTime();
                try (AutoCloseable held = ((Callable<AutoCloseable>) input.get("occupy")).call()) {
                    append("/carrier/1", "test.carrier", map("n", 2));
                }
                return List.of(System.nanoTime() - start < 5_000_000_000L, store().load("/carrier/1").size());""");
    }

    /** Catches a drain that died on an error and left every later append waiting for it. */
    @Test
    void anErrorInOneAppendLeavesTheNextOneServed() {
        on(true, "library", "['no class', true, 1]", """
                beans();
                var pools = bean(Store.Connections.class);
                AtomicBoolean first = new AtomicBoolean(true);
                var failsOnce = new Store.Source() {
                    @Override
                    public <T> T within(long deadlineMs, Store.Call<T> call) throws java.sql.SQLException {
                        if (first.getAndSet(false)) {
                            throw new NoClassDefFoundError("no class");
                        }
                        return pools.appends().within(deadlineMs, call);
                    }
                };
                var client = new app.library.store.PostgresEventStoreClient(failsOnce, pools.commands(), bean(tools.jackson.databind.ObjectMapper.class));
                var event = List.of(new com.opencqrs.esdb.client.EventCandidate("https://it", "/error/1", "test.error", Map.of("payload", map("n", 1), Write.META, map())));
                String said = "stored";
                try {
                    client.write(event, List.of());
                } catch (Throwable failed) {
                    said = Failure.causes(failed).getLast().getMessage();
                }
                long start = System.nanoTime();
                client.write(event, List.of());
                return List.of(said, System.nanoTime() - start < 5_000_000_000L, store().load("/error/1").size());""");
    }

    /** Catches a step that holds its instance in a monitor: while enough steps wait for a store, no virtual thread runs at all. */
    @Test
    void stepsThatWaitForAStoreLeaveTheCarriersFree() {
        both("library", "[true, true, true]", """
                empty();
                int steps = java.lang.Runtime.getRuntime().availableProcessors() + 2;
                CountDownLatch waiting = new CountDownLatch(steps);
                CountDownLatch answer = new CountDownLatch(1);
                var engine = engine(LOANS, new Sent());
                hook = (collection, method, arguments) -> {
                    if (collection.equals(instances().getNamespace().getCollectionName()) && answer.getCount() > 0) {
                        waiting.countDown();
                        answer.await();
                    }
                };
                List<Thread> lanes = new ArrayList<>();
                for (int n = 0; n < steps; n++) {
                    var event = opened(n + 1, "id", "k" + n);
                    lanes.add(Thread.startVirtualThread(() -> engine.handle(event)));
                }
                boolean all = waiting.await(10, TimeUnit.SECONDS);
                boolean free = ((Callable<Boolean>) input.get("free")).call();
                answer.countDown();
                for (Thread lane : lanes) {
                    lane.join(10_000);
                }
                hook = null;
                return List.of(all, free, instances().countDocuments() == steps);""", "Loans");
    }
}
