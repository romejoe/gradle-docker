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
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

class DockerPushIntegrationTests : AbstractDockerTest() {
    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `push warns about the implicit version and records the published digest on cache reuse`(direct: Boolean) {
        val registry = startRegistry()
        val repository = "$registry/$testId"
        val source = image("$repository:rc")
        val destination = image("$repository:unspecified")
        val context = if (direct) directory("image source") else projectDir
        val inputs = if (direct) "contextDir = file('image source')" else "files 'payload'"
        file("Dockerfile", context).writeText("FROM scratch\nCOPY payload /payload\n")
        file("payload", context).writeText(testId)
        buildFile.writeText(
            """
            plugins { id 'com.corevaultsolutions.docker' }
            docker {
                imageName = '$source'
                $inputs
            }
            """.trimIndent(),
        )

        repeat(2) { attempt ->
            val result = gradleRunner("dockerPush", "--configuration-cache", "--configuration-cache-problems=fail").build()
            assertEquals(TaskOutcome.SUCCESS, result.task(":dockerPushUnspecified")?.outcome)
            assertTrue(result.output.contains("Pushing '$destination' because project.version is unset"), result.output)
            if (direct) {
                assertNull(result.task(":dockerPrepare"))
                assertNull(result.task(":dockerClean"))
                assertEquals(setOf("Dockerfile", "payload"), context.list()!!.toSet())
            }
            if (attempt == 1) assertTrue(result.output.contains("Configuration cache entry reused"), result.output)

            val digest = manifestDigest(registry, "unspecified")
            assertTrue(digest.matches(Regex("sha256:[0-9a-f]{64}")), digest)
            val metadata = readMetadata("Unspecified")
            assertEquals(destination, metadata["image.name"])
            assertEquals(digest, metadata["containerimage.digest"])
        }
    }

    @Test
    fun `explicit Buildx push publishes only the selected tag without a version warning`() {
        val registry = startRegistry()
        val repository = "$registry/$testId"
        image("$repository:rc")
        file("Dockerfile").writeText("FROM scratch\nLABEL fixture=$testId\n")
        buildFile.writeText(
            """
            plugins { id 'com.corevaultsolutions.docker' }
            docker {
                imageName = '$repository:local'
                tags = ['rc']
                buildx = true
            }
            """.trimIndent(),
        )

        val result = gradleRunner("dockerPushRc").build()
        assertEquals(TaskOutcome.SUCCESS, result.task(":dockerPushRc")?.outcome)
        assertNull(result.task(":dockerPushUnspecified"))
        assertFalse(result.output.contains("project.version is unset"), result.output)
        assertEquals(manifestDigest(registry, "rc"), readMetadata("Rc")["containerimage.digest"])
        val published = docker("exec", testId, "wget", "-qO-", "http://$registry/v2/$testId/tags/list")
        assertEquals(listOf("rc"), (JsonSlurper().parseText(published) as Map<*, *>)["tags"])
    }

    @Test
    fun `direct Buildx push uses a root context and a subproject jar without staging`() {
        val registry = startRegistry()
        val repository = "$registry/$testId"
        image("$repository:rc")
        file("settings.gradle").writeText("include 'app'")
        file("app/src/main/resources/data.txt").writeText(testId)
        file("app/containers/Runtime").writeText("FROM scratch\nCOPY app/build/libs/app-1.2.3.jar /app.jar\n")
        file("app/build.gradle").writeText(
            """
            plugins {
                id 'java'
                id 'com.corevaultsolutions.docker'
            }
            version = '1.2.3'
            docker {
                imageName = '$repository:local'
                tags = ['rc']
                contextDir = rootProject.projectDir
                dockerfile = file('containers/Runtime')
                dependsOn tasks.jar
                buildx = true
                load = true
            }
            """.trimIndent(),
        )

        // The Java plugin needs the Gradle daemon's module access to cache the Java toolchain.
        val runner = gradleRunner(":app:dockerPushRc", "--configuration-cache", "--configuration-cache-problems=fail")
            .withDebug(false)
        val result = runner.build()
        assertEquals(TaskOutcome.SUCCESS, result.task(":app:jar")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, result.task(":app:dockerPushRc")?.outcome)
        assertNull(result.task(":app:docker"))
        assertNull(result.task(":app:dockerPrepare"))
        assertNull(result.task(":app:dockerClean"))
        assertNull(result.task(":app:dockerPush1.2.3"))
        assertTrue(result.output.contains("No .dockerignore found for direct Docker context"), result.output)
        val repeated = runner.build()
        assertTrue(repeated.output.contains("Configuration cache entry reused"), repeated.output)
        assertEquals(TaskOutcome.SUCCESS, repeated.task(":app:dockerPushRc")?.outcome)
        val metadata = JsonSlurper().parse(file("app/build/docker/metadata-Rc.json")) as Map<*, *>
        assertEquals(manifestDigest(registry, "rc"), metadata["containerimage.digest"])
        assertFalse(projectDir.resolve("metadata-Rc.json").exists())
        assertFalse(projectDir.resolve("app/metadata-Rc.json").exists())
        assertFalse(projectDir.resolve("build/docker").exists())
        assertEquals(listOf("metadata-Rc.json"), projectDir.resolve("app/build/docker").list()!!.toList())
    }

    private fun readMetadata(taskSuffix: String): Map<*, *> =
        JsonSlurper().parse(file("build/docker/metadata-$taskSuffix.json")) as Map<*, *>

    @ParameterizedTest
    @ValueSource(strings = ["min", "max"])
    fun `aggregate Buildx publishes one attested platform index for both tags`(mode: String) {
        val registry = startRegistry()
        val repository = "$registry/$testId"
        val tags = mapOf("Rc" to "rc", "1.2.3" to "1.2.3")
        tags.values.forEach { image("$repository:$it") }
        val inputs = if (mode == "min") "contextDir = projectDir" else "files 'payload'"
        file("Dockerfile").writeText("FROM scratch\nCOPY payload /payload\n")
        file("payload").writeText(testId)
        buildFile.writeText(
            """
            plugins { id 'com.corevaultsolutions.docker' }
            version = '1.2.3'
            docker {
                imageName = '$repository:local'
                tags = ['rc']
                $inputs
                buildx = true
                builder = providers.environmentVariable('GRADLE_DOCKER_TEST_BUILDER').orNull
                platform = ['linux/amd64', 'linux/arm64']
                sbom = true
                provenance '$mode'
            }
            """.trimIndent(),
        )
        val result = gradleRunner("dockerPush", "--configuration-cache", "--configuration-cache-problems=fail").build()
        assertEquals(TaskOutcome.SUCCESS, result.task(":dockerBuildxPush")?.outcome)
        assertNull(result.task(":dockerPushRc"))
        assertNull(result.task(":dockerPush1.2.3"))
        val digests = tags.map { (suffix, tag) ->
            val metadata = readMetadata(suffix)
            val published = manifestDigest(registry, tag)
            assertEquals("$repository:$tag", metadata["image.name"])
            assertEquals(published, metadata["containerimage.digest"])
            assertEquals(published, (metadata["containerimage.descriptor"] as Map<*, *>)["digest"])
            published
        }
        val index = registryManifest(registry, digests.distinct().single())
        val (attestations, images) = index.descriptors("manifests").partition {
            (it["annotations"] as? Map<*, *>)?.get("vnd.docker.reference.type") == "attestation-manifest"
        }
        assertEquals(listOf("linux/amd64", "linux/arm64"), images.map { it.platform() }.sorted())
        assertEquals(images.size, attestations.size)
        for (image in images) {
            val digest = image["digest"] as String
            assertEquals(digest, manifestDigest(registry, digest))
            val attestation = attestations.single {
                (it["annotations"] as Map<*, *>)["vnd.docker.reference.digest"] == digest
            }
            val manifest = registryManifest(registry, attestation["digest"] as String)
            val predicates = manifest.descriptors("layers").map { layer ->
                val statement = registryBlob(registry, layer["digest"] as String)
                assertTrue(statement.descriptors("subject").any {
                    (it["digest"] as Map<*, *>)["sha256"] == digest.removePrefix("sha256:")
                })
                val type = statement["predicateType"] as String
                assertEquals(type, (layer["annotations"] as Map<*, *>)["in-toto.io/predicate-type"])
                assertTrue((statement["predicate"] as Map<*, *>).isNotEmpty())
                type
            }
            assertTrue("https://spdx.dev/Document" in predicates, predicates.toString())
            assertTrue(predicates.any { it.startsWith("https://slsa.dev/provenance/") }, predicates.toString())
        }
    }
}
