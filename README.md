# esdm-2-opencqrs

The **Java codegen** of the ESDM toolchain: it consumes an [ESDM](https://www.esdm.io/) model
(Event-Sourced Domain Modeling - YAML documents describing an event-sourced domain) and emits a
**real, runnable Spring Boot application** built on
[OpenCQRS](https://github.com/open-cqrs/opencqrs), with
[EventSourcingDB](https://www.eventsourcingdb.io/) as the event store and
[MongoDB](https://www.mongodb.com/) for read models.

> Draw the business process. The ESDM toolchain makes it run.

It is the sibling of `esdm-2-nimbus` (TypeScript -> Nimbus), `esdm-2-symfony`
(PHP -> Symfony + patchlevel/event-sourcing) and `esdm-2-python` (Python -> Django): **same model
in, an equivalent event-sourced app out**, in a different stack. All four serve the same HTTP
surface and write the same event envelope, so their apps are behaviorally conformant and can share
a store.

## The ESDM generator family

Version: v0.3.1 (blueprint 0.3: hash chain with `ops verify`, no lock or carrier held while a step waits, one test catalog for the family)

Implements blueprint 0.3 ([esdm-extensions/blueprint](https://github.com/r-sw-eet/esdm-extensions/blob/main/blueprint/BLUEPRINT.md)).

| Component  | Stack             | Repository                                                     |
|------------|-------------------|----------------------------------------------------------------|
| `symfony`  | PHP/Symfony 7     | [esdm-2-symfony](https://github.com/r-sw-eet/esdm-2-symfony)   |
| `nimbus`   | TypeScript/NestJS | [esdm-2-nimbus](https://github.com/r-sw-eet/esdm-2-nimbus)     |
| `python`   | Python/Django     | [esdm-2-python](https://github.com/r-sw-eet/esdm-2-python)     |
| `rust`     | Rust              | [esdm-2-rust](https://github.com/r-sw-eet/esdm-2-rust)         |
| `opencqrs` | Java/Spring       | [esdm-2-opencqrs](https://github.com/r-sw-eet/esdm-2-opencqrs) |
| Spec       | ESDM extensions   | [esdm-extensions](https://github.com/r-sw-eet/esdm-extensions) |
| Benchmarks | —                 | esdm-bench                                                     |

## Status

**Working.** The generator emits, compiles and boots real apps: all five example models generate,
their emitted given-when-then tests run green, and the `todo` scenario passes **C4 cross-generator
conformance** against the golden answers recorded by the Symfony oracle - with no unregistered
divergences. See [SCOPE.md](SCOPE.md) for the design, the ESDM -> OpenCQRS mapping and the
answered spikes.

Authoring from BPMN (proposal 2001) is [bpmn-2-esdm](https://github.com/r-sw-eet/bpmn-2-esdm), a
separate tool: draw the process, and it writes the ESDM this generator reads. The mapping is
stack-agnostic, so one tool serves the whole family and no generator carries its own copy. The
emitted app serves the diagram back at `/_dev/bpmn` for the domain console.

## Target

| Target                     | Slug                | Event store                     | Read models    | Status                          |
|----------------------------|---------------------|---------------------------------|----------------|---------------------------------|
| `opencqrs-eventsourcingdb` | `opencqrs-esdb`     | EventSourcingDB (OpenCQRS 2.0)  | MongoDB `rm_*` | conformant                      |
| `opencqrs-postgres`        | `opencqrs-postgres` | PostgreSQL (`eventstore` table) | MongoDB `rm_*` | prototype, needs an upstream PR |

Both targets emit the same app; only the event store differs. The framework reaches its store through
three methods (`read`, `observe`, `write`), so a PostgreSQL store is a plug-in - once OpenCQRS exposes
that seam. Today it names the concrete `EsdbClient`, so the Postgres target builds against a locally
patched OpenCQRS. [SCOPE.md](SCOPE.md) section 10 has the analysis and the proposed three-file change.

Because a Postgres store keeps a real per-subject `playhead`, that target matches the C4 golden
observations **exactly, with zero registered divergences** - EventSourcingDB-backed targets across
the whole family have to mask that field.

### Concurrency and failures

Both targets follow the family runtime contract (Generator Proposal 1002) and the module map of
Generator Proposal 1001: every app carries a `modules.json` that names where each module lives, and
`esdm-extensions/conformance/modules.py` checks it.

- **One image, two roles.** `APP_ROLE=api` serves HTTP only (commands, queries, `/health`,
  `/_dev`); `APP_ROLE=worker` runs every subscription (projections, policies, process managers,
  outbound handlers) and serves nothing; `all` does both, for local debugging only. The compose file
  runs `eventstore`, `readstore`, `api` and `worker`, each `restart: unless-stopped`. The two share
  nothing in memory: subscription states, attempt counts, halts and cursors live in the MongoDB
  collection `subscriptions`, so the api reports what the worker does. At boot each role probes its
  stores with a real authenticated call and exits with 78 on a configuration error (a token or
  password the store refuses, a missing database or right, a setting with no meaning); a
  store that is merely not up yet is waited for, and a step that fails three times for another reason
  ends the process with exit 1. The worker's healthcheck is `ops status --alive`.
- **A stop ends within 15 s, exit 0.** On SIGTERM the api answers the requests it has and the worker
  finishes its events and saves its cursors (8 s each at most), then the stores are closed. A store that
  does not answer, or a boot that still waits for one, does not hold it up (`support/Stop`).
- **A worker that stands still is noticed.** It marks itself every 5 s in its container and every 10 s in
  the collection `heartbeats`; after 60 s without a mark `/health` says `worker: DEGRADED`. A process
  whose threads get no turn for 30 s ends itself.
- **Safe to deploy by default.** `compose.yaml` has no secret and publishes the api only; the known local
  secret, the ports of the stores and the domain console (`DEV_CONSOLE=true`) are in
  `compose.override.yaml`, which `docker compose up` adds by itself. The README of the app has the steps.
- **Bodies have limits.** At most 1 MiB, strict UTF-8, JSON without a byte order mark or an encoding; a
  larger one answers 413 `BODY_TOO_LARGE`, and so does an event the event store refuses for its size.
- **Outbound calls name nothing they should not.** A call without its key or address is not sent, a
  redirect is not followed, an error says `<system>.<capability> <METHOD> <path>: <one word>`, and the log
  holds the status only. Answers 429, 502, 503 and 504 are waited out like no answer.
- **A lost race re-decides.** OpenCQRS appends on the version it read (`SubjectIsOnEventId`). A
  command that loses that race is read and decided again, at most 3 times with a jittered pause
  (`support/Write`), then answers `409 CONCURRENCY_CONFLICT` ("`<command> lost 3 concurrent
  writes`"). A write checked by a 0007 boundary answers `409 CONCURRENT_WRITE` ("`<command> lost 3
  concurrent writes on <boundary>`") instead. The command is built once, so a minted id stays the
  same across attempts. EventSourcingDB answers a refused write with 200 and an `error` item: its code is
  read, only `precondition-violated` is a lost race, and an append refused for its data
  answers the fixed `500 INTERNAL_SERVER_ERROR` body and counts as a failure in a subscription, never as a retry.
- **A create on a subject with events** answers `409 SUBJECT_NOT_PRISTINE` ("Subject /<root>/<id>
  already has events"). A create that lost the pristine race decides again and gets the same answer,
  so of N concurrent same-id creates one succeeds and every other one gets this body. A missing or
  unaddressable caller-assigned id answers `400 INVALID_INPUT` (`INVALID_ID`) before the store is hit.
- **Boundaries hold across processes.** A 0007 check reads each touched instance from the store,
  judges its invariants with the new events, and appends with a guard the store itself judges: on
  EventSourcingDB an EventQL precondition (no event of the instance after the one read), on
  PostgreSQL the same condition checked inside the append under advisory lock 4711. A guard that
  fails is a lost race and re-decides.
- **PostgreSQL appends are group-committed.** Appends wait in one queue per process; a drain takes
  up to 32 of them (`APPEND_BATCH`) into one transaction and one call of
  `eventstore_append_batch(jsonb)`, each in its own subtransaction, so a refused one leaves the
  others in. One batch is in flight at a time. The whole append, lock wait included, gets 20 s
  (`WRITE_DEADLINE_MS`, also for the schema statements); past it the command answers `503
  STORE_UNAVAILABLE`. The server ends a transaction that idles for 5 s
  (`idle_in_transaction_session_timeout`, SQLSTATE 25P03, transient), so a frozen process cannot
  keep the append lock.
- **PostgreSQL rows form a hash chain.** A trigger gives every row the hash of its content and of
  the row before it, under the same lock as the append. Both roles bring the schema up to this
  release at boot; a complete one is only read. Rows of a release before the chain stay as they are
  and `ops verify` counts them.
- **No monitors.** The emitted code uses `ReentrantLock` and never `synchronized` or `Object.wait`: on
  JDK 21 a virtual thread that waits inside a monitor keeps its carrier thread, and with two CPUs two
  such waits stop every other virtual thread. The append drain runs on platform threads.
- **Subscriptions halt, never skip.** Each subscription is a runner of its own (`support/Subscription`)
  that reads the store after its cursor. An event of a type none of its handlers takes is passed
  over; an event of a handled type is decoded, keyed and handled under one rule (`support/Failure`):
  a transient failure (a lost race, a store out of reach, an error the store itself calls passing;
  the full list is the shared vector `classify`) is retried with a backoff from 500 ms doubling to 30 s and never counts;
  any other failure is counted in the store before the pause, and the third halts the subscription
  on that event, its cursor before it, while the others go on. A restart keeps both the count and
  the halt. A failed read of the feed follows the same rule against the cursor (shown as `retrying`
  with `event {id: <cursor>, type: "read-after"}`); the store ending the stream (EventSourcingDB
  shutting down, a restart) is transient and the feed reconnects from its cursor. A subscription
  that has been retrying for more than 5 minutes is reported degraded. An event that got no
  answer for 30 s is shown as `retrying` too (`no progress for 30 s`), until it passes.
- **Repairs go through `ops`.** In the worker image: `ops status` (exit 0 when nothing is halted or
  degraded, else 1), `ops status --alive`, `ops retry <subscription>`, `ops skip <subscription>
  <eventId>` (passes over exactly the event it halted on, once), `ops retry-instance <pm>
  <instance>` and `ops skip-instance <pm> <instance> <commandId>`, on PostgreSQL also `ops verify`,
  which computes the hash chain again (exit 1 when a row was changed, added or removed). Each prints one JSON document
  in the 1001 M16 shape (`ops status` the /health lists plus every subscription, `ops retry`
  `{retried, event}`, errors `{error, message}`); exit 1 not halted or another event, 2 unknown
  id, 3 store error, 64 wrong arguments.
- **No writer stores an event its reader refuses.** Every written payload is checked against the
  same event schema the subscriptions decode with; a mismatch answers 400 `SCHEMA_MISMATCH`.
- **A lost race is not a refusal.** A command a policy or a process manager sends has three
  answers. A lost race (or an outage) is transient and retried. A refusal by the domain (an illegal
  transition, a guard, a boundary invariant) is final after one send: the reaction is done and the
  refusal is logged with the command id; a target subject the store calls malformed is answered like an unknown id, so it is a domain refusal too. A refusal of the command itself (an id no store
  addresses, a payload the store's schema refuses, any other 4xx) counts as an attempt: it is sent
  exactly 3 times, then the subscription or the instance halts naming the command.
- **A process manager halts one instance, durably.** The commands of one instance are sent strictly
  in order. A transient failure is retried and never counts; any other failure of a reaction or of
  the command at the head of the outbox is counted on the instance record (created by the first
  failure when the instance has none yet), and the third halts that instance with `{command, error,
  attempts, since}`. Its later events wait in the durable inbox `pm_<manager>_inbox` and the
  instance is marked `parked`; `ops retry-instance` clears the halt, and the poll sends what the
  outbox owes, then applies the inbox in order. The instance record has the family shape: `state,
  position, retired, retiredAt, timers {<name>: {armingId, due}}, nextDue, outbox [{id, command,
  type, data}], halted`; a failing event or timer step counts in `stepFailures` beside
  `failingStep` (`event:<id>` or `timer:<name>:<armingId>`, another step starts at one), a failing
  outbox head in `failures`.
- **Outbound handlers follow the same rule.** A failed call counts like any failure and halts the
  handler's subscription at 3. Every call carries its causation (`handler_<h>_1:<event id>:<index>`)
  as `Idempotency-Key`, so a call repeated after a crash is one the receiver can drop.
- **A reaction takes effect once.** The feed is at least once, so every command a policy or a
  process manager sends carries a causation id as metadata (`policy_<p>_1:<event id>:<index>`, or
  the process manager's command id), which OpenCQRS writes into the command's own events
  (`nimbusMeta.causation`). Before a send the target subject's events are read: one that carries the
  causation means the command took effect before, and it is not sent again. An aggregate id a
  reaction mints is the UUID version 5 of that causation id; an id a create mints with no cause is a
  UUID version 7 (time ordered). A caller-assigned id holds only `[A-Za-z0-9_-]`, the subject
  alphabet EventSourcingDB accepts; another one answers 400 `INVALID_ID` before the store is asked.
- **Process instance position.** An instance that applied no event has `position` -1, below every
  store position (EventSourcingDB numbers its first event 0); `halted: false` is a live instance.
  Records of an older release that stored 0 for "none yet" are rewritten once at boot.
- **Telemetry.** With `OTEL_EXPORTER_OTLP_ENDPOINT` set, the app exports over OTLP/HTTP (metrics
  every 10 s, `service.name` from `OTEL_SERVICE_NAME` or the app name): one `HTTP <METHOD> <path>`
  span per request, one `router.route` span per routed command or query (a command's input is
  checked inside it, so a refused 400 counts as a routing error), one `eventsourcingdb.writeEvents`
  or `postgresql.writeEvents` span per append, and the metrics `router_messages_routed_total`,
  `router_routing_duration_seconds`, `<store>_operation_total`,
  `<store>_operation_duration_seconds` and `<store>_event_size_bytes`. A body that is not JSON
  answers 400 `INVALID_BODY` before the router.
- **Health.** `GET /health` reports `status.httpApi`, `status.eventStore`, `status.readStore`,
  `status.subscriptions` (`OK | HALTED | DEGRADED`), `status.processes` (`OK | HALTED`) and
  `status.worker` (`OK | DEGRADED`), with
  `haltedSubscriptions` (`{id, event: {id, type}, error, attempts, since}`), `haltedProcesses`
  (`{id: "pm_<m>_1", instance, command, error, attempts, since}`) and `degraded` (`{id, since,
  error}`); `GET /health/subscriptions` lists every subscription. All of it is read from the store.
  `GET /health/ready` answers 200 once the app takes traffic and 503 before.
- **Names.** Subscriptions are `<read_model>_1` (from the start of the stream), `policy_<p>_1`,
  `pm_<m>_1` and `handler_<h>_1` (from the moment they are created); the cursor of an id used before
  these names carries over once. Rows live in `rm_<read_model>`, process instances in `pm_<m>`,
  webhook answers in `inbound_calls`.
- **Keyed subscriptions (1002 section 9).** Projections (by row), policies (by the subject their
  command acts on), process-manager feeds (by instance) and outbound handlers (by subject) hand each
  event to one of 16 lanes of its key, so one key's events apply in stream order while other keys go
  on. At most 1024 events are in flight. The cursor moves only over the gap-free prefix of handled
  events, is saved at most every 100 ms and when the feed stops; a halt on a lane stops the feed. A
  restart may run handled events after the saved cursor again: projections only upsert or delete, a
  process manager skips what its position has seen, and a policy finds its command's causation in
  the target stream and sends nothing.
- **A process manager fires on time.** Its clock wakes at the earliest `nextDue` it knows of and looks
  at the store every 250 ms for what another process, a failed write or an ops repair left there. At
  most 8 commands are under way at once; one that hangs holds up its own instance only.
- **Every service comes back after it exits, on the data it had.** Every store keeps its data in a
  named volume, EventSourcingDB included (`--data-directory=/var/lib/esdb` on `esdb-data`), so a
  cursor in MongoDB never points past the events the store still has. EventSourcingDB refuses a kept
  data directory with an API token shorter than 32 characters, hence the long local default in
  `.env.example`. Every healthcheck probes every 30 s (5 s timeout, 3 retries) and every 1 s during
  the 120 s start period.
- **EventSourcingDB is called on its v2 API only**, so the store is 1.3.0 or newer, and a proxy in front of it
  lets the HTTP method `QUERY` through. The client of OpenCQRS 2.0.0 knows v1 only: the app gives it an HTTP
  client and a `Marshaller` of its own (`support/Store`), which move its two calls to v2 and refuse any other.
- **PostgreSQL feeds wake on append.** Every append notifies channel `eventstore` when it commits,
  so feeds in every process wake at once; a feed reads at most 100 events per query.
- **Lists page in the store.** Every row keeps sort copies of the columns its lists sort on
  (`_sort`, the 0008 sort copy for text); a list without words or distance whose applied
  constraints all have an exact store form is filtered, sorted, paged and counted by MongoDB. Its rows
  come one by one, so a page may be larger than one document of MongoDB.
- **Searches read slim candidates.** Every other list reads its candidates with only the key, the
  constraint, facet and sort columns and the position, plus the stored word arrays cut in MongoDB to
  the words a query word can earn points on; it scores those, computes each text sort copy once per
  row, and reads only the page's rows whole. A row that is gone by then, or whose whole form no
  longer passes the filter or the words, leaves the page; total and facets stay as scored. A facet
  counts only string values (and the strings in a list); any other value is ignored.
- **The vocabulary of a search index is the words its rows hold now.** A search reads its words from
  `<collection>_vocabulary` (one document per word), cached per process behind a version document
  that moves with every change of the word set. Every row write goes through `support/Vocabulary`:
  it reads the row's stored words, writes the row, reads them back (so a replay the row refused
  changes nothing), adds the words gained and drops each word given up once no row holds it, checked
  on the rows' own word fields. A drop marks the word and deletes it only while the mark is still
  there; a row that takes the word in between clears the mark. A failed attempt settles all the row's
  words again on its retry, and each role makes the vocabulary equal to the rows at start, before the
  projections write.

## Stack

The generator runs on Java; the **emitted** apps run on this stack:

| Layer                | Technology                                                                                                                     |
|----------------------|--------------------------------------------------------------------------------------------------------------------------------|
| Model / input format | [ESDM](https://www.esdm.io/) + [esdm-extensions](https://github.com/r-sw-eet/esdm-extensions) proposals 0001-0010, 1001-1003 |
| Generator runtime    | Java 21 - Gradle - SnakeYAML - picocli                                                                                         |
| Generated app        | [Spring Boot](https://spring.io/projects/spring-boot) - [OpenCQRS](https://docs.opencqrs.com/) - Maven                         |
| Event store          | [EventSourcingDB](https://www.eventsourcingdb.io/)                                                                             |
| Read side            | [MongoDB](https://www.mongodb.com/) projections + query API                                                                    |

## Getting started

Requires JDK 21 and Docker.

```sh
./gradlew run --args="targets"                          # what this repo can emit
./gradlew run --args="generate examples/todo"           # ESDM model in, app out
cd examples/todo/generated/opencqrs-esdb && docker compose up --build
```

`bin/esdmgen <args>` is the same CLI without the `--args=` quoting, for tools that append their own
arguments (it builds the start script on first use). That is how
[esdm-studio](https://github.com/r-sw-eet/esdm-studio) drives this generator, through the two
commands every sibling codegen exposes: `bin/esdmgen targets --json` and
`bin/esdmgen generate <app-dir>`.

The app serves the domain routes on `http://localhost:8080` plus, with `DEV_CONSOLE=true`, the 1003 console contract at
`/_dev/catalog`, `/_dev/bpmn` and `/_dev/events` - point [esdm-vue-reader](https://github.com/r-sw-eet/esdm-vue-reader)
at it to drive the domain from a browser.

`generate` runs `esdm lint` first and refuses to emit from an invalid model; `scripts/fetch-esdm.sh`
pulls the pinned binary into `tools/`, or pass `--skip-lint`. After it the gates of the proposals run, also
with `--skip-lint`: every finding is printed as `error <code>: <document>: <text>` or `warning <code>: ...`, and one error
writes nothing. `--strict` (or `lint.strict` in `esdmgen.yaml`) makes every warning an error. The wiring of the external systems
is read from `external-systems/` in or beside the model folder, or from `--wiring <dir>`. The written files are listed in
`.generated-files` of the output folder; the next run removes those it does not write any more.

## Checks

Each test of the shared catalog (`esdm-extensions/blueprint/tests.md`) has a line
`// blueprint-test: <ID>` above its Java test; the shared vectors are read from
`esdm-extensions/blueprint/vectors/`. A test run starts its own event store and read store
containers and removes them at its end.

```sh
./gradlew test                    # the core tier, some against real stores (needs Docker and ../esdm-extensions)
./gradlew test -Pfull             # both tiers: also the long searches and the whole combination vectors
./gradlew test --tests '*CommandTest.<method>'   # one test
scripts/examples.sh               # every example: generate, compile, run its emitted tests
scripts/conformance.sh todo       # C4 against ../esdm-extensions/conformance
scripts/conformance-full.sh       # both conformance levels: C4, then level 2
```

`scripts/conformance-full.sh [app ...]` (default todo, directory, search, library, external-systems) is the one entry
point for both conformance levels: C4 (`scripts/conformance.sh`, ports 1814x) per app, then level 2, the load
conformance of the sibling `../esdm-bench` (`esdm-bench conform --target <t>`, ports 18170/18179) on
both targets: concurrent writers, search narrowing, read-model indexes, odd inputs. Every target
must pass both. Exit code 0 on a pass, 1 on a failed check. `L2_ONLY=1` skips C4.

A C4 run of a scenario that has no golden file fails: nothing was compared. It still writes what it
observed to `build/c4/<app>.<target>.observations.json`, for a check by hand against the spec.

## License

[MIT](LICENSE) © 2026 Ralf Süss
