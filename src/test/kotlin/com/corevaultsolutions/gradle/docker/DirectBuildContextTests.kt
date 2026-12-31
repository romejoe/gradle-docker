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
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Files
import java.util.zip.ZipFile

class DirectBuildContextTests : AbstractPluginTest() {
    @Test
    fun `project context bypasses staging even for explicit prepare and clean`() {
        file("Dockerfile").writeText("FROM scratch\n")
        val source = file("src/keep.txt").apply { writeText("source") }
        val oldOutput = file("build/docker/keep.txt").apply { writeText("previous output") }
        buildFile.writeText(
            """
            plugins { id 'com.corevaultsolutions.docker' }
            docker {
                imageName = 'sample:local'
                contextDir = projectDir
                tags = ['rc']
            }
            afterEvaluate {
                def build = tasks.docker
                assert build.workingDir == projectDir
                assert build.commandLine == ['docker', 'build', '-t', 'sample:local',
                    '-f', file('Dockerfile').absolutePath, projectDir.absolutePath]
                assert build.taskDependencies.getDependencies(build).empty
                assert tasks.dockerTagRc.workingDir == projectDir
                assert tasks.dockerPushRc.workingDir == projectDir
                assert tasks.dockerClean.targetFiles.empty
            }
            """.trimIndent(),
        )

        val prepare = gradleRunner("dockerPrepare").build()
        assertEquals(TaskOutcome.SKIPPED, prepare.task(":dockerPrepare")?.outcome)
        assertNull(prepare.task(":dockerClean"))
        val clean = gradleRunner("dockerClean").build()
        assertEquals(TaskOutcome.SKIPPED, clean.task(":dockerClean")?.outcome)
        assertEquals("source", source.readText())
        assertEquals("previous output", oldOutput.readText())
        assertEquals("FROM scratch\n", file("Dockerfile").readText())
        assertFalse(file("build/docker/Dockerfile").exists())
    }

    @Test
    fun `Kotlin DSL resolves a subproject directory and archives its context Dockerfile`() {
        file("settings.gradle").writeText("include 'app'")
        file("app/Dockerfile").writeText("wrong file")
        file("app/image source/Dockerfile").writeText("FROM scratch\n")
        file("app/build.gradle.kts").writeText(
            """
            plugins { id("com.corevaultsolutions.docker") }
            docker {
                imageName = "sample"
                contextDir = file("image source")
            }
            afterEvaluate {
                val build = tasks.named<Exec>("docker").get()
                check(build.workingDir == file("image source"))
                check(build.commandLine.takeLast(3) == listOf(
                    "-f", file("image source/Dockerfile").absolutePath, file("image source").absolutePath
                ))
            }
            """.trimIndent(),
        )

        val result = gradleRunner(":app:dockerfileZip").build()
        assertEquals(TaskOutcome.SUCCESS, result.task(":app:dockerfileZip")?.outcome)
        ZipFile(file("app/build/distributions/app.zip")).use { zip ->
            val content = zip.getInputStream(zip.getEntry("Dockerfile")).bufferedReader().use { it.readText() }
            assertEquals("FROM scratch\n", content)
        }
        assertFalse(projectDir.resolve("app/build/docker").exists())
    }

    @Test
    fun `Buildx uses the same custom Dockerfile secrets and producers for build and push`() {
        directory("image source")
        file("other dir/Runtime file").writeText("FROM scratch\n")
        buildFile.writeText(
            """
            plugins { id 'com.corevaultsolutions.docker' }
            layout.buildDirectory = file('out dir')
            task produceInput
            docker {
                imageName = 'sample:local'
                tags = ['rc']
                contextDir = file('image source')
                dockerfile = file('other dir/Runtime file')
                dependsOn tasks.produceInput
                secrets = ['id=key,src=relative path', 'type=env,id=token,src=TOKEN']
                buildx = true
                load = true
            }
            afterEvaluate {
                def args = ['--secret', 'id=key,src=relative path', '--secret', 'type=env,id=token,src=TOKEN', '-t']
                def context = ['-f', file('other dir/Runtime file').absolutePath, file('image source').absolutePath]
                def metadata = file('out dir/docker/metadata-Rc.json').absolutePath
                def build = tasks.docker
                def push = tasks.dockerPushRc
                assert push.imageName.get() == 'sample:rc'
                assert push.imageMetadata.get().asFile.absolutePath == metadata
                assert build.commandLine == ['docker', 'buildx', 'build', '--load'] + args + ['sample:local'] + context
                assert push.commandLine == ['docker', 'buildx', 'build', '--push'] + args +
                    ['sample:rc', '--metadata-file', metadata] + context
                [build, push].each { t ->
                    assert t.workingDir == file('image source')
                    assert t.taskDependencies.getDependencies(t)*.name == ['produceInput']
                }
            }
            """.trimIndent(),
        )
        val result = gradleRunner("help").build()
        assertFalse(result.output.contains("No .dockerignore"))
        assertFalse(projectDir.resolve("out dir/docker").exists())
    }

    @ParameterizedTest
    @ValueSource(strings = ["files 'payload'\ncontextDir = projectDir", "contextDir = projectDir\ncopySpec.from('missing')"])
    fun `rejects staging rules regardless of declaration order or source existence`(rules: String) {
        file("Dockerfile").writeText("FROM scratch\n")
        buildFile.writeText(
            """
            plugins { id 'com.corevaultsolutions.docker' }
            docker {
                imageName = 'sample'
                $rules
            }
            """.trimIndent(),
        )
        val result = gradleRunner("dockerPrepare").buildAndFail()
        assertTrue(result.output.contains("contextDir cannot be combined with files or copySpec"))
        assertTrue(result.output.contains("dependsOn"))
        assertTrue(result.output.contains("COPY"))
    }

    @ParameterizedTest
    @ValueSource(strings = ["missing", "regular-file", "no-dockerfile", "custom/docker", "custom/docker/subdir"])
    fun `rejects invalid or unsafe direct contexts before cleanup`(path: String) {
        file("Dockerfile").writeText("FROM scratch\n")
        file("regular-file").writeText("not a directory")
        directory("no-dockerfile")
        val sentinel = file("custom/docker/subdir/Dockerfile").apply { writeText("FROM scratch\n") }
        file("custom/docker/Dockerfile").writeText("FROM scratch\n")
        // Unix CI can also exercise a link into the staging tree without elevated privileges.
        val posix = "posix" in projectDir.toPath().fileSystem.supportedFileAttributeViews()
        val candidate = if (path == "custom/docker/subdir" && posix) {
            Files.createSymbolicLink(projectDir.resolve("alias").toPath(), sentinel.parentFile.toPath())
            "alias"
        } else {
            path
        }
        buildFile.writeText(
            """
            plugins { id 'com.corevaultsolutions.docker' }
            layout.buildDirectory = file('custom')
            docker {
                imageName = 'sample'
                contextDir = file('$candidate')
            }
            """.trimIndent(),
        )
        val result = gradleRunner("dockerClean").buildAndFail()
        val expected = when (path) {
            "missing", "regular-file" -> "contextDir must be an existing directory"
            "no-dockerfile" -> "No Dockerfile found"
            else -> "outside the plugin's staging directory"
        }
        assertTrue(result.output.contains(expected), result.output)
        assertEquals("FROM scratch\n", sentinel.readText())
    }

    @Test
    fun `a direct push cannot overwrite a directory at the metadata path`() {
        file("Dockerfile").writeText("FROM scratch\n")
        val sentinel = file("build/docker/metadata-Rc.json/keep").apply { writeText("source") }
        buildFile.writeText(
            """
            plugins { id 'com.corevaultsolutions.docker' }
            docker {
                imageName = 'sample'
                contextDir = projectDir
                tags = ['rc']
                buildx = true
            }
            afterEvaluate { tasks.dockerPushRc.commandLine 'java', '-version' }
            """.trimIndent(),
        )
        val result = gradleRunner("dockerPushRc").buildAndFail()
        assertTrue(result.output.contains("imageMetadata"), result.output)
        assertTrue(result.output.contains("metadata-Rc.json"), result.output)
        assertTrue(result.output.contains("is not a file"), result.output)
        assertEquals("source", sentinel.readText())
    }

    @Test
    fun `ignore warning follows the selected Dockerfile at execution time on cache reuse`() {
        file("container/Runtime").writeText("FROM scratch\n")
        file(".containerignore").writeText("build/\n")
        file("Dockerfile.dockerignore").writeText("build/\n")
        buildFile.writeText(
            """
            plugins { id 'com.corevaultsolutions.docker' }
            docker {
                imageName = 'sample'
                contextDir = projectDir
                dockerfile = file('container/Runtime')
            }
            // Exercise the real task actions without requiring a container engine.
            afterEvaluate { tasks.docker.commandLine 'java', '-version' }
            """.trimIndent(),
        )
        fun runBuild() = gradleRunner("docker", "--configuration-cache", "--configuration-cache-problems=fail").build()
        val warning = "No .dockerignore found for direct Docker context"
        val first = runBuild()
        assertTrue(first.output.contains(warning), first.output)
        assertTrue(first.output.contains("Configuration cache entry stored"), first.output)
        file("container/Runtime.dockerignore").writeText("build/\n")
        val second = runBuild()
        assertTrue(second.output.contains("Configuration cache entry reused"), second.output)
        assertFalse(second.output.contains(warning), second.output)
        file("container/Runtime.dockerignore").delete()
        file(".dockerignore").writeText("build/\n")
        assertFalse(runBuild().output.contains(warning))
    }
}
