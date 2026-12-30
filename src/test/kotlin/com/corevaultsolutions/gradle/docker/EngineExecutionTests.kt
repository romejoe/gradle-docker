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
import org.junit.jupiter.api.Test
import java.io.File
import kotlin.system.exitProcess

/** A real child process that records its working directory and the argument boundaries it received. */
object RecordingCli {
    @JvmStatic
    fun main(args: Array<String>) {
        val log = File(args[0])
        val command = args.drop(1)
        log.appendText((listOf(File("").absolutePath) + command).joinToString("\t") + "\n")
        System.getenv("GRADLE_DOCKER_RECORD_MARKER")?.let { println("marker=$it") }
        when (command[1]) {
            "inspect" -> {
                System.err.println("diagnostic on stderr")
                when (command[2]) {
                    "--format={{.State.Running}}" -> println("true")
                    "--format={{.HostConfig.NetworkMode}}" -> println("bridge")
                    "--format" -> println("registry.invalid/app@sha256:" + "a".repeat(64))
                    else -> exitProcess(3)
                }
            }
            "buildx" -> {
                val index = command.indexOf("--metadata-file")
                if (index >= 0) File(command[index + 1]).writeText("""{"containerimage.digest":"recorded"}""")
            }
            "push" -> if (command.last().endsWith(":fail")) exitProcess(18)
        }
    }
}

class EngineExecutionTests : AbstractPluginTest() {
    private val trace: File get() = file("commands.log")

    private fun recorder(name: String): File {
        val windows = File.separatorChar == '\\'
        val launcher = file("test tools/$name" + if (windows) ".cmd" else "")
        val java = File(System.getProperty("java.home"), if (windows) "bin/java.exe" else "bin/java")
        val cli = RecordingCli::class.java
        val classpath = listOf(cli, Unit::class.java).joinToString(File.pathSeparator) {
            File(it.protectionDomain.codeSource.location.toURI()).absolutePath
        }
        val invoke = """ "$java" -cp "$classpath" ${cli.name} "${trace.absolutePath}" $name""".trim()
        launcher.writeText(if (windows) "@echo off\r\n$invoke %*\r\n" else "#!/bin/sh\nexec $invoke \"\$@\"\n")
        if (!windows) check(launcher.setExecutable(true))
        return launcher
    }

    private fun calls(directory: File = projectDir): List<List<String>> =
        trace.readLines().map { line ->
            val parts = line.split('\t')
            assertEquals(directory.canonicalFile, File(parts.first()).canonicalFile)
            parts.drop(1)
        }

    @Test
    fun `classic push uses the selected engine for every step including digest inspection on cache reuse`() {
        val engine = recorder("podman")
        file("Dockerfile").writeText("FROM scratch\n")
        buildFile.writeText(
            """
            plugins { id 'com.corevaultsolutions.docker' }
            docker {
                imageName = 'registry.invalid/app:local'
                tags = ['rc']
                buildArgs = [MESSAGE: 'two words']
            }
            """.trimIndent(),
        )
        val expected = listOf(
            listOf("podman", "build", "--build-arg", "MESSAGE=two words", "-t", "registry.invalid/app:local", "."),
            listOf("podman", "tag", "registry.invalid/app:local", "registry.invalid/app:rc"),
            listOf("podman", "push", "registry.invalid/app:rc"),
            listOf("podman", "inspect", "--format", "{{index .RepoDigests 0}}", "registry.invalid/app:rc"),
        )
        repeat(2) { attempt ->
            val result = gradleRunner(
                "dockerPushRc", "-PcontainerEngine=$engine", "--configuration-cache", "--configuration-cache-problems=fail",
            ).build()
            assertEquals(TaskOutcome.SUCCESS, result.task(":dockerPushRc")?.outcome)
            if (attempt == 1) assertTrue(result.output.contains("Configuration cache entry reused"), result.output)
            assertEquals(expected, calls(file("build/docker")).takeLast(4))
            val metadata = JsonSlurper().parse(file("build/docker/metadata-Rc.json")) as Map<*, *>
            assertEquals("registry.invalid/app@sha256:" + "a".repeat(64), metadata["containerimage.digest"])
            assertEquals("registry.invalid/app:rc", metadata["image.name"])
        }
        assertEquals(expected + expected, calls(file("build/docker")))
    }

    @Test
    fun `switching engines with the configuration cache updates both direct builds and Run`() {
        val docker = recorder("docker")
        val podman = recorder("podman")
        file("gradle.properties").writeText("containerEngine=${docker.invariantSeparatorsPath}\n")
        val dockerfile = file("Dockerfile").apply { writeText("FROM scratch\n") }
        file(".containerignore").writeText("**\n")
        buildFile.writeText(
            """
            plugins {
                id 'com.corevaultsolutions.docker'
                id 'com.corevaultsolutions.docker-run'
            }
            docker {
                imageName = 'app:dev'
                contextDir = projectDir
            }
            dockerRun { name = 'app' }
            tasks.named('dockerRunStatus') { dependsOn 'docker' }
            """.trimIndent(),
        )
        fun status(vararg options: String) = gradleRunner(
            "dockerRunStatus", "--configuration-cache", "--configuration-cache-problems=fail", *options,
        ).build()
        assertTrue(status().output.contains("No .dockerignore"))
        val switched = status("-PcontainerEngine=$podman")
        assertFalse(switched.output.contains("No .dockerignore"))
        assertTrue(switched.output.contains("Podman container 'app' is RUNNING."), switched.output)
        val expected = listOf("docker", "podman").flatMap { engine ->
            listOf(
                listOf(engine, "build", "-t", "app:dev", "-f", dockerfile.absolutePath, projectDir.absolutePath),
                listOf(engine, "inspect", "--format={{.State.Running}}", "app"),
            )
        }
        assertEquals(expected, calls())
    }

    @Test
    fun `standalone Run uses the selected CLI for run finalizer network stop and removal`() {
        val engine = recorder("podman")
        val host = directory("local volume")
        buildFile.writeText(
            """
            plugins { id 'com.corevaultsolutions.docker-run' }
            dockerRun {
                name = 'fixture'
                image = 'sample:local'
                network = 'bridge'
                ports '8080:80'
                volumes 'local volume': '/data'
                env 'MESSAGE': 'two words'
                arguments '--read-only'
                command 'echo', 'hello world'
            }
            """.trimIndent(),
        )
        fun runTask(name: String) = gradleRunner(
            name, "-PcontainerEngine=$engine", "--configuration-cache", "--configuration-cache-problems=fail",
        ).build()
        val result = runTask("dockerRun")
        assertTrue(result.output.contains("Podman container 'fixture' is RUNNING."), result.output)
        val network = runTask("dockerNetworkModeStatus")
        assertTrue(network.output.contains("'bridge' network mode"), network.output)
        runTask("dockerStop")
        runTask("dockerRemoveContainer")
        val actual = calls()
        assertEquals(5, actual.size)
        assertEquals(
            listOf(
                listOf(
                    "podman", "run", "-d", "--network", "bridge", "-p", "8080:80", "-v", "$host:/data",
                    "-e", "MESSAGE=two words", "--name", "fixture", "--read-only", "sample:local", "echo", "hello world",
                ),
                listOf("podman", "inspect", "--format={{.State.Running}}", "fixture"),
                listOf("podman", "inspect", "--format={{.HostConfig.NetworkMode}}", "fixture"),
                listOf("podman", "stop", "fixture"),
                listOf("podman", "rm", "fixture"),
            ),
            actual,
        )
    }

    @Test
    fun `standalone Compose honors gradle properties and works with a hand-written file`() {
        val engine = recorder("podman")
        file("gradle.properties").writeText("containerEngine=${engine.invariantSeparatorsPath}\n")
        val compose = file("stack folder/stack.yml").apply { writeText("services: {}\n") }
        buildFile.writeText(
            """
            plugins { id 'com.corevaultsolutions.docker-compose' }
            dockerCompose { dockerComposeFile 'stack folder/stack.yml' }
            """.trimIndent(),
        )
        for (name in listOf("dockerComposeUp", "dockerComposeDown")) {
            val result = gradleRunner(name, "--configuration-cache", "--configuration-cache-problems=fail").build()
            assertNull(result.task(":generateDockerCompose"))
        }
        assertEquals(
            listOf(
                listOf("podman", "compose", "-f", compose.absolutePath, "up", "-d"),
                listOf("podman", "compose", "-f", compose.absolutePath, "down"),
            ),
            calls(),
        )
        assertEquals("services: {}\n", compose.readText())
    }

    @Test
    fun `direct Buildx push preserves Exec options arguments and execution result`() {
        val engine = recorder("docker")
        val dir = directory("image source")
        val dockerfile = file("image source/Dockerfile").apply { writeText("FROM scratch\n") }
        file("image source/.dockerignore").writeText("ignored\n")
        buildFile.writeText(
            """
            plugins { id 'com.corevaultsolutions.docker' }
            docker {
                imageName = 'registry.invalid/app:dev'
                contextDir = file('image source')
                tags = ['rc']
                buildx = true
                load = true
            }
            tasks.withType(Exec).configureEach { t ->
                t.environment 'GRADLE_DOCKER_RECORD_MARKER', 'custom'
                t.argumentProviders.add({ ['--progress=plain'] } as CommandLineArgumentProvider)
                t.doLast { completed -> assert completed.executionResult.get().exitValue == 0 }
            }
            """.trimIndent(),
        )
        val result = gradleRunner("dockerPushRc", "-PcontainerEngine=$engine").build()
        val metadata = file("build/docker/metadata-Rc.json")
        assertTrue(result.output.contains("marker=custom"), result.output)
        assertEquals(
            listOf(
                "docker", "buildx", "build", "--push", "-t", "registry.invalid/app:rc",
                "--metadata-file", metadata.absolutePath, "-f", dockerfile.absolutePath, dir.absolutePath, "--progress=plain",
            ),
            calls(dir).single(),
        )
        assertEquals("recorded", (JsonSlurper().parse(metadata) as Map<*, *>)["containerimage.digest"])
    }

    @Test
    fun `a failing push never runs inspection or publishes metadata`() {
        val engine = recorder("docker")
        file("Dockerfile").writeText("FROM scratch\n")
        buildFile.writeText(
            """
            plugins { id 'com.corevaultsolutions.docker' }
            docker {
                imageName = 'registry.invalid/app:local'
                tags = ['fail']
            }
            """.trimIndent(),
        )
        val result = gradleRunner("dockerPushFail", "-PcontainerEngine=$engine").buildAndFail()
        assertEquals(TaskOutcome.FAILED, result.task(":dockerPushFail")?.outcome)
        assertTrue(result.output.contains("exit value 18"), result.output)
        assertEquals(listOf("build", "tag", "push"), calls(file("build/docker")).map { it[1] })
        assertFalse(file("build/docker/metadata-Fail.json").exists())
    }
}
