---
title: Remote Catalogs
sidebar_position: 14
---
# Remote Catalogs

Remote Catalogs bring a **GitOps and infrastructure-as-code approach** to Otoroshi configuration management. Instead of manually configuring routes, backends, API keys, and other entities through the admin UI or API, you define them as JSON or YAML files in an external source of truth -- a Git repository, an S3 bucket, a Consul KV store, or any HTTP endpoint -- and let Otoroshi synchronize them automatically.

### The problem they solve

In production environments, managing API gateway configuration through a UI or imperative API calls can lead to configuration drift, lack of auditability, and difficulty reproducing environments. Remote Catalogs solve this by treating Otoroshi configuration as code: entity definitions are versioned, reviewed, and deployed through the same workflows you already use for application code.

### How they work

When a Remote Catalog is deployed (either manually or on a schedule), Otoroshi performs a **full reconciliation cycle**:

1. **Fetch** -- Otoroshi connects to the configured external source and retrieves entity definitions
2. **Parse** -- Each file is parsed as JSON or YAML (with support for multi-document YAML files separated by `---`)
3. **Compare** -- Fetched entities are compared with the current state of entities in Otoroshi that were previously managed by this catalog
4. **Reconcile** -- Entities are **created**, **updated**, or **deleted** to make the Otoroshi state match the external source of truth

This is not a one-way import: if an entity is removed from the external source, it will also be removed from Otoroshi on the next sync. Otoroshi tracks which entities were created by each catalog through metadata tagging, so manually created entities are never affected.

### Supported sources

Remote Catalogs support a wide range of external sources:

- **Git hosting platforms**: GitHub, GitLab, Bitbucket Cloud, Bitbucket Server / Data Center, Gitea, Forgejo, Codeberg (using their respective APIs with token-based authentication). Each of them accepts a custom API base URL, so GitHub Enterprise Server, a self-managed GitLab or any hosted Forgejo/Gitea instance is covered by the matching source kind
- **Git repositories**: any Git repository cloned directly
- **Object storage**: S3-compatible buckets (AWS S3, MinIO, etc.)
- **HTTP endpoints**: any URL returning entity definitions (custom config servers, CI/CD artifact stores, etc.)
- **Key-value stores**: Consul KV
- **Local filesystem**: file paths on the Otoroshi host

### Key features

- **Full reconciliation**: not just creates, but also updates and deletes -- the external source is the single source of truth
- **Flexible scheduling**: fixed-interval polling, cron expressions, or manual deployment
- **Dry-run mode**: test what a deployment would do before applying changes
- **Undeploy**: cleanly remove all entities that were created by a catalog
- **Multi-format**: JSON and YAML, including multi-document YAML files and Kubernetes-style manifests
- **Webhook triggers**: some sources support webhook-based deployment in addition to polling
- **Deploy listings**: use a listing file to control exactly which entity files are deployed and in what order

### When to use Remote Catalogs

- **GitOps workflows**: store your Otoroshi configuration alongside your application code in Git, and have changes deployed automatically when merged
- **CI/CD pipelines**: generate or update entity definitions as part of your build pipeline and push them to a source that Otoroshi watches
- **Environment synchronization**: share a common configuration baseline across development, staging, and production environments
- **Disaster recovery**: rebuild an Otoroshi instance from a known, versioned configuration stored externally
- **Multi-team collaboration**: let different teams manage their own route and API key definitions through pull requests, with review and approval workflows

The underlying philosophy is straightforward: Otoroshi configuration should be treated like any other piece of infrastructure -- defined declaratively, stored in version control, reviewed through standard processes, and deployed automatically.

## UI page

You can find all remote catalogs [here](http://otoroshi.oto.tools:8080/bo/dashboard/extensions/remote-catalogs)

## Properties

| Property | Type | Description |
|----------|------|-------------|
| `id` | string | Unique identifier of the remote catalog |
| `name` | string | Display name |
| `description` | string | Description of the catalog |
| `enabled` | boolean | Whether the catalog is active |
| `source_kind` | string | The type of source to fetch entities from (see below) |
| `source_config` | object | Source-specific configuration |
| `scheduling` | object | Optional auto-sync scheduling configuration |
| `test_deploy_args` | object | Arguments used for manual test/dry-run |
| `kinds` | object | The kinds of entities the catalog deploys, globally and by location (see [below](#kinds-of-entities)). Every kind when absent |
| `tags` | array of string | Tags |
| `metadata` | object | Key/value metadata |

## Source kinds

| Source | Description |
|--------|-------------|
| `http` | Fetch entities from an HTTP/HTTPS endpoint |
| `file` | Read entities from a local file path |
| `github` | Sync from a GitHub repository |
| `gitlab` | Sync from a GitLab repository |
| `bitbucket` | Sync from a Bitbucket Cloud repository |
| `bitbucketserver` | Sync from a Bitbucket Server / Data Center repository |
| `git` | Sync from any Git repository via clone |
| `s3` | Fetch entities from an S3-compatible bucket |
| `consulkv` | Read entities from a Consul KV store |
| `gitea` | Sync from a Gitea repository |
| `forgejo` | Sync from a Forgejo repository |
| `codeberg` | Sync from a Codeberg repository |

### Compatible instances

The `github`, `gitlab`, `gitea`, `forgejo` and `codeberg` source kinds all accept a `base_url` in their `source_config`, so a single source kind covers every instance speaking the same API. There is no need for a dedicated source kind per hosting provider:

| Source kind | Also covers |
|-------------|-------------|
| `github` | GitHub Enterprise Server, and any forge exposing a GitHub-compatible API |
| `gitlab` | self-managed GitLab (CE/EE), GitLab Dedicated |
| `gitea` / `forgejo` / `codeberg` | any Gitea or Forgejo instance, self-hosted or managed (Codebahn, OpenCommit, Codey, etc.) |

The `bitbucket` source kind is the exception: it targets the Bitbucket **Cloud** API 2.0 only. Bitbucket Server / Data Center exposes a different API (`/rest/api/1.0`) and has its own `bitbucketserver` source kind. For any forge without a supported API, use the generic `git` source kind, which clones the repository over HTTPS or SSH.

### Source configuration

Each source kind requires specific configuration. Common fields include:

| Property | Type | Description |
|----------|------|-------------|
| `url` | string | Source URL or endpoint |
| `token` | string | Authentication token (for Git providers) |
| `branch` | string | Git branch or tag to sync from (default: `main`). `bitbucketserver` only follows branches |
| `path` | string | Path or prefix within the source |
| `headers` | object | Additional HTTP headers (for HTTP sources) |

The values of the source configuration can be [vault references](../topics/secrets.md), like `${vault://local/github_token}` (the name of the vault, then the path of the secret in it), resolved when the catalog is fetched.

## Scheduling

The catalog can be deployed manually or on a schedule:

| Property | Type | Description |
|----------|------|-------------|
| `enabled` | boolean | Enable scheduled deployment |
| `kind` | string | `ScheduledEvery` (fixed interval) or `Cron` (cron expression). Another value is read as `ScheduledEvery` |
| `interval` | number | Interval in milliseconds (for `ScheduledEvery`) |
| `cron_expression` | string | Cron expression (for `Cron`) |
| `initial_delay` | number | Initial delay in milliseconds before first run |
| `deploy_args` | object | Arguments passed during each scheduled deploy |

## Reconciliation

When a catalog is deployed, Otoroshi performs a full reconciliation:

1. **Fetch**: Entities are fetched from the configured source
2. **Parse**: Each entity is parsed (JSON or YAML format, with support for multi-document YAML separated by `---`)
3. **Compare**: Fetched entities are compared with existing entities in Otoroshi
4. **Reconcile**: Entities are created, updated, or deleted to match the remote state

This ensures that the Otoroshi state always matches the external source of truth.

## Kinds of entities

By default, a catalog deploys every kind of entity found in its source, wherever the entities say they are located (`_loc`). `kinds` limits what it deploys, globally and by location, both at once if needed:

```json
{
  "kinds": {
    "include": ["*"],
    "exclude": ["global-configs", "admins", "remote-catalogs"],
    "locations": {
      "orga-*": { "include": ["routes", "backends", "apikeys"] },
      "orga-1/sandbox": { "exclude": ["apikeys"] }
    }
  }
}
```

* a kind is written as the plural name of its resource (`routes`), its kind (`Route`), with its group (`proxy.otoroshi.io/routes`, `proxy.otoroshi.io/Route`) or as a pattern (`*`, `proxy.otoroshi.io/*`, `*-plugins`), compared without case
* `include` and `exclude` are the global rule: a kind is deployed when it matches one of the included patterns and none of the excluded ones. `include` is `["*"]` when absent
* `locations` holds the rules of some locations, keyed by `<organization>` or `<organization>/<team>`, patterns too: a key without `/` is an organization (`orga-*`), the teams named `sandbox` of every organization are `*/sandbox`. They only narrow the global rule: an entity is deployed when the global rule allows its kind, and the rule of every location matching its `_loc` allows it too. An entity located in every organization or every team (`*`) gets the rules of all of them
* the entities refused are listed in `refused` in the deploy report (and in the one of a dry run), apart from its `errors`. The catalog neither writes them, nor deletes the entities of a kind it does not deploy anymore at their location: an entity deployed before its kind was excluded stays in Otoroshi. Undeploying the catalog still deletes every entity it created
* an entity that already exists in Otoroshi at a location where the catalog does not deploy its kind is refused too, whatever the location the source gives it: a catalog neither overwrites nor moves it
* a catalog whose `kinds` cannot be read, or hold a pattern that is not valid, is refused by the admin api

:::warning
The location of an entity (`_loc`) is the one its source gives it. The rules of `locations` are a guard rail for a source you trust, they do not isolate organizations or teams from a source you do not: such a source only has to give its entities a location without any rule. Only the global `include` and `exclude` limit what an untrusted source can deploy.

For such a source, prefer a short list of included kinds (`"include": ["routes", "backends"]`) to a list of excluded ones. With `"include": ["*"]`, a source can still deploy apikeys, auth. modules, organizations, teams, certificates, or another remote catalog without any `kinds`, that deploys everything.
:::

## JSON example

A GitHub-based remote catalog syncing every 5 minutes:

```json
{
  "id": "catalog_github_infra",
  "name": "Infrastructure catalog",
  "description": "Sync routes and backends from GitHub infrastructure repo",
  "enabled": true,
  "source_kind": "github",
  "source_config": {
    "url": "https://github.com/my-org/otoroshi-config",
    "token": "${vault://local/github_token}",
    "branch": "main",
    "path": "otoroshi/"
  },
  "scheduling": {
    "enabled": true,
    "kind": "ScheduledEvery",
    "interval": 300000,
    "initial_delay": 10000,
    "deploy_args": {}
  },
  "test_deploy_args": {},
  "tags": ["infra", "gitops"],
  "metadata": {}
}
```

An HTTP-based catalog for a simple endpoint:

```json
{
  "id": "catalog_http_config",
  "name": "Config server catalog",
  "description": "Fetch entities from internal config server",
  "enabled": true,
  "source_kind": "http",
  "source_config": {
    "url": "https://config-server.internal/otoroshi/entities",
    "headers": {
      "Authorization": "Bearer ${vault://local/config_token}"
    }
  },
  "scheduling": {
    "enabled": true,
    "kind": "Cron",
    "cron_expression": "0 */10 * * * ?",
    "initial_delay": 5000,
    "deploy_args": {}
  },
  "tags": [],
  "metadata": {}
}
```

## Admin API

The admin API is available at:

```
GET    /apis/catalogs.otoroshi.io/v1/remote-catalogs           # List all catalogs
POST   /apis/catalogs.otoroshi.io/v1/remote-catalogs           # Create a catalog
GET    /apis/catalogs.otoroshi.io/v1/remote-catalogs/:id       # Get a catalog
PUT    /apis/catalogs.otoroshi.io/v1/remote-catalogs/:id       # Update a catalog
DELETE /apis/catalogs.otoroshi.io/v1/remote-catalogs/:id       # Delete a catalog
```

Additional action endpoints:

```
POST /api/extensions/remote-catalogs/_deploy     # Deploy one or more catalogs
POST /api/extensions/remote-catalogs/_undeploy   # Undeploy one or more catalogs
POST /api/extensions/remote-catalogs/_test       # Dry-run a catalog
```

## Learn more

For detailed information about entity format, supported sources, reconciliation, webhook deployment, and available plugins, see [Remote Catalogs detailed topic](../topics/remote-catalogs.md).
