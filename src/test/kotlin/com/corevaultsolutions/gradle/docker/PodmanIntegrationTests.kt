/*
 * (c) Copyright 2026 CoreVault Solutions.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.corevaultsolutions.gradle.docker

import groovy.json.JsonSlurper
import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.net.ServerSocket

@Tag("podman")
class PodmanIntegrationTests : AbstractContainerTest("podman") {
    @BeforeEach
    fun requireRootlessPodman() {
        assertEquals("true", cli("info", "--format={{.Host.Security.Rootless}}"), "Run podmanTest without sudo")
        file("gradle.properties").writeText("containerEngine=podman\n")
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `Containerfile builds push the selected tag and record the registry digest on cache reuse`(direct: Boolean) {
        val registry = startRegistry()
        val source = image("$registry/$testId:local")
        val target = image("$registry/$testId:rc")
        val context = if (direct) directory("image source") else projectDir
        val inputs = if (direct) "contextDir = file('image source')" else "files 'payload'"
        file("Containerfile", context).writeText("FROM $alpine\nCOPY . /context/\n")
        file("payload", context).writeText(testId)
        file("ignored", context).writeText("excluded")
        file(".containerignore", context).writeText("ignored\n")
        file(".dockerignore", context).writeText("payload\n")
        // Allow plain HTTP only for this fixture's ephemeral listener, only for its push task.
        file("test-registry.conf").writeText("[[registry]]\nlocation = \"$registry\"\ninsecure = true\n")
        buildFile.writeText(
            """
            plugins { id 'com.corevaultsolutions.docker' }
            version = 'dev'
            docker {
                imageName = '$source'
                tags = ['rc']
                $inputs
            }
            def conf = file('test-registry.conf').absolutePath
            tasks.withType(Exec).configureEach {
                if (name == 'dockerPushRc') environment 'CONTAINERS_REGISTRIES_CONF', conf
            }
            """.trimIndent(),
        )
        repeat(2) { attempt ->
            val result = gradleRunner("dockerPushRc", "--configuration-cache", "--configuration-cache-problems=fail").build()
            assertEquals(TaskOutcome.SUCCESS, result.task(":dockerTagRc")?.outcome)
            assertEquals(TaskOutcome.SUCCESS, result.task(":dockerPushRc")?.outcome)
            assertNull(result.task(":dockerPushDev"))
            if (attempt == 1) assertTrue(result.output.contains("Configuration cache entry reused"), result.output)
            if (direct) {
                assertNull(result.task(":dockerPrepare"))
                assertEquals(listOf("metadata-Rc.json"), file("build/docker").list()!!.toList())
            } else {
                assertEquals(TaskOutcome.SUCCESS, result.task(":dockerPrepare")?.outcome)
                assertTrue(file("build/docker/Dockerfile").isFile)
            }
            val metadata = JsonSlurper().parse(file("build/docker/metadata-Rc.json")) as Map<*, *>
            assertEquals(target, metadata["image.name"])
            assertEquals(manifestDigest(registry, "rc"), metadata["containerimage.digest"])
            assertFalse(projectDir.resolve("build/tmp/dockerPushRc/podman.digest").exists())
        }
        val verify = "test ! -e /context/ignored && cat /context/payload"
        assertEquals(testId, cli("run", "--rm", "--network=none", target, "sh", "-c", verify))
        assertEquals("excluded", file("ignored", context).readText())
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `Dockerfile has priority when both build files exist`(direct: Boolean) {
        val reference = image("localhost/$testId:dev")
        val architecture = cli("info", "--format={{.Host.Arch}}")
        file("Dockerfile").writeText("FROM scratch\nLABEL fixture=$testId\n")
        file("Containerfile").writeText("invalid\n")
        buildFile.writeText(
            """
            plugins { id 'com.corevaultsolutions.docker' }
            docker {
                imageName = '$reference'
                platform = ['linux/$architecture']
                ${if (direct) "contextDir = projectDir" else "files 'Containerfile'"}
            }
            """.trimIndent(),
        )
        gradleRunner("docker").build()
        assertEquals(testId, cli("image", "inspect", "--format={{.Config.Labels.fixture}}", reference))
        assertEquals(architecture, cli("image", "inspect", "--format={{.Architecture}}", reference))
    }

    @Test
    fun `standalone Run reports actual network and lifecycle state with ports and bind mounts`() {
        val name = container()
        val port = ServerSocket(0).use { it.localPort }
        file("host data/payload").writeText(testId)
        buildFile.writeText(
            """
            plugins { id 'com.corevaultsolutions.docker-run' }
            dockerRun {
                name = '$name'
                image = '$alpine'
                ports '$port:8080'
                volumes 'host data': '/data'
                arguments '--stop-timeout=1'
                command 'sleep', '300'
            }
            """.trimIndent(),
        )
        val result = gradleRunner("dockerRun").build()
        assertEquals(TaskOutcome.SUCCESS, result.task(":dockerRunStatus")?.outcome)
        assertTrue(result.output.contains("Podman container '$name' is RUNNING."), result.output)
        assertTrue(cli("port", name, "8080/tcp").contains(":$port"))
        assertEquals(testId, cli("exec", name, "cat", "/data/payload"))
        val actual = cli("container", "inspect", "--format={{.HostConfig.NetworkMode}}", name)
        assertTrue(actual.isNotBlank())
        val network = gradleRunner("dockerNetworkModeStatus").build()
        assertTrue(network.output.contains("'$actual' network mode"), network.output)

        gradleRunner("dockerStop").build()
        assertTrue(gradleRunner("dockerRunStatus").build().output.contains("is STOPPED."))
        gradleRunner("dockerRemoveContainer").build()
        assertTrue(cli("ps", "-aq", "--filter", "name=$name").isEmpty())
        assertTrue(gradleRunner("dockerRunStatus").build().output.contains("is STOPPED."))
        gradleRunner("dockerStop", "dockerRemoveContainer").build()
    }

    @Test
    fun `a removed container with a matching image name is reported as stopped`() {
        val name = container()
        val reference = image("localhost/$name:latest")
        if (cli("image", "ls", "-q", alpine).isEmpty()) cli("pull", alpine)
        cli("tag", alpine, reference)
        buildFile.writeText(
            """
            plugins { id 'com.corevaultsolutions.docker-run' }
            dockerRun {
                name = '$name'
                image = '$reference'
                clean = true
                daemonize = false
                command 'true'
            }
            """.trimIndent(),
        )
        val result = gradleRunner("dockerRun").build()
        assertTrue(result.output.contains("Podman container '$name' is STOPPED."), result.output)
    }

    @Test
    fun `standalone Compose starts and removes a service from a hand-written file`() {
        val name = container()
        file("stack file.yml").writeText(
            """
            services:
              example:
                image: "$alpine"
                container_name: "$name"
                command: ["sleep", "300"]
                stop_grace_period: 1s
            networks:
              default:
                name: "${network()}"
            """.trimIndent(),
        )
        buildFile.writeText(
            """
            plugins { id 'com.corevaultsolutions.docker-compose' }
            dockerCompose { dockerComposeFile 'stack file.yml' }
            tasks.withType(Exec).configureEach { environment 'COMPOSE_PROJECT_NAME', '$testId' }
            """.trimIndent(),
        )
        try {
            val up = gradleRunner("dockerComposeUp").build()
            assertNull(up.task(":generateDockerCompose"))
            assertEquals("true", cli("container", "inspect", "--format={{.State.Running}}", name))
        } finally {
            val down = gradleRunner("dockerComposeDown").build()
            assertNull(down.task(":generateDockerCompose"))
        }
        assertTrue(cli("ps", "-aq", "--filter", "name=$name").isEmpty())
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `manifest pushes publish exactly the requested platforms per tag on successive builds`(direct: Boolean) {
        val registry = startRegistry()
        val repository = "$registry/$testId"
        val source = manifest("$repository:local")
        val tags = mapOf("Rc" to "rc", "Dev" to "dev")
        tags.values.forEach { manifest("$repository:$it") }
        val context = if (direct) directory("image source") else projectDir
        val inputs = if (direct) "contextDir = file('image source')" else "files 'payload'"
        file("Containerfile", context).writeText("FROM scratch\nCOPY payload /payload\n")
        file("test-registry.conf").writeText("[[registry]]\nlocation = \"$registry\"\ninsecure = true\n")
        buildFile.writeText(
            """
            plugins { id 'com.corevaultsolutions.docker' }
            version = 'dev'
            docker {
                imageName = '$source'
                tags = ['rc']
                platform = ['linux/amd64', 'linux/arm64']
                noCache = true
                $inputs
            }
            def conf = file('test-registry.conf').absolutePath
            tasks.withType(Exec).configureEach {
                if (name.startsWith('dockerPush')) environment 'CONTAINERS_REGISTRIES_CONF', conf
            }
            """.trimIndent(),
        )
        var previous: String? = null
        repeat(2) { attempt ->
            file("payload", context).writeText("$testId-$attempt")
            val result = gradleRunner("dockerPush", "--configuration-cache", "--configuration-cache-problems=fail").build()
            if (attempt == 1) assertTrue(result.output.contains("Configuration cache entry reused"), result.output)
            assertEquals(TaskOutcome.SUCCESS, result.task(":docker")?.outcome)
            val digests = tags.map { (suffix, tag) ->
                assertEquals(TaskOutcome.SUCCESS, result.task(":dockerPush$suffix")?.outcome)
                val metadata = JsonSlurper().parse(file("build/docker/metadata-$suffix.json")) as Map<*, *>
                val digest = manifestDigest(registry, tag)
                assertEquals("$repository:$tag", metadata["image.name"])
                assertEquals(digest, metadata["containerimage.digest"])
                assertFalse(projectDir.resolve("build/tmp/dockerPush$suffix/podman.digest").exists())
                digest
            }
            val published = digests.distinct().single()
            assertFalse(previous == published, "Changing the payload must change the published index")
            previous = published
            val platforms = listOf("linux/amd64", "linux/arm64")
            val images = registryManifest(registry, published).descriptors("manifests")
            assertEquals(platforms, images.map { it.platform() }.sorted())
            for (child in images) {
                val digest = child["digest"] as String
                assertEquals(digest, manifestDigest(registry, digest))
            }
            val local = JsonSlurper().parseText(cli("manifest", "inspect", source)) as Map<*, *>
            assertEquals(platforms, local.descriptors("manifests").map { it.platform() }.sorted())
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `native SBOM output is local and distinct per platform or reports missing CLI support`(multi: Boolean) {
        val source = "localhost/$testId:local"
        if (multi) manifest(source) else image(source)
        val context = directory("container source")
        file("Containerfile", context).writeText("FROM scratch\nCOPY payload /payload\n")
        file("payload", context).writeText(testId)
        file(".containerignore", context).writeText("ignored/\n")
        val targets = if (multi) "platform = ['linux/amd64', 'linux/arm64']" else ""
        buildFile.writeText(
            """
            plugins { id 'com.corevaultsolutions.docker' }
            layout.buildDirectory = file('custom output')
            docker {
                imageName = '$source'
                contextDir = file('container source')
                sbom = true
                noCache = true
                $targets
            }
            """.trimIndent(),
        )
        val runner = gradleRunner("docker", "--configuration-cache", "--configuration-cache-problems=fail")
        val dir = file("custom output/docker")
        if ("--sbom-output" !in cli("build", "--help")) {
            val result = runner.buildAndFail()
            assertTrue(result.output.contains("Upgrade Podman or set sbom = false"), result.output)
            assertTrue(dir.list().isNullOrEmpty())
            return
        }
        val result = runner.build()
        assertEquals(TaskOutcome.SUCCESS, result.task(":docker")?.outcome)
        assertTrue(result.output.contains("SBOM scanner can read ignored files"), result.output)
        val files = if (multi) listOf("sbom-linux-amd64.json", "sbom-linux-arm64.json") else listOf("sbom.json")
        assertEquals(files, dir.list()!!.sorted())
        for (name in files) {
            val report = JsonSlurper().parse(dir.resolve(name)) as Map<*, *>
            assertEquals("CycloneDX", report["bomFormat"])
        }
        assertEquals(listOf(".containerignore", "Containerfile", "payload"), context.list()!!.sorted())
    }
}
