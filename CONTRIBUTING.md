# Contributing

The connector follows the contracts of `mcp-contracts` (the connector section of the receiver API, `source: adapter` manifests, the
connector configuration schema). A change that needs a different contract starts as a `proposed` entry in `CONTRACT_CHANGES.md` of that
repository and needs approval before it is implemented here.

## Setup

JDK 25. The tests need no container runtime: a foreign server is a stub inside the test JVM. The platform artifacts
(`mcp-platform-starter` and `mcp-contracts`, versions in `pom.xml`) come from Maven Central, or must already be in `~/.m2`.

```bash
./mvnw -B verify                        # tests and target/mcp-connector.jar; the same command runs in CI
docker build -t mcp-connector:dev .
```

`./mvnw -B verify` must pass before a merge.

The image runs as user 10001:10001 on a glibc base (the native Cedar library does not work on musl) and listens on 8443. It writes
only to `/var/lib/mcp/state` (a volume): the generated certificate. The release image is published as
`ghcr.io/aiwcorpo/mcp-connector:<version>` by `.github/workflows/release.yml`. The workflow refuses a tag whose commit is not on
`main` and a version already in the registry; who may push a tag and start the publish job is decided on GitHub: a tag ruleset on `v*`
limited to the release maintainers, and required reviewers on the environment `release`.

## How it works

```
MCP client -> gateway --TLS + internal JWT + X-MCP-Credential--> connector /s/<serverId>/ --HTTPS + header from template--> foreign server
                 |                                                  ^
                 +--- POST /s/<serverId>/.well-known/mcp-connector-config (configuration, every minute at most)
```

1. Routing. The starter verifies the token (`aud` equals the `serverId` of the path), keeps the policy data per server and answers
   `404`, `409 config_missing` and the other routing answers. The application reads the server from the request attribute
   `InternalJwtFilter.SERVER_ID_ATTRIBUTE` and never parses the path.
2. Registry. `ConnectorServerRegistry` implements the starter's `ConnectorRegistry`: it replaces, renews and expires configurations
   in memory, keeps a tombstone after a `DELETE`, and answers a push with the acknowledgement (address rule, TLS handshake with the
   foreign server, `trustDigest`).
3. Foreign calls. The classes in `foreign/` and `schema/` read `tools/list` of a foreign server, bound every `inputSchema` and drop
   the tools that cannot be bounded.

## Invariants to keep

- Only the gateway can call the connector: a request without a valid internal JWT gets `401`; `/actuator/health` and the manifest of a
  server are the only paths without one.
- The connector keeps no state that the gateway cannot push again, and writes no configuration to disk.
- The user's credential reaches the foreign server, never a shared one. A session lives for one operation, redirects are not followed,
  and nothing the foreign server answered is logged or copied into errors.
- Fail closed: a configuration that does not match its path, its schema or the budget of the process is refused and the held one stays.

## Commits

Subject in English, imperative, up to 72 characters. The body describes the change, not the process. Tests go in the same commit as
the code they cover.

## License

Contributions are licensed under Apache-2.0 (see `LICENSE`).
