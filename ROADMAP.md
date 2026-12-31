# CoreVault Gradle Docker roadmap

The goal is to let a Gradle project build from the same directory it uses on the
command line and switch between Docker and Podman without rewriting its build.
Keep the three existing plugins in one Kotlin module and share the code that
selects the build context and invokes the container engine.

This plan starts from **0.41.0**. The work through the 0.46.0 milestone is
implemented on this branch. **1.0.0 is in development.** See the
[1.x API contract](readme.md#what-stays-stable-in-1x),
[compatibility matrix](COMPATIBILITY.md) and [migration guide](MIGRATION.md).
The milestones below describe development scope. Release versions come from
Git tags.

| Milestone | Outcome |
| --- | --- |
| 0.42.0 | Simplify the build and establish a Docker test baseline |
| 0.43.0 | Build directly from an existing directory |
| 0.44.0 | Share engine selection and command execution across all three plugins |
| 0.45.0 | Support native Podman builds, pushes, container lifecycle and Compose |
| 0.46.0 | Improve multi-platform builds, metadata and attestations |
| 1.0.0 | Publish a stable API, compatibility matrix and migration guide |

## 0.42.0 — Simplify the build and strengthen tests

- Audit inherited Java, Groovy, IDE and JDK tooling. Remove unused plugins in
  small changes while preserving versioning, dependency checks and publication
  to Maven Central and the Gradle Plugin Portal. Verify whether CircleCI still
  runs before retiring its release workflow.
- Separate command and Gradle TestKit tests from integration tests. Replace the
  blanket `CI=true` skip with a dedicated Docker job that fails if its engine
  is unavailable. Use a disposable registry for push tests.
- Cover tag selection when `imageName` already contains a tag and the project
  version is unset. Warn when the plugin would push `:unspecified` and document
  how to select the intended tag before changing any default push destination.

**Release check** — Run the Groovy and Kotlin DSL suites, build and push a real
image, and verify its tag and digest. Run the same TestKit build twice with the
configuration cache enabled and assert that the second run reuses it.

## 0.43.0 — Direct build contexts

Add an optional `contextDir` property. Keep staged builds as the default so
existing projects retain their file layout. Both modes remain supported.

| Gradle configuration | Build context |
| --- | --- |
| Omit `contextDir` | Plugin stages selected files under `build/docker` |
| `contextDir = projectDir` | Directory of the Gradle project applying the plugin |
| `contextDir = rootProject.projectDir` | Root of a multi-project build |
| `contextDir = file('containers/app')` | An explicit directory relative to the project |

Use Gradle's project directory to keep the context consistent when developers
launch the same task from a subdirectory, the repository root or an IDE.

```groovy
// build.gradle for a Java project named app
version = '1.0.0'

docker {
    imageName = "registry.example.com/team/app:${project.version}"
    contextDir = projectDir
    dockerfile = file('containers/Dockerfile')
    dependsOn tasks.jar
}
```

Here, `jar` runs before the image build. The Dockerfile can use
`COPY build/libs/app-1.0.0.jar /app/app.jar` with the default archive name.
[`COPY` paths are relative to the context root](https://docs.docker.com/reference/dockerfile/#copy),
even when the Dockerfile lives in a subdirectory.

### Protect the source directory

- Treat the direct context as read-only input. Never pass it to a delete, copy
  destination or sync operation. Keep cleanup restricted to plugin-owned files.
  Reject a context that cleanup could erase.
- Bypass staging for both `docker` and generated Buildx push tasks. Explicit
  invocations of `dockerPrepare` and `dockerClean` must also leave source files
  intact. Reject `files` and `copySpec` staging rules in direct mode with a
  message explaining how to use `dependsOn` and the original output paths.
- In direct mode, look for `Dockerfile` in the context root unless the user
  supplies `dockerfile`. Pass the selected file with `-f` and the context as
  a separate argument. Keep the existing staged Dockerfile lookup unchanged.
- Preserve producer dependencies and resolve relative secret paths consistently. Keep
  push metadata at `build/docker/metadata-<taskName>.json` using an absolute
  output path, independent of the command's working directory.
- Warn when no applicable ignore file exists. Document how to exclude secrets,
  Git history, caches and plugin metadata while allowing required build outputs.
  Account for [Dockerfile-specific ignore files](https://docs.docker.com/build/concepts/context/#dockerignore-files)
  and [Podman's preference for `.containerignore`](https://docs.podman.io/en/latest/markdown/podman-build.1.html#containerignore-dockerignore).

**Release check** — In disposable single-project and multi-project fixtures,
exercise staged and direct builds, custom Dockerfiles, generated JARs, tag-specific
pushes and explicit cleanup. Verify source files survive unchanged, ignored files
stay out of the image and metadata stays in the plugin output directory.

## 0.44.0 — Shared engine selection and execution

- Introduce one Gradle property, `containerEngine`, with Docker as the default.
  Each plugin must read it independently so Run and Compose work on their own.
  Keep all existing plugin IDs, task names and configuration blocks.
- Let Gradle tasks own inputs, outputs and dependencies. Keep command construction,
  feature validation and output parsing in small, testable Kotlin functions.
  Use Gradle's `ExecOperations` for subprocesses, including digest inspection.
- Reuse the lazy task inputs already used by the Run plugin. Reduce
  `afterEvaluate` and eager task lookups. Keep Compose template generation
  independent of up and down so hand-written Compose files still work.

**Release check** — Use a recording executable to verify arguments for build,
tag, push, run, status, stop, removal and Compose. Check that the default Docker
commands still work and that unrelated tasks such as `help` need no engine.

## 0.45.0 — Native Podman support

Select Podman per invocation or persist `containerEngine=podman` in
`gradle.properties`. The existing task names stay the same.

```sh
./gradlew -PcontainerEngine=podman docker
./gradlew -PcontainerEngine=podman dockerPush
```

- Support single-platform builds with Dockerfiles and Containerfiles in both
  context modes. In direct mode, fall back to `Containerfile` when no file is
  specified and the context has no `Dockerfile`.
- Implement tag and push using the Podman CLI. Capture the pushed
  digest with [`podman push --digestfile`](https://docs.podman.io/en/latest/markdown/podman-push.1.html#digestfile-digestfile).
- Route the full container lifecycle through Podman, including automatic status
  checks. Report the observed network mode and distinguish a missing or stopped
  container from an engine connection failure.
- Default to [`podman compose`](https://docs.podman.io/en/latest/markdown/podman-compose.1.html)
  when Podman is selected. Respect an explicit `composeCommand` override and
  explain how to install or select the required external Compose provider.
- Reject unsupported Buildx options before invoking Podman. Explain which
  setting to change and preserve Docker's existing Buildx behavior.

**Release check** — Run separate Docker and rootless Podman jobs on Linux.
Build, tag, push and verify the registry digest, then exercise ports, bind
mounts, status, stop, removal and Compose up/down. Run the Podman job without
relying on a Docker executable or daemon.

## 0.46.0 — Advanced builds and publishing

- Combine compatible aggregate Docker Buildx pushes into one build with
  [multiple tags](https://docs.docker.com/reference/cli/docker/buildx/build/#tag-an-image--t---tag).
  Preserve individual push tasks and per-tag metadata.
- Add Podman multi-platform builds using `--manifest` and
  [`podman manifest push`](https://docs.podman.io/en/latest/markdown/podman-manifest-push.1.html).
  Verify the published platform list and index digest.
- Define common image name and digest fields across engines. Preserve additional
  Buildx metadata.
- Add [native Podman SBOM generation](https://docs.podman.io/en/latest/markdown/podman-build.1.html#sbom-preset).
  Document which engines produce a local software bill of materials (SBOM)
  and which publish an attestation with the image. Enable provenance only
  where verified.

**Release check** — Compare each tag's metadata with the registry and verify
the requested platforms and advertised attestations on the published image.

## 1.0.0 — Stable API and compatibility

- Replace internal Gradle component APIs with
  [public publishing APIs](https://docs.gradle.org/current/userguide/publishing_customization.html).
  Compare the published Dockerfile ZIP, POM and dependency metadata before and
  after the change.
- Publish a tested Gradle, Java, Docker, Podman and Compose provider compatibility
  matrix. Distinguish native Linux coverage from Windows and macOS virtual machine
  coverage.
- Provide Groovy and Kotlin examples for both context modes and engines. Explain
  defaults, ignore rules, tag selection, unsupported options and any deprecations
  in a migration guide.

**Release check** — Run representative existing Docker builds unchanged and
verify the documented migration paths on every supported Gradle version.
