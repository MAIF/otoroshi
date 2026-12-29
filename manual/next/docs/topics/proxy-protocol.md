---
title: PROXY protocol
---
# PROXY protocol

A TCP (layer 4) load balancer forwards bytes: it does not read the requests, so it cannot add an
`X-Forwarded-For` header to them, and it does not terminate TLS. Behind such a load balancer, Otoroshi only
sees the address of the load balancer, and everything based on the address of the caller (IP allow and block
lists, per-IP quotas, access logs, events, the `${req.ip_address}` expression) works on the wrong one.

The [PROXY protocol](https://www.haproxy.org/download/3.2/doc/proxy-protocol.txt) solves this: the load
balancer writes a small header with the address of the caller at the very start of each connection, before the
TLS handshake. Otoroshi reads the versions 1 (text) and 2 (binary) of this protocol, and uses the address of the
header as the address of the connection.

If your load balancer works at the HTTP level (layer 7), you do not need this: see
[the trusted proxies](./production-checklist.md#declare-your-reverse-proxies-as-trusted-proxies) instead.

## Enable it

Declare the addresses of your load balancers, as Otoroshi sees them:

```conf
otoroshi.options.proxyProtocol {
  from = "10.0.0.10, 10.0.1.0/24"
  required = true
}
```

or with environment variables:

```sh
OTOROSHI_OPTIONS_PROXY_PROTOCOL_FROM="10.0.0.10, 10.0.1.0/24"
OTOROSHI_OPTIONS_PROXY_PROTOCOL_REQUIRED=true
```

| Setting | Environment variable | Default | Description |
|---------|----------------------|---------|-------------|
| `from` | `OTOROSHI_OPTIONS_PROXY_PROTOCOL_FROM` | empty | Comma separated list of IP addresses, CIDR ranges or wildcard patterns. The header is only read on the connections coming from these addresses. When the list is empty, it is never read |
| `required` | `OTOROSHI_OPTIONS_PROXY_PROTOCOL_REQUIRED` | `true` | Whether a connection coming from one of these addresses is closed when it does not start with the header |

These settings are read once, at startup.

:::warning Only declare your load balancers
Whatever connects from one of the `from` addresses chooses the address Otoroshi sees. The connections coming from
any other address are handled as if this protocol did not exist: a header sent by a client that reaches Otoroshi
directly is not believed, and makes its request fail.
:::

## Where it applies

| Port | Supported |
|------|-----------|
| Main HTTP and HTTPS ports | Yes, as long as HTTP/2 is enabled on the server, which is the default |
| [Netty server](./netty-server.md) | Yes, over HTTP/1.1 and HTTP/2 |
| [Custom HTTP listeners](./http-listeners.mdx) | Yes, over HTTP/1.1 and HTTP/2 |
| [TCP services](../entities/tcp-services.md) | Yes, in every TLS mode. The address is the `remote` one of the TCP events. The header is not forwarded to the targets |
| [HTTP/3](./http3.md) | No, it runs over UDP |

The settings are the same for all of these ports. If HTTP/2 is disabled (`OTOROSHI_HTTP2_ENABLED=false`), the main
ports cannot read the header, and Otoroshi logs an error at startup.

## Turn off the trust in `X-Forwarded-For`

A TCP load balancer forwards the headers of the caller untouched, `X-Forwarded-For` included. As
`trustXForwarded` is on by default, a caller could still choose its own address with this header. When nothing
else than TCP load balancers stands in front of Otoroshi, turn `trustXForwarded` off in the global config: the
address of the caller is then always the one of the PROXY protocol header.

If there is also an HTTP proxy or a CDN in front of the load balancer, keep `trustXForwarded` on and declare this
proxy as a [trusted proxy](./production-checklist.md#declare-your-reverse-proxies-as-trusted-proxies). The address
of the PROXY protocol header is then the one compared with the trusted proxies.

## Load balancer examples

### HAProxy

```
frontend https
  mode tcp
  bind *:443
  default_backend otoroshi

backend otoroshi
  mode tcp
  server otoroshi1 10.0.2.1:8443 send-proxy-v2 check
  server otoroshi2 10.0.2.2:8443 send-proxy-v2 check
```

HAProxy also sends the header with its health checks, unless they use another port or address: add
`check-send-proxy` in that case.

### NGINX

```
stream {
  upstream otoroshi {
    server 10.0.2.1:8443;
    server 10.0.2.2:8443;
  }
  server {
    listen 443;
    proxy_pass otoroshi;
    proxy_protocol on;
  }
}
```

## Connections without header

By default, a connection coming from a load balancer has to start with the header. It is closed, and a warning is
logged by `otoroshi-proxy-protocol`, when:

- it starts with something else
- the header is not valid
- the header is not complete after 10 seconds

A connection opened and closed without sending anything, like a TCP health check does, is not logged.

A valid header can come without an address, for instance when the load balancer opens a connection for its own
health checks (the `LOCAL` command of the version 2, or `UNKNOWN` in the version 1). The connection then keeps its
own address.

Set `required` to `false` when something else calls Otoroshi from the same addresses without going through the
load balancer: Kubernetes probes when the load balancer runs on the nodes, or HTTP health checks that do not send
the header. The connections without header are then accepted, with their own address. An invalid or incomplete
header still closes the connection. Protocols where the server speaks first, like SSH or MySQL behind a TCP
service, have to send the header even then: Otoroshi waits for the first bytes of the caller to know whether there
is one, and closes the connection after 10 seconds.

## Check that it works

Otoroshi logs the addresses at startup:

```log
[info] otoroshi-proxy-protocol - the PROXY protocol header is read on the connections from 10.0.0.10, 10.0.1.0/24, it is required
```

`curl` can send the header in version 1, from a machine whose address is in `from`:

```sh
curl --haproxy-protocol https://my-route.oto.tools:8443
```

## Related

- [Production checklist](./production-checklist.md)
- [TLS](./tls.md)
- [Netty server](./netty-server.md)
- [Custom HTTP listeners](./http-listeners.mdx)
- [TCP services](../entities/tcp-services.md)
