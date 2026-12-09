package app.todo.support;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Values of a field without a type: a missing one is null, a JSON null is a node of its own. */
public final class Json {

    private static final JsonMapper MAPPER = JsonMapper.shared();

    private Json() {}

    /** The plain value of a node; a missing field and a JSON null both give null. */
    public static Object value(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (node.isArray()) {
            List<Object> items = new ArrayList<>();
            node.forEach(item -> items.add(value(item)));
            return items;
        }
        if (node.isObject()) {
            Map<String, Object> fields = new LinkedHashMap<>();
            node.properties().forEach(field -> fields.put(field.getKey(), value(field.getValue())));
            return fields;
        }
        return Numbers.plain(MAPPER.treeToValue(node, Object.class));
    }

    /** The node that states a value, null included. */
    public static JsonNode node(Object value) {
        return value == null ? MAPPER.nullNode() : MAPPER.valueToTree(value);
    }
}
