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

import org.gradle.api.DefaultTask
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.SetProperty
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.TaskAction
import org.gradle.process.ExecOperations
import org.gradle.work.DisableCachingByDefault
import java.io.ByteArrayOutputStream
import javax.inject.Inject

class DockerRunPlugin : Plugin<Project> {

    private companion object {
        const val GROUP = "Docker Run"
    }

    override fun apply(project: Project) {
        val ext = project.extensions.create("dockerRun", DockerRunExtension::class.java)
        // Task providers keep extension values lazy for unrelated tasks such as help.
        val containerName = project.provider { ext.name }
        val projectDir = project.layout.projectDirectory

        fun <T : DockerContainerTask> register(name: String, type: Class<T>, configure: (T) -> Unit) =
            project.tasks.register(name, type) { task ->
                task.group = GROUP
                task.containerName.set(containerName)
                configure(task)
            }

        val dockerRunStatus = register("dockerRunStatus", DockerRunStatusTask::class.java) { t ->
            t.description = "Checks the run status of the container"
        }

        register("dockerNetworkModeStatus", DockerNetworkModeStatusTask::class.java) { t ->
            t.description = "Checks the network configuration of the container"
            t.configuredNetwork.set(project.provider { ext.network })
        }

        register("dockerRun", DockerRunTask::class.java) { t ->
            t.description = "Runs the specified container with port mappings"
            t.image.set(project.provider { ext.image })
            t.network.set(project.provider { ext.network })
            t.ports.set(project.provider { ext.ports })
            t.envVars.set(project.provider { ext.env })
            t.volumes.set(project.provider { ext.volumes.entries.associate { (k, v) -> k.toString() to v } })
            t.command.set(project.provider { ext.command })
            t.arguments.set(project.provider { ext.arguments })
            t.daemonize.set(project.provider { ext.daemonize })
            t.clean.set(project.provider { ext.clean })
            t.ignoreExitValue.set(project.provider { ext.ignoreExitValue })
            t.projectDirectory.set(projectDir)
            // An automatically removed container is reported as stopped.
            t.finalizedBy(dockerRunStatus)
        }

        register("dockerStop", DockerContainerCommandTask::class.java) { t ->
            t.description = "Stops the named container if it is running"
            t.dockerCommand.set("stop")
        }

        register("dockerRemoveContainer", DockerContainerCommandTask::class.java) { t ->
            t.description = "Removes the persistent container associated with the Docker Run tasks"
            t.dockerCommand.set("rm")
        }
    }
}

@DisableCachingByDefault(because = "Container commands depend on the current engine state")
abstract class DockerContainerTask(@get:Internal protected val operations: ExecOperations) : DefaultTask() {
    @get:Input abstract val containerEngine: Property<String>
    @get:Input @get:Optional abstract val containerName: Property<String>

    init {
        // Also cover builds that register an additional Run task directly.
        containerEngine.convention(project.providers.containerEngine())
    }

    protected fun requiredName(): String =
        containerName.orNull?.takeIf { it.isNotBlank() }
            ?: error("dockerRun.name is required and must be non-empty.")

    internal fun engine(): ContainerEngine = ContainerEngine.parse(containerEngine.get())

    protected fun inspect(name: String, format: String): String? {
        val result = operations.captureCommand(engine().containerInspectCommand(name, format))
        return inspectValue(result, name)
    }
}

/** Resolve mounts and assemble arguments only when this task runs. */
@DisableCachingByDefault(because = "Starts a container in the selected engine")
abstract class DockerRunTask @Inject constructor(execOperations: ExecOperations) : DockerContainerTask(execOperations) {
    @get:Input @get:Optional abstract val image: Property<String>

    @get:Input @get:Optional abstract val network: Property<String>

    @get:Input abstract val ports: SetProperty<String>

    @get:Input abstract val envVars: MapProperty<String, String>

    @get:Input abstract val volumes: MapProperty<String, String>

    @get:Input abstract val command: ListProperty<String>

    @get:Input abstract val arguments: ListProperty<String>

    @get:Input abstract val daemonize: Property<Boolean>

    @get:Input abstract val clean: Property<Boolean>

    @get:Input abstract val ignoreExitValue: Property<Boolean>

    @get:Internal abstract val projectDirectory: DirectoryProperty

    @TaskAction
    fun run() {
        val options = RunOptions(
            name = requiredName(),
            image = image.orNull?.takeIf { it.isNotBlank() } ?: error("dockerRun.image is required and must be non-empty."),
            daemonize = daemonize.get(),
            clean = clean.get(),
            network = network.orNull,
            ports = ports.get(),
            volumes = volumes.get(),
            envVars = envVars.get(),
            arguments = arguments.get(),
            command = command.get(),
        )
        val args = options.commandLine(engine(), projectDirectory.get().asFile)
        val output = ByteArrayOutputStream()
        val result = operations.runCommand(args, ignoreExitValue = true) { spec ->
            spec.standardOutput = output
            spec.errorOutput = output
        }
        val text = output.toString().trim()
        if (text.isNotEmpty()) logger.lifecycle(text)
        if (!ignoreExitValue.get()) result.assertNormalExitValue()
    }
}

/** Keep stop and removal idempotent when the container is already gone. */
@DisableCachingByDefault(because = "Changes a container in the selected engine")
abstract class DockerContainerCommandTask @Inject constructor(
    execOperations: ExecOperations,
) : DockerContainerTask(execOperations) {
    @get:Input abstract val dockerCommand: Property<String>

    @TaskAction
    fun run() {
        val engine = engine()
        operations.runCommand(engine.cleanupCommand(dockerCommand.get(), requiredName()), ignoreExitValue = !engine.isPodman)
    }
}

@DisableCachingByDefault(because = "Queries the current container state")
abstract class DockerRunStatusTask @Inject constructor(
    execOperations: ExecOperations,
) : DockerContainerTask(execOperations) {
    @TaskAction
    fun check() {
        val name = requiredName()
        val status = runningStatus(inspect(name, "{{.State.Running}}"))
        logger.lifecycle("${engine().displayName} container '$name' is $status.")
    }
}

@DisableCachingByDefault(because = "Queries the current network configuration")
abstract class DockerNetworkModeStatusTask @Inject constructor(
    execOperations: ExecOperations,
) : DockerContainerTask(execOperations) {
    @get:Input @get:Optional abstract val configuredNetwork: Property<String>

    @TaskAction
    fun check() {
        val name = requiredName()
        val mode = inspect(name, "{{.HostConfig.NetworkMode}}")
        val engine = engine()
        val status = networkStatus(mode, configuredNetwork.orNull, engine.isPodman)
        logger.lifecycle("${engine.displayName} container '$name' $status")
    }
}
