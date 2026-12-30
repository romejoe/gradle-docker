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
import org.gradle.api.tasks.TaskProvider
import org.gradle.api.tasks.bundling.Zip
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import javax.inject.Inject

class CoreVaultDockerPlugin @Inject constructor(
    private val objectFactory: ObjectFactory,
    private val attributesFactory: AttributesFactory,
) : Plugin<Project> {
    private data class DockerTaskProviders(
        val clean: TaskProvider<Delete>,
        val prepare: TaskProvider<Copy>,
        val execBuild: TaskProvider<ContainerExec>,
        val tag: TaskProvider<Task>,
        val pushAllTags: TaskProvider<Task>,
        val dockerfileZip: TaskProvider<Zip>,
    )

    private class BuildConfiguration(
        val project: Project,
        val ext: DockerExtension,
        val tasks: DockerTaskProviders,
    ) {
        val imageName: String get() = ext.imageName!!
        val engine = project.providers.containerEngine().map { ContainerEngine.parse(it) }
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

        // The generated tag and push task names depend on the final project version and DSL tags.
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

        val execBuild = project.tasks.register("docker", ContainerExec::class.java) { t ->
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
        tasks.execBuild.configure { build ->
            configureImageBuild(build, context)
            build.logging.captureStandardOutput(LogLevel.INFO)
            build.logging.captureStandardError(LogLevel.ERROR)
        }
        resolveTags(ext).forEach { (taskName, tag) ->
            val tagTask = registerTagTask(context, taskName, tag)
            val pushTask = registerPushTask(context, tagTask, taskName, tag)
            tasks.tag.configure { it.dependsOn(tagTask) }
            tasks.pushAllTags.configure { it.dependsOn(pushTask) }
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
        task: ContainerExec,
        context: BuildConfiguration,
        imageName: String = context.imageName,
        metadataFile: File? = null,
    ) {
        val engine = context.engine.get()
        task.setWorkingDir(context.workingDir)
        task.commandLine(imageBuildCommand(engine, context.ext, imageName, metadataFile))
        task.dependsOn(context.dockerDependencies)
        val direct = context.directDir
        if (direct == null) {
            task.dependsOn(context.tasks.prepare)
        } else {
            val dockerfile = context.dockerfile
            // Check after producers run, including on configuration-cache reuse.
            task.doFirst { running ->
                engine.ignoreWarning(direct, dockerfile)?.let { running.logger.warn(it) }
            }
        }
    }

    private class ImageTag(val displayName: String, val named: Boolean) {
        fun target(imageName: String): String = if (named) displayName else computeName(imageName, displayName)
    }

    private fun resolveTags(ext: DockerExtension): Map<String, ImageTag> {
        val tags = linkedMapOf<String, ImageTag>()
        ext.namedTags.forEach { (taskName, tagName) ->
            val normalized = generateTagTaskName(taskName)
            require(normalized !in tags) {
                "Task name '$normalized' (from named tag '$taskName') already exists."
            }
            tags[normalized] = ImageTag(tagName, named = true)
        }
        ext.allTags.forEach { tag ->
            val taskName = generateTagTaskName(tag)
            require(taskName !in tags) { "Task name '$taskName' already exists." }
            tags[taskName] = ImageTag(tag, named = false)
        }
        return tags
    }

    private fun registerTagTask(
        context: BuildConfiguration,
        taskName: String,
        tag: ImageTag,
    ): TaskProvider<ContainerExec> =
        context.project.tasks.register("dockerTag$taskName", ContainerExec::class.java) { task ->
            task.group = "Docker"
            task.description = "Tags Docker image with tag '${tag.displayName}'"
            task.setWorkingDir(context.workingDir)
            val image = context.imageName
            task.commandLine(context.engine.get().command("tag", image, tag.target(image)))
            task.dependsOn(context.tasks.execBuild)
        }

    private fun registerPushTask(
        context: BuildConfiguration,
        tagSubTask: TaskProvider<ContainerExec>,
        taskName: String,
        tag: ImageTag,
    ): TaskProvider<ContainerExec> =
        context.project.tasks.register("dockerPush$taskName", ContainerExec::class.java) { task ->
            val displayName = tag.displayName
            val finalTag = tag.target(context.imageName)
            task.group = "Docker"
            task.description = "Pushes the Docker image with tag '$displayName'"
            val metadataFile = context.outputDir.resolve("metadata-$taskName.json")
            val ext = context.ext
            task.outputs.file(metadataFile).withPropertyName("imageMetadata")
            task.doNotTrackState("A registry push must run even when local metadata exists")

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
                task.commandLine(context.engine.get().command("push", finalTag))
                task.dependsOn(tagSubTask)
                task.doLast { completed ->
                    val output = (completed as ContainerExec).inspect("--format", "{{index .RepoDigests 0}}", finalTag)
                    metadataFile.writeText(imageMetadata(finalTag, pushedDigest(finalTag, output)))
                }
            }
        }

    companion object {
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
    }
}
