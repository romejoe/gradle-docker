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

class DockerPushIntegrationTests : AbstractDockerTest() {
    @Test
    fun `push warns about the implicit version and records the published digest on cache reuse`() {
        val registry = startRegistry()
        val repository = "$registry/$testId"
        val source = image("$repository:rc")
        val destination = image("$repository:unspecified")
        file("Dockerfile").writeText("FROM scratch\nCOPY payload /payload\n")
        file("payload").writeText(testId)
        buildFile.writeText(
            """
            plugins { id 'com.corevaultsolutions.docker' }
            docker {
                imageName = '$source'
                files 'payload'
            }
            """.trimIndent(),
        )

        repeat(2) { attempt ->
            val result = gradleRunner("dockerPush", "--configuration-cache", "--configuration-cache-problems=fail").build()
            assertEquals(TaskOutcome.SUCCESS, result.task(":dockerPushUnspecified")?.outcome)
            assertTrue(result.output.contains("Pushing '$destination' because project.version is unset"), result.output)
            if (attempt == 1) assertTrue(result.output.contains("Configuration cache entry reused"), result.output)

            val digest = manifestDigest(registry, "unspecified")
            assertTrue(digest.matches(Regex("sha256:[0-9a-f]{64}")), digest)
            val metadata = readMetadata("Unspecified")
            assertEquals(destination, metadata["image.name"])
            assertEquals("$repository@$digest", metadata["containerimage.digest"])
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

    private fun readMetadata(taskSuffix: String): Map<*, *> =
        JsonSlurper().parse(file("build/docker/metadata-$taskSuffix.json")) as Map<*, *>

    private fun startRegistry(): String {
        // Docker Desktop's daemon has its own loopback interface inside its Linux VM.
        // Bind there on an OS-assigned port, with no listener on external interfaces.
        val name = container()
        docker(
            "run", "-d", "--rm", "--name", name, "--network", "host",
            "-e", "REGISTRY_HTTP_ADDR=127.0.0.1:0",
            "-e", "REGISTRY_HTTP_DEBUG_ADDR=127.0.0.1:0",
            "-e", "REGISTRY_LOG_LEVEL=info",
            "registry:3",
        )
        val listening = Regex("listening on (127[.]0[.]0[.]1:[0-9]+)")
        repeat(30) {
            val logs = docker("logs", name)
            listening.find(logs)?.let { return it.groupValues[1] }
            Thread.sleep(200)
        }
        error("Registry did not start: ${docker("logs", name)}")
    }

    private fun manifestDigest(registry: String, tag: String): String {
        // Fetch the manifest by tag and hash the bytes independently of the plugin's docker inspect.
        val formats = listOf(
            "application/vnd.oci.image.manifest.v1+json",
            "application/vnd.oci.image.index.v1+json",
            "application/vnd.docker.distribution.manifest.v2+json",
            "application/vnd.docker.distribution.manifest.list.v2+json",
        )
        docker(
            "exec", testId, "wget", "-q", "-O", "/tmp/manifest",
            "--header", "Accept: ${formats.joinToString(", ")}",
            "http://$registry/v2/$testId/manifests/$tag",
        )
        return "sha256:" + docker("exec", testId, "sha256sum", "/tmp/manifest").substringBefore(' ')
    }
}
