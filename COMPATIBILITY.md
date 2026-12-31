# Compatibility for 1.0.0

This matrix records local checks of the development build. Use the
[migration guide](MIGRATION.md) for runnable Groovy and Kotlin examples.
For a new project, JDK 21 works with every Gradle version listed below.

## Gradle and Java

The plugin targets Java 17 bytecode and supports Gradle 8.14 through 9.x.
The table shows TestKit results for the JVM running Gradle. Your application
can use a different Java toolchain or container base image.

| Gradle | JDK 17 | JDK 21 | JDK 25 |
| --- | --- | --- | --- |
| 8.14, 8.14.4 (repository wrapper), 8.14.5 | Passed | Passed | Unsupported by Gradle |
| 9.0.0 | Passed | Passed | Unsupported by Gradle |
| 9.1.0, 9.5.1, 9.9.4 | Passed | Passed | Passed |

The Windows runs used JDKs 17.0.17, 21.0.6 and 25.0.1. The Linux wrapper
build used JDK 21.0.11. Gradle [supports running on JDK 25 from 9.1.0](https://docs.gradle.org/current/userguide/compatibility.html#java_runtime).
For JDK 25 we launched the tests with Gradle 9.9.4 and selected the consumer
version with `-PtestGradleVersion`.

- The engine-free suite covers both DSLs, task wiring, recorded CLI commands,
  validation and configuration-cache reuse. The build also compiles against
  each listed Gradle API and checks public JVM signatures.
- Publication checks verify the selected file inside the ZIP, runtime
  dependencies and exclusions. A separate Compose build resolves transitive
  versions from a file repository using Gradle metadata and Maven POMs.
- On JDK 21, the packaged plugin built all four migration examples on every
  listed Gradle version with Docker 29.1.3 and rootless Podman 4.9.3. The JAR
  extracted from each image matched Gradle's output and the local and
  release-candidate tags identified the same image.

## Live engine and Compose checks

The full live suites used the wrapper and JDK 21. Each row is one tested
combination. For other versions, check the flags available on your engine.

| Engine | Build tool or mode | Compose provider | SBOM and provenance |
| --- | --- | --- | --- |
| Docker 29.1.3 | Classic Docker and Buildx 0.30.1 | Docker Compose v2.40.3 via `docker compose` | Buildx published SPDX and provenance in both `min` and `max` modes |
| Podman 4.9.3 | Rootless, native manifests | podman-compose 1.0.6 | Missing `--sbom-output` reported before scanning |
| Podman 5.7.0 | Rootless, native manifests | podman-compose 1.5.0 | Local CycloneDX reports |
| Podman 6.2.1 | Rootless, native manifests | podman-compose 1.6.0 | Local CycloneDX reports |

The suites exercise staged and direct contexts, pushes to a disposable
registry, digest checks, container lifecycle and Compose up/down. The
multi-platform fixtures check `linux/amd64` and `linux/arm64`. Podman runs
with the Docker CLI and daemon blocked. Native Podman has no provenance
option in this plugin. See [SBOMs and provenance](readme.md#sboms-and-provenance)
for scanner requirements and the direct-context caveat.

The Docker default remains `docker-compose`. Set
`composeCommand = "docker compose"` for the v2 invocation tested here.
Podman uses `podman compose` with an external provider.

## Host coverage

| Where Gradle runs | Coverage |
| --- | --- |
| Windows 11 x64 | TestKit matrix and Docker Desktop with a Linux engine. The live tests use Linux containers. |
| Ubuntu 22.04 x86-64 in WSL 2 | Linux wrapper build, TestKit and native rootless Podman inside WSL. |
| Native Linux runners | [CI configuration](.github/workflows/ci.yml) runs the wrapper and cross-version jobs, Docker on Ubuntu, and rootless Podman on Ubuntu 24.04 and 26.04. Hosted results are pending for this revision. |
| macOS, Podman Machine on Windows or macOS, Windows containers | Unverified. Check VM file sharing, bind mounts and registry connectivity in your environment. |

For test commands and prerequisites, see [Contributing](CONTRIBUTING.md#testing).
