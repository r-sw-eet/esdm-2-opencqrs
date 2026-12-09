package io.github.rsweet.esdm2opencqrs.plan;

import io.github.rsweet.esdm2opencqrs.feel.FeelType;
import io.github.rsweet.esdm2opencqrs.model.Aggregate;
import io.github.rsweet.esdm2opencqrs.model.BoundedContext;
import io.github.rsweet.esdm2opencqrs.model.Command;
import io.github.rsweet.esdm2opencqrs.model.Event;
import io.github.rsweet.esdm2opencqrs.model.Feature;
import io.github.rsweet.esdm2opencqrs.model.Field;
import io.github.rsweet.esdm2opencqrs.model.Findings;
import io.github.rsweet.esdm2opencqrs.model.Lifecycle;
import io.github.rsweet.esdm2opencqrs.model.Model;
import io.github.rsweet.esdm2opencqrs.model.Query;
import io.github.rsweet.esdm2opencqrs.model.ReadModel;
import io.github.rsweet.esdm2opencqrs.model.Wiring;
import java.util.ArrayList;
import java.util.List;

/** Every gate of the proposals over a resolved model. All of them run, so the author sees every finding at once. */
public final class Gates {

    private Gates() {}

    public static Findings findings(Model model, Wiring wiring) {
        Findings all = new Findings().add(model.findings());
        for (Aggregate aggregate : model.aggregates()) {
            all.add(StateMachineRules.findings(aggregate)).add(AggregateRules.findings(aggregate)).add(ValueRules.findings(aggregate));
        }
        all.add(Allowances.findings(model));
        scenarios(model, all);
        model.policies().forEach(policy -> PolicyPlan.of(policy, model, all));
        model.processManagers().forEach(manager -> PmPlan.of(manager, model, all));
        model.boundaries().forEach(boundary -> BoundaryPlan.of(boundary, model, all));
        all.add(BoundaryPlan.boundCommands(model));
        for (BoundedContext context : model.boundedContexts()) {
            for (ReadModel readModel : context.readModels()) {
                SearchPlan.of(readModel, all);
                projections(model, readModel, all);
            }
            for (Query query : context.queries()) {
                ReadModel readModel = context.readModel(query.readModel());
                if (readModel == null) {
                    all.error("core: query \"" + query.name() + "\": the read model \"" + query.readModel() + "\" does not exist in \"" + context.name() + "\"");
                } else {
                    QueryPlan.of(query, readModel, all);
                }
            }
        }
        WiringPlan.of(model, wiring, all);
        return all.distinct();
    }

    /** A projection of an event that does not exist would leave its rows as they are, and nobody would know why. */
    private static void projections(Model model, ReadModel readModel, Findings findings) {
        String at = "core: read model \"" + readModel.name() + "\": ";
        List<Event> events = new ArrayList<>();
        for (ReadModel.Projection projection : readModel.projections()) {
            Event event = model.event(projection.boundedContext(), projection.aggregate(), projection.event());
            if (event == null) {
                findings.error(at + "the projected event \"" + projection.event() + "\" does not exist in \"" + projection.boundedContext() + "\"");
            } else {
                events.add(event);
            }
        }
        String key = readModel.key();
        Event anchor = events.stream().filter(event -> event.lifecycle() == Lifecycle.CREATE).findFirst().or(() -> events.stream().findFirst()).orElse(null);
        for (Event event : events) {
            for (Field field : event.data().fields()) {
                Field column = readModel.columns().field(field.name());
                String other = column == null ? null : FeelType.mismatch(field, column);
                if (other != null) {
                    findings.error(at + "\"" + field.name() + "\" of \"" + event.name() + "\" " + other + ", as the column of this name is");
                }
            }
            // Rows that the anchor keys by a field of its own are out of reach for an event without that field.
            if (!event.data().has(key) && (model.aggregate(event.boundedContext(), event.aggregate()).free() || anchor.data().has(key))) {
                findings.error(at + "\"" + event.name() + "\" has no \"" + key + "\", so it finds no row");
            }
        }
    }

    /** A command emits exactly the events it publishes; a further event is a cascade, which belongs in a policy. */
    private static void scenarios(Model model, Findings findings) {
        for (Feature feature : model.features()) {
            Aggregate aggregate = model.aggregate(feature.boundedContext(), feature.aggregate());
            for (Feature.Scenario scenario : feature.scenarios()) {
                String at = "core: feature \"" + feature.name() + "\": scenario \"" + scenario.name() + "\": ";
                Command command = aggregate == null ? null : aggregate.command(scenario.commandName());
                if (command == null) {
                    findings.error(at + "the command \"" + scenario.commandName() + "\" does not exist");
                } else if (!scenario.isRejection()) {
                    scenario.thenEvents().stream().map(Feature.EventExample::event).filter(event -> !command.publishes().contains(event)).forEach(event ->
                            findings.error(at + "\"" + command.name() + "\" does not publish \"" + event + "\"; a further event belongs in a policy"));
                }
            }
        }
    }
}
