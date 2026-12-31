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

import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import org.gradle.api.GradleException
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption

private val SHA256 = Regex("sha256:[0-9a-f]{64}")

/** A registry manifest (or index) digest, never the local configuration ID. */
internal class ImageMetadata private constructor(
    private val digest: String,
    private val extra: Map<*, *> = emptyMap<Any, Any>(),
) {
    fun forTag(image: String): String = JsonOutput.toJson(
        extra + mapOf("containerimage.digest" to digest, "image.name" to image),
    )

    companion object {
        fun fromBuildx(file: File): ImageMetadata {
            if (!file.isFile || file.length() == 0L) {
                throw GradleException("Buildx did not write push metadata to $file.")
            }
            val metadata = readJsonObject(file.readText(), "Buildx metadata in $file")
            val digest = metadata["containerimage.digest"] as? String
            if (digest == null || !SHA256.matches(digest)) {
                throw GradleException("Buildx metadata in $file has no valid SHA-256 containerimage.digest.")
            }
            return ImageMetadata(digest, metadata)
        }

        fun fromPodman(image: String, contents: String): ImageMetadata {
            val digest = contents.trim()
            if (!SHA256.matches(digest)) {
                throw GradleException("Podman did not write a valid SHA-256 digest for $image to --digestfile.")
            }
            return ImageMetadata(digest)
        }

        fun fromDocker(image: String, result: CommandOutput): ImageMetadata {
            if (result.exitCode != 0) {
                throw GradleException("Failed to extract digest for $image (exit ${result.exitCode}): ${result.stderr}")
            }
            // The image may have been pushed to several repositories. RepoDigests has no guaranteed order.
            val repository = dockerRepository(image)
            val digest = result.stdout.lineSequence()
                .filter { '@' in it && dockerRepository(it.substringBefore('@')) == repository }
                .map { it.substringAfter('@') }
                .distinct()
                .singleOrNull()
            if (digest == null || !SHA256.matches(digest)) {
                throw GradleException("Failed to extract a unique SHA-256 repository digest for $image from Docker inspect.")
            }
            return ImageMetadata(digest)
        }

        private fun dockerRepository(image: String): String {
            val name = if (image.lastIndexOf(':') > image.lastIndexOf('/')) image.substringBeforeLast(':') else image
            // Docker Hub references may be returned in familiar (short) or canonical form.
            return name.removePrefix("index.docker.io/").removePrefix("docker.io/").removePrefix("library/")
        }
    }
}

internal fun readJsonObject(contents: String, description: String): Map<*, *> {
    val parsed = try {
        JsonSlurper().parseText(contents)
    } catch (ex: RuntimeException) {
        throw GradleException("Invalid JSON in $description.", ex)
    }
    return parsed as? Map<*, *> ?: throw GradleException("Expected a JSON object in $description.")
}

/** Validate all destinations before touching any. Drop incomplete outputs even for ignored engine failures. */
internal inline fun withFreshOutputs(files: Collection<File>, write: () -> Boolean) {
    files.forEach { validateOutputFile(it) }
    files.forEach { Files.deleteIfExists(it.toPath()) }
    var complete = false
    try {
        complete = write()
    } finally {
        if (!complete) files.forEach { Files.deleteIfExists(it.toPath()) }
    }
}

/** A direct context can contain the output directory. Never follow a previous output back into source. */
private fun validateOutputFile(file: File) {
    val path = file.toPath()
    val directory = Files.createDirectories(path.parent)
    check(directory.toRealPath() == directory.parent.toRealPath().resolve(directory.fileName)) {
        "Docker output directory must not redirect to another directory: $directory"
    }
    check(!Files.exists(path, LinkOption.NOFOLLOW_LINKS) || Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
        "Docker output must be a regular file: $file"
    }
}
