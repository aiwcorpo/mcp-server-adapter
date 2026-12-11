# Changelog

Format: SemVer versions, newest first.

## Unreleased (3.0.0)

mcp-server-adapter is now mcp-connector: one process in front of many foreign MCP servers instead of one container per server. Built on
`mcp-platform-starter` 5.1.0 in multi-server mode and `mcp-contracts` 9.0.0. Needs gateway 3.0.0 and starter 5.1.0.

- Agents: the gateway's `allowedAgentClients` in the policy data and `pty` in the internal JWT are judged by the starter for every foreign
  server: an agent or delegated call needs its client in `allowedAgentClients`, a human call in `allowedClients`, and a refused caller never
  reaches the foreign server. Covered by a connector test.
- Renamed: artifact `mcp-connector`, Java package `pl.aiwcorpo.mcp.connector`, image `ghcr.io/aiwcorpo/mcp-connector`, Compose service
  and env file `mcp-connector`, metric `mcp_connector_foreign_failures_total`.
- Breaking: the single-server mode configured from environment variables is gone. `MCP_SERVER_ID`, `MCP_FOREIGN_URL`,
  `MCP_FOREIGN_PATH`, `MCP_FOREIGN_AUTHORIZATION_FORMAT`, `MCP_FOREIGN_DISCOVERY_AUTHORIZATION`, `MCP_FOREIGN_STARTUP_WAIT`,
  `MCP_FOREIGN_SSL_BUNDLE`, `MCP_FOREIGN_ALLOW_PLAIN_HTTP`, `MCP_ADAPTER_TOOLS_INCLUDE`, `MCP_ADAPTER_STRIP_PREFIX`,
  `MCP_ACCEPTED_CREDENTIAL_TYPES`, `MCP_MANIFEST_OUTPUT_FILE`, `MCP_REDIS_*` and `MCP_PAGING_CURSOR_KEY` are not read. The Compose demo
  fragment and the IntelliJ run configurations are removed.
- Migration: in the portal add the foreign server with the same data as the old container (take over the existing server to keep
  approved tools), approve the connection, then stop the old container. `deploy/README.md` has the steps.
- The `version` of the manifest of a foreign server is the version that server reports in `serverInfo` of its initialize result, not the
  version of the connector (which the portal showed next to the foreign server). A value that is no SemVer is written as
  `0.0.0+<text>`, none as `0.0.0`. The connector's own version is in `serverInfo` of its MCP endpoint and in the start log.
- Servers are configured by the gateway. The connector serves `/s/<serverId>/` for every server it holds a configuration for, accepts
  `POST` and `DELETE` of `/s/<serverId>/.well-known/mcp-connector-config`, keeps the configuration in memory (renewed by each push, dropped
  after 15 minutes, tombstone for 15 minutes after a `DELETE`), and answers a push with the acknowledgement: address rule, TLS handshake
  with the foreign server and its certificate, `trustDigest` of `MCP_CONNECTOR_TRUSTED_CAS`.
- `MCP_GATEWAY_JWKS_URI`, `MCP_GATEWAY_ISSUER`, `MCP_CONNECT_URL` and the `MCP_TLS_*` and `MCP_PLAIN_HTTP` settings keep their meaning.
- New variables: `MCP_CONNECTOR_REFUSED_ADDRESSES`, `MCP_CONNECTOR_TRUSTED_CAS`, `MCP_CONNECTOR_MAX_IN_FLIGHT`,
  `MCP_CONNECTOR_MAX_IN_FLIGHT_BYTES`. Exactly one replica.
- Catalog: after each accepted push the connector reads `tools/list` of the foreign server (20 pages, 500 entries at most), bounds the
  schemas, and serves the manifest per server from it (`source: adapter`, hint annotations, definition hashes); refreshed every 300 s, the last
  good one kept. Until it is built the manifest answers `503 catalog_pending`.
- `tools/call` is forwarded to the foreign server with the credential in the header of the configured template: one session per call,
  no redirects, no cookies, a TLS context per server, nothing of the gateway request forwarded. Per-server limits (concurrent calls, timeout,
  response size) keep one server from starving the others.
- Not served yet: resources, resource templates and prompts of foreign servers (`-32601`; no entry for them in the catalog).
- Hardening of 2.1.0, carried over to the connector: the request body is capped at 1 MB and the request threads at 100
  (`application.yml`); a foreign pattern is kept only when it passes the contracts' linear-time grammar and has no repeated group that
  repeats (the one form kept despite that is a separator-led group such as `-\d+(?:-\d+)*`); the DELETE that ends a
  session is read only up to its status; Jackson 3.1.7, Tomcat 11.0.27, Spring 7.0.10 and the other overrides of 2.1.0 stay in `pom.xml`.
- A call whose `X-MCP-Credential-Type` is not the authentication mode of the server (the one type its manifest accepts), or is missing,
  is refused as `internal_error` with reason `credential_type_not_accepted` before anything is sent to the foreign server. A server with
  mode `none` is not affected.
- `deploy/compose.yaml` publishes port 8443 on `MCP_PUBLISH_ADDRESS` (default all addresses); the manifests are served without a token,
  so limit the port to the gateway.

## 2.1.0

Hardening release: limits on request size, calls in flight and answer size, stricter checks of foreign schemas and credentials. Built on `mcp-platform-starter` 4.1.0 and `mcp-contracts` 7.2.0.

- Cap the request body at 1 MB and the request threads at 100 (#5).
- Bound foreign calls in flight and foreign answer tokens (#6).
- Close the session DELETE's body as soon as its status arrives (#9).
- Keep a foreign schema pattern only when it matches in linear time (#12).
- Refuse a credential whose type the adapter does not accept (#11).
- Raise Jackson 3.1.7, Tomcat 11.0.27, Spring 7.0.10 (#10).
- Document the manifest open path and publishing the port on one address (#8); `deploy/compose.yaml` pins image tag 2.1.0.
- The release workflow refuses a tag that is off main or whose version already exists (#7); the image stage checks its branch before entering its agent (#4).

## 2.0.0

Major release: no list of systems, no policy settings. Built on `mcp-platform-starter` 4.0.0 and `mcp-contracts` 7.0.0 (CC-229 ... CC-241).

- CC-249, the gateway connects to the adapter by its address: the adapter no longer submits its manifest (no registry channel, no certificate
  `mcp-adapter-<serverId>`, no `MCP_REGISTRY_*`, `ManifestSubmitter`, `AdapterManifest` or the metrics `mcp_adapter_manifest_*`). The starter serves the manifest
  it builds in `receiver-mode: adapter` (`source: adapter`) at `GET /.well-known/mcp-manifest`, and the gateway pulls it; the server is an adapter because that
  manifest says so, no `adapter: true` is given when it is added. The adapter takes `POST /.well-known/mcp-policy-data` and decides nothing with it. No server
  certificate from the internal CA, no mTLS, no `MCP_INTERNAL_URL`, `MCP_TLS_TRUSTSTORE` and no Redis service in `deploy/compose.yaml`: TLS is the author's own
  certificate (`MCP_TLS_CERT` and `MCP_TLS_KEY`, or `MCP_TLS_KEYSTORE`), a self-signed one generated once into `MCP_STATE_DIR` (its fingerprint is in the log at
  start), or `MCP_PLAIN_HTTP=true`; the jti is kept in memory unless `MCP_REDIS_HOST` is set. `MCP_GATEWAY_JWKS_URI` is the public
  `https://<domain>/.well-known/mcp-jwks.json`. `deploy/README.md` has the new procedure.
- Works for any system id that matches the contracts (`^[a-z][a-z0-9]{1,30}$`): `MCP_SERVER_ID` has no default and the adapter holds no list of
  systems. The server is added in the gateway with `adapter: true` at creation (the flag cannot be changed later).
- The manifest stays `source: adapter` with no `risk`, `action`, `resourceTypes`, `policies` or `policiesHash`; tests check the absence and a system
  outside the five former ones.
- Removed: `MCP_POLICY_URL`, `MCP_POLICY_KEY_ID`, `MCP_POLICY_PUBLIC_KEY_FILE`, `MCP_POLICY_STATE_DIR`, `aiwcorpo.mcp.platform.policy.*`, the
  `/app/state` volume and the policy keys. An adapter takes no policy data from the gateway either: the starter turns its policy engine off in the
  `adapter` receiver mode, so the gateway alone decides `call`.
- Removed `ClassifiedToolRiskRegistry`: nothing asks the starter for the risk of a tool during a call any more. The local refusal of a
  classification other than `READ_ONLY` (`ClassificationInterceptor`) and the divergence log and counter stay. The test of the local read group is gone
  with the local Cedar check.
- `deploy/` has `README.md` (certificates: server CN `mcp-<system>`, SAN `mcp-<system>.internal`, `serverAuth` and `clientAuth`; registry CN
  `mcp-adapter-mcp-<system>`; the procedure that adds the system in the broker and the server in the gateway with `adapter: true`, deploys, classifies
  the tools and removes both, with nothing restarting), `compose.yaml`, `mcp-adapter.env` and `certs/`. The demo fragment lost its policy settings.

## 1.0.0

First public release. Built on `mcp-platform-starter` 3.0.0 and `mcp-contracts` 6.3.2 (CC-193, CC-206, CC-207, CC-226, CC-227).

- Sidecar that puts a foreign MCP server behind the gateway: it accepts only gateway traffic (mTLS and the internal JWT) and forwards
  calls with the credential of the calling user.
- Reads `tools/list` of the foreign server at start (waiting for it), rewrites schemas into closed and bounded ones, skips tools that cannot
  be bounded, supports a name prefix and a list of allowed tools.
- C6 manifest with `source: adapter`, built from the tool list the adapter exposes and submitted with `submitAdapterManifest` over mTLS
  (CN `mcp-adapter-<serverId>`), with retries.
- `tools/call`: the user's credential in a header of configurable format (default `Authorization: Token <PAT>`), one session per call,
  argument validation before forwarding, result as `UntrustedText`, fixed `not_found_or_denied`, `X-Request-Id` passed to the foreign server.
- Demo: `sooperset/mcp-atlassian` 0.23.1 (MIT), image pinned by digest, details in the README.
- Receiver mode `adapter` (CC-226): the local decision uses the administrator's classification from the JWT (`mcp_risk`, `mcp_action`); a
  missing classification gives `401`; a value other than `READ_ONLY` is refused locally (CC-227); a divergence from the foreign server's hints is
  logged and counted. The substitute risk is used only for the hints in the manifest and for the hash.
- After review: one deadline for the whole exchange with the foreign server, hygiene of argument descriptions, `enum`/`const` and property
  names (the tool is rejected), a schema node budget, validation of `mcp-path`, of the header format and of the registry address, HTTP 401 of
  the foreign server as `credential_required`, the technical reason in the log and in a metric, the substitute risk raised to `DESTRUCTIVE`
  for names with a destructive word, a hardened foreign container in separate networks, user 10001, the CI image pinned by digest.
- Apache-2.0 license, a release workflow with an image on ghcr.io and a CycloneDX SBOM, `SECURITY.md`, `CONTRIBUTING.md`.
