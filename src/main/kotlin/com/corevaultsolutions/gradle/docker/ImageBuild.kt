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

import org.gradle.api.GradleException
import org.gradle.api.model.ObjectFactory
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.SetProperty
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.OutputFiles
import org.gradle.process.ExecOperations
import org.gradle.work.DisableCachingByDefault
import java.io.File
import java.nio.file.Files
import java.util.UUID
import javax.inject.Inject

@DisableCachingByDefault(because = "Image builds affect external engine state")
internal abstract class ImageBuild @Inject constructor(
    operations: ExecOperations,
    objects: ObjectFactory,
) : ContainerExec(operations, objects) {
    @get:Input abstract val manifestPlatforms: SetProperty<String>

    @get:OutputFiles abstract val sbomFiles: MapProperty<String, File>

    override fun exec() {
        val reports = sbomFiles.get()
        if (reports.isNotEmpty()) {
            check("--sbom-output" in podman("build", "--help")) {
                "This Podman build command lacks --sbom-output. Upgrade Podman or set sbom = false."
            }
        }
        withFreshOutputs(reports.values) {
            if (manifestPlatforms.get().isNotEmpty()) {
                buildManifest(reports)
            } else {
                super.exec()
                if (executionResult.get().exitValue != 0) return@withFreshOutputs false
                reports.values.forEach(::checkReport)
                true
            }
        }
    }

    private fun buildManifest(reports: Map<String, File>): Boolean {
        // --manifest appends to an existing list, including on cache reuse. Build a fresh list per execution.
        val command = commandLine.toMutableList()
        val temporary = "localhost/gradle-docker-${UUID.randomUUID()}:build"
        val destination = command.replaceOption("--manifest", temporary)
        podman("manifest", "create", temporary)
        try {
            if (reports.isEmpty()) {
                executeCommand(command)
                if (executionResult.get().exitValue != 0) return false
            } else if (!buildWithReports(command, reports)) {
                return false
            }
            val manifest = podman("manifest", "inspect", temporary)
            verifyManifestPlatforms(manifest, manifestPlatforms.get())
            podman("tag", temporary, destination)
            return true
        } finally {
            // Remove only the unique temporary name. Keep the verified local tag for dockerTag and dockerPush.
            val cleanup = captureEngine("manifest", "rm", temporary)
            if (cleanup.exitCode != 0) logger.warn("Could not remove temporary manifest $temporary: ${cleanup.stderr}")
        }
    }

    private fun buildWithReports(command: MutableList<String>, reports: Map<String, File>): Boolean {
        // Podman writes one report per invocation. Keep reports out of COPY . until all builds have finished.
        val directory = Files.createTempDirectory("gradle-docker-sbom-")
        val pending = reports.mapValues { (_, output) -> directory.resolve(output.name) }
        try {
            for ((platform, path) in pending) {
                command.replaceOption("--platform", platform)
                command.replaceOption("--sbom-output", path.toString())
                executeCommand(command)
                if (executionResult.get().exitValue != 0) return false
                checkReport(path.toFile())
            }
            for ((platform, path) in pending) Files.copy(path, reports.getValue(platform).toPath())
            return true
        } finally {
            pending.values.forEach { Files.deleteIfExists(it) }
            Files.deleteIfExists(directory)
        }
    }

    private fun checkReport(file: File) {
        check(file.isFile && file.length() > 0) { "Podman did not write a local SBOM to $file." }
    }

    private fun MutableList<String>.replaceOption(option: String, value: String): String {
        val index = indexOf(option)
        check(index >= 0 && index < lastIndex) { "Podman multi-platform builds require $option." }
        return set(index + 1, value)
    }

    private fun podman(vararg arguments: String): String {
        val result = captureEngine(*arguments)
        if (result.exitCode != 0) {
            throw GradleException("Podman ${arguments.joinToString(" ")} failed (exit ${result.exitCode}): ${result.stderr}")
        }
        return result.stdout
    }
}

/** Older Podman versions can reuse one platform's cached layers for another in FROM scratch builds. */
internal fun verifyManifestPlatforms(manifest: String, expected: Set<String>) {
    val entries = readJsonObject(manifest, "Podman manifest")["manifests"] as? List<*>
        ?: throw GradleException("Missing platform descriptors in Podman manifest.")
    val actual = entries.map { entry ->
        val platform = (entry as? Map<*, *>)?.get("platform") as? Map<*, *>
            ?: throw GradleException("Missing platform in Podman manifest descriptor.")
        listOfNotNull(platform["os"], platform["architecture"], platform["variant"]).joinToString("/")
    }
    if (actual.map(::normalizedPlatform).sorted() != expected.map(::normalizedPlatform).sorted()) {
        throw GradleException(
            "Podman built platforms $actual, expected $expected. Check the build file and try noCache = true or upgrade Podman.",
        )
    }
}

private fun normalizedPlatform(platform: String): String = when (platform) {
    "linux/arm64/v8" -> "linux/arm64"
    "linux/arm/v7" -> "linux/arm"
    "linux/amd64/v1" -> "linux/amd64"
    else -> platform
}
