# todo

Generated from the `todo` ESDM model by **esdm-2-opencqrs**. Do not hand-edit:
change the model and regenerate.

Spring Boot + [OpenCQRS](https://docs.opencqrs.com/) on
[EventSourcingDB](https://www.eventsourcingdb.io/), with MongoDB read models.

## Run

```sh
docker compose up --build
```

The API listens on `http://localhost:8080`.

## Deploy

`docker compose up` is for local work: it also reads `compose.override.yaml`, which has a known `ESDB_API_TOKEN`,
opens the ports of both stores on 127.0.0.1 and switches the domain console on. To deploy, name the one file:

```sh
export ESDB_API_TOKEN=...   # at least 32 characters, no spaces; or a line in the file .env
docker compose -f compose.yaml up -d --build
```

- Without `ESDB_API_TOKEN` compose refuses to start. The `.env` you copied from `.env.example` is for local work, do
  not deploy it.
- Only the api has a port (8080). Put a proxy with TLS and a login in front of it: the app has neither.
- MongoDB has no login. It can be reached from the containers of this compose network only, so put nothing else
  in there.
- An outbound call whose key is not set is not sent: its handler stops and names the variable (`ops status`).
- On `docker compose stop` the api answers the requests it has before it ends, for up to 8 s, and the worker
  finishes the events it has and saves how far it is.
- Run one worker. With several every event still has its effect once, but an outbound call may go out once per
  worker, with the same `Idempotency-Key`.
- Restore both stores from the same moment, or a read store that is older than the event store, never a newer
  one: the worker then ends with exit 78, since it would pass over new events it takes for read.
- If only the newer read store is left, for example after a failover that lost the last events: stop api and
  worker, empty the read store, start again. Projections are built again from the first event. Policies, process
  managers and outbound handlers begin at the newest event, as on a first start: nothing is sent twice, but
  events they had not handled are passed over, and the instances of the process managers with their timers are
  gone.
- `GET /health` answers 200 also when something is wrong: read `status`. `worker` is `DEGRADED` when no worker
  has been heard of for 60 s. `GET /health/ready` answers 200 once the app takes traffic, and 503 before.
- The health routes are for the operator: they name subscriptions, events and the error they stand at. A public
  proxy passes on only `/health/ready`.
- The app speaks the v2 API of EventSourcingDB, so the store is 1.3.0 or newer, and a proxy in front of the store lets
  the HTTP method `QUERY` through.

## Domain console

With `DEV_CONSOLE=true` the app serves the domain console contract (proposal 1003) under `/_dev`, with CORS.
`compose.override.yaml` and `.env.example` set it for local work. Without it `/_dev/*` answers 404 and no CORS
header is sent.

## Surface

| Route                       | Purpose                                   |
|-----------------------------|-------------------------------------------|
| `POST /<context>/<command>` | fire a command                            |
| `GET  /<context>/<query>`   | read a read model                         |
| `GET  /_dev/catalog`        | the model catalog (1003 console contract) |
| `GET  /_dev/bpmn`           | the authoring diagram                     |
| `GET  /_dev/events`         | the newest 50 raw events                  |

Events are written as `<domain>.<aggregate>.<event>` on subject `/<aggregate>/<id>`,
with `data = { payload, nimbusMeta }` - the envelope shared with the sibling
generators, so all of them can run against one store.

## Tests

```sh
mvn test
```

The emitted tests are the model's given-when-then scenarios, run against OpenCQRS'
`CommandHandlingTestFixture` - no database required.
