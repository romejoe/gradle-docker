Contributing
============
All contributions are welcome to be submitted for review for inclusion, but before they will be accepted, we ask that
you follow these simple guidelines:


Legal
-----
When submitting a PR for the first time you will be asked to agree to the Contributor License Agreement. This
agreement is required for contributions to be accepted.

Code Style
----------
When submitting code, please make every effort to follow existing conventions and style in order to keep the code as
readable as possible. We realize that the style used in this project might be different that what is used in your
projects, but in the end it makes it easier to merge changes and maintain in the future.


Testing
-------
Use the Gradle wrapper with JDK 17 or 21. CI runs the wrapper on both and
uses 21 for the [Gradle matrix](COMPATIBILITY.md) and live engines. Set
`JAVA_HOME` to your installed JDK. On Windows, use `.\gradlew.bat`.

| Command | Checks |
| --- | --- |
| `./gradlew build` | Compile, package, verify dependency locks and the JVM API, validate the plugins and run the engine-free suite |
| `./gradlew checkKotlinAbi` | Compare public JVM signatures with the checked-in baseline |
| `./gradlew test --tests '*DockerPublicationTests'` | Publish and consume Dockerfile ZIPs using a local file repository |
| `./gradlew test --tests '*EngineExecutionTests.migration*'` | Exercise the migration guide's four build scripts on both recorded engines |
| `./gradlew test` | Unit and TestKit coverage for Groovy and Kotlin builds, including configuration-cache reuse |
| `./gradlew test --tests '*ContainerEngineTests' --tests '*EngineExecutionTests'` | Engine selection and recorded CLI arguments across all three plugins |
| `./gradlew test -PtestGradleVersion=9.9.4` | Run TestKit consumer builds with a chosen Gradle version |
| `./gradlew dockerTest` | Exercise Docker, Buildx multi-platform pushes, attestations and Compose |
| `./gradlew podmanTest` | Exercise rootless Podman, manifest pushes, local SBOM support and Compose |

Run `build` and the live suite for each affected engine. For shared code,
run both live suites. The Docker job requires Linux containers, Buildx and
Compose v2 (`docker compose`). The multi-platform test needs a builder that
can push attestations and reach the registry on the engine host's loopback
interface. To run it with a dedicated container builder as CI does, use a
subshell so the builder is cleaned up on exit.

```sh
(
  builder="$(docker buildx create --driver docker-container --driver-opt network=host)" || exit 1
  trap 'docker buildx rm "$builder"' EXIT
  GRADLE_DOCKER_TEST_BUILDER="$builder" ./gradlew dockerTest
)
```

The Podman job uses Linux and a non-root user. CI exercises Ubuntu 24.04
and 26.04. The older CLI checks the error for a missing `--sbom-output`.
The newer job requires that flag and verifies the scanner's CycloneDX JSON.

```sh
sudo apt-get install podman podman-compose uidmap slirp4netns
# On Ubuntu 26.04, enable the foreign-architecture scanner as well.
sudo apt-get install qemu-user-binfmt
export PODMAN_COMPOSE_PROVIDER=podman-compose
podman info --format '{{.Host.Security.Rootless}}'  # expect true
podman compose version
./gradlew podmanTest
```

CI blocks Docker commands in the Podman jobs. Live tests may pull Alpine,
the official registry image and the engines' SBOM scanners. Pushes go to an
ephemeral loopback listener on the engine host. The Podman fixture permits
HTTP only for that registry in its push tasks. No external push credentials
are needed. The tests fetch manifests by tag, hash the registry bytes and
compare each digest to plugin metadata. The Buildx tests also fetch each
attestation and check its subject against the platform image digest.
Fixture containers, tags and networks are cleaned up after each test.
Engines can retain cached layers, scanner images and untagged platform images.

Include tests for every new feature or fix. Add engine-free tests to
`AbstractPluginTest` subclasses. For changes to CLI arguments, use the
recording executable in `EngineExecutionTests` to check argument boundaries,
working directories and exit handling without installing Docker or Podman.
Use `AbstractDockerTest` for Docker and `@Tag("podman")` with
`AbstractContainerTest("podman")` for Podman. Each live suite must fail
when its engine is missing, including when `CI=true`.

Compatibility checks
--------------------
The [1.x contract](readme.md#what-stays-stable-in-1x) covers the build DSL,
task names, publishing and common push metadata. Use public Gradle APIs.
Keep implementation helpers Kotlin `internal` when they are outside that
contract.

The [Kotlin ABI check](https://kotlinlang.org/docs/gradle-binary-compatibility-validation.html)
runs during `check` and `build`. Inspect any differences against
[`api/gradle-docker.api`](api/gradle-docker.api). For an intentional API
addition, run `./gradlew updateKotlinAbi`, review the generated diff and
include it with the code. Run `./gradlew check` in a separate invocation.
Avoid editing the dump manually or refreshing it to silence a breaking change.

JVM signatures cannot verify DSL syntax or artifact contents. The tests read
the four labelled build scripts and their Dockerfiles from
[MIGRATION.md](MIGRATION.md). Keep the script labels when updating the guide.
`DockerPublicationTests` publishes into a temporary file repository, checks
the ZIP and dependencies, then resolves transitive image versions from
Gradle metadata and Maven POMs independently.

For a new Gradle target, run the wrapper with `-PtestGradleVersion=<version>`
on the `test` task. Use the target Gradle distribution to run
`gradle compileKotlin compileTestKotlin checkKotlinAbi validatePlugins -x verifyLocks`.
Verify locks with the wrapper. Update the [workflow](.github/workflows/ci.yml)
and [matrix](COMPATIBILITY.md) together, recording the actual runtime,
engine and Compose provider for each live check.

When comparing JDKs, inspect both the launcher and daemon JVM in
`./gradlew --version`. A user-level `org.gradle.java.home` can override
`JAVA_HOME`. Pass `"-Dorg.gradle.java.home=$JAVA_HOME"` to the wrapper
for that invocation (`"-Dorg.gradle.java.home=$env:JAVA_HOME"` in
PowerShell). For a forked TestKit run, check `javaVersion` in the daemon
log under `build/tmp/test/work/.gradle-test-kit/test-kit-daemon/<version>/`.


Documentation
-------------
Up-to-date documentation makes all our lives easier. If you are adding a new feature, enhancing an existing feature, or
fixing an issue, please add or modify the documentation as needed and include it with your pull request.
