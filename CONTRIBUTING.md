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
Use the Gradle wrapper with an installed JDK 17 or newer. CI uses JDK 21 and
the plugin targets Java 17. Set `JAVA_HOME` to your JDK if necessary. The
wrapper no longer downloads JDKs. On Windows, use `.\gradlew.bat`.

| Command | Checks |
| --- | --- |
| `./gradlew build` | Compile, package, verify dependency locks, validate the plugins and run the engine-free suite |
| `./gradlew test` | Unit and TestKit coverage for Groovy and Kotlin builds, including configuration-cache reuse |
| `./gradlew test --tests '*ContainerEngineTests' --tests '*EngineExecutionTests'` | Engine selection and recorded CLI arguments across all three plugins |
| `./gradlew test -PtestGradleVersion=9.5.1` | Run TestKit consumer builds with a chosen Gradle version |
| `./gradlew dockerTest` | Run the live Docker suite with Buildx, Compose and a disposable registry |
| `./gradlew podmanTest` | Run the rootless Podman suite with a Compose provider and a disposable registry |

Run `build` and the live suite for each affected engine. For shared code,
run both live suites. The Docker job requires Linux containers, Buildx and
Compose v2 (`docker compose`). The Podman job uses Linux and a non-root user.
On Ubuntu 24.04, prepare the Podman job with the following commands.

```sh
sudo apt-get install podman podman-compose uidmap slirp4netns
export PODMAN_COMPOSE_PROVIDER=podman-compose
podman info --format '{{.Host.Security.Rootless}}'  # expect true
podman compose version
./gradlew podmanTest
```

CI blocks Docker commands in the Podman job. Both live suites may pull Alpine
and the official registry image. Pushes go to an ephemeral loopback listener
on the engine host. The Podman fixture permits HTTP only for that registry
in its push task. The tests create uniquely named resources and clean them
up after each test. No external push credentials are needed.

Include tests for every new feature or fix. Add engine-free tests to
`AbstractPluginTest` subclasses. For changes to CLI arguments, use the
recording executable in `EngineExecutionTests` to check argument boundaries,
working directories and exit handling without installing Docker or Podman.
Use `AbstractDockerTest` for Docker and `@Tag("podman")` with
`AbstractContainerTest("podman")` for Podman. Each live suite must fail
when its engine is missing, including when `CI=true`.


Documentation
-------------
Up-to-date documentation makes all our lives easier. If you are adding a new feature, enhancing an existing feature, or
fixing an issue, please add or modify the documentation as needed and include it with your pull request.
