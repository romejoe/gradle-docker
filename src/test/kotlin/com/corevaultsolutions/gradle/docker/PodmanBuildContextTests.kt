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

import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.util.zip.ZipFile

class PodmanBuildContextTests : AbstractPluginTest() {
    @Test
    fun `Podman stages the fallback Containerfile and updates the selection when a Dockerfile appears`() {
        file("settings.gradle").writeText("rootProject.name = 'app'\n")
        file("Containerfile").writeText("FROM scratch\n")
        file("ExtraContainerfile").writeText("additional input")
        buildFile.writeText(
            """
            plugins { id 'com.corevaultsolutions.docker' }
            docker {
                imageName = 'app:local'
                files 'ExtraContainerfile'
            }
            """.trimIndent(),
        )
        fun prepare() = gradleRunner(
            "dockerPrepare", "dockerfileZip", "-PcontainerEngine=podman", "--configuration-cache",
        ).build()
        prepare()
        assertEquals("FROM scratch\n", file("build/docker/Dockerfile").readText())
        assertEquals("additional input", file("build/docker/ExtraContainerfile").readText())
        ZipFile(file("build/distributions/app.zip")).use { zip ->
            assertEquals("Containerfile", zip.entries().asSequence().single().name)
        }
        file("Dockerfile").writeText("FROM preferred\n")
        prepare()
        assertEquals("FROM preferred\n", file("build/docker/Dockerfile").readText())
        assertEquals("FROM scratch\n", file("Containerfile").readText())
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `explicit file wins over both defaults with a native single platform build`(direct: Boolean) {
        val context = if (direct) directory("app context") else projectDir
        val paths = if (direct) {
            "[file('containers/App file').absolutePath, file('app context').absolutePath]"
        } else {
            "['Dockerfile', '.']"
        }
        file("Dockerfile", context).writeText("unused")
        file("Containerfile", context).writeText("unused")
        val selected = file("containers/App file").apply { writeText("FROM scratch\n") }
        buildFile.writeText(
            """
            plugins { id 'com.corevaultsolutions.docker' }
            docker {
                imageName = 'app:dev'
                ${if (direct) "contextDir = file('app context')" else ""}
                dockerfile = file('containers/App file')
                platform = ['linux/arm64']
                pull = true
            }
            afterEvaluate {
                def prefix = ['podman', 'build', '--platform', 'linux/arm64', '--pull', '-t', 'app:dev', '-f']
                assert tasks.docker.commandLine == prefix + $paths
            }
            """.trimIndent(),
        )
        val result = gradleRunner("dockerPrepare", "-PcontainerEngine=podman").build()
        if (direct) {
            assertEquals(TaskOutcome.SKIPPED, result.task(":dockerPrepare")?.outcome)
            assertFalse(projectDir.resolve("build/docker").exists())
        } else {
            assertEquals(selected.readText(), file("build/docker/Dockerfile").readText())
        }
    }

    @Test
    fun `direct Containerfile discovery is limited to Podman and the context root`() {
        file("Containerfile").writeText("FROM wrong-parent\n")
        directory("context")
        buildFile.writeText(
            """
            plugins { id 'com.corevaultsolutions.docker' }
            docker {
                imageName = 'app:dev'
                contextDir = file('context')
            }
            """.trimIndent(),
        )
        val missing = gradleRunner("docker", "-PcontainerEngine=podman", "--dry-run").buildAndFail()
        assertTrue(missing.output.contains("No Dockerfile or Containerfile found"), missing.output)
        file("context/Containerfile").writeText("FROM scratch\n")
        val docker = gradleRunner("docker", "--dry-run").buildAndFail()
        assertTrue(docker.output.contains("No Dockerfile found"), docker.output)
        gradleRunner("docker", "-PcontainerEngine=podman", "--dry-run").build()
    }
}
