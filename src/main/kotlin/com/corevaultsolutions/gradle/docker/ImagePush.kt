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
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.OutputFile
import org.gradle.process.ExecOperations
import org.gradle.work.DisableCachingByDefault
import java.io.File
import java.nio.file.Files
import javax.inject.Inject

internal enum class PushMode { DOCKER, BUILDX, PODMAN }

/** Each tag owns a metadata output, even when multiple push tasks share a build. */
@DisableCachingByDefault(because = "A registry push must run even when local metadata exists")
internal abstract class ImagePush @Inject constructor(
    operations: ExecOperations,
    objects: ObjectFactory,
) : ContainerExec(operations, objects) {
    @get:Input abstract val imageName: Property<String>
    @get:Input abstract val mode: Property<PushMode>
    @get:OutputFile abstract val imageMetadata: RegularFileProperty

    @get:Internal
    val digestFile: File get() = temporaryDir.resolve("podman.digest")

    override fun exec() {
        val image = imageName.get()
        val source = mode.get()
        // CREATE_NEW prevents a stale digest or symlink from being used after a failed build.
        val file = if (source == PushMode.PODMAN) Files.createFile(digestFile.toPath()) else null
        try {
            super.exec()
            if (executionResult.get().exitValue != 0) return
            val digest = when (source) {
                PushMode.BUILDX -> return // Buildx writes the full metadata itself.
                PushMode.DOCKER -> pushedDigest(image, inspect("--format", "{{index .RepoDigests 0}}", image))
                PushMode.PODMAN -> podmanDigest(image, Files.readString(checkNotNull(file)))
            }
            imageMetadata.get().asFile.writeText(renderImageMetadata(image, digest))
        } finally {
            if (file != null) Files.deleteIfExists(file)
        }
    }
}
