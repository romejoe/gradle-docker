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
import org.junit.jupiter.api.AfterEach
import java.util.UUID

/** Each test owns its resources on the selected engine, including its loopback registry. */
abstract class AbstractContainerTest(private val engine: String) : AbstractPluginTest() {
    protected val testId = "gradle-$engine-${UUID.randomUUID()}"
    protected val alpine = if (engine == "podman") "docker.io/library/alpine:3.22" else "alpine:3.22"
    private val images = mutableSetOf<String>()
    private val manifests = mutableSetOf<String>()
    private val containers = mutableSetOf<String>()
    private val networks = mutableSetOf<String>()

    protected fun image(reference: String = testId): String = reference.also { images.add(it) }

    protected fun manifest(reference: String): String = reference.also { manifests.add(it) }

    protected fun container(): String = testId.also { containers.add(it) }

    protected fun network(): String = "${testId}_default".also { networks.add(it) }

    protected fun cli(vararg args: String): String {
        val prefix = if (engine == "podman") listOf(engine, "--log-level=error") else listOf(engine)
        val process = ProcessBuilder(prefix + args)
            .redirectErrorStream(true)
            .start()
        val output = process.inputStream.bufferedReader().use { it.readText().trim() }
        check(process.waitFor() == 0) { "$engine ${args.joinToString(" ")} failed: $output" }
        return output
    }

    protected fun startRegistry(): String {
        // Use the engine host loopback interface, which may be inside a VM.
        // Bind there on an OS-assigned port, with no listener on external interfaces.
        val name = container()
        cli(
            "run", "-d", "--rm", "--name", name, "--network", "host",
            "-e", "REGISTRY_HTTP_ADDR=127.0.0.1:0",
            "-e", "REGISTRY_HTTP_DEBUG_ADDR=127.0.0.1:0",
            "-e", "REGISTRY_LOG_LEVEL=info",
            "docker.io/library/registry:3",
        )
        val listening = Regex("listening on (127[.]0[.]0[.]1:[0-9]+)")
        repeat(30) {
            val logs = cli("logs", name)
            listening.find(logs)?.let { return it.groupValues[1] }
            Thread.sleep(200)
        }
        error("Registry did not start: ${cli("logs", name)}")
    }

    protected fun manifestDigest(registry: String, tag: String): String {
        // Fetch the manifest by tag and hash the bytes independently of the engine's reported digest.
        fetchManifest(registry, tag)
        return "sha256:" + cli("exec", testId, "sha256sum", "/tmp/manifest").substringBefore(' ')
    }

    protected fun registryManifest(registry: String, reference: String): Map<*, *> {
        fetchManifest(registry, reference)
        return JsonSlurper().parseText(cli("exec", testId, "cat", "/tmp/manifest")) as Map<*, *>
    }

    protected fun registryBlob(registry: String, digest: String): Map<*, *> {
        val body = cli("exec", testId, "wget", "-qO-", "http://$registry/v2/$testId/blobs/$digest")
        return JsonSlurper().parseText(body) as Map<*, *>
    }

    protected fun Map<*, *>.descriptors(key: String): List<Map<*, *>> =
        (get(key) as List<*>).map { it as Map<*, *> }

    protected fun Map<*, *>.platform(): String {
        val target = get("platform") as Map<*, *>
        return "${target["os"]}/${target["architecture"]}"
    }

    private fun fetchManifest(registry: String, tag: String) {
        val formats = listOf(
            "application/vnd.oci.image.manifest.v1+json",
            "application/vnd.oci.image.index.v1+json",
            "application/vnd.docker.distribution.manifest.v2+json",
            "application/vnd.docker.distribution.manifest.list.v2+json",
        )
        cli(
            "exec", testId, "wget", "-q", "-O", "/tmp/manifest",
            "--header", "Accept: ${formats.joinToString(", ")}",
            "http://$registry/v2/$testId/manifests/$tag",
        )
    }

    @AfterEach
    fun cleanUpContainers() {
        // A test may already have removed its container, or failed before creating the image.
        for (name in containers) {
            if (engine == "podman") {
                cli("rm", "--ignore", "--force", "--time", "1", "--volumes", name)
            } else if (cli("ps", "-aq", "--filter", "name=^/$name$").isNotEmpty()) {
                cli("rm", "-fv", name)
            }
        }
        // Older Compose providers can leave the project's network behind after down.
        for (name in networks) {
            if (name in cli("network", "ls", "--format={{.Name}}").lines()) {
                cli("network", "rm", name)
            }
        }
        for (name in manifests) {
            if (name in cli("image", "ls", "--format={{.Repository}}:{{.Tag}}").lines()) {
                cli("manifest", "rm", name)
            }
        }
        for (tag in images) {
            if (engine == "podman") {
                cli("image", "rm", "--ignore", tag)
            } else if (cli("image", "ls", "-q", tag).isNotEmpty()) {
                cli("image", "rm", tag)
            }
        }
    }
}
