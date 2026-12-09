package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Occupies every carrier thread of the virtual thread scheduler, as a virtual thread that waits in a monitor does on JDK 21. */
final class Carriers implements AutoCloseable {

    private final CountDownLatch release = new CountDownLatch(1);

    static Carriers occupyAll() throws InterruptedException {
        Carriers carriers = new Carriers();
        for (int n = 0; n < java.lang.Runtime.getRuntime().availableProcessors(); n++) {
            Thread.startVirtualThread(carriers::waitInsideAMonitor);
        }
        Thread.sleep(200);
        if (runWithin(300)) {
            carriers.close();
            throw new AssertionError("a carrier is still free, so this test would prove nothing");
        }
        return carriers;
    }

    /** True when a new virtual thread gets to run within {@code millis}. */
    static boolean runWithin(long millis) throws InterruptedException {
        CountDownLatch ran = new CountDownLatch(1);
        Thread.startVirtualThread(ran::countDown);
        return ran.await(millis, TimeUnit.MILLISECONDS);
    }

    private void waitInsideAMonitor() {
        Object monitor = new Object();
        synchronized (monitor) {
            try {
                release.await();
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
            }
        }
    }

    @Override
    public void close() {
        release.countDown();
    }
}
