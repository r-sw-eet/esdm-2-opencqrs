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

## Surface

| Route                       | Purpose                                   |
|-----------------------------|-------------------------------------------|
| `POST /<context>/<command>` | fire a command                            |
| `GET  /<context>/<query>`   | read a read model                         |
| `GET  /_dev/catalog`        | the model catalog (0004 console contract) |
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
