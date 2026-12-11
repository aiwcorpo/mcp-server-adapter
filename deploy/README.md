# Install mcp-connector

The connector of foreign MCP servers as a container. It runs on any host that the platform can reach; the platform (gateway, broker, portal) is installed separately. One connector serves all foreign servers: you do not copy this directory per server.

## Requirements

- Docker Engine with Compose v2.20 or newer, 1 GiB of memory.
- The domain of the platform, from its operator. This host must reach `https://<platform>` on port 443.
- The platform must reach this host on port 8443, and nothing else should: the manifest of each server
  (`/s/<serverId>/.well-known/mcp-manifest`: server id, version and every tool definition) is served there without a token. Limit the
  port to the gateway with the host firewall, or publish it on one address with `MCP_PUBLISH_ADDRESS` in a `.env` file next to
  `compose.yaml`.
- A network that the connector shares with the foreign servers and nothing else. The servers receive the credential of the calling user.

## Install

1. Fill in the empty values in `mcp-connector.env`:

    ```bash
    MCP_GATEWAY_JWKS_URI=https://<platform>/.well-known/mcp-jwks.json
    MCP_CONNECT_URL=https://<platform>/connections?system={system}
    ```

    Put the addresses of the platform services (broker, identity provider, secret store, database, Redis, administration ports) in `MCP_CONNECTOR_REFUSED_ADDRESSES`: the connector never connects to them, whatever a foreign server entry says.

2. If the foreign servers are not on the default Docker network, add the network under `mcp-connector` and under `networks:` in `compose.yaml`. The servers must not be reachable from the networks of other services.

3. Start the connector:

    ```bash
    docker compose up -d
    ```

4. Read the certificate fingerprint:

    ```bash
    docker compose logs mcp-connector | grep event=tls_certificate
    ```

    Expected: `event=tls_certificate source=generated fingerprint=sha256:...`

5. Send the platform operator the address `https://<this host>:8443` and the fingerprint. The operator sets it as `MCP_CONNECTOR_URL` of the gateway.

The connector generates its certificate on the first start and keeps it in the `state` volume. A new volume means a new certificate and a new approval. `docker compose down -v` deletes the volume.

## Check that it works

```bash
docker compose ps
```

Expected: `mcp-connector` is `healthy`. Every path except `/actuator/health` and `GET /s/<serverId>/.well-known/mcp-manifest` answers 401 without a token from the gateway.

## Add a foreign server

The platform operator does this in the portal, Administration, with a fresh login and OTP:

1. Add a foreign server: the address of the server, how the credential of the user becomes a header, the tools to publish and the limits. The gateway pushes the configuration to the connector, which answers with the certificate the foreign server showed.
2. Approvals: approve the connection to the foreign server after comparing its fingerprint (or accept a certificate that a trusted authority signed).
3. Classify every tool the connector found.
4. In Keycloak, give the users the groups the portal names for the server.

Each user then stores a credential for the system in the portal, Connections.

The limits of a server (concurrent calls, request timeout, response size, result length) are set in the same form; the defaults suit most servers, and each server has its own, so a slow one cannot take the places of another. The README of the repository lists them.

To remove a server, delete it in the portal. The gateway tells the connector, which drops the configuration.

## Common problems

| Symptom | Cause | Fix |
| --- | --- | --- |
| Every server answers `config_missing` | The connector restarted or did not hear from the gateway for 15 minutes | The gateway pushes the configuration again within a minute; check that `MCP_CONNECTOR_URL` is reachable from the gateway |
| Server status `certificate_changed` | The foreign server presented another certificate than the approved one | Compare the new fingerprint and approve it in the portal |
| Server rejected with `connector_policy_mismatch` | The trusted authorities differ between connector and gateway | Give both the same `MCP_CONNECTOR_TRUSTED_CAS` and `MCP_SERVER_TRUSTED_CAS` |
| `foreign_address_refused` | The server resolves to a refused network | Check `MCP_CONNECTOR_REFUSED_ADDRESSES` and the refused list of the gateway |
| The portal waits for the tool list (`foreign_catalog_pending`) | The connector cannot read `tools/list` of the foreign server: wrong address, no shared network, or the server refuses a list without the discovery header | `docker compose logs mcp-connector \| grep event=catalog_build_failed` names the reason (`address_refused`, `http_401`, `timeout`, `unreachable`) |
| A call answers `upstream_unavailable` while the foreign server is up | The server is at its `maxConcurrentCalls`, or is slower than `requestTimeoutMs` | `event=foreign_call_refused` and `event=foreign_call_failed` in the log; raise the limits of that server in the portal |

## Your own certificate

Put a PEM pair or a PKCS12 keystore in `certs/` and set `MCP_TLS_CERT` and `MCP_TLS_KEY`, or `MCP_TLS_KEYSTORE` and `MCP_TLS_STORE_PASSWORD`, in `mcp-connector.env`. A certificate from a CA the gateway trusts, for the host name in the address, is trusted without pinning, and a renewal needs no new approval.

## Closed network

Copy the image to your registry and set it in a `.env` file next to `compose.yaml`:

```bash
MCP_REGISTRY=artifactory.corp.test/mcp
```

## Upgrade from mcp-server-adapter 2.x

The connector replaces one adapter container per foreign server, and a server is no longer configured with environment variables. For each adapter you run:

1. In the portal, add a foreign server with the same data as the old container: the address (`MCP_FOREIGN_URL` and `MCP_FOREIGN_PATH`), the header format (`MCP_FOREIGN_AUTHORIZATION_FORMAT`), the discovery header (`MCP_FOREIGN_DISCOVERY_AUTHORIZATION`), the tool list (`MCP_ADAPTER_TOOLS_INCLUDE`), the prefix (`MCP_ADAPTER_STRIP_PREFIX`) and the schema limits. Choose to take over the existing server so that approved tools keep their approval.
2. Approve the connection to the foreign server.
3. Review the entries that came back for approval and classify them.
4. Check that the tools are approved.
5. Stop the old adapter container and remove its `state` volume.

Environment variables of the old container (`MCP_SERVER_ID`, `MCP_FOREIGN_*`, `MCP_ADAPTER_*`, `MCP_ACCEPTED_CREDENTIAL_TYPES`, `MCP_MANIFEST_OUTPUT_FILE`) are not read by the connector. `MCP_REDIS_*` and `MCP_PAGING_CURSOR_KEY` are read by the platform starter and keep their meaning.
