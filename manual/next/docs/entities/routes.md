---
title: Routes
sidebar_position: 16
---
# Routes

A route is the core entity of the Otoroshi proxy engine. It defines a unique routing rule: **which incoming requests to match** (the frontend), **where to forward them** (the backend), and **what processing to apply along the way** (the plugin chain).

Routes are the building blocks of your API gateway configuration. Every HTTP request that reaches Otoroshi is matched against the set of enabled routes. When a match is found, the request flows through the route's plugin pipeline and is ultimately forwarded to one of the backend targets.

## How a route works

A route is made of three main parts:

```
                          ┌─────────────────────────────────────┐
  Incoming request  ───►  │  Frontend     (match the request)   │
                          │  Plugin chain (process the request) │
                          │  Backend      (forward the request) │
                          └──────────────────┬──────────────────┘
                                             │
                                             ▼
                                      Backend targets
```

1. **Frontend** — defines the matching criteria: domain names, paths, HTTP methods, headers, query parameters, and cookies. If an incoming request satisfies all the criteria, the route is selected.
2. **Backend** — defines where matched requests are forwarded: a list of target servers with load balancing, health checks, timeouts, retries, and TLS settings.
3. **Plugins** — an ordered chain of plugins that process the request and response as they flow through the route. Plugins handle cross-cutting concerns like authentication, rate limiting, header manipulation, CORS, caching, etc.

## Request lifecycle

When a request hits Otoroshi, it goes through the following steps:

1. **Route matching** — the router compares the request against all enabled routes. It matches on domain, path, method, headers, query params, and cookies. The router is optimized to handle thousands of routes without performance impact.
2. **Pre-route plugins** — plugins that run before the request is routed (e.g., early redirections, pre-routing logic).
3. **Access validation plugins** — plugins that decide whether the request is allowed to proceed (e.g., API key validation, IP filtering, OAuth token verification).
4. **Request transformation plugins** — plugins that modify the request before it is sent to the backend (e.g., add/remove headers, rewrite the body).
5. **Backend call** — Otoroshi selects a target using the configured load balancing strategy and forwards the (possibly transformed) request.
6. **Response transformation plugins** — plugins that modify the response before sending it back to the client (e.g., add security headers, transform the body).
7. **Client response** — the final response is streamed back to the caller.

Each step is recorded in an execution report (when `debug_flow` or `export_reporting` is enabled), making it easy to understand exactly what happened during a request. See [engine docs](../topics/engine.mdx#reporting) for details.

## Frontend matching in depth

The frontend controls which requests a route captures. All specified criteria must match (AND logic).

### Domain and path patterns

Domains and paths are combined in the `domains` field (e.g., `api.example.com/v1/users`). Several patterns are supported:

| Pattern | Example | Matches |
|---------|---------|---------|
| Exact domain | `api.example.com` | only `api.example.com` |
| Wildcard subdomain | `*.example.com` | `api.example.com`, `admin.example.com`, etc. |
| Wildcard segment | `api.*.com` | `api.example.com`, `api.test.com`, etc. |
| Plain path | `api.example.com/users` | `/users`, `/users/123` (prefix mode) or just `/users` (exact mode) |
| Wildcard path | `api.example.com/users/*/bills` | `/users/42/bills`, `/users/abc/bills` |
| Named path param | `api.example.com/users/:id/bills` | `/users/42/bills` (captures `id=42`) |
| Regex path param | `api.example.com/users/$id<[0-9]+>/bills` | `/users/42/bills` but not `/users/abc/bills` |

### Path matching modes

- **Prefix mode** (`exact: false`, the default) — `/api/users` matches `/api/users`, `/api/users/123`, `/api/users/123/orders`, etc.
- **Exact mode** (`exact: true`) — `/api/users` matches only `/api/users` and nothing else.

### Strip path

When `strip_path` is `true` (the default), the matched path prefix is removed before forwarding to the backend. For example:

| Frontend path | Incoming request | `strip_path: true` | `strip_path: false` |
|---------------|-----------------|---------------------|----------------------|
| `/api/users` | `/api/users/123` | backend receives `/123` | backend receives `/api/users/123` |
| `/v1` | `/v1/orders` | backend receives `/orders` | backend receives `/v1/orders` |

Combined with the backend `root` path, this gives full control over URL rewriting. If `root` is `/legacy-api` and `strip_path` is `true`, then a request to `/api/users/123` on a route matching `/api` is forwarded to `/legacy-api/users/123`.

In exact mode, the matched path is the whole path of the request: `strip_path` removes all of it, and the backend only receives its `root`.

### Strip prefix

`strip_prefix` removes an explicit path prefix, in place of `strip_path` (which is then ignored). It is what you need when a route matches an exact path, or a path with named params, under a public prefix the backend does not know about. For instance, to expose an API served on `/api/v3` under `petstore.oto.tools/v1`, with one exact route per endpoint:

```json
{
  "frontend": {
    "domains": ["petstore.oto.tools/v1/pet/:petId"],
    "exact": true,
    "strip_prefix": "/v1"
  },
  "backend": {
    "root": "/api/v3"
  }
}
```

| Incoming request | Backend receives |
|------------------|------------------|
| `/v1/pet/42` | `/api/v3/pet/42` |
| `/v1/pet/findByStatus?status=available` (on a route matching `/v1/pet/findByStatus`) | `/api/v3/pet/findByStatus?status=available` |

The prefix is removed as text, on a segment boundary (`/v1` does not touch `/v10/pet`), and the query string is kept. A request whose path does not start with the prefix, matched through another domain of the route, is forwarded unchanged. The leading and trailing slashes of the prefix are optional.

### Named path params and URL rewriting

When using named path parameters (`:id` or `$id<regex>`), captured values are available for URL rewriting on the backend side. For example:

- Frontend: `api.example.com/users/$id<[0-9]+>/bills`
- Backend rewrite target: `/apis/v1/basic_users/${req.pathparams.id}/all_bills`

This allows completely reshaping URLs between the client-facing API and the actual backend.

### Header, query, and cookie matching

Headers, query parameters, and cookies support several matching modes:

| Syntax | Meaning |
|--------|---------|
| `"exact_value"` | The value must match exactly |
| `"Regex(pattern)"` | The value must match the regex pattern |
| `"Wildcard(val*)"` | The value must match the wildcard pattern |
| `"Exists()"` or `"IsDefined()"` | The header/param/cookie must be present (any value) |
| `"NotDefined()"` | The header/param/cookie must **not** be present |

If the map is empty, any value is accepted (no constraint).

## Plugin pipeline

Plugins are the primary extension mechanism. Each plugin in the chain can inspect, modify, or short-circuit the request at a specific phase of the lifecycle. A route's plugin list is an ordered array of plugin slots, each with its own configuration.

Key concepts:

- **Ordering**: plugins execute in array order by default. Use `plugin_index` to set explicit positions per phase (e.g., `{ "pre_route": 0, "validate_access": 1 }`).
- **Scoping**: each plugin can have `include`/`exclude` path patterns so it only applies to certain sub-paths of the route.
- **Per-plugin debug**: enable `debug: true` on a single plugin slot to get detailed execution info for that plugin only, without turning on `debug_flow` for the entire route.
- **Listener binding**: a plugin can be restricted to specific [HTTP listeners](./http-listeners.md) via `bound_listeners`.
- **Enable/disable**: toggle a plugin with `enabled: true/false` without removing it from the configuration.
- **Per-consumer plugins**: a call identified as the consumer of an [API plan](./apis.mdx#plan-plugins), or made with an [API key carrying its own chain](./apikeys.mdx#plugin-flow), goes through those plugins on top of the ones listed here. See [API consumers and plugin flows](../topics/api-consumers.md).

For the full list of available plugins, see [built-in plugins](../plugins/built-in-plugins.mdx).

## UI page

You can find all routes [here](http://otoroshi.oto.tools:8080/bo/dashboard/routes)

## Properties

| Property | Type | Default | Description |
|----------|------|---------|-------------|
| `id`     | string |    | Unique identifier of the route |
| `name`   | string |    | Display name of the route |
| `description` | string |    | Description of the route |
| `tags` | array of string | `[]` | Tags for categorization and API automation |
| `metadata` | object | `{}` | Key/value metadata. Some keys are [reserved](#reserved-metadata) |
| `enabled` | boolean | `true` | Whether the route is active. Disabled routes are ignored by the router |
| `debug_flow` | boolean | `false` | Enable debug flow. Execution reports will contain all input/output values. See [engine docs](../topics/engine.mdx#reporting) |
| `capture` | boolean | `false` | Enable request/response capture. Generates events with full request content. Use with caution! See [engine docs](../topics/engine.mdx#http-traffic-capture) |
| `export_reporting` | boolean | `false` | Export execution reports for each request via [data exporters](./data-exporters.mdx). See [engine docs](../topics/engine.mdx#reporting) |
| `groups` | array of string | `["default"]` | Service groups this route belongs to. Used for API key authorization |
| `bound_listeners` | array of string | `[]` | List of [HTTP listener](./http-listeners.md) IDs this route is bound to. When a listener is exclusive, only bound routes are served on its port |
| `frontend` | object |    | Frontend configuration (how the router matches this route). See [below](#frontend-configuration) |
| `backend` | object |    | Backend configuration (where to forward requests). See [backends](./backends.md) |
| `backend_ref` | string | `null` | Reference to a global [stored backend](./backends.md) by ID. If set, takes precedence over inline `backend` |
| `api_ref` | string | `null` | ID of the [API](./apis.mdx) this route was generated from. Set automatically, and also mirrored in the `Otoroshi-Api-Ref` metadata |
| `api_only` | boolean | `false` | The route is written for the [APIs](./apis.mdx#adopted-routes) only: it is served once a published API adopts it, with the plans of that API, and not served otherwise. Only such a route can be adopted by an API |
| `plugins` | object |    | Plugin chain configuration. See [below](#plugins) |

### Reserved metadata

Some metadata keys are reserved for Otoroshi internal use:

| Key | Description |
|-----|-------------|
| `otoroshi-core-user-facing` | Is this a user-facing app for the Snow Monkey |
| `otoroshi-core-use-akka-http-client` | Use the pure Akka HTTP client |
| `otoroshi-core-use-netty-http-client` | Use the pure Netty HTTP client |
| `otoroshi-core-use-akka-http-ws-client` | Use the modern WebSocket client |
| `otoroshi-core-issue-lets-encrypt-certificate` | Enable Let's Encrypt certificate issuance for this route (`true`/`false`) |
| `otoroshi-core-issue-certificate` | Enable certificate issuance for this route (`true`/`false`) |
| `otoroshi-core-issue-certificate-ca` | ID of the CA cert to generate the certificate |
| `otoroshi-core-openapi-url` | OpenAPI spec URL for this route |
| `otoroshi-core-env` | Environment for this route (legacy) |
| `otoroshi-deployment-providers` | Relay routing: infrastructure providers |
| `otoroshi-deployment-regions` | Relay routing: network regions |
| `otoroshi-deployment-zones` | Relay routing: network zones |
| `otoroshi-deployment-dcs` | Relay routing: datacenters |
| `otoroshi-deployment-racks` | Relay routing: racks |

## Frontend configuration

The frontend defines how the Otoroshi router matches incoming requests to this route.

| Property | Type | Default | Description |
|----------|------|---------|-------------|
| `domains` | array of string | `[]` | Matched domains and paths. Supports wildcards in domain and path, and named path params (e.g., `api.oto.tools/users/$id<[0-9]+>`) |
| `strip_path` | boolean | `true` | Strip the matched path from the forwarded request. Ignored when `strip_prefix` is set |
| `strip_prefix` | string | `""` | A path prefix to strip from the forwarded request, whatever the way the route matched it. Empty: nothing is stripped. See [Strip prefix](#strip-prefix) |
| `exact` | boolean | `false` | Perform exact path matching. If `false`, matches on `/path*` |
| `headers` | object | `{}` | Required HTTP headers to match. If empty, any headers match |
| `query` | object | `{}` | Required query parameters to match. If empty, any query params match |
| `cookies` | object | `{}` | Required cookies to match. If empty, any cookies match |
| `methods` | array of string | `[]` | Allowed HTTP methods. If empty, any method matches |

For more information about routing, check the [engine documentation](../topics/engine.mdx#routing).

### Frontend JSON example

```json
{
  "domains": [
    "api.oto.tools/users"
  ],
  "strip_path": true,
  "exact": false,
  "headers": {},
  "query": {},
  "cookies": {},
  "methods": ["GET", "POST"]
}
```

## Backend configuration

The `backend` field defines the target servers to forward requests to. For detailed documentation, see [backends](./backends.md).

Alternatively, use `backend_ref` to reference a global stored backend by ID, making the backend reusable across multiple routes.

## Plugins

The `plugins` field contains the list of plugins applied on this route. Each plugin definition has the following structure:

| Property | Type | Default | Description |
|----------|------|---------|-------------|
| `enabled` | boolean | `true` | Whether the plugin is active |
| `debug` | boolean | `false` | Enable debug output for this specific plugin |
| `plugin` | string |     | The plugin identifier (e.g., `cp:otoroshi.next.plugins.Redirection`) |
| `include` | array of string | `[]` | Path patterns to include. If empty, all paths are included |
| `exclude` | array of string | `[]` | Path patterns to exclude. If empty, no paths are excluded |
| `config` | object | `{}` | Plugin-specific configuration |
| `plugin_index` | object | `null` | Explicit plugin execution order. If not provided, array order is used |
| `bound_listeners` | array of string | `[]` | Listener-specific plugin binding |

### Plugin JSON example

```json
{
  "enabled": true,
  "debug": false,
  "plugin": "cp:otoroshi.next.plugins.Redirection",
  "include": [],
  "exclude": [],
  "config": {
    "code": 303,
    "to": "https://www.otoroshi.io"
  },
  "plugin_index": {
    "pre_route": 0
  }
}
```

For the full list of available plugins, see [built-in plugins](../plugins/built-in-plugins.mdx).

## Complete route JSON example

```json
{
  "id": "route_users_api",
  "name": "Users API",
  "description": "Route for the users microservice",
  "tags": ["users", "api"],
  "metadata": {},
  "enabled": true,
  "debug_flow": false,
  "capture": false,
  "export_reporting": false,
  "groups": ["default"],
  "bound_listeners": [],
  "frontend": {
    "domains": ["api.oto.tools/users"],
    "strip_path": true,
    "exact": false,
    "headers": {},
    "query": {},
    "cookies": {},
    "methods": []
  },
  "backend": {
    "targets": [
      {
        "id": "target_1",
        "hostname": "users-service.internal",
        "port": 8080,
        "tls": false,
        "weight": 1,
        "protocol": "HTTP/1.1"
      }
    ],
    "root": "/",
    "rewrite": false,
    "load_balancing": { "type": "RoundRobin" }
  },
  "backend_ref": null,
  "api_ref": null,
  "plugins": [
    {
      "plugin": "cp:otoroshi.next.plugins.OverrideHost",
      "enabled": true,
      "include": [],
      "exclude": [],
      "config": {}
    }
  ]
}
```

## Admin API

```
GET    /api/routes           # List all routes
POST   /api/routes           # Create a route
GET    /api/routes/:id       # Get a route
PUT    /api/routes/:id       # Update a route
DELETE /api/routes/:id       # Delete a route
PATCH  /api/routes/:id       # Partially update a route
POST   /api/routes/:id/_tryit                         # Try a request on a route
POST   /apis/proxy.otoroshi.io/v1/routes/:id/_tryit   # Same, on the new admin API
```

## Trying a request on a route

The tester of the route designer sends a request through a route and answers its response together with the execution report of the call. The admin API does the same, so that a script or a CI pipeline can answer "why was this call refused" without a human in the backoffice:

```sh
curl -X POST 'http://otoroshi-api.oto.tools:8080/apis/proxy.otoroshi.io/v1/routes/my-route/_tryit' \
  -u admin-api-apikey-id:admin-api-apikey-secret \
  -H 'Content-Type: application/json' \
  -d '{
    "method": "POST",
    "path": "/users",
    "headers": { "Content-Type": "application/json" },
    "body": "eyJuYW1lIjoiam9obiJ9",
    "base_64": true
  }'
```

Every field of the body is optional, an empty body sends a `GET` on the path of the first domain of the route:

| Field | Description |
|-------|-------------|
| `method` | the http method, `GET` by default |
| `path` | the path, with its query string, starting with `/`. The path of the first domain of the route by default |
| `headers` | an object of strings. `Host` is always the first domain of the route |
| `cookies` | an array of cookies, each with a `name` and a `value` |
| `body` | the body, as text, or in base64 when `base_64` is `true` |
| `client_cert` | the id of a certificate of the store, presented as the client certificate of the request, for a route that checks it (mTLS) |

The answer holds the `status`, the `headers`, the `cookies` and the body (`body_base_64`) of the response, a `curl` command sending the same request, and the execution `report` of the call. A call refused by a plugin is still a successful trial: its `status` is the one of the refusal, and the report says which plugin refused it.

A few things to know about a trial:

* the request is sent by the node that answers the admin API, to its own gateway port, with the ip address of the caller of the admin API in its `X-Forwarded-For` header (or the client address header of the global config), whatever the headers of the trial say. A rule based on the ip address of the client, like an ip allowed list or the `${req.ip}` expression of a keyless plan, sees that address when the forwarded headers are trusted
* the route tried has to be served: a disabled route, or one whose last write has not reached the proxy state yet, is not found (`404`)
* the admin API key has to be able to read the route (`403` otherwise), and a `client_cert` it cannot read is refused (`400`), not silently ignored
* the key has to be able to read the route that handles the call too: the route found for the domain and the path, which may be another one when several routes match them. Otherwise the request is not sent (`404`)
* an audit event `ACCESS_SERVICE_TRYIT` is sent, with the method and the path of the request, but neither its headers nor its body

### Reading the report

The `steps` of the report are the steps of the engine, in the order they ran, each with its `duration`:

| Step | What its `ctx` holds |
|------|----------------------|
| `find-route` | the route that handled the call (`found_route`, its full json), the path it matched (`matched_path`) and the parameters of that path (`params`) |
| `call-pre-route-plugins` | the pre route plugins |
| `call-access-validator-plugins` | the access validators, each one `allowed` or `denied` with the status of the refusal. On a route of an api, the extractors of its plans and the api consumer enforcer run here |
| `transform-request` | the request transformers |
| `call-backend` | the call to the backend |
| `transform-response` | the response transformers |

The `ctx` of a step that runs plugins lists them in `plugins`: the id of each one (`plugin`), how long it took, what it was given (`execution_debug.in`) and what it answered (`execution_debug.out`, whose `result.kind` is `successful`, `allowed`, `denied` or `failure`). A call refused by a plugin stops at the step of that plugin.

## Related entities

* [Backends](./backends.md) - Reusable backend configurations
* [APIs](./apis.mdx) - Group multiple routes into a managed API
* [HTTP Listeners](./http-listeners.md) - Custom listeners that routes can be bound to
* [Route Templates](./route-templates.md) - Reusable route blueprints
* [Service Groups](./service-groups.mdx) - Group routes for API key authorization
