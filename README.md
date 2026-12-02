# mcp-connector

Part of [MCP Platform](https://github.com/aiwcorpo/mcp-platform), a self-hosted MCP gateway for companies. Documentation: [mcp.aiwcorpo.pl](https://mcp.aiwcorpo.pl/).

One process that puts third-party MCP servers, ones whose code you do not control, behind the aiwcorpo MCP gateway. For platform operators who want to connect ready-made open source or vendor servers.

The connector holds no server settings of its own. An administrator adds a foreign server in the portal (address, how the credential becomes a header, which tools to publish, limits); the gateway pushes that configuration to the connector, which reads the tool list of the foreign server, serves it to the gateway as a manifest and forwards each call with the credential of the user who made it. One connector serves any number of foreign servers, each under its own path `/s/<serverId>/`.

## Quick start

```bash
cd deploy
# fill in MCP_GATEWAY_JWKS_URI and MCP_CONNECT_URL in mcp-connector.env
docker compose up -d
docker compose logs mcp-connector | grep event=tls_certificate
```

Then the platform operator sets `MCP_CONNECTOR_URL` of the gateway to `https://<this host>:8443`, adds the foreign server in the portal and approves the connection. Full steps: [deploy/README.md](deploy/README.md).

## What to expect

- One replica. Configuration, policy data, catalogs and one-time token ids are in the memory of the process. After a restart every server answers `409 config_missing` until the gateway pushes its configuration again, which it does at once.
- The connector keeps no state that the gateway cannot push again: a configuration not renewed for 15 minutes is dropped, and a removed one leaves a tombstone for 15 minutes so that a late push does not bring it back.
- Nothing is written to disk except the self-signed certificate of the server port.
- The foreign server gets the credential of the calling user, never a shared one, and nothing else of the request: no internal token, no `X-MCP-*` header, no cookie. Keep it on a network that only the connector shares with it.
- Every connection to a foreign server passes the address rule: the refused networks pushed by the gateway plus `MCP_CONNECTOR_REFUSED_ADDRESSES`. The rule is applied before each operation, not only when a configuration arrives.
- Only tools are served. Resources, resource templates and prompts of a foreign server are not read into the catalog and `resources/*`, `prompts/*`, `completion/*` and `logging/*` answer JSON-RPC `-32601`.

## Process settings

The environment holds only what concerns the process, in `deploy/mcp-connector.env`:

| Variable | Description |
| --- | --- |
| `MCP_GATEWAY_JWKS_URI` | key set of the gateway: `https://<platform>/.well-known/mcp-jwks.json` (required) |
| `MCP_CONNECT_URL` | portal page where a user connects an account: `https://<platform>/connections?system={system}` (required) |
| `MCP_CONNECTOR_REFUSED_ADDRESSES` | CIDR list the connector never connects to, for the addresses of platform services |
| `MCP_CONNECTOR_TRUSTED_CAS` | PEM files of certificate authorities added to the JVM store for the `ca` TLS mode; the gateway needs the same set |
| `MCP_CONNECTOR_MAX_IN_FLIGHT`, `MCP_CONNECTOR_MAX_IN_FLIGHT_BYTES` | operations in flight and the bytes they may reserve, shared by all servers (64 and 268435456) |

Own certificate and the plain-http option are described in the same file.

## Settings of a foreign server

These come from the gateway in the body of the push, from what the administrator entered in the portal. None of them is read from the environment.

| Setting | Meaning | Default |
| --- | --- | --- |
| `foreign.url` | the MCP endpoint of the foreign server; it never changes during an operation, whatever the server answers | required |
| `foreign.allowPlainHttp` | allows an `http` address | `false` |
| `foreign.tls.approved` | approved connection: `ca` (chain to a trusted authority and the host name in the certificate), `pinned` (the approved certificate itself) or `plain`; `null` until approved. Each server has a TLS context of its own | `null` |
| `auth.mode` | `none`, `user-secret`, `service-account` or `token-exchange`; every mode with a credential takes it from `X-MCP-Credential` | required |
| `auth.header` | name and template of the header sent with a call, for example `Authorization` and `Bearer {credential}`; one `{credential}` and at most one `{scheme}` | required unless `none` |
| `discovery` | one header sent with the lists of the catalog and never with a call; held in memory only | none |
| `addressPolicy.refused` | networks refused for this server, up to 256 | empty |
| `tools.include`, `tools.stripPrefix` | foreign tool names to publish (absent means all that can be bounded, an empty list none) and a prefix removed from each name | all, none |
| `schemaLimits` | bounds put on the schemas of the tools: `stringMaxLength` 4096, `arrayMaxItems` 100, `numberMinimum` and `numberMaximum` (32-bit range), `descriptionMaxLength` 2000, `propertyDescriptionMaxLength` 1000, `enumValueMaxLength` 256, `schemaMaxNodes` 2000, `stringMaxLengthByProperty` | as listed |

## Limits

A slow or hostile foreign server must not starve the others, so every server has its own bounds, pushed in `limits`:

| Limit | Meaning | Default and range |
| --- | --- | --- |
| `maxConcurrentCalls` | operations in flight for this server; the next one is refused with `upstream_unavailable` without calling the server | 8, 1 to 64 |
| `requestTimeoutMs` | one deadline per exchange, covering headers and body, so a stream that stays open or trickles bytes ends there | 30000, 1000 to 60000 |
| `maxResponseBytes` | the most one answer may have; more is an error, not a cut result | 2097152, 65536 to 16777216 |
| `maxResultChars` | the text of a result is cut to this length | 100000, 1000 to 1000000 |

A configuration is rejected with `limits_over_budget` when `maxConcurrentCalls * maxResponseBytes` is more than half of the process byte budget. At run time an operation (call or catalog build) also needs a place in the process: fewer than `MCP_CONNECTOR_MAX_IN_FLIGHT` operations in flight and its `maxResponseBytes` inside `MCP_CONNECTOR_MAX_IN_FLIGHT_BYTES`.

The connection to a foreign server is hardened the same way for every server: one MCP session per operation, closed after it and never shared between users; no redirects (a `3xx` is an error, because it would carry the credential elsewhere); no cookies; a list is read for at most 20 pages and 500 entries; a request of the foreign server to the client (`sampling`, `elicitation`, `roots`, anything else) is answered with `-32601` and not carried out.

## The catalog

After each accepted push the connector reads `tools/list` of the foreign server in the background, bounds each schema, and builds the manifest of the server: `source: adapter`, no risk and no action (the administrator classifies at approval), annotations written from the hints of the foreign server (`readOnlyHint`, `destructiveHint`, a destructive word in the name) as a hint only, and a definition hash per tool. The `version` of the manifest is the `serverInfo.version` the foreign server reported in its initialize result (a leading `v` dropped); the schema takes a SemVer there, so a version that is none becomes `0.0.0+<its text, cut and limited to build-metadata characters>`, and a server that reports none is `0.0.0`. The version of the connector itself is not in the manifest (the schema is closed): it is in `serverInfo.version` of the connector's own MCP endpoint and in the log line `event=connector_version` at start. A tool is left out, logged and counted in `catalog.skipped` when its name is not snake_case, two tools get the same name after the prefix is removed, its schema cannot be bounded, or it declares `confirmation_code`. The catalog is rebuilt every 300 seconds, or every 30 seconds while a server has none; a failed rebuild keeps the last good manifest. `tools/list` and the manifest are answered from the catalog, never from a live request.

Before the connection is approved only the catalog is built, with the certificate shown and without a credential; the discovery header leaves only when the certificate passes the `ca` check.

## Behaviour for the gateway

| Request under `/s/<serverId>/` | Answer |
| --- | --- |
| segment is not a server id, or any path at the origin | `404`, no body |
| `GET .../.well-known/mcp-manifest` without a configuration | `409 {"error":"config_missing","serverId":...}` |
| the same, configuration held, catalog not built yet | `503 {"error":"catalog_pending"}` |
| `POST .../.well-known/mcp-connector-config` | `200` with the acknowledgement, or `400 {"error":"config_rejected","reason":...}` |
| `DELETE .../.well-known/mcp-connector-config` | `204`, also when nothing was held |
| any other authenticated path, no configuration | `409 config_missing`, after the token check |
| `.../mcp` before the connection is approved | `503 {"error":"connection_not_approved"}` |
| `POST .../mcp`: `initialize`, `ping`, `tools/list` | answered from the catalog; `503 catalog_pending` for the list while there is none |
| `POST .../mcp`: `tools/call` | forwarded to the foreign server; failures are the usual tool errors (`credential_required`, `invalid_argument`, `access_denied`, `not_found_or_denied`, `upstream_unavailable`, `internal_error`) |
| `POST .../mcp`: anything else | JSON-RPC `-32601` |

The acknowledgement carries the revision, whether the push was accepted, the `configId`, the `trustDigest` of the trusted authorities, the state of the leg to the foreign server (`ok`, `address_refused`, `unreachable`, `tls_handshake_failed`, `certificate_changed`) with the certificate it showed, and the state of the catalog (`pending`, `ready`, `failed`, with the time of the last build and the number of skipped entries). Rejection reasons: `revision_mismatch`, `server_id_mismatch`, `system_mismatch`, `limits_over_budget`, `schema_invalid`.

## Build

```bash
export JAVA_HOME=<path to JDK 25>
./mvnw -B verify
```

The jar is `target/mcp-connector.jar`; `docker build -t mcp-connector:dev .` builds the image. The tests need no Docker; those that start stub servers need a private IPv4 address on the host, because the address rule refuses loopback, and skip themselves without one. Working on the code: [CONTRIBUTING.md](CONTRIBUTING.md).

## More

- [deploy/README.md](deploy/README.md): installation, adding a server to the platform, upgrade from mcp-server-adapter 2.x
- [CHANGELOG.md](CHANGELOG.md), [SECURITY.md](SECURITY.md)

Apache License 2.0.
