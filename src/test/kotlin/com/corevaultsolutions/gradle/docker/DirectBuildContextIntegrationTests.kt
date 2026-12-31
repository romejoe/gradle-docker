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
import org.junit.jupiter.api.Test

class DirectBuildContextIntegrationTests : AbstractDockerTest() {
    @Test
    fun `the Java example includes only the generated jar in a project context`() {
        val id = image()
        file("settings.gradle").writeText("rootProject.name = 'app'")
        file("src/main/resources/payload").writeText(testId)
        file(".env").writeText("fixture")
        file("build/docker/metadata-Rc.json").writeText("{}")
        file("build/libs/extra.jar").writeText("excluded")
        file("containers/Runtime.Dockerfile.dockerignore").writeText("**\n!build/libs/app-1.2.3.jar\n")
        file("containers/Runtime.Dockerfile").writeText("FROM $alpine\nCOPY . /context/\n")
        buildFile.writeText(
            """
            plugins {
                id 'java'
                id 'com.corevaultsolutions.docker'
            }
            version = '1.2.3'
            docker {
                imageName = '$id'
                contextDir = projectDir
                dockerfile = file('containers/Runtime.Dockerfile')
                dependsOn tasks.jar
            }
            """.trimIndent(),
        )
        val result = gradleRunner("docker").build()
        assertEquals(TaskOutcome.SUCCESS, result.task(":jar")?.outcome)
        assertNull(result.task(":dockerPrepare"))
        assertNull(result.task(":dockerClean"))
        assertEquals("/context/build/libs/app-1.2.3.jar", docker("run", "--rm", id, "find", "/context", "-type", "f"))
        assertEquals("{}", file("build/docker/metadata-Rc.json").readText())
    }

    @Test
    fun `a direct build uses the selected ignore file and keeps the source tree intact`() {
        val local = image("$testId:local")
        val tagged = image("$testId:rc")
        val inputs = mapOf(
            "payload" to testId,
            "fixture.key" to "fixture",
            "build/docker/previous.json" to "previous metadata",
            "Dockerfile" to "wrong Dockerfile",
            ".dockerignore" to "payload\n",
            "containers/App file.dockerignore" to "fixture.key\n.gradle\nbuild/docker\n",
            "containers/App file" to """
                FROM $alpine
                RUN --mount=type=secret,id=sample,required=true grep -qx fixture /run/secrets/sample
                COPY . /context/
            """.trimIndent(),
        )
        inputs.forEach { (path, text) -> file(path).writeText(text) }
        buildFile.writeText(
            """
            plugins { id 'com.corevaultsolutions.docker' }
            docker {
                imageName = '$local'
                tags = ['rc']
                contextDir = projectDir
                dockerfile = file('containers/App file')
                secrets = ['id=sample,src=fixture.key']
            }
            """.trimIndent(),
        )
        val result = gradleRunner("dockerTagRc").build()
        assertEquals(TaskOutcome.SUCCESS, result.task(":docker")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, result.task(":dockerTagRc")?.outcome)
        assertNull(result.task(":dockerPrepare"))
        assertNull(result.task(":dockerClean"))
        assertFalse(result.output.contains("No .dockerignore"))
        val verify = "test ! -e /context/fixture.key && test ! -e /context/build/docker/previous.json && cat /context/payload"
        assertEquals(testId, docker("run", "--rm", tagged, "sh", "-c", verify))

        gradleRunner("dockerClean", "dockerPrepare").build()
        inputs.forEach { (path, text) -> assertEquals(text, file(path).readText(), path) }
        assertFalse(file("build/docker/Dockerfile").exists())
    }
}
