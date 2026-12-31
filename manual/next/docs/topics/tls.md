---
title: TLS
sidebar_position: 26
---
# TLS

Otoroshi manages TLS certificates dynamically. Once a certificate is imported or created in Otoroshi, it can immediately be used to serve HTTPS requests, to perform mTLS calls to backends, or to sign and verify JWT tokens. Certificates are stored in the Otoroshi datastore and synchronized across cluster nodes.

## TLS termination

Any certificate added to Otoroshi with a valid CN and/or SANs can be used within seconds to serve HTTPS requests. Otoroshi uses a dynamic TLS engine based on SNI (Server Name Indication) to select the right certificate for each incoming connection.

If you import a certificate **without a private key**, it will be treated as a trusted CA (useful for backend mTLS verification or client certificate validation).

### Client authentication (mTLS)

By default, Otoroshi uses the `Dynamic` client authentication mode. In this mode, the actual mTLS behavior is **read from the global configuration at each TLS handshake**, which means it can be changed at runtime without restarting Otoroshi. This also works correctly in cluster mode, since the global configuration is synchronized between leader and worker nodes.

The static configuration key is:

```conf
otoroshi.ssl.fromOutside.clientAuth = "Dynamic"
```

| Mode | Env variable | Description |
|------|--------------|-------------|
| `None` | `SSL_OUTSIDE_CLIENT_AUTH=None` | No client certificate requested. Default for best performance |
| `Want` | `SSL_OUTSIDE_CLIENT_AUTH=Want` | Client certificate is requested but not required. If provided, it is validated |
| `Need` | `SSL_OUTSIDE_CLIENT_AUTH=Need` | Client certificate is required. Connections without a valid client certificate are rejected |
| `Dynamic` | `SSL_OUTSIDE_CLIENT_AUTH=Dynamic` | The actual mode (`None`, `Want`, or `Need`) is read from the global configuration `tlsSettings.clientAuth` at each handshake. This is the default |

You can also set this via:

```sh
OTOROSHI_SSL_OUTSIDE_CLIENT_AUTH=Dynamic
```

For the Netty server specifically:

```sh
OTOROSHI_SSL_OUTSIDE_NETTY_CLIENT_AUTH=Dynamic
```

### Dynamic mTLS via global configuration

When `clientAuth` is set to `Dynamic` (the default), the actual mTLS mode is controlled by the `tlsSettings` section of the global configuration entity. This can be updated at runtime via the admin API or the Danger Zone in the UI.

The global configuration `tlsSettings` object controls:

| Property | Type | Default | Description |
|----------|------|---------|-------------|
| `clientAuth` | string | `None` | mTLS mode applied at TLS handshake time: `None`, `Want`, or `Need` |
| `defaultDomain` | string | `null` | Default domain used when no certificate matches the SNI. If set, the certificate for this domain is used as fallback |
| `randomIfNotFound` | boolean | `false` | If `true` and no certificate matches, a random certificate is used instead of failing |
| `includeJdkCaServer` | boolean | `true` | Include JDK built-in CAs when validating client certificates (server-side mTLS). Set to `false` to only trust Otoroshi-managed CAs |
| `includeJdkCaClient` | boolean | `true` | Include JDK built-in CAs when calling backends over TLS (client-side). Set to `false` to only trust Otoroshi-managed CAs |
| `trustedCAsServer` | array of string | `[]` | List of Otoroshi certificate IDs to present as trusted CAs during mTLS handshake. When not empty (and `includeJdkCaServer` is `false`), only these CAs are trusted for client certificate validation |
| `strictBackendServerValidation` | boolean | `true` (`false` for an installation upgraded from a version without it) | Refuse the certificates that no trusted CA signed: the ones of the backends, and the ones of the clients when `clientAuth` is on. A change is applied to the running instances within a few seconds. A write of the global config without this field keeps the stored value |
| `bannedAlpnProtocols` | object | `{}` | Map of domain names to lists of banned ALPN protocols. Useful to force HTTP/1.1 on specific domains |

#### Example: enable mTLS via admin API

```sh
curl -X PATCH 'http://otoroshi-api.oto.tools:8080/api/globalconfig' \
  -H 'Content-Type: application/json' \
  -u admin-api-apikey-id:admin-api-apikey-secret \
  -d '{
    "tlsSettings": {
      "clientAuth": "Need",
      "includeJdkCaServer": false,
      "trustedCAsServer": ["otoroshi-intermediate-ca", "my-custom-ca-id"]
    }
  }'
```

This immediately changes the mTLS mode for all new connections, including on cluster worker nodes once they sync the global config.

#### Example: disable mTLS

```sh
curl -X PATCH 'http://otoroshi-api.oto.tools:8080/api/globalconfig' \
  -H 'Content-Type: application/json' \
  -u admin-api-apikey-id:admin-api-apikey-secret \
  -d '{
    "tlsSettings": {
      "clientAuth": "None"
    }
  }'
```

### Trusted CAs for server-side mTLS

The list of CAs presented to clients during the mTLS handshake comes from two sources combined:

1. **Global config**: `tlsSettings.trustedCAsServer` (certificate IDs, updatable at runtime)
2. **Static config**: `otoroshi.ssl.trust.server_cas` (certificate IDs in the config file)

```conf
otoroshi.ssl.trust {
  server_cas = ["my-ca-cert-id-1", "my-ca-cert-id-2"]
  # or as a comma-separated string via env variable:
  server_cas_str = ${?OTOROSHI_SSL_TRUST_SERVER_CAS}
}
```

When `includeJdkCaServer` is `true` (default), JDK built-in CAs are also included in the trust store. Set it to `false` if you want a strict, Otoroshi-only trust store.

:::warning Several organizations on the same instance
Without any CA in those two lists, the handshake trusts **every certificate of the store, whatever its organization**: somebody who can write certificates in one organization can add a CA of their own, and the handshake accepts the client certificates it signs, on every domain. Fill `trustedCAsServer` with the CAs that every organization trusts when several organizations share an instance.

The plugins that read the client certificate (`NgHasClientCertValidator`, `NgHasClientCertMatchingApikeyValidator`, `NgHasClientCertMatchingValidator`, `NgCertificateAsApikey`, `NgClientCertApikeyExtractor`) and the mTLS plans of the APIs restrict it further, whatever the handshake accepted:

- with `trusted_ca_refs` (certificate IDs) in their configuration, the chain of the client has to lead to one of those certificates;
- without it, the chain has to lead to a certificate that the organization of the route can read: one of its own, one of the organization `*`, a CA generated by Otoroshi, or a CA of the JDK when `includeJdkCaServer` is `true`. This applies when the handshake validates the chains (`strictBackendServerValidation`), when no CA is named in the two lists above, and when the store has certificates of other organizations.

A CA of the organization `default` used by the routes of another organization has to be moved to `*`, or named in one of those settings. The rest of the engine (the headers sent to the backends, the expression language, the validation over HTTP) sees the certificate the handshake accepted.
:::

## TLS termination configuration

You can configure TLS termination statically using the configuration file. All settings are under `otoroshi.ssl`:

```conf
otoroshi.ssl {
  # Cipher suites for TLS termination (defaults to JDK 11 suite)
  cipherSuites = ${otoroshi.ssl.cipherSuitesJDK11}

  # TLS protocol versions (defaults to modern: TLSv1.3 + TLSv1.2)
  protocols = ${otoroshi.ssl.modernProtocols}

  # Available protocol presets:
  # modernProtocols = ["TLSv1.3", "TLSv1.2"]
  # protocolsJDK11 = ["TLSv1.3", "TLSv1.2", "TLSv1.1", "TLSv1"]
  # protocolsJDK8 = ["SSLv2Hello", "TLSv1", "TLSv1.1", "TLSv1.2"]

  # Key exchange groups (TLS named groups) accepted when otoroshi terminates TLS.
  # Defaults to the post-quantum hybrid groups followed by the classical ones
  namedGroups = ${otoroshi.ssl.postQuantumHybridWithClassicalFallbacksNamedGroups}
  # or as a comma-separated string via env variable (takes precedence):
  namedGroupsStr = ${?OTOROSHI_SSL_NAMED_GROUPS}

  # Key exchange groups offered when otoroshi calls backends over TLS
  outboundNamedGroups = ${otoroshi.ssl.postQuantumHybridWithClassicalFallbacksNamedGroups}
  # or as a comma-separated string via env variable (takes precedence):
  outboundNamedGroupsStr = ${?OTOROSHI_SSL_OUTBOUND_NAMED_GROUPS}

  # Available named groups presets:
  # postQuantumHybridOnlyNamedGroups = ["X25519MLKEM768", "SecP256r1MLKEM768", "SecP384r1MLKEM1024"]
  # postQuantumHybridWithClassicalFallbacksNamedGroups = ["X25519MLKEM768", "SecP256r1MLKEM768", "SecP384r1MLKEM1024", "x25519", "secp256r1", "secp384r1", "secp521r1", "x448", "ffdhe2048", "ffdhe3072", "ffdhe4096"]

  # JDK cacert trust store
  cacert {
    path = "$JAVA_HOME/lib/security/cacerts"
    password = "changeit"
  }

  # mTLS mode for incoming connections
  fromOutside {
    clientAuth = "Dynamic"
    clientAuth = ${?SSL_OUTSIDE_CLIENT_AUTH}
    clientAuth = ${?OTOROSHI_SSL_OUTSIDE_CLIENT_AUTH}
  }

  # Trust settings
  trust {
    all = false                                       # Trust ALL CAs (dangerous, for dev only)
    all = ${?OTOROSHI_SSL_TRUST_ALL}
    server_cas = []                                   # Static trusted CA IDs for mTLS
    server_cas_str = ${?OTOROSHI_SSL_TRUST_SERVER_CAS}  # Comma-separated CA IDs
  }

  # Custom root CA for Otoroshi (replaces auto-generated)
  rootCa {
    ca = ${?OTOROSHI_SSL_ROOTCA_CA}         # PEM CA certificate
    cert = ${?OTOROSHI_SSL_ROOTCA_CERT}     # PEM certificate
    key = ${?OTOROSHI_SSL_ROOTCA_KEY}       # PEM private key
    importCa = false
    importCa = ${?OTOROSHI_SSL_ROOTCA_IMPORTCA}
  }

  # Initial certificates for bootstrapping (useful for cluster workers)
  initialCacert = ${?OTOROSHI_INITIAL_CACERT}
  initialCert = ${?OTOROSHI_INITIAL_CERT}
  initialCertKey = ${?OTOROSHI_INITIAL_CERT_KEY}
  initialCertImportCa = ${?OTOROSHI_INITIAL_CERT_IMPORTCA}
}
```

### Key exchange groups and post-quantum TLS

The `namedGroups` setting lists the key exchange groups (the TLS "named groups") Otoroshi accepts when it terminates TLS. The default list puts the hybrid post-quantum groups (`X25519MLKEM768`, `SecP256r1MLKEM768` and `SecP384r1MLKEM1024`) first, followed by the classical ones. TLS 1.3 clients that support post-quantum key exchange use it, and the others keep working as before.

Over HTTPS, the setting is applied on JDK 25.0.5 and later (the post-quantum hybrid groups of JEP 527 were backported to the JDK 25 updates) and on JDK 27 and later. On older JDKs, JDK 26 included, it is ignored and the JVM defaults apply. The default Docker image runs on JDK 25, the current Java LTS, and gets post-quantum key exchange over HTTPS from JDK 25.0.5. Over HTTP/3, the QUIC TLS stack applies the groups it supports, including `X25519MLKEM768`, on any JDK. The `OTOROSHI_SSL_NAMED_GROUPS` env variable (comma-separated) takes precedence over `namedGroups`. Both are read at startup. [Custom HTTP listeners](./http-listeners.mdx) can set their own list with their `namedGroups` field.

The `outboundNamedGroups` setting (`OTOROSHI_SSL_OUTBOUND_NAMED_GROUPS`) lists the groups Otoroshi offers when it calls backends over TLS, with the same default. It is kept apart from `namedGroups`, so that refusing classical clients does not cut the backends that only support classical key exchanges.

See [Post-quantum TLS](./post-quantum-tls.mdx) for the details, the hybrid-only mode, the outbound calls and how to check what a client negotiates.

### TLS termination settings in the UI

In the Danger Zone (`/bo/dashboard/dangerzone`), the **TLS Settings** section lets you configure:

* **Default domain**: the domain whose certificate is used when no SNI match is found
* **Random if not found**: use a random certificate when no SNI match is found (instead of failing)
* **Trust JDK CAs (client)**: include JDK built-in CAs when calling backends
* **Trust JDK CAs (server)**: include JDK built-in CAs when validating client certificates in mTLS
* **Trusted CAs (server)**: select specific Otoroshi CA certificates to present during mTLS handshake

## Auto-generated certificates

Otoroshi can automatically generate TLS certificates on the fly for domains that don't have one, without losing the incoming request. This is configured in the Danger Zone under **Auto Generate Certificates** or via the global config.

| Property | Type | Default | Description |
|----------|------|---------|-------------|
| `enabled` | boolean | `false` | Enable automatic certificate generation |
| `caRef` | string | `null` | ID of the CA certificate used to sign auto-generated certificates. The client must trust this CA |
| `allowed` | array of string | `["*"]` | Regex patterns for domains allowed to trigger auto-generation |
| `notAllowed` | array of string | `[]` | Regex patterns for domains that must NOT trigger auto-generation (takes precedence over `allowed`) |
| `replyNicely` | boolean | `false` | When a domain is not allowed, reply with a human-readable error instead of a TLS error |

### Example: enable auto-cert in global config

```json
{
  "autoCert": {
    "enabled": true,
    "caRef": "otoroshi-intermediate-ca",
    "allowed": [".*\\.my-domain\\.com"],
    "notAllowed": ["admin\\.my-domain\\.com"],
    "replyNicely": true
  }
}
```

When a request arrives for `api.my-domain.com` and no matching certificate exists, Otoroshi generates one on the fly using the referenced CA and serves the response without dropping the connection.

## Backend TLS and mTLS

For each backend target, you can configure TLS behavior independently using the `tls_config` (or `tlsConfig`) object on the target or backend.

| Property | JSON key | Type | Default | Description |
|----------|----------|------|---------|-------------|
| `enabled` | `enabled` | boolean | `false` | Enable custom TLS settings for this backend |
| `certs` | `certs` | array of string | `[]` | Otoroshi certificate IDs to use as client certificates for mTLS to the backend |
| `trustedCerts` | `trusted_certs` | array of string | `[]` | Otoroshi certificate IDs to trust as CAs for verifying the backend's certificate |
| `loose` | `loose` | boolean | `false` | Skip hostname verification (useful for backends with self-signed certs) |
| `trustAll` | `trust_all` | boolean | `false` | Trust any CA (dangerous, for dev/test only) |

### Example: backend mTLS configuration

```json
{
  "backend": {
    "targets": [
      {
        "hostname": "secure-api.internal",
        "port": 443,
        "tls": true,
        "tls_config": {
          "enabled": true,
          "certs": ["my-client-cert-id"],
          "trusted_certs": ["internal-ca-id"],
          "loose": false,
          "trust_all": false
        }
      }
    ]
  }
}
```

This configuration tells Otoroshi to:

1. Present the certificate `my-client-cert-id` as the client certificate to the backend
2. Only trust the CA `internal-ca-id` when verifying the backend's TLS certificate
3. Perform strict hostname verification

### Which HTTP client calls a backend with a TLS config

By default, a target with `tls_config.enabled` is called with the Pekko HTTP client (or the Netty client when the route or the configuration asks for it), while the targets without TLS config use the default HTTP client (Play WS, backed by async-http-client).

Setting `otoroshi.ssl.wsClientTlsIdentities.enabled` (`OTOROSHI_SSL_WS_CLIENT_TLS_IDENTITIES_ENABLED`) to `true` calls them with the default HTTP client too. Each TLS identity (client certificates, trusted certificates, `trust_all` and `loose`) gets its own client and connection pool, built from the default client and running on its event loop: a connection opened with a client certificate is never reused with another one, two routes calling the same host with different client certificates use two pools, and two routes with the same TLS config share one. The `outboundNamedGroups` are offered on these connections too.

| Setting | Env. variable | Default | Description |
|---------|---------------|---------|-------------|
| `enabled` | `OTOROSHI_SSL_WS_CLIENT_TLS_IDENTITIES_ENABLED` | `false` | Call the backends with a TLS config with the default HTTP client |
| `idleTimeout` | `OTOROSHI_SSL_WS_CLIENT_TLS_IDENTITIES_IDLE_TIMEOUT` | `600000` | A TLS identity unused for this long is released (in milliseconds), once its last connection is free |
| `maxClients` | `OTOROSHI_SSL_WS_CLIENT_TLS_IDENTITIES_MAX_CLIENTS` | `1000` | The max number of TLS identities kept at the same time |

Some calls keep the Pekko HTTP client even when it is enabled:

* the TLS configs without any client certificate, trusted certificate or `trust_all` (`loose` alone included): they rely on the global client context, which trusts the certificates of Otoroshi
* the targets with an `ip_address`, that the default HTTP client would not use
* the routes using the Pekko HTTP or the Netty client explicitly, and the configurations forcing one of them everywhere
* HTTP/2 and HTTP/3 targets, which always use the Netty client

Like for the targets without TLS config, the per route `connectionTimeout` and `idleTimeout` of the client settings do not apply to the default HTTP client.

## Forwarding the client certificate to backends

When Otoroshi terminates mTLS at the edge, the TLS handshake stops at the gateway and the upstream application never sees the underlying socket. The backend, however, often still needs to know **which** certificate was presented — to authorize the call, attach identity to audit logs, enforce per-client quotas, or feed downstream tracing. Otoroshi ships several plugins to forward that information; the standards-compliant one is `NgRfc9440ClientCertHeader`.

### RFC 9440 — `Client-Cert` / `Client-Cert-Chain` headers

The **Client certificate header (RFC 9440)** plugin (`cp:otoroshi.next.plugins.NgRfc9440ClientCertHeader`) implements [RFC 9440](https://datatracker.ietf.org/doc/rfc9440/), which defines two standardized headers a TLS-terminating reverse proxy can use to convey the validated client certificate to its upstream:

* `Client-Cert` — the end-entity (leaf) certificate, base64-encoded DER, wrapped as a structured-field byte sequence (RFC 8941)
* `Client-Cert-Chain` — the chain of intermediates (the leaf is **not** repeated), as a structured-field list of byte sequences

The structured-field byte sequence form is the base64 DER surrounded by two colons:

```http
Client-Cert: :MIIBqDCCAU2gAwIBAgIBBzAKBggqhkjOPQQDAjA...:
Client-Cert-Chain: :MIIBczCCARigAwIBAgIBBzAKBggqhkjOPQQ...:, :MIIBcz...:
```

For every incoming request, the plugin:

1. **Strips** any `Client-Cert` / `Client-Cert-Chain` header that was already present on the original request — RFC 9440 §3 explicitly requires this so an untrusted client cannot spoof a header that the backend treats as a trusted source of identity.
2. If the TLS handshake produced a client certificate, **injects** the encoded leaf as `Client-Cert`.
3. If `send_chain` is enabled and the chain has more than just the leaf, **injects** the intermediates as `Client-Cert-Chain`.

When the request was not mutually authenticated, no header is added (but the strip step still happens).

The older **Client certificate header** plugin (`cp:otoroshi.next.plugins.NgClientCertChainHeader`), with its own header names and formats, strips its three headers in the same way, the ones it is not configured to send included.

#### Configuration

| Key | Type | Default | Description |
|-----|------|---------|-------------|
| `send_chain` | boolean | `true` | Also emit `Client-Cert-Chain` for the intermediates when the chain contains more than the leaf certificate. Set to `false` if the upstream only consumes the leaf |

#### Example: enabling on a route

```json
{
  "frontend": { "domains": ["mtls-api.my-domain.com"] },
  "plugins": [
    {
      "plugin": "cp:otoroshi.next.plugins.NgRfc9440ClientCertHeader",
      "config": { "send_chain": true }
    }
  ]
}
```

Combined with `clientAuth = "Need"` (see [Client authentication (mTLS)](#client-authentication-mtls)), every request that reaches the upstream will carry the validated certificate as a structured header.

#### Decoding the header in the backend

Because the encoded value is just `:` + base64 DER + `:`, parsing it is trivial in any language. Java/Scala:

```java
String header = request.getHeader("Client-Cert"); // ":MIIBqD...:"
String b64    = header.substring(1, header.length() - 1);
byte[] der    = java.util.Base64.getDecoder().decode(b64);
X509Certificate cert = (X509Certificate) java.security.cert.CertificateFactory
  .getInstance("X.509")
  .generateCertificate(new java.io.ByteArrayInputStream(der));
```

Node.js (using the built-in `crypto.X509Certificate`):

```js
const raw = req.headers['client-cert'];
const der = Buffer.from(raw.slice(1, -1), 'base64');
const cert = new crypto.X509Certificate(der);
console.log(cert.subject, cert.issuer, cert.validTo);
```

#### Typical usage patterns

* **Edge mTLS, app-level authorization.** Otoroshi handles the TLS handshake and authenticates the client at the edge; the backend reads `Client-Cert`, extracts the subject DN, and applies its own RBAC. The app stays cleanly out of the TLS machinery.
* **Audit and tracing.** The backend logs the certificate subject or fingerprint on every call so security teams can correlate calls to specific client identities even when the call goes through several internal hops.
* **Migration from / coexistence with NGINX or Envoy.** Both NGINX (`ssl_client_escaped_cert` + a custom header) and Envoy (`forward_client_cert_details`) can produce RFC 9440 headers. Putting Otoroshi in front of (or behind) such a deployment lets the backend keep a single parsing path.
* **Vendor-neutral integration.** Frameworks that ship native support for RFC 9440 (notably Spring Security's `X509AuthenticationFilter` with a header preprocessor, recent Istio/Envoy filters, and the Apache HTTP Server `mod_ssl` forward-cert option) will pick the header up without any glue code.
* **Multi-hop deployments.** When several proxies sit in front of the backend, only the **outermost** trust boundary should set this header — and every intermediate proxy should keep stripping/re-injecting it. The "strip-before-inject" semantics of the plugin make Otoroshi safe to chain in either position.

#### Comparison with the legacy `NgClientCertChainHeader` plugin

Otoroshi also ships the older **Client certificate header** plugin (`NgClientCertChainHeader`) which can forward the cert as `X-Client-Cert-Pem` (inline PEM), `X-Client-Cert-DNs` (JSON array of subject DNs), and `X-Client-Cert-Chain` (JSON array of subject/issuer/serial/validity). Use the RFC 9440 plugin when:

* you want a header format other tools and frameworks already understand;
* you prefer a compact DER payload over inline PEM (which often gets mangled by intermediate logs);
* you need a single, standards-anchored contract with the upstream.

Use the legacy plugin when the backend specifically expects Otoroshi's JSON metadata fields (subject CN, issuer CN, `notAfter`, etc.) and re-implementing them on top of the DER would be wasteful.

The two plugins can also be combined: the RFC 9440 plugin gives the upstream a faithful copy of the certificate, while the legacy plugin offers pre-extracted metadata convenient for header-based routing or log enrichment.

## Key pair for JWT signing and verification

Certificates can also be used as key pairs for signing and verifying JWT tokens. To use a certificate as a key pair, mark it with the `keypair` flag on the certificate page or via the admin API.

Once marked as a key pair, it can be referenced in [JWT verifiers](../entities/jwt-verifiers.md) for token signing and verification using RSA or ECDSA algorithms.

Key pairs with the `exposed` flag set to `true` are published on the JWKS endpoint. See [PKI - Exposed public keys](./pki.md#exposed-public-keys-jwks-) for details.

## Related

* [Post-quantum TLS](./post-quantum-tls.mdx) - Hybrid post-quantum key exchange (ML-KEM) for TLS 1.3
* [PKI](./pki.md) - Certificate management, generation, OCSP, and JWKS
* [Certificates](../entities/certificates.md) - Certificate entity reference
* [End-to-end mTLS](../tutorials/end-to-end-mtls.md) - Step-by-step mTLS guide
* [TLS termination with your own certificates](../tutorials/tls-termination-using-own-certificates.mdx) - Custom TLS termination how-to
* [Let's Encrypt](../tutorials/tls-using-lets-encrypt.md) - Automatic certificate provisioning
* [Custom HTTP Listeners](./http-listeners.mdx) - Per-listener TLS and mTLS settings
