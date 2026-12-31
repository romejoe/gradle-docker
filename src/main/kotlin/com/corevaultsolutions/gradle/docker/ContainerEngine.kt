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

import org.gradle.api.provider.Provider
import org.gradle.api.provider.ProviderFactory
import java.io.File

/** All three plugins consume this provider independently. No CLI is probed during configuration. */
internal fun ProviderFactory.containerEngine(): Provider<String> =
    gradleProperty("containerEngine").orElse("docker")

internal class ContainerEngine private constructor(val executable: String, val isPodman: Boolean) {
    val displayName: String get() = if (isPodman) "Podman" else "Docker"

    fun command(vararg arguments: String): List<String> = listOf(executable, *arguments)

    fun ignoreWarning(directory: File, dockerfile: File): String? {
        if (directory.resolve(".dockerignore").isFile) return null
        val alternative = if (isPodman) {
            directory.resolve(".containerignore")
        } else {
            dockerfile.resolveSibling("${dockerfile.name}.dockerignore")
        }
        if (alternative.isFile) return null
        val expected = if (isPodman) ".containerignore or .dockerignore" else ".dockerignore"
        return "No $expected found for direct $displayName context '$directory'. " +
            "Exclude secrets, Git history, caches and build/docker outputs from the build context."
    }

    fun composeCommand(override: String?): List<String> {
        if (override == null) return if (isPodman) command("compose") else listOf("docker-compose")
        require(override.isNotBlank()) { "dockerCompose.composeCommand must not be blank." }
        return override.trim().split(Regex("\\s+"))
    }

    companion object {
        private val windowsSuffix = Regex("\\.(exe|cmd|bat)$")

        fun parse(value: String): ContainerEngine = requireNotNull(parseOrNull(value)) {
            "Invalid containerEngine '$value'. Choose docker, podman or an absolute path to either executable."
        }

        fun parseOrNull(value: String): ContainerEngine? {
            val text = value.trim()
            val file = File(text)
            val name = if (file.isAbsolute) file.name.lowercase().replace(windowsSuffix, "") else text.lowercase()
            if (name != "docker" && name != "podman") return null
            return ContainerEngine(if (file.isAbsolute) file.path else name, name == "podman")
        }
    }
}
