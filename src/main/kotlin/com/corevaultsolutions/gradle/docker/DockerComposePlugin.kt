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

import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.logging.LogLevel
import org.gradle.api.model.ObjectFactory
import org.gradle.api.provider.ListProperty
import org.gradle.api.tasks.Input
import org.gradle.process.ExecOperations
import org.gradle.work.DisableCachingByDefault
import javax.inject.Inject

class DockerComposePlugin : Plugin<Project> {
    override fun apply(project: Project) {
        val ext = project.extensions.create("dockerCompose", DockerComposeExtension::class.java, project)
        val dockerConfiguration = project.configurations.maybeCreate("docker")

        // sls-packaging adds a 'productDependencies' configuration with inferred lower bounds of products.
        // Wire it up automatically so users don't need to add the dependency manually.
        project.subprojects { subproject ->
            subproject.plugins.withId("com.palantir.product-dependency-introspection") {
                dockerConfiguration.dependencies.add(
                    subproject.dependencies.project(
                        mapOf("path" to subproject.path, "configuration" to "productDependencies"),
                    ),
                )
            }
        }
        project.plugins.withId("com.palantir.product-dependency-introspection") {
            dockerConfiguration.extendsFrom(project.configurations.getByName("productDependencies"))
        }

        // Lazily resolve the docker configuration's artifacts into {{group:name}} -> version tokens.
        // Using the artifact-view provider keeps resolution out of configuration time and out of the
        // task's serialized state (configuration-cache safe — no Configuration held by the task).
        val moduleVersionTokens = dockerConfiguration.incoming.artifacts.resolvedArtifacts.map { artifacts ->
            artifacts.asSequence()
                .map { it.id.componentIdentifier }
                .filterIsInstance<ModuleComponentIdentifier>()
                .associate { "{{${it.group}:${it.module}}}" to it.version }
        }

        project.tasks.register("generateDockerCompose", GenerateDockerCompose::class.java) { t ->
            t.moduleVersionTokens.set(moduleVersionTokens)
            t.extraTemplateTokens.set(project.provider { ext.templateTokens })
            t.templateFile.set(project.layout.file(project.provider { ext.template }))
            t.dockerComposeFile.set(project.layout.file(project.provider { ext.dockerComposeFile }))
        }

        fun registerComposeTask(name: String, vararg args: String) {
            val command = project.provider { ext.commandTokens() + listOf("-f", ext.dockerComposeFile.absolutePath) + args }
            project.tasks.register(name, ComposeExec::class.java) { task ->
                task.group = "Docker"
                task.description = "Executes Compose ${args.first()}"
                task.composeCommandLine.set(command)
                task.logging.captureStandardOutput(LogLevel.INFO)
                task.logging.captureStandardError(LogLevel.ERROR)
            }
        }

        registerComposeTask("dockerComposeUp", "up", "-d")
        registerComposeTask("dockerComposeDown", "down")
    }
}

/** Keep the DSL lazy even if another plugin realizes the Exec task before the Compose block. */
@DisableCachingByDefault(because = "Compose changes live services")
internal abstract class ComposeExec @Inject constructor(
    operations: ExecOperations,
    objects: ObjectFactory,
) : ContainerExec(operations, objects) {
    @get:Input abstract val composeCommandLine: ListProperty<String>

    override fun getExecutable(): String = super.getExecutable() ?: composeCommandLine.get().first()

    override fun getArgs(): List<String> {
        val args = super.getArgs().orEmpty()
        return if (super.getExecutable() == null) composeCommandLine.get().drop(1) + args else args
    }

    override fun getCommandLine(): List<String> =
        listOf(executable) + args + argumentProviders.flatMap { it.asArguments() }
}
