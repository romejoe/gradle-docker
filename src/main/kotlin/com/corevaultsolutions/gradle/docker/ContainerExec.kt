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

import org.gradle.api.model.ObjectFactory
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.Exec
import org.gradle.api.tasks.Internal
import org.gradle.process.ExecOperations
import org.gradle.process.ExecResult
import org.gradle.process.ExecSpec
import org.gradle.work.DisableCachingByDefault
import java.io.ByteArrayOutputStream
import javax.inject.Inject

/** Pass arguments directly to Gradle. Paths, labels and environment values each stay in one argument. */
internal fun ExecOperations.runCommand(
    command: List<String>,
    ignoreExitValue: Boolean = false,
    configure: (ExecSpec) -> Unit = {},
): ExecResult = exec { spec ->
    configure(spec)
    spec.commandLine(command)
    spec.isIgnoreExitValue = ignoreExitValue
}

internal data class CommandOutput(val exitCode: Int, val stdout: String, val stderr: String)

internal fun ExecOperations.captureCommand(
    command: List<String>,
    configure: (ExecSpec) -> Unit = {},
): CommandOutput {
    val stdout = ByteArrayOutputStream()
    val stderr = ByteArrayOutputStream()
    val result = runCommand(command, ignoreExitValue = true) { spec ->
        configure(spec)
        spec.standardOutput = stdout
        spec.errorOutput = stderr
    }
    return CommandOutput(result.exitValue, stdout.toString().trim(), stderr.toString().trim())
}

/** Preserve the Exec API used by existing builds, including overrides and argument providers. */
@DisableCachingByDefault(because = "Container commands affect external engine state")
internal abstract class ContainerExec @Inject constructor(
    private val operations: ExecOperations,
    objects: ObjectFactory,
) : Exec() {
    private val result = objects.property(ExecResult::class.java)

    @Internal
    override fun getExecutionResult(): Provider<ExecResult> = result

    override fun exec() = executeCommand(commandLine)

    protected fun executeCommand(command: List<String>) {
        result.set(
            operations.runCommand(command, isIgnoreExitValue) { spec ->
                copyTo(spec)
                // Unconfigured Exec streams are null on some Gradle versions.
                standardInput?.let { spec.standardInput = it }
                standardOutput?.let { spec.standardOutput = it }
                errorOutput?.let { spec.errorOutput = it }
            },
        )
    }

    /** Query the same engine, in the same directory and environment as the original command. */
    fun inspect(vararg arguments: String): CommandOutput = captureEngine("inspect", *arguments)

    protected fun captureEngine(vararg arguments: String): CommandOutput =
        operations.captureCommand(listOf(checkNotNull(executable), *arguments)) { copyTo(it) }
}
