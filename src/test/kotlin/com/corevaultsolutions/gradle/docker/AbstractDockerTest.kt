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

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Tag
import java.util.UUID

/** Only dockerTest runs these fixtures. Every test owns its own names, even on a shared daemon. */
@Tag("docker")
abstract class AbstractDockerTest : AbstractPluginTest() {
    protected val testId = "gradle-docker-${UUID.randomUUID()}"
    protected val alpine = "alpine:3.22"
    private val images = mutableSetOf<String>()
    private val containers = mutableSetOf<String>()

    protected fun image(reference: String = testId): String = reference.also { images.add(it) }

    protected fun container(): String = testId.also { containers.add(it) }

    protected fun docker(vararg args: String): String {
        val process = ProcessBuilder("docker", *args)
            .redirectErrorStream(true)
            .start()
        val output = process.inputStream.bufferedReader().use { it.readText().trim() }
        check(process.waitFor() == 0) { "docker ${args.joinToString(" ")} failed: $output" }
        return output
    }

    @AfterEach
    fun cleanUpDocker() {
        // A test may already have removed its container, or failed before creating the image.
        for (name in containers) {
            if (docker("ps", "-aq", "--filter", "name=^/$name$").isNotEmpty()) {
                docker("rm", "-fv", name)
            }
        }
        for (tag in images) {
            if (docker("image", "ls", "-q", tag).isNotEmpty()) {
                docker("image", "rm", tag)
            }
        }
    }
}
