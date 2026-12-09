package app.todo.config;

import org.springframework.boot.mongodb.autoconfigure.MongoClientSettingsBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * The read store's connection pool. Every wait is bounded, so a socket killed
 * mid-call surfaces as a transient failure within seconds instead of parking its
 * caller for the driver's two-minute pool wait (the r4 kill-window stall).
 */
@Configuration
public class ReadStoreConfiguration {

    public static final int MONGO_POOL = 100;
    /** How long a call looks for a server; the default of the driver is 30 s. */
    public static final long READ_STORE_DEADLINE_MS = 5_000;

    @Bean
    public MongoClientSettingsBuilderCustomizer readStorePool() {
        return settings -> bounded(settings);
    }

    public static com.mongodb.MongoClientSettings.Builder bounded(com.mongodb.MongoClientSettings.Builder settings) {
        return settings
                .applyToClusterSettings(cluster -> cluster
                        .serverSelectionTimeout(READ_STORE_DEADLINE_MS, java.util.concurrent.TimeUnit.MILLISECONDS))
                .applyToConnectionPoolSettings(pool -> pool
                        .maxSize(MONGO_POOL)
                        .minSize(10)
                        .maxConnecting(50)
                        .maxWaitTime(5, java.util.concurrent.TimeUnit.SECONDS)
                        .maxConnectionLifeTime(30, java.util.concurrent.TimeUnit.SECONDS)
                        .maintenanceFrequency(1, java.util.concurrent.TimeUnit.SECONDS))
                .applyToSocketSettings(sockets -> sockets
                        .readTimeout(10, java.util.concurrent.TimeUnit.SECONDS)
                        .connectTimeout(10, java.util.concurrent.TimeUnit.SECONDS));
    }
}
