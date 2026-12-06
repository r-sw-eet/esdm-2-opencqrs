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

    @Bean
    public MongoClientSettingsBuilderCustomizer readStorePool() {
        return settings -> settings
                .applyToConnectionPoolSettings(pool -> pool
                        .maxSize(MONGO_POOL)
                        .minSize(10)
                        .maxConnecting(50)
                        .maxWaitTime(5, java.util.concurrent.TimeUnit.SECONDS)
                        .maxConnectionLifeTime(5, java.util.concurrent.TimeUnit.SECONDS)
                        .maintenanceFrequency(1, java.util.concurrent.TimeUnit.SECONDS))
                .applyToSocketSettings(sockets -> sockets
                        .readTimeout(10, java.util.concurrent.TimeUnit.SECONDS)
                        .connectTimeout(10, java.util.concurrent.TimeUnit.SECONDS));
    }
}
