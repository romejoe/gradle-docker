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
import java.io.File
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import java.util.stream.Stream
import java.util.zip.ZipFile

class CoreVaultDockerPluginTests : AbstractPluginTest() {

    // -------------------------------------------------------------------------
    // Unit test: computeName (no Docker required)
    // -------------------------------------------------------------------------

    @ParameterizedTest(name = "computeName({0}, {1}) == {2}")
    @MethodSource("computeNameCases")
    fun `computeName replaces name correctly`(name: String, tag: String, expected: String) {
        assertEquals(expected, CoreVaultDockerPlugin.computeName(name, tag))
    }

    companion object {
        @JvmStatic
        fun computeNameCases(): Stream<Arguments> =
            Stream.of(
                Arguments.of("v1", "latest", "v1:latest"),
                Arguments.of("v1:1", "latest", "v1:latest"),
                Arguments.of("host/v1", "latest", "host/v1:latest"),
                Arguments.of("host/v1:1", "latest", "host/v1:latest"),
                Arguments.of("host:port/v1", "latest", "host:port/v1:latest"),
                Arguments.of("host:port/v1:1", "latest", "host:port/v1:latest"),
                Arguments.of("v1", "name@latest", "v1:latest"),
                Arguments.of("v1:1", "name@latest", "v1:latest"),
                Arguments.of("host/v1", "name@latest", "host/v1:latest"),
                Arguments.of("host/v1:1", "name@latest", "host/v1:latest"),
                Arguments.of("host:port/v1", "name@latest", "host:port/v1:latest"),
                Arguments.of("host:port/v1:1", "name@latest", "host:port/v1:latest"),
                Arguments.of("v1", "name@v2:latest", "v2:latest"),
                Arguments.of("v1:1", "name@v2:latest", "v2:latest"),
                Arguments.of("host/v1", "name@v2:latest", "v2:latest"),
                Arguments.of("host/v1:1", "name@v2:latest", "v2:latest"),
                Arguments.of("host:port/v1", "name@v2:latest", "v2:latest"),
                Arguments.of("host:port/v1:1", "name@v2:latest", "v2:latest"),
                Arguments.of("v1", "name@host/v2", "host/v2"),
                Arguments.of("v1:1", "name@host/v2", "host/v2"),
                Arguments.of("host/v1", "name@host/v2", "host/v2"),
                Arguments.of("host/v1:1", "name@host/v2", "host/v2"),
                Arguments.of("host:port/v1", "name@host/v2", "host/v2"),
                Arguments.of("host:port/v1:1", "name@host/v2", "host/v2"),
                Arguments.of("v1", "name@host/v2:2", "host/v2:2"),
                Arguments.of("v1:1", "name@host/v2:2", "host/v2:2"),
                Arguments.of("host/v1", "name@host/v2:2", "host/v2:2"),
                Arguments.of("host/v1:1", "name@host/v2:2", "host/v2:2"),
                Arguments.of("host:port/v1", "name@host/v2:2", "host/v2:2"),
                Arguments.of("host:port/v1:1", "name@host/v2:2", "host/v2:2"),
                Arguments.of("v1", "name@host:port/v2:2", "host:port/v2:2"),
                Arguments.of("v1:1", "name@host:port/v2:2", "host:port/v2:2"),
                Arguments.of("host/v1", "name@host:port/v2:2", "host:port/v2:2"),
                Arguments.of("host/v1:1", "name@host:port/v2:2", "host:port/v2:2"),
                Arguments.of("host:port/v1", "name@host:port/v2:2", "host:port/v2:2"),
                Arguments.of("host:port/v1:1", "name@host:port/v2:2", "host:port/v2:2"),
            )
    }

    // -------------------------------------------------------------------------
    // Configuration-error tests (no Docker required)
    // -------------------------------------------------------------------------

    @Test
    fun `fail when missing docker configuration`() {
        buildFile.writeText(
            """
            plugins {
                id 'com.corevaultsolutions.docker'
            }
            """.trimIndent(),
        )
        val result = gradleRunner("docker").buildAndFail()
        assertTrue(result.output.contains("imageName is a required docker configuration item."))
    }

    @Test
    fun `fail with empty container name`() {
        buildFile.writeText(
            """
            plugins {
                id 'com.corevaultsolutions.docker'
            }
            docker {
                imageName = ''
            }
            """.trimIndent(),
        )
        val result = gradleRunner("docker").buildAndFail()
        assertTrue(result.output.contains("imageName is a required docker configuration item."))
    }

    @Test
    fun `fail with bad label key character`() {
        file("Dockerfile").writeText("FROM alpine:3.2\n")
        buildFile.writeText(
            """
            plugins {
                id 'com.corevaultsolutions.docker'
            }
            docker {
                imageName = 'test-bad-labels'
                labels['test_label'] = 'test_value'
            }
            """.trimIndent(),
        )
        val result = gradleRunner("docker").buildAndFail()
        assertTrue(
            result.output.contains(
                "Docker label 'test_label' contains illegal characters. " +
                    "Label keys must only contain lowercase alphanumeric, `.`, or `-` characters " +
                    "(must match ^[a-z0-9.-]+\$).",
            ),
        )
    }

    @Test
    fun `fail with empty label key`() {
        file("Dockerfile").writeText("FROM alpine:3.2\n")
        buildFile.writeText(
            """
            plugins {
                id 'com.corevaultsolutions.docker'
            }
            docker {
                imageName = 'test-empty-label'
                labels[''] = 'test_value'
            }
            """.trimIndent(),
        )
        val result = gradleRunner("docker").buildAndFail()
        assertTrue(result.output.contains("Docker label '' contains illegal characters."))
    }

    @Test
    fun `fail with missing dockerfile`() {
        buildFile.writeText(
            """
            plugins { id 'com.corevaultsolutions.docker' }
            docker {
                imageName = 'missing-dockerfile'
                dockerfile = project.file('missing.Dockerfile')
            }
            """.trimIndent(),
        )
        val result = gradleRunner("tasks").buildAndFail()
        assertTrue(result.output.contains("Specified Dockerfile must be an existing file:"))
        assertTrue(result.output.contains("missing.Dockerfile"))
    }

    @Test
    fun `fail when dockerfile points to directory`() {
        directory("DockerfileDir")
        buildFile.writeText(
            """
            plugins { id 'com.corevaultsolutions.docker' }
            docker {
                imageName = 'directory-dockerfile'
                dockerfile = project.file('DockerfileDir')
            }
            """.trimIndent(),
        )
        val result = gradleRunner("tasks").buildAndFail()
        assertTrue(result.output.contains("Specified Dockerfile must be an existing file:"))
        assertTrue(result.output.contains("DockerfileDir"))
    }

    // -------------------------------------------------------------------------
    // Task graph test (no Docker required)
    // -------------------------------------------------------------------------

    @Test
    fun `tag and push tasks created for each tag`() {
        val id = "id5"
        file("Dockerfile").writeText("FROM alpine:3.2\nMAINTAINER $id\n")
        buildFile.writeText(
            """
            plugins {
                id 'com.corevaultsolutions.docker'
            }
            docker {
                imageName = '$id'
                tags = ['latest', 'another', 'withTaskName@2.0', "newImageName@${id}-new:latest"]
                tag 'withTaskNameByTag', '${id}:new-latest'
            }
            """.trimIndent(),
        )
        val result = gradleRunner("tasks").build()
        assertTrue(result.output.contains("dockerTagLatest"))
        assertTrue(result.output.contains("dockerTagAnother"))
        assertTrue(result.output.contains("dockerTagWithTaskName"))
        assertTrue(result.output.contains("dockerTagNewImageName"))
        assertTrue(result.output.contains("dockerTagWithTaskNameByTag"))
        assertTrue(result.output.contains("dockerPushLatest"))
        assertTrue(result.output.contains("dockerPushAnother"))
        assertTrue(result.output.contains("dockerPushWithTaskName"))
        assertTrue(result.output.contains("dockerPushNewImageName"))
        assertTrue(result.output.contains("dockerPushWithTaskNameByTag"))
    }

    @Test
    fun `fails when two named tags normalize to the same task name`() {
        file("Dockerfile").writeText("FROM alpine:3.2\n")
        // 'myTag@1' and 'myTag@2' both normalize to the 'MyTag' task name -> collision.
        buildFile.writeText(
            """
            plugins {
                id 'com.corevaultsolutions.docker'
            }
            docker {
                imageName = 'collide'
                tag 'myTag@1', 'collide:1'
                tag 'myTag@2', 'collide:2'
            }
            """.trimIndent(),
        )
        val result = gradleRunner("tasks").buildAndFail()
        assertTrue(result.output.contains("already exists."))
    }

    @Test
    fun `can apply both docker and docker-compose plugins`() {
        file("Dockerfile").writeText("Foo")
        buildFile.writeText(
            """
            plugins {
                id 'com.corevaultsolutions.docker'
                id 'com.corevaultsolutions.docker-compose'
            }
            docker {
                imageName = 'foo'
            }
            """.trimIndent(),
        )
        val result = gradleRunner("tasks").build()
        assertEquals(TaskOutcome.SUCCESS, result.task(":tasks")?.outcome)
    }

    @Test
    fun `target stage is forwarded to docker build command`() {
        file("Dockerfile").writeText("FROM alpine:3.2 AS runtime\n")
        buildFile.writeText(
            """
            plugins { id 'com.corevaultsolutions.docker' }
            docker {
                imageName = 'target-image'
                target = 'runtime'
            }
            task printInfo {
                doLast {
                    println "DOCKER: ${'$'}{tasks.docker.commandLine}"
                }
            }
            """.trimIndent(),
        )
        val result = gradleRunner("printInfo").build()
        assertTrue(result.output.contains("DOCKER: [docker, build, --target, runtime, -t, target-image, .]"))
    }

    @Test
    fun `sbom and provenance are forwarded to docker buildx command`() {
        file("Dockerfile").writeText("FROM alpine:3.2\n")
        buildFile.writeText(
            """
            plugins { id 'com.corevaultsolutions.docker' }
            docker {
                imageName = 'attest-image'
                buildx = true
                sbom = true
                sbomGenerator = 'docker/scout-sbom-indexer:latest'
                provenanceMode = 'max'
            }
            task printInfo {
                doLast {
                    println "DOCKER: ${'$'}{tasks.docker.commandLine}"
                }
            }
            """.trimIndent(),
        )
        val result = gradleRunner("printInfo").build()
        assertTrue(
            result.output.contains(
                "DOCKER: [docker, buildx, build, " +
                    "--attest, type=sbom,generator=docker/scout-sbom-indexer:latest, " +
                    "--attest, type=provenance,mode=max, -t, attest-image, .]",
            ),
        )
    }

    @Test
    fun `buildx push task builds final tag with metadata file and attestations`() {
        file("Dockerfile").writeText("FROM alpine:3.2\n")
        buildFile.writeText(
            """
            plugins { id 'com.corevaultsolutions.docker' }
            docker {
                imageName = 'push-image'
                tags = ['latest']
                buildx = true
                load = true
                sbom = true
                provenance 'min'
            }
            task printInfo {
                doLast {
                    println "DOCKER_PUSH: ${'$'}{tasks.dockerPushLatest.commandLine}"
                }
            }
            """.trimIndent(),
        )
        val result = gradleRunner("printInfo").build()
        val pushLine = result.output.lineSequence().first { it.startsWith("DOCKER_PUSH:") }
        assertTrue(
            pushLine.contains(
                "[docker, buildx, build, --push, --attest, type=sbom, " +
                    "--attest, type=provenance,mode=min, -t, push-image:latest, " +
                    "--metadata-file, metadata-Latest.json, .]",
            ),
        )
        assertFalse(pushLine.contains("--load"))
    }

    @Test
    fun `buildx push task depends on configured docker dependencies`() {
        file("Dockerfile").writeText("FROM alpine:3.2\n")
        buildFile.writeText(
            """
            plugins { id 'com.corevaultsolutions.docker' }
            task produceDockerInput
            docker {
                imageName = 'push-image'
                tags = ['latest']
                buildx = true
                dependsOn tasks.produceDockerInput
            }
            task printInfo {
                doLast {
                    def dependencyNames = tasks.dockerPushLatest.taskDependencies
                        .getDependencies(tasks.dockerPushLatest)
                        *.name
                        .sort()
                    println "DOCKER_PUSH_DEPENDENCIES: ${'$'}dependencyNames"
                }
            }
            """.trimIndent(),
        )
        val result = gradleRunner("printInfo").build()
        assertTrue(result.output.contains("DOCKER_PUSH_DEPENDENCIES: [dockerPrepare, produceDockerInput]"))
    }

    @Test
    fun `sbom requires buildx`() {
        file("Dockerfile").writeText("FROM alpine:3.2\n")
        buildFile.writeText(
            """
            plugins { id 'com.corevaultsolutions.docker' }
            docker {
                imageName = 'attest-image'
                sbom = true
            }
            """.trimIndent(),
        )
        val result = gradleRunner("tasks").buildAndFail()
        assertTrue(
            result.output.contains(
                "SBOM and provenance attestations require buildx to be enabled. Set buildx = true in docker { }.",
            ),
        )
    }

    @Test
    fun `provenance mode must be min or max`() {
        file("Dockerfile").writeText("FROM alpine:3.2\n")
        buildFile.writeText(
            """
            plugins { id 'com.corevaultsolutions.docker' }
            docker {
                imageName = 'attest-image'
                buildx = true
                provenanceMode = 'full'
            }
            """.trimIndent(),
        )
        val result = gradleRunner("tasks").buildAndFail()
        assertTrue(result.output.contains("Provenance mode must be 'min' or 'max', got 'full'"))
    }

    @Test
    fun `default tag uses the project version`() {
        file("Dockerfile").writeText("FROM alpine:3.2\n")
        buildFile.writeText(
            """
            plugins { id 'com.corevaultsolutions.docker' }
            version = '2.3.4'
            docker {
                imageName = 'verimg'
            }
            """.trimIndent(),
        )
        // With no explicit tags, the project version (2.3.4) is the default tag — matching the
        // original Palantir behavior so versioned image publication keeps working.
        val result = gradleRunner("tasks").build()
        assertTrue(result.output.contains("dockerTag2.3.4"))
        assertTrue(result.output.contains("dockerPush2.3.4"))
    }

    @Test
    fun `unset version preserves the implicit tag even when imageName has a tag`() {
        buildFile.writeText(
            """
            plugins { id 'com.corevaultsolutions.docker' }
            docker { imageName = 'registry.example.com:5000/app:rc' }
            task printInfo {
                doLast {
                    println "TAG: ${'$'}{tasks.dockerTagUnspecified.commandLine}"
                    println "PUSH: ${'$'}{tasks.dockerPushUnspecified.commandLine}"
                }
            }
            """.trimIndent(),
        )
        val result = gradleRunner("printInfo").build()
        val repo = "registry.example.com:5000/app"
        assertTrue(result.output.contains("TAG: [docker, tag, $repo:rc, $repo:unspecified]"))
        assertTrue(result.output.contains("PUSH: [docker, push, $repo:unspecified]"))
        assertFalse(result.output.contains("project.version is unset"))
    }

    @Test
    fun `dockerfileZip works without applying a language or base plugin`() {
        file("settings.gradle").writeText("rootProject.name = 'sample'")
        file("Dockerfile").writeText("FROM scratch\n")
        buildFile.writeText(
            """
            plugins { id 'com.corevaultsolutions.docker' }
            version = '1.2.3'
            docker { imageName = 'sample' }
            """.trimIndent(),
        )
        val result = gradleRunner("dockerfileZip").build()
        assertEquals(TaskOutcome.SUCCESS, result.task(":dockerfileZip")?.outcome)
        ZipFile(file("build/distributions/sample-1.2.3.zip")).use { zip ->
            assertEquals(1, zip.size())
            val contents = zip.getInputStream(zip.getEntry("Dockerfile")).bufferedReader().use { it.readText() }
            assertEquals("FROM scratch\n", contents)
        }
    }

    @Test
    fun `dockerfileZip respects custom base plugin conventions`() {
        file("Dockerfile").writeText("FROM scratch\n")
        buildFile.writeText(
            """
            plugins {
                id 'base'
                id 'com.corevaultsolutions.docker'
            }
            base {
                archivesName = 'custom'
                distsDirectory = layout.buildDirectory.dir('artifacts')
            }
            docker { imageName = 'sample' }
            """.trimIndent(),
        )
        gradleRunner("dockerfileZip").build()
        assertTrue(file("build/artifacts/custom.zip").isFile)
    }

    @Test
    fun `tag task command lines use the specified tags`() {
        val id = "id6"
        file("Dockerfile").writeText("FROM alpine:3.2\nMAINTAINER $id\n")
        buildFile.writeText(
            """
            plugins { id 'com.corevaultsolutions.docker' }
            docker {
                imageName = '$id'
                tags = ['latest', 'another', 'withTaskName@2.0', "newImageName@${id}-new:latest"]
                tag 'withTaskNameByTag', '${id}:new-latest'
            }
            task printInfo {
                doLast {
                    println "LATEST: ${'$'}{tasks.dockerTagLatest.commandLine}"
                    println "ANOTHER: ${'$'}{tasks.dockerTagAnother.commandLine}"
                    println "WITH_TASK_NAME: ${'$'}{tasks.dockerTagWithTaskName.commandLine}"
                    println "NEW_IMAGE_NAME: ${'$'}{tasks.dockerTagNewImageName.commandLine}"
                    println "WITH_TASK_NAME_BY_TAG: ${'$'}{tasks.dockerTagWithTaskNameByTag.commandLine}"
                }
            }
            """.trimIndent(),
        )
        val result = gradleRunner("printInfo").build()
        // Tag command lines are resolved at configuration time.
        assertTrue(result.output.contains("LATEST: [docker, tag, $id, $id:latest]"))
        assertTrue(result.output.contains("ANOTHER: [docker, tag, $id, $id:another]"))
        assertTrue(result.output.contains("WITH_TASK_NAME: [docker, tag, $id, $id:2.0]"))
        assertTrue(result.output.contains("NEW_IMAGE_NAME: [docker, tag, $id, $id-new:latest]"))
        assertTrue(result.output.contains("WITH_TASK_NAME_BY_TAG: [docker, tag, $id, $id:new-latest]"))
    }

    @Test
    fun `noCache pull and network options are passed to docker build`() {
        buildFile.writeText(
            """
            plugins { id 'com.corevaultsolutions.docker' }
            docker {
                imageName = 'build-flags'
                noCache = true
                pull = true
                network = 'none'
            }
            task printInfo {
                doLast { println "DOCKER: ${'$'}{tasks.docker.commandLine}" }
            }
            """.trimIndent(),
        )
        val result = gradleRunner("printInfo").build()
        assertTrue(result.output.contains("DOCKER: [docker, build, --no-cache, --network, none, --pull, -t, build-flags, .]"))
    }
}

class DockerBuildIntegrationTests : AbstractDockerTest() {
    @Test
    fun `builds an image with default configuration`() {
        val id = image()
        file("Dockerfile").writeText("FROM scratch\nLABEL fixture=$id\n")
        buildFile.writeText(
            """
            plugins { id 'com.corevaultsolutions.docker' }
            docker { imageName = '$id' }
            """.trimIndent(),
        )
        val result = gradleRunner("docker").build()
        assertEquals(TaskOutcome.SUCCESS, result.task(":dockerPrepare")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, result.task(":docker")?.outcome)
        assertEquals(id, docker("image", "inspect", "--format", "{{.Config.Labels.fixture}}", id))
    }

    @Test
    fun `builds an image with non-standard Dockerfile name`() {
        val id = image()
        file("foo").writeText("FROM scratch\nLABEL fixture=$id\n")
        buildFile.writeText(
            """
            plugins { id 'com.corevaultsolutions.docker' }
            docker {
                imageName = '$id'
                dockerfile project.file("foo")
            }
            """.trimIndent(),
        )
        val result = gradleRunner("docker").build()
        assertEquals(TaskOutcome.SUCCESS, result.task(":dockerPrepare")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, result.task(":docker")?.outcome)
        assertEquals(id, docker("image", "inspect", "--format", "{{.Config.Labels.fixture}}", id))
    }

    @Test
    fun `check files are correctly added to docker context`() {
        val id = image()
        val filename = "foo.txt"
        file("Dockerfile").writeText("FROM scratch\nLABEL fixture=$id\nADD $filename /tmp/\n")
        buildFile.writeText(
            """
            plugins { id 'com.corevaultsolutions.docker' }
            docker {
                imageName = '$id'
                files "$filename"
            }
            """.trimIndent(),
        )
        File(projectDir, filename).createNewFile()
        val result = gradleRunner("docker").build()
        assertEquals(TaskOutcome.SUCCESS, result.task(":dockerPrepare")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, result.task(":docker")?.outcome)
    }

    @Test
    fun `Buildx loads an arm64 image`() {
        val id = image()
        val filename = "foo.txt"
        file("Dockerfile").writeText("FROM scratch\nLABEL fixture=$id\nADD $filename /tmp/\n")
        buildFile.writeText(
            """
            plugins { id 'com.corevaultsolutions.docker' }
            docker {
                imageName = '$id'
                files "$filename"
                buildx = true
                load = true
                platform = ['linux/arm64']
            }
            """.trimIndent(),
        )
        File(projectDir, filename).createNewFile()
        val result = gradleRunner("docker").build()
        assertEquals(TaskOutcome.SUCCESS, result.task(":dockerPrepare")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, result.task(":docker")?.outcome)
        assertEquals("arm64", docker("image", "inspect", "--format", "{{.Architecture}}", id))
    }

    @Test
    fun `applies all configured tags`() {
        val id = image()
        val tags = listOf("$id:another", "$id:2.0", "$id-new:latest", "$id:new-latest", "$id:unspecified")
        tags.forEach { image(it) }
        file("Dockerfile").writeText("FROM scratch\nLABEL fixture=$id\n")
        buildFile.writeText(
            """
            plugins { id 'com.corevaultsolutions.docker' }
            docker {
                imageName = '$id'
                tags = ['latest', 'another', 'withTaskName@2.0', "newImageName@${id}-new:latest"]
                tag 'withTaskNameByTag', '${id}:new-latest'
            }
            """.trimIndent(),
        )
        val result = gradleRunner("dockerTag").build()
        assertEquals(TaskOutcome.SUCCESS, result.task(":dockerPrepare")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, result.task(":docker")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, result.task(":dockerTag")?.outcome)
        val built = docker("image", "inspect", "--format", "{{.Id}}", id)
        tags.forEach { tag -> assertEquals(built, docker("image", "inspect", "--format", "{{.Id}}", tag)) }
    }

    @Test
    fun `build args are correctly processed`() {
        val id = image()
        file("Dockerfile").writeText(
            """
            FROM scratch
            ARG BUILD_ARG_NO_DEFAULT
            ARG BUILD_ARG_WITH_DEFAULT=defaultBuildArg
            ENV ENV_BUILD_ARG_NO_DEFAULT=${'$'}BUILD_ARG_NO_DEFAULT
            ENV ENV_BUILD_ARG_WITH_DEFAULT=${'$'}BUILD_ARG_WITH_DEFAULT
            """.trimIndent(),
        )
        buildFile.writeText(
            """
            plugins { id 'com.corevaultsolutions.docker' }
            docker {
                imageName = '$id'
                buildArgs = [BUILD_ARG_NO_DEFAULT: 'gradleBuildArg', BUILD_ARG_WITH_DEFAULT: 'gradleOverrideBuildArg']
            }
            """.trimIndent(),
        )
        val result = gradleRunner("docker").build()
        assertEquals(TaskOutcome.SUCCESS, result.task(":docker")?.outcome)
        assertTrue(docker("image", "inspect", "--format", "{{.Config.Env}}", id).contains("ENV_BUILD_ARG_NO_DEFAULT=gradleBuildArg"))
        assertTrue(docker("image", "inspect", "--format", "{{.Config.Env}}", id).contains("BUILD_ARG_WITH_DEFAULT=gradleOverrideBuildArg"))
    }

    @Test
    fun `noCache reruns a build step with unchanged inputs`() {
        val id = image()
        file("Dockerfile").writeText(
            """
            FROM $alpine
            RUN head -c 32 /dev/urandom | sha256sum > /build-id
            """.trimIndent(),
        )
        buildFile.writeText(
            """
            plugins { id 'com.corevaultsolutions.docker' }
            docker {
                imageName = '$id'
                pull = true
                noCache = true
                network = 'none'
            }
            """.trimIndent(),
        )
        gradleRunner("docker").build()
        val first = docker("run", "--rm", id, "cat", "/build-id")
        docker("tag", id, image("$id:first"))
        gradleRunner("docker").build()
        val second = docker("run", "--rm", id, "cat", "/build-id")
        assertNotEquals(first, second, "The build reused the cached RUN layer")
    }

    @Test
    fun `when adding a project-dir file and a Tar file they both end up unzipped in docker image`() {
        val id = image()
        createFile("from_project")
        createFile("from_tgz")
        file("Dockerfile").writeText("FROM scratch\nADD foo.tgz /tmp/\nADD from_project /tmp/\n")
        buildFile.writeText(
            """
            plugins { id 'com.corevaultsolutions.docker' }
            task myTgz(type: Tar) {
                destinationDirectory = layout.buildDirectory
                archiveBaseName = 'foo'
                archiveExtension = 'tgz'
                compression = Compression.GZIP
                into('.') {
                    from 'from_tgz'
                }
            }
            docker {
                imageName = '$id'
                files tasks.myTgz.outputs, 'from_project'
            }
            """.trimIndent(),
        )
        val result = gradleRunner("docker").build()
        assertEquals(TaskOutcome.SUCCESS, result.task(":myTgz")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, result.task(":dockerPrepare")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, result.task(":docker")?.outcome)
    }

    @Test
    fun `check labels are correctly applied to image`() {
        val id = image()
        file("Dockerfile").writeText("FROM scratch\n")
        buildFile.writeText(
            """
            plugins { id 'com.corevaultsolutions.docker' }
            docker {
                imageName = '$id'
                labels['test-label'] = 'test-value'
                labels['another.label'] = 'another.value'
            }
            """.trimIndent(),
        )
        val result = gradleRunner("docker").build()
        assertEquals(TaskOutcome.SUCCESS, result.task(":docker")?.outcome)
        assertTrue(docker("image", "inspect", "--format", "{{.Config.Labels}}", id).contains("test-label"))
    }

    @Test
    fun `can add entire directories via copyspec`() {
        val id = image()
        createFile("myDir/bar")
        file("Dockerfile").writeText("FROM scratch\nLABEL fixture=$id\nADD myDir /myDir/\n")
        buildFile.writeText(
            """
            plugins { id 'com.corevaultsolutions.docker' }
            docker {
                imageName = '$id'
                copySpec.from("myDir").into("myDir")
            }
            """.trimIndent(),
        )
        val result = gradleRunner("docker").build()
        assertEquals(TaskOutcome.SUCCESS, result.task(":dockerPrepare")?.outcome)
        assertTrue(file("build/docker/myDir/bar").exists())
    }
}
