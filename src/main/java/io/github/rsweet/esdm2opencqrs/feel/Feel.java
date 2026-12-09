package io.github.rsweet.esdm2opencqrs.feel;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

public final class Feel {

    private static final Pattern PREFIX = Pattern.compile("^\\s*feel:\\s+");

    private Feel() {}

    /** A parsed expression with the errors of its text and its check; the node is null when the text is no FEEL. */
    public record Read(FeelNode node, List<String> errors) {}

    public static FeelNode parse(String source) {
        return Parser.parse(source);
    }

    /**
     * Binds the names of an expression to a scope and compares its types; empty when it is valid. {@code wanted} is what the
     * place asks for: a type, {@link FeelType#PREDICATE} or {@link FeelType#ANY_VALUE}.
     */
    public static List<String> check(FeelNode node, Map<String, FeelType> scope, FeelType wanted) {
        return FeelCheck.errors(node, scope, wanted);
    }

    public static Read read(String source, Map<String, FeelType> scope, FeelType wanted) {
        try {
            FeelNode node = parse(source);
            return new Read(node, check(node, scope, wanted));
        } catch (FeelException syntax) {
            return new Read(null, List.of(syntax.getMessage()));
        }
    }

    /** The errors of every value expression of a mapping, prefixed with the key they came from. */
    public static List<String> checkMapping(Map<String, FeelNode> mapping, Map<String, FeelType> scope, Map<String, FeelType> target) {
        List<String> errors = new ArrayList<>();
        mapping.forEach((key, value) -> check(value, scope, target.getOrDefault(key, FeelType.ANY_VALUE)).forEach(error -> errors.add(key + ": " + error)));
        return errors;
    }

    /** A {@code feel: } prefix marks one rule of a document that is not declared as FEEL (0002). */
    public static boolean hasPrefix(String rule) {
        return PREFIX.matcher(rule).find();
    }

    public static String withoutPrefix(String rule) {
        return PREFIX.matcher(rule).replaceFirst("");
    }

    public static long durationDays(List<FeelNode> arguments) {
        return FeelCheck.durationDays(arguments);
    }

    /** Whether the expression reads the clock: what it says changes without any event. */
    public static boolean readsClock(FeelNode node) {
        return node instanceof FeelNode.Call call && (call.function().equals("today") || call.function().equals("now"))
                || node.children().stream().anyMatch(Feel::readsClock);
    }

    /** Whether the rule, valid in the scope, needs this name of it: at a root, or below {@code root} when one is given. */
    public static boolean needs(String rule, Map<String, FeelType> scope, String root, String name) {
        Map<String, FeelType> names = root == null ? scope : scope.get(root).of();
        Map<String, FeelType> others = new LinkedHashMap<>(names);
        others.remove(name);
        Map<String, FeelType> without = others;
        if (root != null) {
            without = new LinkedHashMap<>(scope);
            without.put(root, FeelType.object(others));
        }
        return read(rule, scope, FeelType.ANY_VALUE).errors().isEmpty() && !read(rule, without, FeelType.ANY_VALUE).errors().isEmpty();
    }
}
