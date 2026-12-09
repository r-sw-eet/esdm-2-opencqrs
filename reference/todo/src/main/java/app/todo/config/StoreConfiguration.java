package app.todo.config;

import app.todo.support.Store;
import com.opencqrs.esdb.client.Marshaller;
import java.net.URI;
import java.net.http.HttpClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.ObjectMapper;

/** The event store port the subscriptions, the boundaries and the health route read through. */
@Configuration
public class StoreConfiguration {

    @Bean
    public Store store(@Value("${esdb.server.uri}") String uri, @Value("${esdb.server.api-token}") String token,
            ObjectMapper objectMapper) {
        return new Store(URI.create(uri), token, objectMapper);
    }

    /** The framework's command client calls the store through the same bounded HTTP client, on the v2 API. */
    @Bean
    public HttpClient.Builder esdbHttpClientBuilder() {
        return Store.httpClient();
    }

    @Bean
    public Marshaller esdbMarshaller(ObjectMapper objectMapper) {
        return new Store.FrameworkMarshaller(objectMapper);
    }
}
