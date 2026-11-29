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

- One replica. Configuration, policy data, sessions and one-time token ids are in the memory of the process. After a restart every server answers `409 config_missing` until the gateway pushes its configuration again, which it does at once.
- The connector keeps no state that the gateway cannot push again: a configuration not renewed for 15 minutes is dropped, and a removed one leaves a tombstone for 15 minutes so that a late push does not bring it back.
- Nothing is written to disk except the self-signed certificate of the server port.
- The server gets the credential of the calling user, never a shared one. Keep it on a network that only the connector shares with it.
- Every connection to a foreign server passes the address rule: the refused networks pushed by the gateway plus `MCP_CONNECTOR_REFUSED_ADDRESSES`.

## Configuration

The environment holds only what concerns the process, in `deploy/mcp-connector.env`:

| Variable | Description |
| --- | --- |
| `MCP_GATEWAY_JWKS_URI` | key set of the gateway: `https://<platform>/.well-known/mcp-jwks.json` (required) |
| `MCP_CONNECT_URL` | portal page where a user connects an account: `https://<platform>/connections?system={system}` (required) |
| `MCP_CONNECTOR_REFUSED_ADDRESSES` | CIDR list the connector never connects to, for the addresses of platform services |
| `MCP_CONNECTOR_TRUSTED_CAS` | PEM files of certificate authorities added to the JVM store for the `ca` TLS mode; the gateway needs the same set |
| `MCP_CONNECTOR_MAX_IN_FLIGHT`, `MCP_CONNECTOR_MAX_IN_FLIGHT_BYTES` | operations in flight and the bytes they may reserve, shared by all servers (64 and 268435456) |

Own certificate and the plain-http option are described in the same file.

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

The acknowledgement carries the revision, whether the push was accepted, the `configId`, the `trustDigest` of the trusted authorities, the state of the leg to the foreign server (`ok`, `address_refused`, `unreachable`, `tls_handshake_failed`, `certificate_changed`) with the certificate it showed, and the state of the catalog. Rejection reasons: `revision_mismatch`, `server_id_mismatch`, `system_mismatch`, `limits_over_budget`, `schema_invalid`.

## Build

```bash
export JAVA_HOME=<path to JDK 25>
./mvnw -B verify
```

The jar is `target/mcp-connector.jar`; `docker build -t mcp-connector:dev .` builds the image. The tests need no Docker. Working on the code: [CONTRIBUTING.md](CONTRIBUTING.md).

## More

- [deploy/README.md](deploy/README.md): installation, adding a server to the platform, upgrade from mcp-server-adapter 2.x
- [CHANGELOG.md](CHANGELOG.md), [SECURITY.md](SECURITY.md)

Apache License 2.0.
