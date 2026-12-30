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

import org.gradle.api.Project
import org.gradle.api.Task
import org.gradle.api.file.CopySpec
import java.io.File
import kotlin.jvm.JvmName

open class DockerExtension(val project: Project) {

    companion object {
        private const val DEFAULT_DOCKERFILE_PATH = "Dockerfile"
        private const val DEFAULT_CONTAINERFILE_PATH = "Containerfile"
    }

    private val engineSetting = project.providers.containerEngine()
    internal val engine = engineSetting.map { ContainerEngine.parse(it) }

    var secrets: MutableList<String> = mutableListOf()

    var imageName: String? = null
        get() {
            val name = field
            check(!name.isNullOrEmpty()) { "imageName is a required docker configuration item." }
            return name
        }

    /** Use this existing directory directly. A null value selects staging under build/docker. */
    var contextDir: File? = null
        set(value) {
            field = value?.let { project.file(it) }
        }

    @set:JvmName("setDockerfileProperty")
    var dockerfile: File? = null
        set(value) {
            field = value?.let {
                val file = project.file(it)
                check(file.isFile) { "Specified Dockerfile must be an existing file: $file" }
                file
            }
        }
    private var dockerComposeTemplate: String = "docker-compose.yml.template"
    private var dockerComposeFile: String = "docker-compose.yml"
    private val dependencies: MutableSet<Task> = linkedSetOf()

    /** Tags to apply to the image. The project version is always added on top — see [allTags]. */
    var tags: Set<String> = emptySet()

    var namedTags: HashMap<String, String> = HashMap()
        set(value) {
            field = HashMap(value)
        }
    var labels: HashMap<String, String> = HashMap()
    var buildArgs: Map<String, String> = emptyMap()
    var pull: Boolean = false
    var noCache: Boolean = false
    var target: String? = null
    var network: String? = null
    var buildx: Boolean = false
    var platform: Set<String> = emptySet()
    var load: Boolean = false
    var push: Boolean = false
    var builder: String? = null
    var sbom: Boolean = false
    var sbomGenerator: String? = null
    var provenanceMode: String? = null
        set(value) {
            value?.let(::validateProvenanceMode)
            field = value
        }

    var resolvedDockerfile: File? = null
        private set
    var resolvedDockerComposeTemplate: File? = null
        private set
    var resolvedDockerComposeFile: File? = null
        private set

    // Detect staging requests in either DSL order without resolving task outputs or inspecting Gradle internals.
    private val stagingSpec = lazy { project.copySpec() }
    val copySpec: CopySpec by stagingSpec

    /**
     * The full set of tags to apply, always including the project version (matching the original
     * Palantir behavior, so a versioned project publishes a version-tagged image).
     */
    val allTags: Set<String>
        get() = tags + project.version.toString()

    fun setDockerfile(dockerfile: File) {
        this.dockerfile = dockerfile
    }

    fun setDockerComposeTemplate(dockerComposeTemplate: String) {
        this.dockerComposeTemplate = dockerComposeTemplate
        check(project.file(dockerComposeTemplate).exists()) {
            "Could not find specified template file: ${project.file(dockerComposeTemplate)}"
        }
    }

    fun setDockerComposeFile(dockerComposeFile: String) {
        this.dockerComposeFile = dockerComposeFile
    }

    fun dependsOn(vararg args: Task) {
        this.dependencies.addAll(args)
    }

    fun getDependencies(): Set<Task> = dependencies.toSet()

    fun files(vararg files: Any): CopySpec = copySpec.from(*files)

    fun tag(taskName: String, tag: String) {
        if (namedTags.putIfAbsent(taskName, tag) != null) {
            project.logger.warn("Tag $taskName already exists.")
        }
    }

    fun provenance(mode: String) {
        provenanceMode = mode
    }

    fun resolvePathsAndValidate() {
        val direct = contextDir
        val directory = direct ?: project.projectDir
        if (direct != null) {
            check(!stagingSpec.isInitialized()) {
                "docker.contextDir cannot be combined with files or copySpec. " +
                    "Use dependsOn for producer tasks and COPY their original output paths, or omit contextDir to stage files."
            }
            check(direct.isDirectory) { "docker.contextDir must be an existing directory: $direct" }
        }
        val selected = dockerfile ?: defaultBuildFile(directory)
        if (direct != null) {
            check(selected.isFile) {
                if (engine.get().isPodman) {
                    "No Dockerfile or Containerfile found in $direct. Add one or set dockerfile explicitly."
                } else {
                    "No Dockerfile found at $selected. Add a Dockerfile to contextDir or set dockerfile explicitly."
                }
            }
        }
        resolvedDockerfile = selected
        resolvedDockerComposeFile = project.file(dockerComposeFile)
        resolvedDockerComposeTemplate = project.file(dockerComposeTemplate)
    }

    private fun defaultBuildFile(directory: File): File {
        val docker = directory.resolve(DEFAULT_DOCKERFILE_PATH)
        if (docker.isFile) return docker
        val container = directory.resolve(DEFAULT_CONTAINERFILE_PATH)
        // Discovery runs during project configuration, including for help and template generation.
        // Leave validation to tasks that actually need the CLI.
        return if (container.isFile && ContainerEngine.parseOrNull(engineSetting.get())?.isPodman == true) {
            container
        } else {
            docker
        }
    }

    private fun validateProvenanceMode(mode: String) {
        require(mode == "min" || mode == "max") {
            "Provenance mode must be 'min' or 'max', got '$mode'"
        }
    }
}
