package io.github.rsweet.esdm2opencqrs.feel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import org.junit.jupiter.api.Test;

class FeelTest {

    @Test
    void parsesNullAsALiteralAndNotAsAField() {
        assertThat(Feel.parse("cancelledAt = null"))
                .isInstanceOfSatisfying(FeelNode.Binary.class, binary -> {
                    assertThat(binary.left()).isEqualTo(new FeelNode.Id("cancelledAt"));
                    assertThat(binary.right()).isEqualTo(new FeelNode.NullLiteral());
                });
    }

    @Test
    void bindsNullWithoutBlamingTheModel() {
        // `null` used to lex as a name, so this reported: unknown field "null".
        assertThat(FeelScope.errors("cancelledAt = null", java.util.Map.of("cancelledAt", "any")))
                .isEmpty();
    }

    @Test
    void foldsANegativeLiteralSoTheEmittedCodeReadsNaturally() {
        assertThat(Feel.parse("amount > -1"))
                .isInstanceOfSatisfying(FeelNode.Binary.class, binary ->
                        assertThat(binary.right()).isEqualTo(new FeelNode.Num(-1)));
    }

    @Test
    void desugarsBetweenIntoTwoComparisons() {
        assertThat(Feel.parse("qty between 1 and 10"))
                .isEqualTo(Feel.parse("qty >= 1 and qty <= 10"));
    }

    @Test
    void desugarsARangeIntoTwoComparisons() {
        assertThat(Feel.parse("qty in [1..10]"))
                .isEqualTo(Feel.parse("qty >= 1 and qty <= 10"));
    }

    @Test
    void keepsMembershipAsMembership() {
        assertThat(Feel.parse("status in [\"a\", \"b\"]")).isInstanceOf(FeelNode.In.class);
    }

    @Test
    void aQuantifierBindsItsVariableForThePredicateOnly() {
        assertThat(FeelScope.errors("every t in tags satisfies t != \"\"", java.util.Map.of("tags", "any")))
                .isEmpty();
        assertThat(FeelScope.errors("some t in tags satisfies u = 1", java.util.Map.of("tags", "any")))
                .containsExactly("unknown field \"u\"");
    }

    @Test
    void theModelLayerKeepsNestedAndElementTypes() {
        io.github.rsweet.esdm2opencqrs.model.Schema schema =
                io.github.rsweet.esdm2opencqrs.model.Schema.fromRaw(java.util.Map.of(
                        "properties",
                        java.util.Map.of(
                                "tags", java.util.Map.of("type", "array", "items", java.util.Map.of("type", "string")),
                                "customer",
                                java.util.Map.of(
                                        "type",
                                        "object",
                                        "properties",
                                        java.util.Map.of("name", java.util.Map.of("type", "string"))))));

        assertThat(schema.field("tags").element().jsonType()).isEqualTo("string");
        assertThat(schema.field("customer").property("name").jsonType()).isEqualTo("string");
    }

    @Test
    void callsCarryArgumentsAndTheirArityIsChecked() {
        assertThat(FeelScope.errors("contains(product, \"c\")", java.util.Map.of("product", "string")))
                .isEmpty();
        assertThat(FeelScope.errors("starts with(product)", java.util.Map.of("product", "string")))
                .containsExactly("starts with takes 2 arguments, got 1");
    }

    @Test
    void conditionalsParseAndBindTheirBranches() {
        String expression = "if quantity > 1 then amount * quantity >= 5000 else amount >= 99999";

        assertThat(Feel.parse(expression)).isInstanceOf(FeelNode.Conditional.class);
        assertThat(FeelScope.errors(expression, java.util.Map.of("amount", "number", "quantity", "integer")))
                .isEmpty();
        assertThatThrownBy(() -> Feel.parse("if a then b")).isInstanceOf(FeelException.class);
    }

    @Test
    void theArithmeticGateRejectsWhatTheAmendmentSaysItShould() {
        java.util.Map<String, String> types =
                java.util.Map.of("amount", "number", "quantity", "integer", "status", "string");

        assertThat(FeelScope.errors("amount * quantity >= 5000", types)).isEmpty();
        assertThat(FeelScope.errors("status * 2 > 1", types))
                .containsExactly("arithmetic on the string field \"status\"");
        assertThat(FeelScope.errors("amount / 0 > 1", types))
                .containsExactly("division by a literal zero");
    }

    @Test
    void arithmeticBindsTighterThanComparison() {
        assertThat(Feel.parse("a - b > 1"))
                .isInstanceOfSatisfying(FeelNode.Binary.class, comparison -> {
                    assertThat(comparison.operator()).isEqualTo(">");
                    assertThat(comparison.left()).isInstanceOf(FeelNode.Binary.class);
                });
    }

    @Test
    void multiplicationBindsTighterThanAddition() {
        assertThat(Feel.parse("x = 1 + 2 * 3")).isEqualTo(Feel.parse("x = 1 + (2 * 3)"));
        assertThat(Feel.parse("x = 1 + 2 * 3")).isNotEqualTo(Feel.parse("x = (1 + 2) * 3"));
    }

    @Test
    void parsesComparison() {
        assertThat(Feel.parse("paidAmount >= total"))
                .isInstanceOfSatisfying(FeelNode.Binary.class, binary -> {
                    assertThat(binary.operator()).isEqualTo(">=");
                    assertThat(binary.left()).isEqualTo(new FeelNode.Id("paidAmount"));
                    assertThat(binary.right()).isEqualTo(new FeelNode.Id("total"));
                });
    }

    @Test
    void parsesConjunctionWithPrecedenceBelowComparison() {
        assertThat(Feel.parse("a = 1 and b = 2")).isInstanceOf(FeelNode.And.class);
    }

    @Test
    void parsesMembership() {
        assertThat(Feel.parse("status in [\"open\", \"sent\"]"))
                .isInstanceOfSatisfying(FeelNode.In.class, in -> assertThat(in.list()).hasSize(2));
    }

    @Test
    void parsesNiladicFunctions() {
        assertThat(Feel.parse("validUntil >= today()"))
                .isInstanceOfSatisfying(
                        FeelNode.Binary.class, binary -> assertThat(binary.right()).isEqualTo(new FeelNode.Call("today")));
    }

    @Test
    void rejectsUnexpectedCharacters() {
        assertThatThrownBy(() -> Feel.parse("a $ b")).isInstanceOf(FeelException.class);
    }

    @Test
    void bindsIdentifiersAgainstAllowedFields() {
        assertThat(FeelScope.errors("paidAmount >= total", java.util.Map.of("paidAmount", "number", "total", "number"))).isEmpty();
        assertThat(FeelScope.errors("paidAmount >= total", java.util.Map.of("paidAmount", "number"))).containsExactly("unknown field \"total\"");
    }
}
