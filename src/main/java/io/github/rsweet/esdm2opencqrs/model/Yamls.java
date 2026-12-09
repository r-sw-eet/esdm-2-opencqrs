package io.github.rsweet.esdm2opencqrs.model;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.AbstractConstruct;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.error.YAMLException;
import org.yaml.snakeyaml.nodes.Node;
import org.yaml.snakeyaml.nodes.ScalarNode;
import org.yaml.snakeyaml.nodes.Tag;
import org.yaml.snakeyaml.representer.Representer;
import org.yaml.snakeyaml.resolver.Resolver;

/**
 * Reads YAML 1.2 (core schema), as the sibling generators do. SnakeYAML reads 1.1, where {@code on} is a boolean (and
 * a state machine would lose its transitions), an unquoted day a date and {@code 010} an octal number.
 */
public final class Yamls {

    private static final Pattern MERGE_KEY = Pattern.compile("^\\s*(- +)?<<\\s*:", Pattern.MULTILINE);

    private Yamls() {}

    public static Yaml newYaml() {
        LoaderOptions loaderOptions = new LoaderOptions();
        loaderOptions.setAllowDuplicateKeys(false);
        DumperOptions dumperOptions = new DumperOptions();
        return new Yaml(
                new CoreSchemaConstructor(loaderOptions),
                new Representer(dumperOptions),
                dumperOptions,
                loaderOptions,
                new CoreSchemaResolver());
    }

    /** The documents of a text without the empty ones; everything else than a mapping is an error that names the file. */
    public static List<Map<String, Object>> mappings(String text, String file) {
        List<Map<String, Object>> documents = new ArrayList<>();
        try {
            for (Object loaded : newYaml().loadAll(text)) {
                if (loaded != null && !(loaded instanceof Map<?, ?>)) {
                    throw new IllegalArgumentException(file + ": a document is not a YAML mapping");
                }
                if (loaded instanceof Map<?, ?> map && !map.isEmpty()) {
                    documents.add(Raw.record(map));
                }
            }
        } catch (YAMLException e) {
            throw new IllegalArgumentException(file + ": " + e.getMessage().lines().findFirst().orElse("no YAML"), e);
        }
        if (MERGE_KEY.matcher(text).find()) {
            throw new IllegalArgumentException(file + ": a merge key \"<<\" is not YAML 1.2, write the keys out");
        }
        return documents;
    }

    /** The only document of a text; an empty one is an empty mapping. */
    public static Map<String, Object> mapping(String text, String file) {
        List<Map<String, Object>> documents = mappings(text, file);
        if (documents.size() > 1) {
            throw new IllegalArgumentException(file + ": it has more than one document");
        }
        return documents.isEmpty() ? Raw.record(null) : documents.getFirst();
    }

    private static final class CoreSchemaConstructor extends SafeConstructor {

        CoreSchemaConstructor(LoaderOptions options) {
            super(options);
            yamlConstructors.put(Tag.INT, new AbstractConstruct() {
                @Override
                public Object construct(Node node) {
                    String text = ((ScalarNode) node).getValue();
                    BigInteger value = text.startsWith("0o") ? new BigInteger(text.substring(2), 8)
                            : text.startsWith("0x") ? new BigInteger(text.substring(2), 16) : new BigInteger(text);
                    return value.bitLength() < 32 ? (Object) value.intValue() : value.bitLength() < 64 ? (Object) value.longValue() : value;
                }
            });
        }
    }

    private static final class CoreSchemaResolver extends Resolver {
        private static final Pattern BOOL = Pattern.compile("true|True|TRUE|false|False|FALSE");
        private static final Pattern INT = Pattern.compile("[-+]?[0-9]+|0o[0-7]+|0x[0-9a-fA-F]+");
        private static final Pattern FLOAT = Pattern.compile(
                "[-+]?(?:\\.[0-9]+|[0-9]+(?:\\.[0-9]*)?)(?:[eE][-+]?[0-9]+)?|[-+]?\\.(?:inf|Inf|INF)|\\.(?:nan|NaN|NAN)");

        @Override
        protected void addImplicitResolvers() {
            addImplicitResolver(Tag.BOOL, BOOL, "tTfF");
            addImplicitResolver(Tag.INT, INT, "-+0123456789");
            addImplicitResolver(Tag.FLOAT, FLOAT, "-+0123456789.");
            addImplicitResolver(Tag.NULL, Resolver.NULL, "~nN\0");
            addImplicitResolver(Tag.NULL, Resolver.EMPTY, null);
        }
    }
}
