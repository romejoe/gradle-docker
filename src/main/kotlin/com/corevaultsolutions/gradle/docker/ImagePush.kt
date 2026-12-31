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

import org.gradle.api.file.RegularFileProperty
import org.gradle.api.model.ObjectFactory
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Nested
import org.gradle.api.tasks.OutputFile
import org.gradle.process.ExecOperations
import org.gradle.work.DisableCachingByDefault
import java.io.File
import java.nio.file.Files
import javax.inject.Inject

internal enum class PushMode { DOCKER, BUILDX, PODMAN }

internal data class PushTarget(
    @get:Input val image: String,
    @get:OutputFile val imageMetadata: File,
    @get:Input val implicitVersion: Boolean,
)

@DisableCachingByDefault(because = "A registry push must run even when local metadata exists")
internal abstract class ImagePush @Inject constructor(
    operations: ExecOperations,
    objects: ObjectFactory,
) : ContainerExec(operations, objects) {
    init {
        doNotTrackState("A registry push must run even when local metadata exists")
    }

    @get:Input abstract val mode: Property<PushMode>
    @get:Input abstract val imageName: Property<String>
    @get:OutputFile abstract val imageMetadata: RegularFileProperty
    @get:Input abstract val implicitVersion: Property<Boolean>
    @get:Nested abstract val additionalTargets: ListProperty<PushTarget>

    @get:Internal
    val digestFile: File get() = temporaryDir.resolve("podman.digest")

    @Transient private val defaultPredicate: Any = onlyIf

    // Keep the original per-tag task properties available to Gradle consumers.
    fun configureTargets(tags: List<PushTarget>) {
        val primary = tags.first()
        imageName.set(primary.image)
        imageMetadata.set(primary.imageMetadata)
        implicitVersion.set(primary.implicitVersion)
        additionalTargets.set(tags.drop(1))
    }

    fun targets(): List<PushTarget> =
        listOf(PushTarget(imageName.get(), imageMetadata.get().asFile, implicitVersion.get())) + additionalTargets.get()

    /** Never bypass a per-tag condition, customization, or dependency to save a build. */
    fun canCombineWith(batch: ImagePush, expected: List<String>, direct: Boolean): Boolean {
        // Exec has one task action. The plugin adds only the direct context ignore-file check.
        // Even a hook on every Exec task may branch on the name of the individual push.
        val defaultActions = if (direct) 2 else 1
        return enabled && onlyIf === defaultPredicate && actions.size == defaultActions &&
            commandLine == expected && argumentProviders.isEmpty() &&
            workingDir == batch.workingDir && environment == batch.environment &&
            !isIgnoreExitValue && standardInput === batch.standardInput &&
            standardOutput === batch.standardOutput && errorOutput === batch.errorOutput &&
            dependsOn == batch.dependsOn && finalizedBy.getDependencies(this).isEmpty() &&
            mustRunAfter.getDependencies(this).isEmpty() && shouldRunAfter.getDependencies(this).isEmpty()
    }

    override fun exec() {
        val tags = targets()
        tags.filter { it.implicitVersion }.forEach {
            logger.warn(
                "Pushing '${it.image}' because project.version is unset. " +
                    "Set project.version or run a specific dockerPush<tag> task to select the intended tag.",
            )
        }
        withFreshOutputs(tags.map { it.imageMetadata }) {
            val metadata = push(tags.first()) ?: return@withFreshOutputs false
            tags.forEach { it.imageMetadata.writeText(metadata.forTag(it.image)) }
            true
        }
    }

    private fun push(target: PushTarget): ImageMetadata? {
        val image = target.image
        val source = mode.get()
        val file = if (source == PushMode.PODMAN) Files.createFile(digestFile.toPath()) else null
        try {
            super.exec()
            if (executionResult.get().exitValue != 0) return null
            return when (source) {
                PushMode.BUILDX -> ImageMetadata.fromBuildx(target.imageMetadata)
                PushMode.DOCKER -> ImageMetadata.fromDocker(
                    image, inspect("--format", "{{range .RepoDigests}}{{println .}}{{end}}", image),
                )
                PushMode.PODMAN -> ImageMetadata.fromPodman(image, Files.readString(checkNotNull(file)))
            }
        } finally {
            if (file != null) Files.deleteIfExists(file)
        }
    }
}
