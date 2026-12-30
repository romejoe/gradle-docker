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
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.Task
import org.gradle.api.internal.attributes.AttributesFactory
import org.gradle.api.logging.LogLevel
import org.gradle.api.model.ObjectFactory
import org.gradle.api.tasks.Copy
import org.gradle.api.tasks.Delete
import org.gradle.api.tasks.Exec
import org.gradle.api.tasks.TaskProvider
import org.gradle.api.tasks.bundling.Zip
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.util.regex.Pattern
import javax.inject.Inject

class CoreVaultDockerPlugin @Inject constructor(
    private val objectFactory: ObjectFactory,
    private val attributesFactory: AttributesFactory,
) : Plugin<Project> {
    private data class DockerTaskProviders(
        val clean: TaskProvider<Delete>,
        val prepare: TaskProvider<Copy>,
        val execBuild: TaskProvider<Exec>,
        val tag: TaskProvider<Task>,
        val pushAllTags: TaskProvider<Task>,
        val dockerfileZip: TaskProvider<Zip>,
    )

    private class BuildConfiguration(
        val project: Project,
        val ext: DockerExtension,
        val tasks: DockerTaskProviders,
    ) {
        val imageName = ext.imageName!!
        val dockerDependencies = ext.getDependencies()
        val outputDir = project.layout.buildDirectory.dir("docker").get().asFile
        val directDir = ext.contextDir
        val workingDir = directDir ?: outputDir
        val dockerfile = checkNotNull(ext.resolvedDockerfile)
    }

    override fun apply(project: Project) {
        val ext = project.extensions.create("docker", DockerExtension::class.java, project)
        ensureDockerConfiguration(project)
        val tasks = registerDockerTasks(project)
        registerDockerComponent(project, tasks.dockerfileZip)

        project.afterEvaluate {
            configureDockerTasks(project, ext, tasks)
        }
    }

    private fun ensureDockerConfiguration(project: Project) {
        if (project.configurations.findByName("docker") == null) {
            project.configurations.create("docker")
        }
    }

    private fun registerDockerTasks(project: Project): DockerTaskProviders {
        val clean = project.tasks.register("dockerClean", Delete::class.java) { t ->
            t.group = "Docker"
            t.description = "Cleans Docker build directory."
        }

        val prepare = project.tasks.register("dockerPrepare", Copy::class.java) { t ->
            t.group = "Docker"
            t.description = "Prepares Docker build directory."
        }

        val execBuild = project.tasks.register("docker", Exec::class.java) { t ->
            t.group = "Docker"
            t.description = "Builds Docker image."
        }

        val tag = project.tasks.register("dockerTag") { t ->
            t.group = "Docker"
            t.description = "Applies all tags to the Docker image."
            t.dependsOn(execBuild)
        }

        val pushAllTags = project.tasks.register("dockerTagsPush") { t ->
            t.group = "Docker"
            t.description = "Pushes all tagged Docker images to configured Docker Hub."
        }

        project.tasks.register("dockerPush") { t ->
            t.group = "Docker"
            t.description = "Pushes named Docker image to configured Docker Hub."
            t.dependsOn(pushAllTags)
        }

        val dockerfileZip = project.tasks.register("dockerfileZip", Zip::class.java) { t ->
            t.group = "Docker"
            t.description = "Bundles the configured Dockerfile in a zip file"
        }

        return DockerTaskProviders(
            clean = clean,
            prepare = prepare,
            execBuild = execBuild,
            tag = tag,
            pushAllTags = pushAllTags,
            dockerfileZip = dockerfileZip,
        )
    }

    private fun registerDockerComponent(
        project: Project,
        dockerfileZip: TaskProvider<Zip>,
    ) {
        val dockerConfiguration = project.configurations.named("docker")
        val dockerArtifact = project.artifacts.add("docker", dockerfileZip)
        project.components.add(
            DockerComponent(
                dockerArtifact,
                dockerConfiguration.get().allDependencies,
                objectFactory,
                attributesFactory,
            ),
        )
    }

    private fun configureDockerTasks(
        project: Project,
        ext: DockerExtension,
        tasks: DockerTaskProviders,
    ) {
        ext.resolvePathsAndValidate()
        val context = BuildConfiguration(project, ext, tasks)
        configureStaging(context)
        val build = tasks.execBuild.get()
        configureImageBuild(build, context)
        build.logging.captureStandardOutput(LogLevel.INFO)
        build.logging.captureStandardError(LogLevel.ERROR)
        resolveTags(ext, context.imageName).forEach { (taskName, tagInfo) ->
            registerTagAndPushTask(context, taskName, tagInfo)
        }
        tasks.dockerfileZip.configure { archive ->
            archive.from(context.dockerfile)
            // Standalone container projects may have no Base plugin to supply archive defaults.
            if (!project.pluginManager.hasPlugin("base")) {
                archive.destinationDirectory.convention(project.layout.buildDirectory.dir("distributions"))
                archive.archiveBaseName.convention(project.name)
                if (project.version != Project.DEFAULT_VERSION) {
                    archive.archiveVersion.convention(project.version.toString())
                }
            }
        }
    }

    private fun configureStaging(context: BuildConfiguration) {
        val tasks = context.tasks
        val direct = context.directDir
        if (direct != null) {
            // A later staged build may delete the entire output directory, including nested contexts.
            check(!isStagingPath(direct, context.outputDir)) {
                "docker.contextDir must be outside the plugin's staging directory (${context.outputDir})."
            }
            // Leave both tasks without a target, even when explicitly requested.
            tasks.clean.configure { it.enabled = false }
            tasks.prepare.configure { it.enabled = false }
            return
        }

        tasks.clean.configure { it.setDelete(context.outputDir) }
        tasks.prepare.configure { prepare ->
            prepare.dependsOn(tasks.clean)
            prepare.with(context.ext.copySpec)
            val dockerfileName = context.dockerfile.name
            prepare.from(context.dockerfile).rename { name: String -> name.replace(dockerfileName, "Dockerfile") }
            prepare.into(context.outputDir)
        }
    }

    private fun isStagingPath(source: File, output: File): Boolean {
        if (source.toPath().startsWith(output.toPath())) return true
        // File.canonicalFile does not resolve Windows junctions. A fresh build has no staging directory yet.
        val realOutput = try {
            output.toPath().toRealPath()
        } catch (_: NoSuchFileException) {
            return false
        }
        return source.toPath().toRealPath().startsWith(realOutput)
    }

    private fun configureImageBuild(
        task: Exec,
        context: BuildConfiguration,
        imageName: String = context.imageName,
        metadataFile: File? = null,
    ) {
        task.setWorkingDir(context.workingDir)
        task.commandLine(buildCommandLine(context, imageName, metadataFile))
        task.dependsOn(context.dockerDependencies)
        val direct = context.directDir
        if (direct == null) {
            task.dependsOn(context.tasks.prepare)
        } else {
            val dockerfile = context.dockerfile
            // Check after producers run, including on configuration-cache reuse.
            task.doFirst {
                val specific = dockerfile.resolveSibling("${dockerfile.name}.dockerignore")
                if (!specific.isFile && !direct.resolve(".dockerignore").isFile) {
                    it.logger.warn(
                        "No .dockerignore found for direct Docker context '$direct'. " +
                            "Exclude secrets, Git history, caches and build/docker outputs from the build context.",
                    )
                }
            }
        }
    }

    private fun resolveTags(
        ext: DockerExtension,
        imageName: String,
    ): Map<String, Pair<String, String>> {
        val tags = linkedMapOf<String, Pair<String, String>>()
        ext.namedTags.forEach { (taskName, tagName) ->
            val normalizedTaskName = generateTagTaskName(taskName)
            require(!tags.containsKey(normalizedTaskName)) {
                "Task name '$normalizedTaskName' (from named tag '$taskName') already exists."
            }
            // For named tags the supplied value is already the fully-qualified tag.
            tags[normalizedTaskName] = Pair(tagName, tagName)
        }
        ext.allTags.forEach { unresolvedTagName ->
            val taskName = generateTagTaskName(unresolvedTagName)
            require(!tags.containsKey(taskName)) { "Task name '$taskName' already exists." }
            tags[taskName] = Pair(unresolvedTagName, computeName(imageName, unresolvedTagName))
        }
        return tags
    }

    private fun registerTagAndPushTask(
        context: BuildConfiguration,
        taskName: String,
        tagInfo: Pair<String, String>,
    ) {
        val (displayName, finalTag) = tagInfo
        val tagSubTask = registerTagTask(
            context,
            taskName,
            displayName,
            finalTag,
        )
        context.tasks.tag.get().dependsOn(tagSubTask)

        val pushSubTask = registerPushTask(
            context,
            tagSubTask,
            taskName,
            displayName,
            finalTag,
        )
        context.tasks.pushAllTags.get().dependsOn(pushSubTask)
    }

    private fun registerTagTask(
        context: BuildConfiguration,
        taskName: String,
        displayName: String,
        finalTag: String,
    ): TaskProvider<Exec> =
        context.project.tasks.register("dockerTag$taskName", Exec::class.java) { t ->
            t.group = "Docker"
            t.description = "Tags Docker image with tag '$displayName'"
            t.setWorkingDir(context.workingDir)
            t.commandLine("docker", "tag", context.imageName, finalTag)
            t.dependsOn(context.tasks.execBuild)
        }

    private fun registerPushTask(
        context: BuildConfiguration,
        tagSubTask: TaskProvider<Exec>,
        taskName: String,
        displayName: String,
        finalTag: String,
    ): TaskProvider<Exec> =
        context.project.tasks.register("dockerPush$taskName", Exec::class.java) { task ->
            task.group = "Docker"
            task.description = "Pushes the Docker image with tag '$displayName'"
            val metadataFile = context.outputDir.resolve("metadata-$taskName.json")
            val ext = context.ext

            // The version tag is historically included even when the project has no version.
            // Warn only when that implicit push executes, including on configuration-cache reuse.
            if (context.project.version == Project.DEFAULT_VERSION &&
                displayName == Project.DEFAULT_VERSION &&
                displayName !in ext.tags &&
                finalTag.endsWith(":$displayName")
            ) {
                task.doFirst {
                    it.logger.warn(
                        "Pushing '$finalTag' because project.version is unset. " +
                            "Set project.version or run a specific dockerPush<tag> task to select the intended tag.",
                    )
                }
            }

            if (context.directDir != null) {
                task.doFirst { prepareMetadataFile(metadataFile) }
            }
            if (ext.buildx) {
                configureImageBuild(task, context, finalTag, metadataFile)
            } else {
                task.setWorkingDir(context.workingDir)
                configureClassicPushTask(task, tagSubTask, finalTag, metadataFile)
            }
        }

    private fun configureClassicPushTask(
        task: Exec,
        tagSubTask: TaskProvider<Exec>,
        finalTag: String,
        metadataFile: File,
    ) {
        task.commandLine("docker", "push", finalTag)
        task.dependsOn(tagSubTask)
        task.doLast {
            val digest = extractPushedDigest(finalTag)
            metadataFile.parentFile.mkdirs()
            metadataFile.writeText(
                """{"containerimage.digest":"${jsonEscape(digest)}","image.name":"${jsonEscape(finalTag)}"}""",
            )
        }
    }

    private fun extractPushedDigest(finalTag: String): String {
        val process = ProcessBuilder(
            "docker",
            "inspect",
            "--format",
            "{{index .RepoDigests 0}}",
            finalTag,
        ).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText().trim()
        val exitCode = process.waitFor()
        if (exitCode == 0 && output.isNotBlank()) {
            return output
        }
        throw GradleException("Failed to extract digest for $finalTag: $output")
    }

    companion object {
        private val LABEL_KEY_PATTERN: Pattern = Pattern.compile("^[a-z0-9.-]+$")

        private fun prepareMetadataFile(file: File) {
            // Direct builds keep previous outputs. Do not follow a link from an old output into the source tree.
            val path = file.toPath()
            val directory = Files.createDirectories(path.parent)
            check(directory.toRealPath() == directory.parent.toRealPath().resolve(directory.fileName)) {
                "Docker metadata directory must not redirect to another directory: $directory"
            }
            check(!Files.exists(path, LinkOption.NOFOLLOW_LINKS) || Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                "Docker metadata output must be a regular file: $file"
            }
        }

        private fun buildCommandLine(
            context: BuildConfiguration,
            imageName: String,
            metadataFile: File?,
        ): List<String> {
            val ext = context.ext
            if ((ext.sbom || ext.provenanceMode != null) && !ext.buildx) {
                throw GradleException(
                    "SBOM and provenance attestations require buildx to be enabled. Set buildx = true in docker { }.",
                )
            }
            val cmdList = mutableListOf("docker")
            if (ext.buildx) {
                appendBuildxArgs(cmdList, ext, forceBuildxPush = metadataFile != null)
            } else {
                cmdList.add("build")
            }
            if (ext.noCache) cmdList.add("--no-cache")
            ext.target?.takeIf { it.isNotBlank() }?.let { cmdList.addAll(listOf("--target", it)) }
            if (ext.network != null) cmdList.addAll(listOf("--network", ext.network!!))
            for ((key, value) in ext.buildArgs) {
                cmdList.addAll(listOf("--build-arg", "$key=$value"))
            }
            for (secret in ext.secrets) {
                cmdList.addAll(listOf("--secret", secret))
            }
            appendLabelArgs(cmdList, ext)
            if (ext.pull) cmdList.add("--pull")
            cmdList.addAll(listOf("-t", imageName))
            val direct = context.directDir
            if (metadataFile != null) {
                val path = if (direct == null) metadataFile.name else metadataFile.absolutePath
                cmdList.addAll(listOf("--metadata-file", path))
            }
            if (direct == null) {
                cmdList.add(".")
            } else {
                cmdList.addAll(listOf("-f", context.dockerfile.absolutePath, direct.absolutePath))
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
            if (ext.builder != null) {
                cmdList.addAll(listOf("--builder", ext.builder!!))
            }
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
                if (!LABEL_KEY_PATTERN.matcher(key).matches()) {
                    throw GradleException(
                        "Docker label '$key' contains illegal characters. " +
                            "Label keys must only contain lowercase alphanumeric, `.`, or `-` characters " +
                            "(must match ${LABEL_KEY_PATTERN.pattern()}).",
                    )
                }
                cmdList.addAll(listOf("--label", "$key=$value"))
            }
        }

        internal fun computeName(name: String, tag: String): String {
            val firstAt = tag.indexOf("@")
            val tagValue = if (firstAt > 0) tag.substring(firstAt + 1) else tag
            if (tagValue.isBlank()) {
                throw GradleException("Docker tag '$tag' must not be empty.")
            }
            return if (tagValue.contains(":") || tagValue.contains("/")) {
                tagValue
            } else {
                val lastColon = name.lastIndexOf(':')
                val lastSlash = name.lastIndexOf('/')
                val endIndex = if (lastColon > lastSlash) lastColon else name.length
                name.substring(0, endIndex) + ":" + tagValue
            }
        }

        internal fun generateTagTaskName(name: String): String {
            if (name.isBlank()) {
                throw GradleException("Docker tag must not be empty.")
            }
            val firstAt = name.indexOf("@")
            val tagTaskName =
                when {
                    firstAt > 0 -> name.substring(0, firstAt)
                    firstAt == 0 -> throw GradleException("Task name of docker tag '$name' must not be empty.")
                    name.contains(":") || name.contains("/") ->
                        throw GradleException("Docker tag '$name' must have a task name.")
                    else -> name
                }
            if (tagTaskName.isBlank()) {
                throw GradleException("Task name of docker tag '$name' must not be empty.")
            }
            return tagTaskName.replaceFirstChar { it.uppercase() }
        }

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
    }
}
