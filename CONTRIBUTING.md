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
| `./gradlew dockerTest` | Run the live integration suite, including a push to a disposable registry |

Run both `build` and `dockerTest` for changes to Docker behavior. The Docker
job requires a running Linux container engine, Buildx and Compose v2
(`docker compose`). It may pull Alpine and the official registry image.
The registry listens on an ephemeral port on the engine's loopback interface
using host networking. The tests create uniquely named resources and clean
them up after each test. No external push credentials are needed.

Include tests for every new feature or fix. Add engine-free tests to
`AbstractPluginTest` subclasses. For changes to CLI arguments, use the
recording executable in `EngineExecutionTests` to check argument boundaries,
working directories and exit handling without installing Docker or Podman.
Use `AbstractDockerTest` for tests that need Docker so that JUnit selects them
only for `dockerTest`. Missing engine support must fail that job, including
when `CI=true`.


Documentation
-------------
Up-to-date documentation makes all our lives easier. If you are adding a new feature, enhancing an existing feature, or
fixing an issue, please add or modify the documentation as needed and include it with your pull request.
