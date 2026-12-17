---
sidebar_position: 34
---

# Plan and apply a set of entities

Otoroshi can take a whole set of entities at once (routes, backends, apikeys, certificates, auth modules, apis, …), tell you what writing them would do, and write them all or nothing. It works like the `plan` and `apply` of infrastructure as code tools:

| Method | URL                     | Purpose                                                                                  |
|--------|-------------------------|------------------------------------------------------------------------------------------|
| `POST` | `/api/resources/_plan`  | Answers what an apply would do with each entity. Nothing is written                     |
| `POST` | `/api/resources/_apply` | Computes the same plan and applies it when it holds no error, all or nothing            |

Both endpoints belong to the admin API: call them with an admin apikey, like the [generic admin API](./generic-resource-api.md).

## The payload

The body holds the entities to plan, in one of these formats:

- a json array of entities (`Content-Type: application/json`)
- a json envelope with the options of the plan: `{"options": {...}, "resources": [...]}`
- a single json entity
- ndjson, one entity per line (`Content-Type: application/x-ndjson`)
- yaml documents separated by `---` lines (`Content-Type: application/yaml`), each holding an entity or a list of entities

An entity is either flat, its `kind` then its fields, or kubernetes style:

```yaml
apiVersion: proxy.otoroshi.io/v1
kind: Backend
metadata:
  name: backend_users        # the id of the entity when its spec has none
spec:
  name: users backend
  backend:
    targets:
      - hostname: users.internal.oto.tools
        port: 8080
---
kind: proxy.otoroshi.io/Route   # or just Route
id: route_users
name: users
frontend:
  domains:
    - api.oto.tools/users
backend_ref: backend_users
---
kind: Backend
id: backend_legacy
$delete: true                   # deletes the entity
```

The `kind` is the kind of a resource (`Route`), its group and kind (`proxy.otoroshi.io/Route`), or its plural or singular name. A kind served by several groups has to be written with its group.

Every entity needs an id (its `id` field, or the id field of its kind: `clientId` for an apikey, …): a plan only handles entities with an id, so that applying it twice does the same. An entity replaces the stored one as a whole, like a `PUT` of the generic API: the fields it does not give take their default value.

Deletions are explicit: an entry with `"$delete": true` deletes the entity, its kind and its id are enough. Nothing else is ever deleted.

## What the plan checks

Each entity goes through these checks. Each finding is reported with the `stage` of the check and, when it is about a part of the entity, the json pointer of that part (`path`).

| Stage            | Check                                                                                                                                                                                                                       |
|------------------|-----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `parse`          | the document can be read as json or yaml                                                                                                                                                                                    |
| `kind`           | the entry is an object, its kind is known and not ambiguous                                                                                                                                                                |
| `id`             | the entity has an id                                                                                                                                                                                                        |
| `duplicate`      | the entity is not given twice                                                                                                                                                                                               |
| `rights`         | the caller can write the entity, at its location and at the location of the stored one, with the role its kind requires, without granting rights it does not have: the checks of the generic admin API                    |
| `ownership`      | the stored entity is not managed as code by a [remote catalog](./remote-catalogs.md) or an outside tool (`metadata.created_by` set to `remote_catalog=<id>` or `external=<tool>`), unless the entity carries the same owner |
| `schema`         | the entity matches the json schema of its kind (the schemas of the OpenAPI document of the admin API)                                                                                                                      |
| `format`         | the format of the kind reads the entity                                                                                                                                                                                     |
| `unknown_fields` | the format of the kind keeps every field of the entity: a field it ignores is often a typo, items dropped from an array a broken part of the entity                                                                         |
| `validation`     | the write checks of the kind accept the entity (the business rules of an api, …)                                                                                                                                           |
| `references`     | the entities it points to exist, in the payload or stored, and are not deleted by the plan                                                                                                                                 |
| `dangling`       | an entity the plan deletes is no longer referenced by an entity the plan leaves in place                                                                                                                                   |
| `delete`         | what a deletion takes with it, or a deletion with nothing to delete                                                                                                                                                         |

Then the plan compares the entity with the stored one: the entity is created, updated (with the diff), left unchanged, or deleted.

### The references between entities

The plan knows the references between the entities of Otoroshi, and resolves each of them against the entities of the payload and the stored ones:

- the location of every entity (`_loc.tenant`, `_loc.teams`), the tenant of a team
- the backend (`backend_ref`), the groups, the http listeners and the api of a route
- the authorized entities of an apikey (routes, groups, apis, in any of their forms), its api, plan, subscription and credential
- the api and the plan of a subscription, its apikeys
- the backends, flows, backend clients and routes of an api, the verifiers, certificates and authorized entities of its plans
- the CA of a certificate, the certificates of every TLS configuration (by id or subject DN) and of every `certId` field
- the wasm plugin and the workflow of an auth module, the filters, transformations, workflows, wasm plugins and plugins of a data exporter, the workflows and wasm plugins a workflow calls, the routes of a green score, the authentication module, the CA and the trusted CAs of the global config
- the plugins of every plugin chain (routes, flows and plans of apis, the global plugins), and the references in their configuration: auth modules, JWT verifiers, certificates, wasm plugins, workflows, remote catalogs, Coraza configurations, the api and the plan of the apikey extractors, the plugin wrapped by a conditional plugin

A reference resolves to:

| Status        | Meaning                                                                            |
|---------------|------------------------------------------------------------------------------------|
| `stored`      | a stored entity the plan does not touch                                            |
| `planned`     | an entity of the payload (its `action` says what the plan does with it)            |
| `deleted`     | an entity the plan deletes                                                         |
| `missing`     | nothing                                                                            |
| `inner`       | a part of the entity itself (a flow of an api, …)                                  |
| `builtin`     | something Otoroshi provides (the standard http listeners, …)                       |
| `available`   | a plugin found on the classpath                                                    |
| `unchecked`   | a value computed at runtime (`${...}`, a vault reference) or a pattern (`*`)       |
| `unavailable` | an entity of a kind this instance does not serve (an extension that is disabled)  |

An [admin extension](./admin-extensions.md) declares the references of its own entities and plugins by overriding `entityReferences()` and `pluginReferences()`.

## The options

The options are given in the query string, or in the `options` of a json envelope (the query string wins). The levels are `error` (the plan fails), `warn` (a warning is reported) and `ignore`.

| Option           | Default | Meaning                                                                                                 |
|------------------|---------|---------------------------------------------------------------------------------------------------------|
| `missing_refs`   | `error` | a reference to an entity that is neither in the payload nor stored                                     |
| `dangling_refs`  | `error` | a reference to an entity the plan deletes, or the deletion of an entity still referenced               |
| `schema`         | `warn`  | a violation of the json schema of an entity                                                             |
| `unknown_fields` | `warn`  | a field the format of an entity ignores                                                                 |
| `takeover`       | `false` | writes and deletes the entities a remote catalog or an outside tool manages as code                    |
| `strict`         | `false` | every warning fails the plan                                                                            |
| `show_secrets`   | `false` | shows the values of the secrets in the diffs (masked otherwise: secrets, passwords, private keys, …)   |
| `plan_hash`      |         | for an apply: the hash of the plan it is expected to do                                                 |

## The report

```json
{
  "mode": "plan",
  "valid": false,
  "applied": false,
  "plan_hash": "sha256:9f2c…",
  "options": { "missing_refs": "error", "dangling_refs": "error", "schema": "warn", "unknown_fields": "warn", "takeover": false, "strict": false, "show_secrets": false },
  "summary": { "documents": 3, "entities": 3, "create": 1, "update": 1, "unchanged": 0, "delete": 0, "invalid": 1, "refused": 0, "errors": 2, "warnings": 1 },
  "errors": [],
  "entities": [
    {
      "index": 1, "document": 1, "line": 13,
      "kind": "proxy.otoroshi.io/Route", "id": "route_users", "name": "users",
      "action": "update", "status": "ok",
      "location": { "tenant": "default", "teams": ["default"] },
      "owner": { "stored": null, "planned": null },
      "diff": [ { "op": "replace", "path": "/backend_ref", "old_value": "backend_v1", "value": "backend_users" } ],
      "references": [
        { "path": "/backend_ref", "id": "backend_users", "type": "entity", "kind": "proxy.otoroshi.io/Backend", "status": "planned", "action": "create" }
      ],
      "referenced_by": [],
      "errors": [],
      "warnings": [ { "stage": "unknown_fields", "path": "/frontend/domian", "message": "the field 'domian' is not part of the entity: its format ignores it, or reads it under another name" } ]
    },
    {
      "index": 2, "document": 2, "line": 21,
      "kind": "proxy.otoroshi.io/Backend", "id": "backend_legacy",
      "action": "delete", "status": "invalid",
      "referenced_by": [ { "kind": "proxy.otoroshi.io/Route", "id": "route_legacy", "path": "/backend_ref", "stored": true } ],
      "errors": [ { "stage": "dangling", "message": "the entity is still referenced by 1 stored entity the plan leaves in place" } ]
    }
  ],
  "order": [ "create proxy.otoroshi.io/Backend:backend_users", "update proxy.otoroshi.io/Route:route_users" ]
}
```

- `valid` is true when no entity holds an error and every document can be read. The plan always answers `200`, valid or not.
- `summary` counts the actions of the entities without error, and the invalid and refused ones.
- each entity gives its `action` (what the plan does with it when it holds no error) and its `status`: `ok`, `warning`, `invalid` (it holds errors) or `refused` (the caller cannot write it, or someone else manages it as code).
- `diff` lists the differences between the stored entity and the planned one, as json patch operations (RFC 6902) carrying the value they replace or remove. The timestamps every write stamps are left aside.
- `referenced_by` lists, for a deletion, the entities that still point to the deleted one. A stored entity the caller cannot read is counted without its id.
- `order` is the order an apply follows: the writes first, each after the entities of the plan it points to, then the deletions, each before the entities of the plan it points to.

## The apply

An apply computes the plan, then:

- refuses it with `400` when the plan holds an error: nothing is written
- refuses it with `409` when `plan_hash` is given and the plan differs (an entity changed since the plan was computed), or when another apply of the instance is writing some of the same entities
- writes and deletes the entities in the order of the plan, through the write and delete paths of the generic admin API (with their audit events), then answers `200`

When a write or a deletion fails, the operations done before it are undone in reverse order, by putting back each entity as it was stored just before its operation, and the apply answers `500`. What a deletion takes with it (the subscriptions and the apikeys of an api, the apikeys of a subscription) and the side effects of the write checks are not put back. The `apply` of the answer gives the status of the apply (`applied`, `nothing_to_apply`, `rolled_back`, `rollback_failed`, `refused`) and of each operation (`done`, `rolled_back`, `rollback_failed`, `failed`, `not_run`).

To apply exactly what was reviewed, compute the plan, check it, then apply the same payload with the `plan_hash` of the plan:

```sh
curl -X POST 'http://otoroshi-api.oto.tools:8080/api/resources/_plan' \
  -u admin-api-apikey-id:admin-api-apikey-secret \
  -H 'Content-Type: application/yaml' --data-binary @entities.yaml

curl -X POST 'http://otoroshi-api.oto.tools:8080/api/resources/_apply?plan_hash=sha256:9f2c…' \
  -u admin-api-apikey-id:admin-api-apikey-secret \
  -H 'Content-Type: application/yaml' --data-binary @entities.yaml
```

The stored entities are read from the datastore, not from the state of the proxy, so a plan computed right after an apply sees what the apply wrote.
