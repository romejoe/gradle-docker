# Migrating to CoreVault Gradle Docker 1.0

**1.0.0 is in development.** The examples use its intended version. Use a
published version in an external build until the release is available.
Check the [tested environments](COMPATIBILITY.md) before upgrading.

## Upgrading a CoreVault build

1. Run Gradle with JDK 17 or later. Record the image names and tags your CI
   publishes today. Set the Gradle project version explicitly.
2. Update the version on the CoreVault plugin IDs you already apply. Keep
   your existing `docker`, `dockerRun` and `dockerCompose` blocks.
   Docker and staged inputs remain the defaults. A 0.46.0 build using the
   documented DSL needs no other edits.
3. Run `./gradlew dockerTagRc` for the examples below, or your own local tag
   task. Compare the image contents before enabling pushes. Run
   `./gradlew dockerPush --dry-run` to check the task graph without publishing.
4. Change the context or engine independently. Try the same local tag task
   after each change. If you publish Dockerfile ZIPs or read push metadata,
   check the [publication changes](#publishing-and-consuming-dockerfiles)
   and [digest format](#tags-and-push-metadata).

## Choose a build context

Each build below uses the Java plugin, `rootProject.name = "app"` in the
settings file, and a resource at `src/main/resources/message.txt`. The
examples build an image containing one JAR. Use one build script and the
matching `Dockerfile` in the project directory. Both engines use the same
scripts.

### Staged context

Keep staging when you need to select or rename inputs. Gradle builds the
JAR and copies it to `build/docker` next to the Dockerfile. The plugin can
delete this directory before the next staged build.

```groovy
// build.gradle (staged)
plugins {
    id 'java'
    id 'com.corevaultsolutions.docker' version '1.0.0'
}

version = '1.2.3'
docker {
    imageName = 'localhost/example/app:local'
    tags = ['rc']
    files tasks.jar.outputs
}
```

```kotlin
// build.gradle.kts (staged)
plugins {
    java
    id("com.corevaultsolutions.docker") version "1.0.0"
}

version = "1.2.3"
docker {
    imageName = "localhost/example/app:local"
    tags = setOf("rc")
    files(tasks.jar)
}
```

```dockerfile
FROM scratch
COPY app-1.2.3.jar /app.jar
```

### Direct context

Remove `files` and `copySpec`, set `contextDir`, and declare the producer
with `dependsOn`. Update `COPY` to use paths relative to the context root.
The plugin skips `dockerClean` and `dockerPrepare` in this mode, even when
called explicitly.

```groovy
// build.gradle (direct)
plugins {
    id 'java'
    id 'com.corevaultsolutions.docker' version '1.0.0'
}

version = '1.2.3'
docker {
    imageName = 'localhost/example/app:local'
    tags = ['rc']
    contextDir = projectDir
    dependsOn tasks.jar
}
```

```kotlin
// build.gradle.kts (direct)
plugins {
    java
    id("com.corevaultsolutions.docker") version "1.0.0"
}

version = "1.2.3"
docker {
    imageName = "localhost/example/app:local"
    tags = setOf("rc")
    contextDir = projectDir
    dependsOn(tasks.jar.get())
}
```

```dockerfile
FROM scratch
COPY build/libs/app-1.2.3.jar /app.jar
```

Use a `.dockerignore` at the context root. This example allows only the
required JAR. Keep the pattern in sync with the archive name.

```text
**
!build/libs/app-1.2.3.jar
```

`projectDir` always selects the applying project. Use `rootProject.projectDir`
for the repository root in a multi-project build, or `file("containers/app")`
for a dedicated context. Keep the context outside `build/docker`. Relative
secret paths now resolve from the context instead of the staging directory.

Docker prefers a Dockerfile-specific ignore file when present. Podman prefers
`.containerignore` at the context root. Keep both sets of rules consistent.
See [ignore file precedence](readme.md#limiting-the-direct-context).
**Podman's SBOM scanner can read ignored files** in a direct context.
Use a dedicated directory or staged inputs to limit what it scans.

## Switch engines and check the result

Run either pair from the project directory. `dockerTagRc` builds and tags the
image locally. Neither pair pushes to a registry.

```sh
./gradlew dockerTagRc
docker image inspect localhost/example/app:rc

./gradlew -PcontainerEngine=podman dockerTagRc
podman image inspect localhost/example/app:rc
```

Set `containerEngine=podman` in `gradle.properties` to switch all three plugins.
Use `-PcontainerEngine=docker` to switch back for one build. The property also
accepts an absolute path to the matching executable. Use fully qualified
image names to avoid short-name lookups.

- **Build files.** Set `dockerfile` to choose a file explicitly. Both engines
  look for `Dockerfile` by default. Podman also tries `Containerfile`. The
  search starts in the project directory for staging and the context root
  for direct builds.
- **Platforms.** Use one target per `platform` entry. Multiple targets need
  Docker Buildx or a Podman manifest. Classic Docker now honors a single
  target and rejects multiple targets.
- **Buildx.** For Podman, remove `buildx`, `builder`, `load`, `push`,
  `sbomGenerator` and `provenanceMode` (including `provenance(...)`). Use a
  push task to publish. Buildx can publish SPDX and provenance attestations.
  On Podman, `sbom = true` needs `--sbom-output` and writes local CycloneDX
  reports. See the [feature table](readme.md#sboms-and-provenance).
- **Run and Compose.** Apply either plugin independently. Keep the existing
  `dockerRun` settings and check host paths and port mappings on the engine
  host. Docker defaults to `docker-compose`. Set `composeCommand = 'docker compose'`
  for Compose v2 or `composeCommand = "docker compose"` in Kotlin. Remove the
  override to let Podman select `podman compose` and its external provider.
  Run `generateDockerCompose` before `dockerComposeUp` when using templates.

### Order tasks that share an image or Compose file

Run and Compose work independently of the image plugin. Gradle can
[execute independent tasks in parallel](https://docs.gradle.org/current/userguide/configuration_cache.html)
with the configuration cache enabled. If `dockerRun` needs the local `:rc`
tag, declare the dependency below. Add the second line only if Compose
uses a generated file. Both lines work in Groovy and Kotlin.

```kotlin
tasks.named("dockerRun") { dependsOn("dockerTagRc") }
tasks.named("dockerComposeUp") { dependsOn("generateDockerCompose") }
```

## Tags and push metadata

The examples build `:local` and define two publishing destinations. Both
`dockerPush` and `dockerTagsPush` publish `:1.2.3` and `:rc`. Use `dockerPushRc`
to publish only `:rc`. Replace the example repository with your registry
before pushing. A tag on `imageName` alone does not select a push destination.
An unset project version still produces `:unspecified` with a warning.

Since 0.46.0, compatible Buildx pushes can share a single build. Each tag
still has its own task and output. After a successful `dockerPushRc`, read
`build/docker/metadata-Rc.json`. Use `image.name` for the final tagged
reference and `containerimage.digest` for the bare manifest or index digest.

If you previously consumed classic Docker's `repository@sha256:…` value,
update that consumer. Strip the tag from `image.name`, preserving any
registry port, then append `@` and the digest. For example,
`registry.example.com:5000/team/app:rc` becomes
`registry.example.com:5000/team/app@sha256:…`. Buildx-specific fields remain
available when Buildx supplies them.

## Publishing and consuming Dockerfiles

Continue to declare image dependencies on the `docker` configuration and
publish [the Docker component](readme.md#specifying-and-publishing-dependencies-on-docker-images).
Use `from components.docker` in a Groovy Maven publication or
`from(components["docker"])` in Kotlin. Publishing runs `dockerfileZip`
without needing a container engine. The ZIP contains the selected build
file under its original name. Dependencies have Maven runtime scope and
Gradle usage `java-runtime`.

If you publish a project dependency such as `docker project(':base')`,
declare a publication in `:base` too. For an image module, publish its
own `docker` component. Gradle 9.5.1 and 9.9.4 warn when the target project
has no publication. [Gradle's upgrade guide](https://docs.gradle.org/current/userguide/upgrading_version_9.html#publishing_dependency_on_unpublished_project)
explains the change planned for Gradle 10. Local project dependencies can
still select `configuration: 'docker'` directly to obtain the ZIP.

1.0 replaces the old `DockerComponent` class and the injected constructor of
`CoreVaultDockerPlugin`. If a convention plugin instantiated either class
directly or cast the component, apply the plugin by ID and look up the
component by name. Recompile that convention plugin. This also fixes a
recursive artifact lookup that could prevent 0.46.0 from publishing.

Gradle names the published variant `dockerRuntime` in place of `runtime`.
[Select by attributes](https://docs.gradle.org/current/userguide/variant_aware_resolution.html#sec:variant-aware-matching)
when resolving a dependency. Update scripts that inspect raw `.module`
files by variant name. No documented 0.46.0 DSL setting or task is deprecated.

## Coming from Palantir

Replace the `com.palantir.` prefix with `com.corevaultsolutions.` on
`docker`, `docker-run` and `docker-compose`. Convert the image DSL to
property assignment. Keep `files` for staged builds and `tag` for named
destinations.

| Old Groovy | CoreVault Groovy | CoreVault Kotlin |
| --- | --- | --- |
| `name 'org/app'` | `imageName = 'org/app'` | `imageName = "org/app"` |
| `tags 'rc', 'beta'` | `tags = ['rc', 'beta']` | `tags = setOf("rc", "beta")` |
| `pull true` | `pull = true` | `pull = true` |
| `buildArgs([REV: '1'])` | `buildArgs = [REV: '1']` | `buildArgs = mapOf("REV" to "1")` |
| `labels([team: 'app'])` | `labels['team'] = 'app'` | `labels["team"] = "app"` |
