CoreVault Docker Gradle Plugin
==============================

> **Fork notice:** This project is a Kotlin port and continuation of the
> [Palantir `gradle-docker` plugin](https://github.com/palantir/gradle-docker)
> (Apache 2.0), maintained by CoreVault Solutions since 2025.
> Plugin IDs have moved from `com.palantir.*` to `com.corevaultsolutions.*` and the
> configuration DSL now uses Kotlin-friendly property assignment.
>
> **Development note:** We are striving to actively maintain this project. Some migrations,
> refactors, and compatibility updates were completed with AI assistance and then
> reviewed and refined by hand. The core `docker` plugin is the most actively used
> path. The `docker-compose` and `docker-run` plugin paths have automated test
> coverage, but they currently have less production usage and less real-world
> validation than the main `docker` plugin.

This repository provides three Gradle plugins for Docker and Podman.

- `com.corevaultsolutions.docker` builds, tags and pushes images.
- `com.corevaultsolutions.docker-compose` starts and stops Compose services.
  It can also generate a Compose file from a template and resolved dependencies.
- `com.corevaultsolutions.docker-run` starts, inspects, stops and removes a named container.

The plugins are compatible with Gradle 8.14+ and Gradle 9.x and are compatible
with the Gradle configuration cache. See the [roadmap](ROADMAP.md) for planned
features and the [contribution guide](CONTRIBUTING.md) for build and test commands.

Choosing a container engine
---------------------------

Docker is the default. Each plugin reads the same Gradle property,
`containerEngine`. Run and Compose work independently
of the image plugin. Keep the same plugin IDs, task names and DSL blocks.

```sh
./gradlew docker
./gradlew -PcontainerEngine=podman docker
./gradlew -PcontainerEngine=podman dockerRunStatus
```

To persist the choice, add `containerEngine=podman` to `gradle.properties`.
Use `-PcontainerEngine=docker` to override it for one invocation. The property
accepts `docker`, `podman` or an absolute path to either executable, including
Windows `.exe`, `.cmd` and `.bat` launchers. Pass the executable alone, without
flags. Tasks such as `help` and `generateDockerCompose` need no running engine.

### Native Podman

Install [Podman](https://podman.io/docs/installation) and run `podman info`
as the same user who runs Gradle. The integration suite runs on Linux with
rootless Podman and `podman-compose`. Docker Desktop and a Docker daemon are
unnecessary for this setup.

With the image plugin applied, this example builds from the project directory
and publishes a single tag. Replace the registry and repository with your own
and authenticate with `podman login` if required.

```kotlin
// build.gradle.kts
docker {
    imageName = "registry.example.com/team/app:local"
    contextDir = projectDir
    tags = setOf("rc")
}
```

```sh
./gradlew -PcontainerEngine=podman dockerPushRc
```

The plugin uses the file set by `dockerfile` first. Otherwise it looks for
`Dockerfile`, then `Containerfile` with Podman selected. It searches the context
root for direct builds and the Gradle project directory for staged builds.
Staging copies the selected file to `build/docker/Dockerfile`. To share a
`Containerfile` with Docker, set `dockerfile = file("Containerfile")` explicitly.

Podman targets the host platform by default. Use `platform` to select one or
more targets. When switching to Podman, remove the Docker Buildx settings
`buildx`, `builder`, `load`, `push`, `sbomGenerator` and `provenanceMode`.
Use `dockerPush` or `dockerPush<tag>` to publish. See
[multi-platform builds](#multi-platform-builds)
for the differences between Buildx attestations and local Podman reports.

Docker Plugin
-------------

Apply the plugin using standard gradle convention:

````gradle
plugins {
    id 'com.corevaultsolutions.docker' version '<version>'
}
````

Set `imageName` and choose how Docker gets its build context. By default the
plugin stages the Dockerfile and any inputs selected with `files` or `copySpec`
under `build/docker`. Set `contextDir` to build directly from an existing directory.

### Building directly from the project directory

Use `contextDir = projectDir` to give Docker the same context as running
`docker build .` from the Gradle project directory. This example assumes a
Java project named `app` that produces an executable JAR.

```groovy
// build.gradle
version = '1.2.3'
docker {
    imageName = "registry.example.com/team/app:${project.version}"
    contextDir = projectDir
    dockerfile = file('containers/Runtime.Dockerfile')
    dependsOn tasks.jar
}
```

```dockerfile
# containers/Runtime.Dockerfile
FROM eclipse-temurin:17-jre
COPY build/libs/app-1.2.3.jar /app.jar
ENTRYPOINT ["java", "-jar", "/app.jar"]
```

`./gradlew docker` runs `jar` first. Docker reads the JAR from its original path.
[`COPY` and `ADD` sources](https://docs.docker.com/reference/dockerfile/#copy)
are relative to the context root, even when the Dockerfile lives elsewhere.
When migrating from staging, remove `files` and `copySpec`, declare producer
tasks with `dependsOn` and update those paths. Combining the two modes is an error.

In Kotlin, select a directory with its own `Dockerfile` using `file(...)`.

```kotlin
// build.gradle.kts
docker {
    imageName = "registry.example.com/team/app:local"
    contextDir = file("containers/app")
}
```

| Setting | Directory Docker reads |
| --- | --- |
| Omit `contextDir` | Staged files under the project's `build/docker` |
| `contextDir = projectDir` | The project applying the plugin, independent of the shell or IDE launch directory |
| `contextDir = rootProject.projectDir` | The whole Gradle build, including sibling projects |
| `contextDir = file('containers/app')` | An existing directory relative to the applying project |

In direct mode, `dockerPrepare` and `dockerClean` are skipped even if requested
explicitly. Keep the context outside the plugin's reserved `build/docker`
directory. The project root may contain that directory. All three push modes
write `metadata-<taskName>.json` under the applying project's `build/docker`,
respecting a custom Gradle build directory. A later staged build clears this
directory, so keep source files elsewhere.

### Limiting the direct context

Review the files the builder can read before using a project or repository root.
For Docker, the plugin warns if it finds neither `.dockerignore` at the
context root nor an ignore file specific to the selected Dockerfile. Docker uses the
[Dockerfile-specific file](https://docs.docker.com/build/concepts/context/#dockerignore-files)
in preference to the root file. For the Java example above, put these patterns
in `containers/Runtime.Dockerfile.dockerignore` to include only the required JAR.

```text
**
!build/libs/app-1.2.3.jar
```

This excludes Git history, Gradle caches, credentials and plugin metadata.
Keep secrets outside the context or exclude them from it, even when using
[`--secret`](https://docs.docker.com/reference/cli/docker/buildx/build/#secret).
Relative secret file paths resolve from the selected context directory in
direct mode and from the staging directory otherwise. Docker does not use
`.containerignore` to filter files. When sharing a context with Podman, keep its
[preferred `.containerignore` file](https://docs.podman.io/en/latest/markdown/podman-build.1.html#containerignore-dockerignore)
in sync with the Docker rules. With Podman selected, the plugin checks for
`.containerignore` or `.dockerignore` at the context root.

### Docker configuration parameters

- `imageName` the name to use for this image, may include a tag (**required**).
- `tags` (optional) a set of tags to create; defaults to the empty set. A tag for
  the project version (`project.version`) is always created in addition to these.
- `tag` (optional) a tag to create under a specified task name: `tag 'taskName', 'value'`.
- `contextDir` (optional) a `File` pointing to an existing directory. Omit it to stage inputs.
- `dockerfile` (optional) a `File` selecting the build file. The default is
  `Dockerfile` with a fallback to `Containerfile` for Podman.
- `dependsOn` (optional) tasks to run before building, including Buildx pushes.
- `files` (staged mode only) an argument list of files to be included in the Docker build context,
  evaluated per `Project#files`. For example, `files tasks.distTar.outputs` adds the TAR/TGZ
  file produced by the `distTar` task, and `files tasks.distTar.outputs, 'my-file.txt'` adds the
  archive in addition to file `my-file.txt`. The files are collected in a Gradle CopySpec that may
  be copied `into` the Docker build context directory; the underlying `copySpec` may also be used
  to copy entire directories:
````gradle
docker {
    files tasks.distTar.outputs, 'my-file.txt'
    copySpec.from("src/myDir").into("myDir")
}
````
- `buildArgs` (optional) a map of string to string which sets `--build-arg`
  arguments on the docker build command; defaults to empty.
- `labels` (optional) a map of string to string which sets `--label` arguments
  on the docker build command; defaults to empty. Label keys must match `^[a-z0-9.-]+$`.
- `pull` (optional) whether Docker should attempt to pull a newer base image before
  building; defaults to `false`.
- `noCache` (optional) whether the build should add `--no-cache`; defaults to `false`.
- `target` (optional) the multi-stage Docker build target passed as `--target`; defaults to none.
- `network` (optional) the network mode for the build (`--network`); defaults to none.
- `buildx` (optional) whether to use `docker buildx` for cross-platform builds; defaults to `false`.
- `platform` (optional) a set of target platforms, one per entry. Multiple targets
  require Docker Buildx or Podman.
- `builder` (optional) the buildx builder to use; defaults to `null`.
- `load` (optional) whether buildx should add `--load` (load into the local repository); `false`.
- `push` (optional) whether buildx should add `--push` (push to the remote registry); `false`.
- `sbom` (optional) request a software bill of materials. Buildx attaches it to
  the published image. Podman writes a local CycloneDX report. Defaults to `false`.
- `sbomGenerator` (optional, Buildx only) the generator image to pass as
  `type=sbom,generator=<value>` when `sbom = true`. Defaults to `null`.
- `provenanceMode` (optional) the provenance attestation mode, either `min` or `max`.
  Can also be configured with `provenance 'min'`; requires `buildx = true`.
- `secrets` (optional) a list of `--secret` arguments for the build; defaults to empty.

### Choosing which tags to push

The `docker` task builds the image named by `imageName`. Both `dockerPush`
and `dockerTagsPush` push every generated tag, including the project version,
each entry in `tags` and each named `tag`. A tag in `imageName` alone does not
select the destination of `dockerPush`.

If the project version is unset, Gradle uses `unspecified`. For example,
`imageName = 'registry.example.com/team/app:rc'` with no other tags builds
`:rc` locally and `dockerPush` publishes `:unspecified`. The plugin warns
before that implicit push and preserves the existing destination.

Set the Gradle project version to publish a versioned image. To publish a single
additional tag, declare it and run its specific task.

```gradle
version = '1.2.3'
docker {
    imageName = 'registry.example.com/team/app:local'
    tags = ['rc']
}
```

Here, `./gradlew dockerPushRc` publishes only `:rc`. Running `./gradlew dockerPush`
publishes both `:rc` and `:1.2.3`.

With `buildx = true`, `dockerPush` and `dockerTagsPush` combine compatible
destinations in one [Buildx build with multiple tags](https://docs.docker.com/reference/cli/docker/buildx/build/#tag-an-image--t---tag).
Each tag still has its own push task and metadata file. An explicit
`dockerPushRc` builds and pushes only `:rc`. Task exclusions, disabled tags,
custom task actions, per-tag conditions or different commands cause the
aggregate to use individual tasks. Buildx push tasks always use `--push`, even when the
standalone `docker` task uses `load = true`.

### Multi-platform builds

**New in 0.46.0 (in development)**

Set the project version and run `./gradlew dockerPush` to publish both
`:1.2.3` and `:rc` for Linux on amd64 and arm64. Choose a Buildx builder
that can push multi-platform images to your registry.

```kotlin
// build.gradle.kts with Docker Buildx
version = "1.2.3"
docker {
    imageName = "registry.example.com/team/app:local"
    contextDir = projectDir
    tags = setOf("rc")
    platform = setOf("linux/amd64", "linux/arm64")
    buildx = true
    sbom = true
    provenanceMode = "min"
}
```

To publish the same tags with Podman, run
`./gradlew -PcontainerEngine=podman dockerPush` with this configuration.

```groovy
// build.gradle with native Podman
version = '1.2.3'
docker {
    imageName = 'registry.example.com/team/app:local'
    contextDir = projectDir
    tags = ['rc']
    platform = ['linux/amd64', 'linux/arm64']
}
```

For a single target, Podman builds and tags a local image and pushes it
with [`podman push --digestfile`](https://docs.podman.io/en/latest/markdown/podman-push.1.html#digestfile-digestfile).
For multiple targets, the plugin builds a fresh manifest list, checks that
it contains exactly the requested platforms, then assigns `imageName` and
publishes each tag with [`podman manifest push --all`](https://docs.podman.io/en/latest/markdown/podman-manifest-push.1.html).
Using a fresh list keeps old platforms out of subsequent builds. If Podman
4.9 reuses a cached `FROM scratch` image across architectures and the check
fails, set `noCache = true` or upgrade Podman.

Use `os/arch` or `os/arch/variant` for each target, for example `linux/arm/v7`.
Steps that run foreign binaries, including some SBOM scans, require a matching
worker or configured emulation such as QEMU.

### SBOMs and provenance

| Engine | `sbom = true` | `provenanceMode` |
| --- | --- | --- |
| Docker Buildx | SPDX attestation on a registry push with the default generator | `min` or `max` |
| Podman with `--sbom-output` | Local CycloneDX JSON from the Syft preset | Unsupported |
| Classic Docker | Requires Buildx | Requires Buildx |

Use a registry push to retain [Buildx attestations](https://docs.docker.com/build/metadata/attestations/).
Local image stores differ in what they preserve. On a multi-platform push,
each platform has its own attestation manifest. Buildx's local build record
and its published provenance are separate.

Podman's [native SBOM scanner](https://docs.podman.io/en/latest/markdown/podman-build.1.html#sbom-preset)
reads the image filesystem and build context and can pull a scanner image.
Check `podman build --help` for `--sbom-output` before enabling it.
A single build writes `build/docker/sbom.json`. With multiple targets the
plugin runs one scan per platform and writes files such as
`build/docker/sbom-linux-amd64.json` and `build/docker/sbom-linux-arm64.json`.
These reports stay local. Exclude `build/docker/` from direct contexts and
archive any reports you need before the next staged build.

**Direct Podman scans can include ignored files.** The Syft preset scans the
context as well as the image. A package excluded from `COPY` by
`.containerignore` or `.dockerignore` can still appear in the report.
Use a dedicated `contextDir` or stage only the required inputs with `files`
to keep unrelated code and secrets outside the scanner's reach.

### Push metadata

For every successful push task, read `build/docker/metadata-<taskName>.json`
under the applying project's build directory. For example, `dockerPushRc`
writes `metadata-Rc.json`. All engines provide the same two fields.

| Field | Value |
| --- | --- |
| `image.name` | The requested final reference for that tag, such as `registry.example.com/team/app:rc` |
| `containerimage.digest` | `sha256:` followed by 64 hexadecimal digits identifying the published manifest or multi-platform index |

Buildx files retain the [other metadata fields](https://docs.docker.com/reference/cli/docker/buildx/build/#write-build-result-metadata-to-a-file---metadata-file)
including descriptors and build records when present. A combined push gives
each tag its own `image.name` and the same index digest.

**Migration from 0.45.0** — Classic Docker previously returned
`repository@sha256:…` in `containerimage.digest`. Use the bare digest for
comparisons. To pin a deployment, combine the repository without its tag,
`@`, and the new digest. Read metadata only after a successful push.

### More examples

Simplest configuration:

```gradle
docker {
    imageName = 'hub.docker.com/username/my-app:version'
}
```

Building from a distribution archive:

```gradle
// Assumes that the Gradle "distribution" plugin is applied
docker {
    imageName = 'hub.docker.com/username/my-app:version'
    files tasks.distTar.outputs   // adds resulting *.tgz to the build context
}
```

Configuration specifying many parameters:

```gradle
docker {
    imageName = 'hub.docker.com/username/my-app:version'
    tags = ['latest', 'release']
    tag 'myRegistry', 'my.registry.com/username/my-app:version'
    dockerfile project.file('Dockerfile')
    files tasks.distTar.outputs, 'file1.txt', 'file2.txt'
    buildArgs = [BUILD_VERSION: 'version']
    labels['maintainer'] = 'team@example.com'
    pull = true
    noCache = true
    target = 'runtime'
}
```

> **DSL note (migrating from `com.palantir.docker`):** configuration now uses
> property assignment. `name '...'` → `imageName = '...'`, `tags 'a', 'b'` →
> `tags = ['a', 'b']`, `pull true` → `pull = true`, `labels(['k': 'v'])` →
> `labels['k'] = 'v'`, `buildArgs([...])` → `buildArgs = [...]`. The `tag`,
> `files`, and `dockerfile` settings are unchanged.

Managing Docker image dependencies
----------------------------------
The `com.corevaultsolutions.docker` and `com.corevaultsolutions.docker-compose` plugins provide
functionality to declare and resolve version-aware dependencies between docker
images, primarily to generate `docker-compose.yml` files whose image versions
are mutually compatible.

### Specifying and publishing dependencies on Docker images

The `docker` plugin adds a `docker` Gradle component and a `docker` Gradle
configuration that can be used to specify and publish dependencies on other
Docker containers.

```gradle
plugins {
    id 'maven-publish'
    id 'com.corevaultsolutions.docker'
}

dependencies {
    docker 'foogroup:barmodule:0.1.2'
    docker project(":someSubProject")
}

publishing {
    publications {
        dockerPublication(MavenPublication) {
            from components.docker
            artifactId project.name + "-docker"
        }
    }
}
```

### Generating docker-compose.yml files from dependencies

The `com.corevaultsolutions.docker-compose` plugin uses the transitive dependencies of the
`docker` configuration to populate a `docker-compose.yml.template` file with the
resolved image versions. The `generateDockerCompose` task replaces each
`{{group:name}}` token in the template with the concrete resolved version and
writes the result to `docker-compose.yml`. User-supplied `{{key}}` tokens can be
provided via `templateTokens`.

```gradle
plugins {
    id 'com.corevaultsolutions.docker-compose'
}

dependencies {
    docker 'othergroup:otherservice:0.1.2'
}

dockerCompose {
    // template 'my-template.yml'
    // dockerComposeFile 'my-docker-compose.yml'
    // composeCommand = 'docker compose'
    templateTokens(['currentImageName': 'repository/current:1.0.0'])
}
```

Given a template:

```yaml
myservice:
  image: 'repository/myservice:{{mygroup:myservice}}'
```

`generateDockerCompose` resolves `{{mygroup:myservice}}` to the version declared by
the `docker` dependencies. It fails if the template contains tokens that cannot be
resolved. The `dockerComposeUp`/`dockerComposeDown` tasks bring the services up
(detached) and down. The default command is `docker-compose` for Docker and
`podman compose` for Podman. An explicit `composeCommand` takes precedence
over either default. Set `composeCommand = 'docker compose'` for Docker Compose
v2. The plugin splits this setting on whitespace.

[`podman compose`](https://docs.podman.io/en/latest/markdown/podman-compose.1.html)
delegates to an external provider. On Ubuntu 24.04, install it with
`sudo apt-get install podman-compose`. To select this provider when several are
installed, set `PODMAN_COMPOSE_PROVIDER` in the shell that runs Gradle.

```sh
export PODMAN_COMPOSE_PROVIDER=podman-compose
podman compose version
./gradlew -PcontainerEngine=podman dockerComposeUp
./gradlew -PcontainerEngine=podman dockerComposeDown
```

> **Execution order:** `dockerComposeUp`/`dockerComposeDown` operate directly on
> `dockerComposeFile` and are intentionally **not** wired to depend on
> `generateDockerCompose` — this lets you bring up an existing, hand-written
> compose file. When using the template workflow, run `generateDockerCompose`
> first, e.g. `./gradlew generateDockerCompose dockerComposeUp`.

Docker Run Plugin
-----------------

```gradle
plugins {
    id 'com.corevaultsolutions.docker-run' version '<version>'
}
```

Use the `dockerRun` block to configure the container. Fully qualified image
names work without a short-name lookup.

```gradle
dockerRun {
    name = 'my-container'
    image = 'docker.io/library/busybox:latest'
    network = 'bridge'
    volumes 'hostvolume': '/containervolume'
    ports '7080:5000'
    env 'MYVAR1': 'MYVALUE1', 'MYVAR2': 'MYVALUE2'
    command 'sleep', '100'
    arguments '--hostname=custom', '-P'
    daemonize = true
    clean = false
}
```

With Podman selected, `dockerRun` runs `dockerRunStatus` automatically.
A stopped or automatically removed container reports `STOPPED`.
`dockerNetworkModeStatus` reports the observed network mode. Podman stop and
removal tolerate an absent container. Connection errors fail the task.

**Docker Run Configuration Parameters**
- `name` the container name (property: `name = '...'`).
- `image` the image to use (property: `image = '...'`).
- `network` (optional) the network mode (property: `network = '...'`).
- `volumes` (optional) map of host path (resolved via `project.file()`) to container path.
- `ports` (optional) `local:container` port mappings.
- `env` (optional) environment variables to supply to the container.
- `command` (optional) the command to run.
- `arguments` (optional) extra arguments passed to `docker run`.
- `daemonize` daemonize the container after starting (property); defaults to `true`.
- `clean` (optional) add `--rm` so the container is removed after running (property); `false`.
- `ignoreExitValue` (optional) ignore the docker command's exit code (property); `false`.

Tasks
-----

 * **Docker**
   * `docker`: build a docker image with the specified name and Dockerfile
   * `dockerTag`: tag the docker image with all specified tags
   * `dockerTag<tag>`: tag the docker image with `<tag>`
   * `dockerPush`: push all generated tags, including the project version
   * `dockerPush<tag>`: push the `<tag>` docker image to a docker repository
   * `dockerTagsPush`: push all tagged docker images to a docker repository
   * `dockerPrepare`: copy selected inputs and the Dockerfile to the staging directory (staged mode only)
   * `dockerClean`: remove the staging directory (staged mode only)
   * `dockerfileZip`: build a ZIP file containing the configured Dockerfile
 * **Docker Compose**
   * `generateDockerCompose`: populate a docker-compose template with image versions
   * `dockerComposeUp`: bring up services defined in `dockerComposeFile` (detached)
   * `dockerComposeDown`: stop services defined in `dockerComposeFile`
 * **Docker Run**
   * `dockerRun`: run the specified image with the specified name
   * `dockerStop`: stop the running container
   * `dockerRunStatus`: report the run status of the container
   * `dockerNetworkModeStatus`: report the container's network mode
   * `dockerRemoveContainer`: remove the container

License
-------
This plugin is made available under the [Apache 2.0 License](http://www.apache.org/licenses/LICENSE-2.0).
It is a derivative work of the Palantir `gradle-docker` plugin; see the `NOTICE`
file and per-file headers for attribution.

Contributing
------------
Contributions to this project must follow the [contribution guide](CONTRIBUTING.md).

Releasing
---------

Releases are automated through GitHub Actions. Push a clean semantic-version Git
tag (for example `0.38.0` or `v0.38.0`) to trigger the publish workflow, which
releases to both Maven Central and the Gradle Plugin Portal.

The repository must have these GitHub Actions secrets configured:
- `MAVEN_CENTRAL_USERNAME`
- `MAVEN_CENTRAL_PASSWORD`
- `SIGNING_KEY`
- `SIGNING_PASSWORD`
- `SIGNING_KEY_ID` (optional, only if your signing subkey requires it)
- `GRADLE_PUBLISH_KEY`
- `GRADLE_PUBLISH_SECRET`

The workflow maps the Maven Central and signing secrets to the Gradle
properties expected by the publication plugins. The Plugin Portal credentials
are consumed directly from `GRADLE_PUBLISH_KEY` and `GRADLE_PUBLISH_SECRET`.

The workflow validates the Plugin Portal publication before upload, then runs
`publishAndReleaseToMavenCentral` and `publishPlugins`. Maven Central typically
takes several minutes to surface newly published artifacts, and Plugin Portal
approval or public visibility can lag behind workflow completion.

