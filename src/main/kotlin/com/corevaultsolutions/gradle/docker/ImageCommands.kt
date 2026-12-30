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

import org.gradle.api.GradleException
import java.io.File

private val LABEL_KEY_PATTERN = Regex("^[a-z0-9.-]+$")

private fun validateBuildOptions(engine: ContainerEngine, ext: DockerExtension) {
    if (engine.isPodman) {
        val options = buildList {
            if (ext.buildx) add("buildx")
            if (ext.load) add("load")
            if (ext.push) add("push")
            if (ext.builder != null) add("builder")
            if (ext.sbom) add("sbom")
            if (ext.sbomGenerator != null) add("sbomGenerator")
            if (ext.provenanceMode != null) add("provenanceMode")
        }
        if (options.isNotEmpty()) {
            throw GradleException(
                "Buildx options require Docker. Remove ${options.joinToString()} from docker { } " +
                    "or set -PcontainerEngine=docker.",
            )
        }
        if (ext.platform.size > 1 || ext.platform.any { it.isBlank() || ',' in it }) {
            throw GradleException(
                "Podman builds support one platform. Set docker.platform to a single target such as linux/amd64 " +
                    "or use Docker Buildx for multiple platforms.",
            )
        }
    }
    if ((ext.sbom || ext.provenanceMode != null) && !ext.buildx) {
        throw GradleException(
            "SBOM and provenance attestations require buildx to be enabled. Set buildx = true in docker { }.",
        )
    }
}

internal fun imageBuildCommand(
    engine: ContainerEngine,
    ext: DockerExtension,
    imageName: String,
    metadataFile: File?,
): List<String> {
    validateBuildOptions(engine, ext)
    val cmdList = mutableListOf(engine.executable)
    if (ext.buildx) {
        appendBuildxArgs(cmdList, ext, forceBuildxPush = metadataFile != null)
    } else {
        cmdList.add("build")
        if (engine.isPodman) ext.platform.singleOrNull()?.let { cmdList.addAll(listOf("--platform", it)) }
    }
    if (ext.noCache) cmdList.add("--no-cache")
    ext.target?.takeIf { it.isNotBlank() }?.let { cmdList.addAll(listOf("--target", it)) }
    ext.network?.let { cmdList.addAll(listOf("--network", it)) }
    for ((key, value) in ext.buildArgs) {
        cmdList.addAll(listOf("--build-arg", "$key=$value"))
    }
    for (secret in ext.secrets) {
        cmdList.addAll(listOf("--secret", secret))
    }
    appendLabelArgs(cmdList, ext)
    if (ext.pull) cmdList.add("--pull")
    cmdList.addAll(listOf("-t", imageName))
    val direct = ext.contextDir
    if (metadataFile != null) {
        val path = if (direct == null) metadataFile.name else metadataFile.absolutePath
        cmdList.addAll(listOf("--metadata-file", path))
    }
    if (direct == null) {
        // Staging always renames the selected file. Podman may otherwise prefer a copied Containerfile.
        if (engine.isPodman) cmdList.addAll(listOf("-f", "Dockerfile"))
        cmdList.add(".")
    } else {
        cmdList.addAll(listOf("-f", checkNotNull(ext.resolvedDockerfile).absolutePath, direct.absolutePath))
    }
    return cmdList
}

private fun appendBuildxArgs(
    cmdList: MutableList<String>,
    ext: DockerExtension,
    forceBuildxPush: Boolean,
) {
    cmdList.addAll(listOf("buildx", "build"))
    if (ext.platform.isNotEmpty()) {
        cmdList.addAll(listOf("--platform", ext.platform.joinToString(",")))
    }
    if (ext.load && !forceBuildxPush) cmdList.add("--load")
    if (ext.push || forceBuildxPush) {
        cmdList.add("--push")
        if (ext.load && !forceBuildxPush) {
            throw GradleException("Cannot combine 'push' and 'load' options.")
        }
    }
    ext.builder?.let { cmdList.addAll(listOf("--builder", it)) }
    if (ext.sbom) {
        val attestType =
            if (ext.sbomGenerator.isNullOrBlank()) {
                "type=sbom"
            } else {
                "type=sbom,generator=${ext.sbomGenerator}"
            }
        cmdList.addAll(listOf("--attest", attestType))
    }
    ext.provenanceMode?.let { mode ->
        cmdList.addAll(listOf("--attest", "type=provenance,mode=$mode"))
    }
}

private fun appendLabelArgs(cmdList: MutableList<String>, ext: DockerExtension) {
    for ((key, value) in ext.labels) {
        if (!LABEL_KEY_PATTERN.matches(key)) {
            throw GradleException(
                "Docker label '$key' contains illegal characters. " +
                    "Label keys must only contain lowercase alphanumeric, `.`, or `-` characters " +
                    "(must match ${LABEL_KEY_PATTERN.pattern}).",
            )
        }
        cmdList.addAll(listOf("--label", "$key=$value"))
    }
}

internal fun pushedDigest(image: String, result: CommandOutput): String {
    if (result.exitCode != 0 || result.stdout.isBlank() || result.stdout == "<no value>") {
        val detail = result.stderr.ifBlank { "no repository digest returned" }
        throw GradleException("Failed to extract digest for $image (exit ${result.exitCode}): $detail")
    }
    return result.stdout
}

private val PODMAN_DIGEST = Regex("sha256:[0-9a-f]{64}")

internal fun podmanDigest(image: String, contents: String): String {
    val digest = contents.trim()
    if (!PODMAN_DIGEST.matches(digest)) {
        throw GradleException("Podman did not write a valid SHA-256 digest for $image to --digestfile.")
    }
    return digest
}

internal fun renderImageMetadata(image: String, digest: String): String =
    """{"containerimage.digest":"${jsonEscape(digest)}","image.name":"${jsonEscape(image)}"}"""

private fun jsonEscape(value: String): String =
    buildString {
        value.forEach { char ->
            when (char) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\b' -> append("\\b")
                '\u000C' -> append("\\f")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else ->
                    if (char < ' ') {
                        append("\\u")
                        append(char.code.toString(16).padStart(4, '0'))
                    } else {
                        append(char)
                    }
            }
        }
    }
