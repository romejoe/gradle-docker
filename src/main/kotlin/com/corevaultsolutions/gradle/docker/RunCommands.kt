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

internal data class RunOptions(
    val name: String,
    val image: String,
    val daemonize: Boolean,
    val clean: Boolean,
    val network: String?,
    val ports: Set<String>,
    val volumes: Map<String, String>,
    val envVars: Map<String, String>,
    val arguments: List<String>,
    val command: List<String>,
) {
    fun commandLine(engine: ContainerEngine, projectDirectory: File): List<String> = buildList {
        addAll(engine.command("run"))
        if (daemonize) add("-d")
        if (clean) add("--rm")
        network?.let { addAll(listOf("--network", it)) }
        ports.forEach { addAll(listOf("-p", it)) }
        volumes.forEach { (host, container) ->
            val directory = projectDirectory.resolve(host)
            check(directory.exists()) {
                "Local folder $directory doesn't exist. Mounted volume will not be visible to container."
            }
            addAll(listOf("-v", "${directory.absolutePath}:$container"))
        }
        envVars.forEach { (key, value) -> addAll(listOf("-e", "$key=$value")) }
        addAll(listOf("--name", name))
        addAll(arguments)
        add(image)
        addAll(command)
    }
}

internal fun ContainerEngine.containerInspectCommand(name: String, format: String): List<String> =
    if (isPodman) command("container", "inspect", "--format=$format", name)
    else command("inspect", "--format=$format", name)

/** Podman's --ignore suppresses only missing containers. Other failures retain their exit status. */
internal fun ContainerEngine.cleanupCommand(operation: String, name: String): List<String> =
    if (isPodman) command(operation, "--ignore", name) else command(operation, name)

/** A missing container is expected after --rm. Other failures must not look like a stopped container. */
internal fun inspectValue(result: CommandOutput, name: String): String? {
    if (result.exitCode == 0 && result.stdout.isNotBlank()) return result.stdout
    if (result.exitCode != 0 && (result.stderr.contains("no such container", ignoreCase = true) ||
            result.stderr.contains("no such object", ignoreCase = true))
    ) return null
    val detail = result.stderr.ifBlank { "no value returned" }
    throw GradleException("Failed to inspect container '$name' (exit ${result.exitCode}): $detail")
}

internal fun runningStatus(value: String?): String = when (value) {
    "true" -> "RUNNING"
    "false", null -> "STOPPED"
    else -> throw GradleException("Unexpected container running state '$value'.")
}

internal fun networkStatus(mode: String?, configured: String?, isPodman: Boolean = false): String = when {
    mode == null -> "was not found."
    mode == "default" && !isPodman -> "has default network configuration (bridge)."
    mode == configured -> "is configured to run with '$configured' network mode."
    configured == null -> "runs with '$mode' network mode."
    else -> "runs with '$mode' network mode instead of the configured '$configured'."
}
