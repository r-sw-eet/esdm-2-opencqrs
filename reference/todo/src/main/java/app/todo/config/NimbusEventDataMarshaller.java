package app.todo.config;

import app.todo.support.EventSchemas;
import app.todo.support.Numbers;
import app.todo.support.Write;
import com.opencqrs.framework.CqrsFrameworkException;
import com.opencqrs.framework.serialization.EventData;
import com.opencqrs.framework.serialization.EventDataMarshaller;
import com.opencqrs.framework.types.EventTypeResolver;
import java.util.Map;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/**
 * Writes the ESDM family event envelope: {@code data = { payload, nimbusMeta }}. OpenCQRS' own
 * marshaller names the meta key {@code metadata}; the sibling generators all write
 * {@code nimbusMeta}, and store interchange depends on that key matching.
 */
public class NimbusEventDataMarshaller implements EventDataMarshaller {

    private final ObjectMapper objectMapper;
    private final ObjectMapper stated;
    private final EventTypeResolver types;

    public NimbusEventDataMarshaller(ObjectMapper objectMapper, EventTypeResolver types) {
        this.objectMapper = objectMapper;
        // An optional field that is not stated stays out of the event; a stated null is a node of its own.
        this.stated = objectMapper.rebuild().changeDefaultPropertyInclusion(
                all -> all.withValueInclusion(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)).build();
        this.types = types;
    }

    @Override
    public <E> Map<String, ?> serialize(EventData<E> data) {
        try {
            Object payload = Numbers.plain(stated.convertValue(data.payload(), Map.class));
            // No writer may store an event its own readers would refuse to decode.
            EventSchemas.check(types.getEventType(data.payload().getClass()), payload);
            Map<?, ?> metaData = objectMapper.convertValue(data.metaData(), Map.class);
            return Map.of("payload", payload, Write.META, metaData);
        } catch (JacksonException e) {
            throw new CqrsFrameworkException.NonTransientException("failed to serialize: " + data, e);
        }
    }

    @Override
    public <E> EventData<E> deserialize(Map<String, ?> json, Class<E> clazz) {
        try {
            NimbusData<E> deserialized = objectMapper.convertValue(
                    json, objectMapper.getTypeFactory().constructParametricType(NimbusData.class, clazz));
            return new EventData<>(
                    deserialized.nimbusMeta() == null ? Map.of() : deserialized.nimbusMeta(),
                    deserialized.payload());
        } catch (JacksonException e) {
            throw new CqrsFrameworkException.NonTransientException("failed to deserialize: " + json, e);
        }
    }

    record NimbusData<E>(Map<String, ?> nimbusMeta, E payload) {}
}
