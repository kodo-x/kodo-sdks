# kodo-sdks

Public customer-facing SDKs for the [Kodo](https://kodo.co) platform.

## Packages

| Package | Description |
| --- | --- |
| [`@kodo-x/analytics-browser`](packages/analytics-browser) | Browser JavaScript SDK for analytics event tracking and profile identification |
| [`@kodo-x/analytics-node`](packages/analytics-node) | Node.js SDK for backend analytics event tracking and profile identification |
| [`@kodo-x/analytics-react`](packages/analytics-react) | React SDK (Provider + hook) wrapping `@kodo-x/analytics-browser` |
| [`@kodo-x/analytics-react-native`](packages/analytics-react-native) | React Native SDK for mobile analytics event tracking and profile identification |
| [`co.kodo:kodo-sdk`](kodo-sdk-kmp) | Kotlin Multiplatform SDK for Android, iOS, macOS, and JVM applications |

## Development

This is an npm workspaces monorepo. From the repo root:

```bash
npm install
```

Each package lives under `packages/` and can be published independently to the `@kodo-x` npm org.

## Publishing

### npm packages

1. Log in to npm with an account that can publish to `@kodo-x`:

```bash
npm login
```

2. Bump the package version in its `package.json` if needed.

3. Publish:

```bash
npm run publish:analytics-browser
npm run publish:analytics-node
npm run publish:analytics-react
npm run publish:analytics-react-native
# or
./scripts/publish.sh analytics-browser
./scripts/publish.sh analytics-node
./scripts/publish.sh analytics-react
./scripts/publish.sh analytics-react-native
```

Scoped packages are published with `--access public`.

### Kotlin Multiplatform (Maven Central)

One-time setup requires these repository secrets in GitHub Actions:

- `MAVEN_CENTRAL_USERNAME`: Sonatype Central Portal user token username for the `co.kodo` namespace.
- `MAVEN_CENTRAL_PASSWORD`: Sonatype Central Portal user token password.
- `SIGNING_IN_MEMORY_KEY`: ASCII-armored GPG private key used to sign artifacts.
- `SIGNING_IN_MEMORY_KEY_ID`: 8-character GPG key ID when signing with a subkey (optional for primary keys).
- `SIGNING_IN_MEMORY_KEY_PASSWORD`: GPG private key passphrase (optional if the key has no passphrase).

To publish a new version of `co.kodo:kodo-sdk`:

1. Set the same version in `kodo-sdk-kmp/gradle.properties` (`VERSION_NAME`) and `kodo-sdk-kmp/kodo-sdk/src/commonMain/kotlin/co/kodo/sdk/internal/PlatformPorts.kt` (`SDK_VERSION`).
2. Merge the version bump to `main` and push a tag named `kodo-sdk-v<version>`, such as `kodo-sdk-v0.1.0`.
3. GitHub Actions runs `.github/workflows/kodo-sdk-kmp-release.yml` to verify all targets, publish all Kotlin Multiplatform artifacts to Maven Central, and attach `KodoSDK-<version>.xcframework.zip` and its `.sha256` checksum to the GitHub Release.

To upload a staging deployment without releasing it automatically, run the **Kodo SDK (KMP) Release** workflow via `workflow_dispatch` from `main` or a `kodo-sdk-v*` tag (`automatic_release` defaults to `false`, and staging runs do not create or update a GitHub Release). To perform a full manual release via `workflow_dispatch`, set `automatic_release` to `true`.

## License

All SDKs in this repository are licensed under the [MIT License](LICENSE).
