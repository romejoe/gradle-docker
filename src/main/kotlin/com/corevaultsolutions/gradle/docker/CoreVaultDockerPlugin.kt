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
import org.gradle.api.attributes.Usage
import org.gradle.api.component.SoftwareComponentFactory
import org.gradle.api.logging.LogLevel
import org.gradle.api.tasks.Copy
import org.gradle.api.tasks.Delete
import org.gradle.api.tasks.TaskProvider
import org.gradle.api.tasks.bundling.Zip
import java.io.File
import java.nio.file.NoSuchFileException
import java.util.concurrent.Callable
import javax.inject.Inject

class CoreVaultDockerPlugin @Inject constructor(
    private val components: SoftwareComponentFactory,
) : Plugin<Project> {
    private data class DockerTaskProviders(
        val clean: TaskProvider<Delete>,
        val prepare: TaskProvider<Copy>,
        val execBuild: TaskProvider<ImageBuild>,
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
        val engine = ext.engine
        val dockerDependencies = ext.getDependencies()
        val outputDir = project.layout.buildDirectory.dir("docker").get().asFile
        val directDir = ext.contextDir
        val workingDir = directDir ?: outputDir
        val dockerfile = checkNotNull(ext.resolvedDockerfile)
    }

    override fun apply(project: Project) {
        val ext = project.extensions.create("docker", DockerExtension::class.java, project)
        val tasks = registerDockerTasks(project)
        registerDockerComponent(project, tasks.dockerfileZip)

        // The generated tag and push task names depend on the final project version and DSL tags.
        project.afterEvaluate {
            configureDockerTasks(project, ext, tasks)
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

        val execBuild = project.tasks.register("docker", ImageBuild::class.java) { t ->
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
            t.description = "Pushes all configured image tags."
        }

        project.tasks.register("dockerPush") { t ->
            t.group = "Docker"
            t.description = "Pushes all configured image tags, including the project version."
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
        val docker = project.configurations.maybeCreate("docker")
        val archive = project.artifacts.add(docker.name, dockerfileZip)
        // Keep the publication's usage off the configuration that Compose resolves. Publish
        // only the Dockerfile ZIP, even if the build attaches other artifacts to "docker".
        val runtime = docker.outgoing.variants.create("runtime") { variant ->
            variant.attributes.attribute(Usage.USAGE_ATTRIBUTE, project.objects.named(Usage::class.java, Usage.JAVA_RUNTIME))
            variant.artifact(archive)
        }
        val component = components.adhoc("docker")
        component.addVariantsFromConfiguration(docker) { details ->
            if (details.configurationVariant == runtime) details.mapToMavenScope("runtime") else details.skip()
        }
        project.components.add(component)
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
            val engine = context.engine.get()
            build.doNotTrackState("Local files do not represent the engine's image state")
            if (engine.isPodman && ext.platform.size > 1) build.manifestPlatforms.set(ext.platform)
            if (engine.isPodman && ext.sbom) {
                if (ext.platform.size > 1) {
                    build.sbomFiles.set(ext.platform.associateWith { platform ->
                        context.outputDir.resolve("sbom-${platform.replace('/', '-')}.json")
                    })
                } else {
                    build.sbomFiles.put("image", context.outputDir.resolve("sbom.json"))
                }
            }
            configureImageBuild(build, context, listOf(context.imageName), sbomFile = build.sbomFiles.get().values.firstOrNull())
            build.logging.captureStandardOutput(LogLevel.INFO)
            build.logging.captureStandardError(LogLevel.ERROR)
        }
        val tags = resolveTags(ext)
        val pushes = tags.map { (taskName, tag) ->
            val tagTask = registerTagTask(context, taskName, tag)
            tasks.tag.configure { it.dependsOn(tagTask) }
            registerPushTask(context, tagTask, taskName, tag)
        }
        configureAggregatePush(context, tags, pushes)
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
            prepare.from(context.dockerfile) { source -> source.rename { _: String -> "Dockerfile" } }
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
        imageNames: List<String>,
        metadataFile: File? = null,
        sbomFile: File? = null,
    ) {
        val engine = context.engine.get()
        task.setWorkingDir(context.workingDir)
        task.commandLine(imageBuildCommand(engine, context.ext, imageNames, metadataFile, sbomFile))
        task.dependsOn(context.dockerDependencies)
        val direct = context.directDir
        if (direct == null) {
            task.dependsOn(context.tasks.prepare)
        } else {
            val dockerfile = context.dockerfile
            val podmanScan = engine.isPodman && context.ext.sbom
            // Check after producers run, including on configuration-cache reuse.
            task.doFirst { running ->
                engine.ignoreWarning(direct, dockerfile)?.let { running.logger.warn(it) }
                if (podmanScan) {
                    running.logger.warn(
                        "Podman's SBOM scanner can read ignored files in the direct context '$direct'. " +
                            "Use a dedicated context or stage selected files to restrict the scan.",
                    )
                }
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

    private fun pushTarget(context: BuildConfiguration, taskName: String, tag: ImageTag): PushTarget {
        val image = tag.target(context.imageName)
        val implicitVersion = context.project.version == Project.DEFAULT_VERSION &&
            tag.displayName == Project.DEFAULT_VERSION && tag.displayName !in context.ext.tags &&
            image.endsWith(":${tag.displayName}")
        return PushTarget(image, context.outputDir.resolve("metadata-$taskName.json"), implicitVersion)
    }

    private fun registerPushTask(
        context: BuildConfiguration,
        tagSubTask: TaskProvider<ContainerExec>,
        taskName: String,
        tag: ImageTag,
    ): TaskProvider<ImagePush> =
        context.project.tasks.register("dockerPush$taskName", ImagePush::class.java) { task ->
            val target = pushTarget(context, taskName, tag)
            task.group = "Docker"
            task.description = "Pushes the Docker image with tag '${tag.displayName}'"
            if (context.ext.buildx) {
                configureBuildxPush(task, context, listOf(target))
            } else {
                val engine = context.engine.get()
                task.configureTargets(listOf(target))
                task.mode.set(if (engine.isPodman) PushMode.PODMAN else PushMode.DOCKER)
                task.setWorkingDir(context.workingDir)
                task.dependsOn(tagSubTask)
                val image = target.image
                val command = when {
                    !engine.isPodman -> engine.command("push", image)
                    context.ext.platform.size > 1 -> engine.command(
                        "manifest", "push", "--all", "--digestfile", task.digestFile.absolutePath, image, "docker://$image",
                    )
                    else -> engine.command("push", "--digestfile", task.digestFile.absolutePath, image)
                }
                task.commandLine(command)
            }
        }

    private fun configureBuildxPush(task: ImagePush, context: BuildConfiguration, targets: List<PushTarget>) {
        task.mode.set(PushMode.BUILDX)
        task.configureTargets(targets)
        configureImageBuild(task, context, targets.map { it.image }, targets.first().imageMetadata)
    }

    private fun configureAggregatePush(
        context: BuildConfiguration,
        tags: Map<String, ImageTag>,
        pushes: List<TaskProvider<ImagePush>>,
    ) {
        val start = context.project.gradle.startParameter
        if (!context.ext.buildx || pushes.size < 2 || start.excludedTaskNames.isNotEmpty() ||
            start.taskNames.any { name -> pushes.any { it.name == name.substringAfterLast(':') } }
        ) {
            context.tasks.pushAllTags.configure { it.dependsOn(pushes) }
            return
        }
        val combined = context.project.tasks.register("dockerBuildxPush", ImagePush::class.java) { task ->
            task.description = "Builds and publishes all compatible tags in one Buildx invocation."
            configureBuildxPush(task, context, tags.map { (name, tag) -> pushTarget(context, name, tag) })
        }
        // Decide after task customizations have run. An individual push never realizes sibling tasks.
        context.tasks.pushAllTags.configure { aggregate ->
            aggregate.dependsOn(Callable {
                val batch = combined.get()
                val compatible = pushes.zip(batch.targets()).all { (provider, target) ->
                    val expected = imageBuildCommand(context.engine.get(), context.ext, listOf(target.image), target.imageMetadata)
                    val individual = provider.get()
                    individual.targets().singleOrNull() == target &&
                        individual.canCombineWith(batch, expected, direct = context.directDir != null)
                }
                if (compatible) listOf(combined) else pushes
            })
        }
    }

    companion object {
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
