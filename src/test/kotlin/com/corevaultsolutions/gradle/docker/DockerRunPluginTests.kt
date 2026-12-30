/*
 * (c) Copyright 2015-2021 Palantir Technologies Inc. All rights reserved.
 * Modifications and additions (c) Copyright 2025-2026 CoreVault Solutions.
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
 *
 * This file is part of the CoreVault gradle-docker plugin, a Kotlin port and
 * derivative of the Palantir gradle-docker plugin, with changes by CoreVault Solutions.
 */
package com.corevaultsolutions.gradle.docker

import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.io.File
import java.net.ServerSocket

class DockerRunPluginTests : AbstractDockerTest() {

    private val name = container()

    @Test
    fun `can run, status, and stop a container made by the docker plugin`() {
        file("Dockerfile").writeText("FROM $alpine\nCMD sleep 1000\n")
        buildFile.writeText(
            """
            plugins {
                id 'com.corevaultsolutions.docker'
                id 'com.corevaultsolutions.docker-run'
            }
            docker {
                imageName = '${image()}:latest'
            }
            dockerRun {
                name = '$name'
                image = '$testId:latest'
            }
            """.trimIndent(),
        )
        val result = gradleRunner("docker", "dockerRun", "dockerRunStatus", "dockerStop").build()
        val offline = gradleRunner("dockerRunStatus", "dockerRemoveContainer").build()

        assertEquals(TaskOutcome.SUCCESS, result.task(":docker")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, result.task(":dockerRun")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, result.task(":dockerRunStatus")?.outcome)
        assertTrue(result.output.contains("Docker container '$name' is RUNNING."))
        assertEquals(TaskOutcome.SUCCESS, result.task(":dockerStop")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, offline.task(":dockerRunStatus")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, offline.task(":dockerRemoveContainer")?.outcome)
        assertTrue(offline.output.contains("Docker container '$name' is STOPPED."))
    }

    @Test
    fun `can run, status, and stop a container`() {
        val port = ServerSocket(0).use { it.localPort }
        buildFile.writeText(
            """
            plugins {
                id 'com.corevaultsolutions.docker-run'
            }
            dockerRun {
                name = '$name'
                image = '$alpine'
                ports '$port:8080'
                command 'sleep', '1000'
            }
            """.trimIndent(),
        )
        val result = gradleRunner("dockerRun", "dockerRunStatus").build()
        assertTrue(docker("port", name, "8080/tcp").contains(":$port"))
        val offline = gradleRunner("dockerStop", "dockerRunStatus", "dockerRemoveContainer").build()

        assertEquals(TaskOutcome.SUCCESS, result.task(":dockerRun")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, result.task(":dockerRunStatus")?.outcome)
        assertTrue(result.output.contains("Docker container '$name' is RUNNING."))
        assertEquals(TaskOutcome.SUCCESS, offline.task(":dockerStop")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, offline.task(":dockerRunStatus")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, offline.task(":dockerRemoveContainer")?.outcome)
        assertTrue(offline.output.contains("Docker container '$name' is STOPPED."))
    }

    @Test
    fun `can run container with configured network`() {
        buildFile.writeText(
            """
            plugins {
                id 'com.corevaultsolutions.docker-run'
            }
            dockerRun {
                name = '$name'
                image = '$alpine'
                network = 'none'
                command 'sleep', '1000'
            }
            """.trimIndent(),
        )
        val result = gradleRunner("dockerRun", "dockerNetworkModeStatus").build()

        assertEquals(TaskOutcome.SUCCESS, result.task(":dockerRun")?.outcome)
        assertTrue(result.output.contains("Docker container '$name' is configured to run with 'none' network mode."))
    }

    @Test
    fun `can optionally not daemonize`() {
        buildFile.writeText(
            """
            plugins {
                id 'com.corevaultsolutions.docker-run'
            }
            dockerRun {
                name = '$name'
                image = '$alpine'
                command 'echo', '"hello world"'
                daemonize = false
            }
            """.trimIndent(),
        )
        val result = gradleRunner("dockerRun", "dockerRunStatus").build()

        assertEquals(TaskOutcome.SUCCESS, result.task(":dockerRun")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, result.task(":dockerRunStatus")?.outcome)
        assertTrue(result.output.contains("Docker container '$name' is STOPPED."))
    }

    @Test
    fun `can optionally ignore exit code`() {
        buildFile.writeText(
            """
            plugins {
                id 'com.corevaultsolutions.docker-run'
            }
            dockerRun {
                name = '$name'
                image = '$alpine'
                command 'sh', '-c', 'exit 100'
                daemonize = false
                ignoreExitValue = true
            }
            """.trimIndent(),
        )
        val result = gradleRunner("dockerRun").build()
        assertEquals(TaskOutcome.SUCCESS, result.task(":dockerRun")?.outcome)
    }

    @Test
    fun `can set additional arguments`() {
        file("Dockerfile").writeText("FROM $alpine\nRUN mkdir /test\n")
        buildFile.writeText(
            """
            plugins {
                id 'com.corevaultsolutions.docker'
                id 'com.corevaultsolutions.docker-run'
            }
            docker {
                imageName = '${image()}:latest'
            }
            dockerRun {
                name = '$name'
                image = '$testId:latest'
                arguments '-w=/test'
                daemonize = false
                command 'pwd'
            }
            """.trimIndent(),
        )
        val result = gradleRunner("docker", "dockerRun", "dockerRunStatus").build()

        assertEquals(TaskOutcome.SUCCESS, result.task(":dockerRun")?.outcome)
        assertTrue(result.output.contains("/test"))
        assertEquals(TaskOutcome.SUCCESS, result.task(":dockerRunStatus")?.outcome)
        assertTrue(result.output.contains("Docker container '$name' is STOPPED."))
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `can mount relative and absolute volumes`(absolute: Boolean) {
        val testFolder = directory("test")
        val hostPath = if (absolute) escapePath(testFolder.absolutePath) else "test"
        File(testFolder, "testfile").writeText("HELLO WORLD")
        buildFile.writeText(
            """
            plugins { id 'com.corevaultsolutions.docker-run' }
            dockerRun {
                name = '$name'
                image = '$alpine'
                volumes "$hostPath": "/test"
                daemonize = false
                command 'cat', '/test/testfile'
            }
            """.trimIndent(),
        )
        val result = gradleRunner("dockerRun").build()
        assertEquals(TaskOutcome.SUCCESS, result.task(":dockerRun")?.outcome)
        assertTrue(result.output.contains("HELLO WORLD"))
        assertEquals(TaskOutcome.SUCCESS, result.task(":dockerRunStatus")?.outcome)
        assertTrue(result.output.contains("Docker container '$name' is STOPPED."))
    }

    @Test
    fun `can run with environment variables`() {
        file("Dockerfile").writeText(
            """
            FROM $alpine
            RUN mkdir /test
            VOLUME /test
            ENV MYVAR1=QUUW
            ENV MYVAR2=QUUX
            ENV MYVAR3=QUUY
            ENV MYVAR4=QUUZ
            CMD echo "${'$'}MYVAR1 = ${'$'}MYVAR2 = ${'$'}MYVAR3 = ${'$'}MYVAR4"
            """.trimIndent(),
        )
        buildFile.writeText(
            """
            plugins {
                id 'com.corevaultsolutions.docker'
                id 'com.corevaultsolutions.docker-run'
            }
            docker {
                imageName = '${image()}:latest'
            }
            dockerRun {
                name = '$name'
                image = '$testId:latest'
                env 'MYVAR1': 'FOO', 'MYVAR2': 'BAR', 'MYVAR4': 'ZIP'
                daemonize = false
            }
            """.trimIndent(),
        )
        val result = gradleRunner("docker", "dockerRun", "dockerRunStatus").build()

        assertEquals(TaskOutcome.SUCCESS, result.task(":dockerRun")?.outcome)
        assertTrue(result.output.contains("FOO = BAR = QUUY = ZIP"))
        assertEquals(TaskOutcome.SUCCESS, result.task(":dockerRunStatus")?.outcome)
        assertTrue(result.output.contains("Docker container '$name' is STOPPED."))
    }

}
