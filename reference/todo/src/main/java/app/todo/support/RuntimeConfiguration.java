package app.todo.support;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.mongodb.core.MongoTemplate;
import tools.jackson.databind.ObjectMapper;

/** The subscription runtime's shared parts: the status registry and cursors in the read store, and the event decoder. */
@Configuration
public class RuntimeConfiguration {

    @Bean
    public Registry registry(MongoTemplate mongo) {
        return new Registry(mongo.getDb(), SubscriptionIds.ALL);
    }

    @Bean
    public Cursor cursor(MongoTemplate mongo) {
        return new Cursor(mongo.getDb());
    }

    @Bean
    public Subscription.Decoder subscriptionDecoder(ObjectMapper json) {
        Subscription.Decoder decoder = (raw, type) -> {
            Object payload = raw.data() == null ? null : raw.data().get("payload");
            if (payload == null) {
                throw new IllegalArgumentException("event " + raw.id() + " carries no payload");
            }
            // Checked first: the mapper would coerce a number into a string field and back.
            EventSchemas.check(raw.type(), payload);
            return json.convertValue(payload, type);
        };
        Subscription.decoder = decoder;
        return decoder;
    }
}
