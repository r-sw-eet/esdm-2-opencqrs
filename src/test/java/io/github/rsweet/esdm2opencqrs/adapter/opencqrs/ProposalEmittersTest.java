package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.rsweet.esdm2opencqrs.feel.ContextLiteral;
import io.github.rsweet.esdm2opencqrs.feel.FeelException;
import io.github.rsweet.esdm2opencqrs.feel.FeelNode;
import io.github.rsweet.esdm2opencqrs.model.DocumentLoader;
import io.github.rsweet.esdm2opencqrs.model.Model;
import io.github.rsweet.esdm2opencqrs.model.ModelFactory;
import io.github.rsweet.esdm2opencqrs.model.Wiring;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The emitters of proposals 0006, 0007 and 0010, run on the example models. */
class ProposalEmittersTest {

    private static Map<String, String> generate(String example, Map<String, Object> options) {
        Model model = ModelFactory.create(DocumentLoader.loadDirectory(Path.of("examples", example, "model")));
        Map<String, Object> all = new LinkedHashMap<>(options);
        all.putIfAbsent("basePackage", "app." + example.replace("-", ""));
        return new OpenCqrsAdapter().generate(model, all).files();
    }

    private static String main(Map<String, String> files, String path) {
        String file = files.get("src/main/java/" + path);
        assertThat(file).as(path).isNotNull();
        return file;
    }

    // ---- 0007 -----------------------------------------------------------------------------

    /** Catches a controller that checks without the lock: two racing sign-ups could both pass. */
    @Test
    void checkedCommandsAreDispatchedUnderTheBoundaryLockAndCheckedBeforePublishing() {
        Map<String, String> files = generate("users", Map.of());
        assertThat(main(files, "app/users/write/identity/user/UserController.java"))
                .contains("id = commands.runRegisterUser(toSend, meta);");
        assertThat(main(files, "app/users/write/identity/user/UserCommands.java"))
                .contains("Write.mutateChecked(\"register-user\", \"one-user-per-email\", () -> commandRouter.send(toSend, meta));");
        String handlers = main(files, "app/users/write/identity/user/UserHandlers.java");
        assertThat(handlers.indexOf("Boundaries.check(\"register-user\""))
                .isPositive()
                .isLessThan(handlers.indexOf("publisher.publish(registeredEvent, metaData, guards);"));
        assertThat(main(files, "app/users/config/BoundaryExceptionHandler.java"))
                .contains("HttpStatus.CONFLICT")
                .contains("\"INVARIANT_VIOLATION\"");
    }

    /** Catches a boundary leaking into a model without one (the todo app must stay unchanged). */
    @Test
    void aModelWithoutBoundariesGetsNoCheck() {
        Map<String, String> files = generate("todo", Map.of("basePackage", "app.todo"));
        assertThat(files.keySet()).noneMatch(path -> path.contains("Boundar"));
        assertThat(String.join("\n", files.values())).doesNotContain("Boundaries.locked");
    }

    // ---- 0006 -----------------------------------------------------------------------------

    /** Catches a context parser that splits on the comma inside the nested emit or drops quoted keys. */
    @Test
    void aReactionRuleIsANestedContextLiteral() {
        Map<String, Object> rule = ContextLiteral.parse(
                "{ set: { outcome: \"expired\", paid: false }, emit: { \"move-to-free-plan\": { id: state.id } } }");
        assertThat(rule).containsOnlyKeys("set", "emit");
        assertThat(List.<Object>copyOf(((Map<?, ?>) rule.get("set")).keySet())).containsExactly("outcome", "paid");
        Map<?, ?> emit = (Map<?, ?>) rule.get("emit");
        assertThat(List.<Object>copyOf(emit.keySet())).containsExactly("move-to-free-plan");
        assertThat(((Map<?, ?>) emit.get("move-to-free-plan")).get("id")).isInstanceOf(FeelNode.class);
        assertThatThrownBy(() -> ContextLiteral.parse("{ set: {}, set: {} }")).isInstanceOf(FeelException.class);
    }

    /**
     * Catches a FEEL parser that rejects a context literal inside {@code if ... then ... else} (the
     * library model failed to generate) and an emit that sends a command when its branch is null.
     */
    @Test
    void aConditionalEmitSendsTheContextOnlyWhenItsBranchIsTaken() throws Exception {
        Map<String, Object> rule = ContextLiteral.parse("{ set: { returned: true }, emit: {"
                + " \"hold-copy\": if state.heldFor != null then { id: state.copyId, heldFor: state.heldFor } else null } }");
        Object holdCopy = ((Map<?, ?>) rule.get("emit")).get("hold-copy");
        assertThat(holdCopy).isInstanceOf(FeelNode.Conditional.class);
        String expression = new FeelDyn("app.probe", root -> root.equals("state") ? "(Object) state" : null)
                .value((FeelNode) holdCopy);
        String dyn = main(generate("users", Map.of("basePackage", "app.probe")), "app/probe/support/Dyn.java");
        InMemoryJava app = InMemoryJava.compile(Map.of(
                "app.probe.support.Dyn", dyn,
                "app.probe.Probe", "package app.probe;\npublic final class Probe {\n"
                        + "    public static Object run(java.util.Map<String, Object> state) {\n        return "
                        + expression + ";\n    }\n}\n"));
        Map<String, Object> held = new LinkedHashMap<>();
        held.put("copyId", "c1");
        held.put("heldFor", "r2");
        assertThat(app.call("app.probe.Probe", "run", held)).isEqualTo(Map.of("id", "c1", "heldFor", "r2"));
        Map<String, Object> free = new LinkedHashMap<>();
        free.put("copyId", "c1");
        free.put("heldFor", null);
        assertThat(app.call("app.probe.Probe", "run", free)).isNull();
    }

    /**
     * Catches a manager that fires a stale timer (no arming id), re-applies a redelivered event
     * (no position), keeps timers after retiring, or sends before the state is stored.
     */
    @Test
    void theProcessManagerIsIdempotentAndCommitsBeforeItSends() {
        String pm = main(generate("trials", Map.of()), "app/trials/processes/TrialExpiryProcessManager.java");
        assertThat(pm)
                .contains("implements Subscription.Definition")
                .contains("if (instance != null && position <= ((Number) instance.get(\"position\")).longValue()) {")
                .contains("!armingId.equals(String.valueOf(timer.get(\"armingId\")))")
                // 0006 section 6: a command's id ends in its trigger, the event's position or the timer's arming id.
                .contains("commit(instance, stamped(commands, key, armingId), position, timerName, armingId)")
                .contains("commit(instance, stamped(commands, key, String.valueOf(position)), position, null, null)")
                .contains("return MANAGER + \":\" + key + \":\" + trigger + \":\" + index;")
                .contains("if (retired) {\n            timers.clear();")
                .contains("arm(timers, \"trial-end\", at.atZone(java.time.ZoneOffset.UTC).plus(3, java.time.temporal.ChronoUnit.SECONDS)");
        // Blueprint R6-1: the step lands in one guarded update that only appends its commands, then they are sent.
        assertThat(pm).contains("update.push(\"outbox\").each(commands.toArray());")
                .doesNotContain("update.set(\"outbox\"")
                .contains("        dispatchIfOwed(key, instance, commands);")
                .contains("onEvent(fed.trigger(), fed.starts(), fed.event(), raw.position(), raw.time());");
    }

    /** Catches a moved account keeping its old plan: the event carries the plan, the projection must take it. */
    @Test
    void aMoveProjectsThePlanTheEventCarries() {
        String projector = main(generate("trials", Map.of()), "app/trials/read/billing/accounts/AccountsProjector.java");
        assertThat(projector).contains("void onMovedToFreePlan(MovedToFreePlanEvent event) {")
                .contains(".ifPresent(row -> rows.upsert(new AccountsRow(row.id(), event.plan())));")
                .doesNotContain("new AccountsRow(row.id(), row.plan())");
    }

    /** Catches a command that leaves a defaulted field null when the caller omits it (the process manager sends only the id). */
    @Test
    void anOmittedCommandFieldTakesItsSchemaDefault() {
        String command = main(generate("trials", Map.of()), "app/trials/write/billing/account/commands/MoveToFreePlanCommand.java");
        assertThat(command).contains("plan = plan == null ? \"free\" : plan;");
    }

    // ---- 0010 -----------------------------------------------------------------------------

    private static Map<String, String> externalSystems() {
        return generate("external-systems",
                Map.of("wiring", Wiring.load(Path.of("examples/external-systems/external-systems"))));
    }

    /** Catches a route that dispatches before the token check, or answers 200 to a bad token. */
    @Test
    void theWebhookChecksTheTokenBeforeAnythingElse() {
        String route = main(externalSystems(), "app/externalsystems/external/WebhookController.java");
        int check = route.indexOf("External.signatureOk(\"hmac\", \"PSP_WEBHOOK_SECRET\", token, bytes)");
        assertThat(check).isPositive();
        assertThat(check).isLessThan(route.indexOf("new SettlePaymentCommand("));
        assertThat(route).contains("ResponseEntity.status(401)")
                .contains("@RequestHeader(name = \"X-Signature\"")
                .contains("Dyn.get((Object) body, \"paymentId\")")
                .contains("External.fingerprint(\"/hooks/psp/payment-settled\", bytes)");
    }

    /** Catches a postbox call that lost its base URL, auth header or literal body value. */
    @Test
    void outboundCallsCarryTheWiredUrlAuthBodyAndRetry() {
        String calls = main(externalSystems(), "app/externalsystems/external/ExternalCalls.java");
        assertThat(calls)
                .contains("External.baseUrl(\"POSTBOX_BASE_URL\", \"https://api.postbox.com/v3\") + \"/smtp/email\"")
                .contains("new External.Auth(\"header\", \"POSTBOX_API_KEY\", \"api-key\"), 1, 0L)")
                .contains("body.put(\"templateId\", app.externalsystems.support.Dyn.asLong((Object) 12L));")
                .contains("External.baseUrl(\"PSP_BASE_URL\", \"\") + \"/charges\"")
                .contains("3, 2000L)");
        String handler = main(externalSystems(), "app/externalsystems/external/SendWelcomeMailHandler.java");
        assertThat(handler).contains("key -> ExternalCalls.postboxSendTransactionalTemplate(data, Map.of(), key)")
                .contains("External.runEffects(\"send-welcome-mail\", ID, eventId, effects);");
    }

    /** Catches the app booting without the wiring's env vars, so the base URL could never be pointed anywhere. */
    @Test
    void theComposeFilePassesTheWiringEnvThrough() {
        assertThat(externalSystems().get("compose.yaml"))
                .contains("      POSTBOX_BASE_URL: \"${POSTBOX_BASE_URL:-}\"")
                .contains("      PSP_WEBHOOK_SECRET: \"${PSP_WEBHOOK_SECRET:-}\"");
    }

    /** Catches a wiring file for an inbound-only capability being accepted (0010 E2). */
    @Test
    void aCallForAnUnknownCapabilityIsRefused() {
        Model model = ModelFactory.create(DocumentLoader.loadDirectory(Path.of("examples/external-systems/model")));
        Wiring wrong = new Wiring(
                Map.of("postbox", new Wiring.Outbound("postbox", "https://x", "none", null, null,
                        Map.of("send-sms", new Wiring.Call("send-sms", "POST", "/sms", List.of(), 1, 0)))),
                Map.of(),
                List.of());
        assertThatThrownBy(() -> ExternalEmitter.validate(model, wrong))
                .hasMessageContaining("send-sms is no capability of postbox");
    }
}
