# Releasing SyncEngine

All five library modules release together on one version. `sample-app` is never published.

## Every release

1. Run the clean check in [`STATUS.md`](STATUS.md) and update that file.
2. Set the version in the root `build.gradle.kts`, the README install snippet and badge link, and move
   `[Unreleased]` in `CHANGELOG.md` under the new version. Public API additions need a minor bump.
3. Push `main` and wait for CI to pass.
4. Tag and push: `git tag vX.Y.Z && git push origin vX.Y.Z`. This runs `.github/workflows/release.yml`,
   which tests, signs and uploads all modules to Maven Central.
5. On the [Central Portal deployments page](https://central.sonatype.com/publishing/deployments), check
   all five modules, then click **Publish**. Nothing is public before this click.
6. After 15–30 minutes, check `https://repo1.maven.org/maven2/io/github/prathamesh2640/sync-core/X.Y.Z/`.
7. Create a GitHub Release from the tag using the matching `CHANGELOG.md` section.

A version published to Maven Central cannot be replaced or deleted. Fix mistakes with a new version.

## Credentials

The namespace `io.github.prathamesh2640` is verified and the workflow already published earlier
versions. To rotate credentials, set these repository secrets (Settings → Secrets and variables →
Actions):

| Secret | Gradle property | Value |
|---|---|---|
| `MAVEN_CENTRAL_USERNAME` | `mavenCentralUsername` | Central Portal user token name |
| `MAVEN_CENTRAL_PASSWORD` | `mavenCentralPassword` | Central Portal user token password |
| `SIGNING_IN_MEMORY_KEY` | `signingInMemoryKey` | `gpg --export-secret-keys --armor <KEY_ID>` |
| `SIGNING_IN_MEMORY_KEY_PASSWORD` | `signingInMemoryKeyPassword` | the key's passphrase |

Publish a new signing key with `gpg --keyserver keyserver.ubuntu.com --send-keys <KEY_ID>`. Never commit
an exported key.

To publish from your own machine instead, put the four Gradle properties in `~/.gradle/gradle.properties`
(never this repository's) and run `./gradlew publishToMavenCentral --no-configuration-cache`.
