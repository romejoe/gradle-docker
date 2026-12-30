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

class DockerComposePluginTests : AbstractPluginTest() {

    @Test
    fun `Generates docker-compose yml from template with version strings replaced`() {
        file("Dockerfile").writeText("Foo")
        file("docker-compose.yml.template").writeText(
            """
            service1:
              image: 'repository/service1:{{com.google.guava:guava}}'
            service2:
              image: 'repository/service2:{{org.slf4j:slf4j-api}}'
            current-service:
              image: '{{currentImageName}}'
            """.trimIndent(),
        )
        buildFile.writeText(
            """
            plugins {
                id 'com.corevaultsolutions.docker-compose'
            }
            repositories {
                mavenCentral()
            }
            dockerCompose {
                templateTokens(['currentImageName': 'snapshot.docker.registry/current-service:1.0.0-1-gabcabcd'])
            }
            dependencies {
                docker 'io.dropwizard:dropwizard-jackson:0.8.2'
                docker 'com.google.guava:guava:17.0'
            }
            """.trimIndent(),
        )
        val result = gradleRunner("generateDockerCompose", "--stacktrace").build()
        assertEquals(TaskOutcome.SUCCESS, result.task(":generateDockerCompose")?.outcome)
        val dockerComposeText = file("docker-compose.yml").readText()
        assertTrue(dockerComposeText.contains("repository/service1:18.0"))
        assertTrue(dockerComposeText.contains("repository/service2:1.7.10"))
        assertTrue(dockerComposeText.contains("image: 'snapshot.docker.registry/current-service:1.0.0-1-gabcabcd'"))
    }

    @Test
    fun `Fails if docker-compose yml template has unmatched version tokens`() {
        file("Dockerfile").writeText("Foo")
        file("docker-compose.yml.template").writeText(
            """
            service1:
              image: 'repository/service1:{{foo:bar}}'
            """.trimIndent(),
        )
        buildFile.writeText(
            """
            plugins {
                id 'com.corevaultsolutions.docker-compose'
            }
            repositories {
                mavenCentral()
            }
            dependencies {
                docker 'com.google.guava:guava:17.0'
            }
            """.trimIndent(),
        )
        val result = gradleRunner("generateDockerCompose", "--stacktrace").buildAndFail()
        assertTrue(result.output.contains("Failed to resolve Docker dependencies declared in"))
        assertTrue(result.output.contains("{{foo:bar}}"))
    }

    @Test
    fun `docker-compose template and file can have custom locations`() {
        file("Dockerfile").writeText("Foo")
        file("templates/customTemplate.yml").writeText("nothing\n")
        buildFile.writeText(
            """
            plugins {
                id 'com.corevaultsolutions.docker-compose'
            }
            repositories {
                mavenCentral()
            }
            dockerCompose {
                template 'templates/customTemplate.yml'
                dockerComposeFile 'compose-files/customDockerCompose.yml'
            }
            """.trimIndent(),
        )
        val result = gradleRunner("generateDockerCompose", "--stacktrace").build()
        assertEquals(TaskOutcome.SUCCESS, result.task(":generateDockerCompose")?.outcome)
        assertTrue(file("compose-files/customDockerCompose.yml").exists())
    }

    @Test
    fun `Fails if template is configured but does not exist`() {
        file("Dockerfile").writeText("Foo")
        buildFile.writeText(
            """
            plugins {
                id 'com.corevaultsolutions.docker-compose'
            }
            dockerCompose {
                template 'templates/customTemplate.yml'
            }
            """.trimIndent(),
        )
        val result = gradleRunner("generateDockerCompose").buildAndFail()
        assertTrue(result.output.contains("Could not find specified template file"))
    }

    @Test
    fun `standalone docker-compose remains the default`() {
        buildFile.writeText(
            """
            plugins { id 'com.corevaultsolutions.docker-compose' }
            task printInfo {
                doLast {
                    println "UP: ${'$'}{tasks.dockerComposeUp.commandLine}"
                    println "DOWN: ${'$'}{tasks.dockerComposeDown.commandLine}"
                }
            }
            """.trimIndent(),
        )
        val result = gradleRunner("printInfo").build()
        val composeFile = file("docker-compose.yml")
        assertTrue(result.output.contains("UP: [docker-compose, -f, $composeFile, up, -d]"))
        assertTrue(result.output.contains("DOWN: [docker-compose, -f, $composeFile, down]"))
    }
}

class DockerComposeIntegrationTests : AbstractDockerTest() {
    private fun configureCompose(fileName: String? = null) {
        buildFile.writeText(
            """
            plugins { id 'com.corevaultsolutions.docker-compose' }
            dockerCompose {
                composeCommand = 'docker compose -p $testId'
                ${fileName?.let { "dockerComposeFile '$it'" }.orEmpty()}
            }
            """.trimIndent(),
        )
    }

    @Test
    fun `compose rejects invalid files`() {
        configureCompose()
        file("docker-compose.yml").writeText("FOO")
        val result = gradleRunner("dockerComposeUp").buildAndFail()
        assertEquals(TaskOutcome.FAILED, result.task(":dockerComposeUp")?.outcome)
        assertTrue(result.output.contains("mapping") || result.output.contains("unmarshal") || result.output.contains("yaml"))
    }

    @Test
    fun `compose uses the default project file`() {
        checkBindMount()
    }

    @Test
    fun `compose uses a custom project file`() {
        checkBindMount("test-file.yml")
    }

    private fun checkBindMount(fileName: String? = null) {
        configureCompose(fileName)
        file(fileName ?: "docker-compose.yml").writeText(
            """
            services:
              hello:
                container_name: "$testId"
                image: "$alpine"
                command: touch /test/result
                volumes:
                  - ./:/test
            """.trimIndent(),
        )
        try {
            gradleRunner("dockerComposeUp").build()
            // Compose starts detached. Wait for the command before inspecting its output.
            assertEquals("0", docker("wait", testId))
            assertTrue(file("result").exists())
        } finally {
            gradleRunner("dockerComposeDown").build()
        }
    }

    @Test
    fun `compose down removes a running service`() {
        configureCompose()
        file("docker-compose.yml").writeText(
            """
            services:
              hello:
                container_name: "$testId"
                image: "$alpine"
                command: sleep 300
                stop_grace_period: 1s
            """.trimIndent(),
        )
        try {
            gradleRunner("dockerComposeUp").build()
            assertEquals("true", docker("inspect", "--format={{.State.Running}}", testId))
        } finally {
            val result = gradleRunner("dockerComposeDown").build()
            assertEquals(TaskOutcome.SUCCESS, result.task(":dockerComposeDown")?.outcome)
        }
        assertTrue(docker("ps", "-aq", "--filter", "name=^/$testId$").isEmpty())
    }
}
