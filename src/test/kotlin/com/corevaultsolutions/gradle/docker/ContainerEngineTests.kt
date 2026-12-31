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

import org.gradle.api.GradleException
import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

class ContainerEngineTests : AbstractPluginTest() {
    @Test
    fun `help and template generation do not realize or launch engine tasks`() {
        file("Containerfile").writeText("FROM scratch\n")
        file("docker-compose.yml.template").writeText("image: '{{app}}'\n")
        buildFile.writeText(
            """
            plugins {
                id 'com.corevaultsolutions.docker'
                id 'com.corevaultsolutions.docker-run'
                id 'com.corevaultsolutions.docker-compose'
            }
            dockerCompose { templateToken 'app', 'repo/app:latest' }
            tasks.withType(Exec).configureEach { throw new GradleException("Eager Exec task") }
            ['dockerRun', 'dockerRunStatus', 'dockerTag', 'dockerTagsPush', 'dockerPrepare', 'dockerClean'].each { n ->
                tasks.named(n) { throw new GradleException("Eager task " + n) }
            }
            """.trimIndent(),
        )

        val result = gradleRunner("help", "generateDockerCompose", "-PcontainerEngine=unavailable").build()
        assertEquals(TaskOutcome.SUCCESS, result.task(":help")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, result.task(":generateDockerCompose")?.outcome)
        assertEquals("image: 'repo/app:latest'", file("docker-compose.yml").readText().trim())
    }

    @Test
    fun `individually registered Run tasks use the same engine convention`() {
        buildFile.writeText(
            """
            import com.corevaultsolutions.gradle.docker.DockerRunStatusTask
            plugins { id 'com.corevaultsolutions.docker-run' }
            def extra = tasks.register('extraStatus', DockerRunStatusTask)
            assert extra.get().containerEngine.get() == tasks.dockerRunStatus.containerEngine.get()
            assert extra.get().containerEngine.get() == (findProperty('containerEngine') ?: 'docker')
            """.trimIndent(),
        )
        gradleRunner("help").build()
        gradleRunner("help", "-PcontainerEngine=podman").build()
    }

    @Test
    fun `command line property overrides project defaults in the Kotlin DSL`() {
        file("gradle.properties").writeText("containerEngine=docker\n")
        buildFileKts.writeText(
            """
            plugins {
                id("com.corevaultsolutions.docker")
                id("com.corevaultsolutions.docker-compose")
            }
            docker {
                imageName = "example:dev"
                tags = setOf("rc")
            }
            afterEvaluate {
                fun command(name: String) = tasks.named<Exec>(name).get().commandLine
                check(command("docker") == listOf("podman", "build", "-t", "example:dev", "-f", "Dockerfile", "."))
                check(command("dockerTagRc") == listOf("podman", "tag", "example:dev", "example:rc"))
                check(command("dockerPushRc") == listOf("podman", "push", "--digestfile",
                    file("build/tmp/dockerPushRc/podman.digest").absolutePath, "example:rc"))
                check(command("dockerComposeUp") == listOf("podman", "compose", "-f",
                    file("docker-compose.yml").absolutePath, "up", "-d"))
            }
            """.trimIndent(),
        )
        gradleRunner("help", "-PcontainerEngine=podman").build()
    }

    @ParameterizedTest
    @ValueSource(strings = ["docker-compose", "docker compose -p test-project"])
    fun `explicit compose command takes precedence over the selected engine`(command: String) {
        buildFile.writeText(
            """
            plugins { id 'com.corevaultsolutions.docker-compose' }
            def early = tasks.getByName('dockerComposeUp')
            dockerCompose {
                composeCommand = '$command'
                dockerComposeFile 'custom file.yml'
            }
            afterEvaluate {
                def prefix = '$command'.split(' ').toList() + ['-f', file('custom file.yml').absolutePath]
                assert early.commandLine == prefix + ['up', '-d']
                assert tasks.dockerComposeDown.commandLine == prefix + ['down']
            }
            """.trimIndent(),
        )
        gradleRunner("help", "-PcontainerEngine=podman").build()
    }

    @ParameterizedTest
    @ValueSource(strings = ["docker", "dockerStop", "dockerComposeUp"])
    fun `invalid engines are rejected by each plugin before execution`(task: String) {
        val suffix = when (task) {
            "dockerStop" -> "-run"
            "dockerComposeUp" -> "-compose"
            else -> ""
        }
        val config = when (task) {
            "dockerStop" -> "dockerRun { name = 'test' }"
            "dockerComposeUp" -> ""
            else -> "docker { imageName = 'test' }"
        }
        buildFile.writeText("plugins { id 'com.corevaultsolutions.docker$suffix' }\n$config\n")
        val result = gradleRunner(task, "-PcontainerEngine=unsupported").buildAndFail()
        assertTrue(result.output.contains("Invalid containerEngine 'unsupported'"), result.output)
        assertTrue(result.output.contains("docker, podman"))
        assertNull(result.task(":dockerPrepare"))
    }

    @ParameterizedTest
    @ValueSource(strings = [
        "buildx = true", "load = true", "push = true",
        "builder = 'remote'", "sbomGenerator = 'generator'", "provenanceMode = 'min'",
    ])
    fun `Docker-only flags fail before Podman can build or push`(setting: String) {
        buildFile.writeText(
            """
            plugins { id 'com.corevaultsolutions.docker' }
            docker {
                imageName = 'registry.invalid/demo'
                tags = ['rc']
                $setting
            }
            """.trimIndent(),
        )
        val result = gradleRunner("dockerPushRc", "-PcontainerEngine=podman").buildAndFail()
        assertTrue(result.output.contains("Buildx options require Docker"), result.output)
        assertTrue(result.output.contains("Remove ${setting.substringBefore(' ')} from docker"), result.output)
        assertTrue(result.output.contains("-PcontainerEngine=docker"))
        assertNull(result.task(":dockerPrepare"))
    }

    @ParameterizedTest
    @ValueSource(strings = ["'linux/amd64,linux/arm64'", "''", "'linux/amd64', ' '"])
    fun `Podman rejects comma-separated or blank targets before staging`(targets: String) {
        buildFile.writeText(
            """
            plugins { id 'com.corevaultsolutions.docker' }
            docker {
                imageName = 'demo'
                platform = [$targets]
            }
            """.trimIndent(),
        )
        val result = gradleRunner("docker", "-PcontainerEngine=podman").buildAndFail()
        assertTrue(result.output.contains("one target per entry"), result.output)
        assertNull(result.task(":dockerPrepare"))
    }

    @Test
    fun `only supported engines and a nonempty Compose override are accepted`() {
        assertEquals("docker", ContainerEngine.parse(" Docker ").executable)
        assertEquals("podman", ContainerEngine.parse("PODMAN").executable)
        listOf("", " ", "docker --debug", "relative/podman").forEach {
            assertThrows(IllegalArgumentException::class.java) { ContainerEngine.parse(it) }
        }
        assertThrows(IllegalArgumentException::class.java) { ContainerEngine.parse("docker").composeCommand("  ") }
    }

    @Test
    fun `direct context warnings respect the selected CLI's ignore files`() {
        val docker = ContainerEngine.parse("docker")
        val podman = ContainerEngine.parse("podman")
        val dockerfile = file("image/Runtime")
        file("image/Runtime.dockerignore").writeText("build/\n")
        assertNull(docker.ignoreWarning(projectDir, dockerfile))
        assertTrue(podman.ignoreWarning(projectDir, dockerfile)!!.contains(".containerignore"))
        file(".containerignore").writeText("build/\n")
        assertNull(podman.ignoreWarning(projectDir, dockerfile))
        assertTrue(docker.ignoreWarning(projectDir, file("Dockerfile"))!!.contains("Docker context"))
    }

    @Test
    fun `status output distinguishes stopped missing and failed inspections`() {
        assertEquals("STOPPED", runningStatus(inspectValue(CommandOutput(0, "false", ""), "demo")))
        assertNull(inspectValue(CommandOutput(1, "", "Error: No such object: demo"), "demo"))
        assertNull(inspectValue(CommandOutput(125, "", "Error: no such container \"demo\""), "demo"))
        val unavailable = CommandOutput(1, "", "Cannot connect to engine")
        val failure = assertThrows(GradleException::class.java) { inspectValue(unavailable, "demo") }
        assertTrue(failure.message!!.contains(unavailable.stderr))
        assertThrows(GradleException::class.java) { runningStatus("unknown") }
        assertFalse(networkStatus("none", null).contains("null"))
        assertEquals("runs with 'pasta' network mode.", networkStatus("pasta", null, isPodman = true))
        assertEquals("runs with 'default' network mode.", networkStatus("default", null, isPodman = true))
    }

    @Test
    fun `empty or failed inspections never become digest metadata`() {
        assertThrows(GradleException::class.java) { ImageMetadata.fromDocker("demo", CommandOutput(0, "", "")) }
        assertThrows(GradleException::class.java) { ImageMetadata.fromDocker("demo", CommandOutput(0, "<no value>", "")) }
        val failure = assertThrows(GradleException::class.java) {
            ImageMetadata.fromDocker("demo", CommandOutput(1, "partial", "cannot inspect"))
        }
        assertTrue(failure.message!!.contains("cannot inspect"))
    }

    @Test
    fun `classic Docker forwards one platform and requires Buildx for multiple platforms`() {
        buildFile.writeText(
            """
            plugins { id 'com.corevaultsolutions.docker' }
            docker {
                imageName = 'demo:local'
                platform = ['linux/amd64']
            }
            afterEvaluate {
                assert tasks.docker.commandLine == ['docker', 'build', '--platform', 'linux/amd64', '-t', 'demo:local', '.']
            }
            """.trimIndent(),
        )
        gradleRunner("help").build()
        buildFile.appendText("\ndocker { platform = ['linux/amd64', 'linux/arm64'] }\n")
        val failure = gradleRunner("dockerPush").buildAndFail()
        assertTrue(failure.output.contains("Multi-platform Docker builds require buildx = true"), failure.output)
        assertNull(failure.task(":dockerPrepare"))
    }

    @Test
    fun `malformed Podman manifest targets fail before creating report files`() {
        buildFile.writeText(
            """
            plugins { id 'com.corevaultsolutions.docker' }
            docker {
                imageName = 'demo:local'
                platform = ['linux/amd64', 'linux/arm/../../bad']
                sbom = true
            }
            """.trimIndent(),
        )
        val failure = gradleRunner("dockerPush", "-PcontainerEngine=podman").buildAndFail()
        assertTrue(failure.output.contains("os/arch/variant"), failure.output)
        assertNull(failure.task(":dockerPrepare"))
        assertFalse(projectDir.resolve("build/docker").exists())
    }
}
