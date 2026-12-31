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

import groovy.json.JsonSlurper
import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import java.io.File
import kotlin.system.exitProcess

/** A real child process that records its working directory and the argument boundaries it received. */
object RecordingCli {
    @JvmStatic
    fun main(args: Array<String>) {
        val log = File(args[0])
        val command = args.drop(1)
        log.appendText((listOf(File("").absolutePath) + command).joinToString("\t") + "\n")
        System.getenv("GRADLE_DOCKER_RECORD_MARKER")?.let { println("marker=$it") }
        if (command.last() == "offline") {
            System.err.println("Cannot connect to Podman")
            exitProcess(125)
        }
        when (command[1]) {
            "inspect", "container" -> {
                System.err.println("diagnostic on stderr")
                when (command[command.indexOf("inspect") + 1]) {
                    "--format={{.State.Running}}" -> println("true")
                    "--format={{.HostConfig.NetworkMode}}" -> println("bridge")
                    "--format" -> {
                        println("registry.invalid/other@sha256:" + "f".repeat(64))
                        println("registry.invalid/app@sha256:" + "a".repeat(64))
                    }
                    else -> exitProcess(3)
                }
            }
            "buildx" -> {
                val index = command.indexOf("--metadata-file")
                if (index >= 0) {
                    val output = File(command[index + 1])
                    val digest = "sha256:" + "c".repeat(64)
                    val tags = command.indices.filter { command[it] == "-t" }.map { command[it + 1] }
                    val record = """
                        {"containerimage.digest":"$digest","image.name":"${tags.joinToString(",")}",
                         "buildx.build.ref":"test/builder/recorded","containerimage.descriptor":{"digest":"$digest"},
                         "buildx.build.provenance":{"labels":["a", "b"],"value":true}}
                    """.trimIndent()
                    when {
                        tags.any { it.endsWith(":missing") } -> Unit
                        tags.any { it.endsWith(":invalid") } -> output.writeText("""{"containerimage.digest":"bad"}""")
                        tags.any { it.endsWith(":fail") } -> {
                            output.writeText(record)
                            exitProcess(18)
                        }
                        else -> output.writeText(record)
                    }
                }
            }
            "build" -> {
                if ("--help" in command) println("--sbom --sbom-output")
                val index = command.indexOf("--sbom-output")
                if (index >= 0) {
                    check(File(".").list()!!.none { it.startsWith("sbom-") })
                    val report = File(command[index + 1])
                    val platform = command.getOrNull(command.indexOf("--platform") + 1)
                    report.writeText("""{"bomFormat":"CycloneDX","platform":"$platform"}""")
                }
            }
            "manifest", "push" -> {
                if (command[2] == "inspect") {
                    val amd64 = """{"platform":{"os":"linux","architecture":"amd64"}}"""
                    val arm64 = """{"platform":{"os":"linux","architecture":"arm64","variant":"v8"}}"""
                    val entries = if (System.getenv("GRADLE_DOCKER_INCOMPLETE") == "true") amd64 else "$arm64,$amd64"
                    println("""{"manifests":[$entries]}""")
                }
                val flag = command.indexOf("--digestfile")
                if (flag >= 0) {
                    val digest = File(command[flag + 1])
                    check(digest.isAbsolute && digest.isFile && digest.length() == 0L)
                    when (command.last().substringAfterLast(':')) {
                        "empty" -> Unit
                        "malformed" -> digest.writeText("sha256:1234")
                        else -> digest.writeText("sha256:" + "b".repeat(64) + "\n")
                    }
                }
                if (command.last().endsWith(":fail")) exitProcess(18)
            }
        }
    }
}

class EngineExecutionTests : AbstractPluginTest() {
    private val trace: File get() = file("commands.log")

    private fun recorder(name: String): File {
        val windows = File.separatorChar == '\\'
        val launcher = file("test tools/$name" + if (windows) ".cmd" else "")
        val java = File(System.getProperty("java.home"), if (windows) "bin/java.exe" else "bin/java")
        val cli = RecordingCli::class.java
        val classpath = listOf(cli, Unit::class.java).joinToString(File.pathSeparator) {
            File(it.protectionDomain.codeSource.location.toURI()).absolutePath
        }
        val invoke = """ "$java" -cp "$classpath" ${cli.name} "${trace.absolutePath}" $name""".trim()
        launcher.writeText(if (windows) "@echo off\r\n$invoke %*\r\n" else "#!/bin/sh\nexec $invoke \"\$@\"\n")
        if (!windows) check(launcher.setExecutable(true))
        return launcher
    }

    private fun calls(directory: File = projectDir): List<List<String>> =
        trace.readLines().map { line ->
            val parts = line.split('\t')
            assertEquals(directory.canonicalFile, File(parts.first()).canonicalFile)
            parts.drop(1)
        }

    @ParameterizedTest
    @CsvSource("staged,build.gradle", "staged,build.gradle.kts", "direct,build.gradle", "direct,build.gradle.kts")
    fun `migration guide builds and tags the Java archive with both engines`(mode: String, script: String) {
        val guide = checkNotNull(javaClass.getResource("/MIGRATION.md")).readText().replace("\r\n", "\n")
        val example = guide.substringAfter("// $script ($mode)\n", "")
        val direct = mode == "direct"
        file("settings.gradle").writeText("rootProject.name = 'app'")
        file("src/main/resources/message.txt").writeText("example")
        file(script).writeText(example.substringBefore("```"))
        val dockerfile = example.substringAfter("```dockerfile\n", "").substringBefore("```")
        file("Dockerfile").writeText(dockerfile)
        if (direct) file(".dockerignore").writeText(example.substringAfter("```text\n", "").substringBefore("```"))

        for (engine in listOf("docker", "podman")) {
            val result = gradleRunner("dockerTagRc", "--offline", "-PcontainerEngine=${recorder(engine)}").build()
            assertEquals(TaskOutcome.SUCCESS, result.task(":dockerTagRc")?.outcome)
            if (direct) assertNull(result.task(":dockerPrepare"))
            val context = if (direct) projectDir else file("build/docker")
            val source = dockerfile.substringAfter("COPY ").substringBefore(' ')
            assertTrue(context.resolve(source).isFile, "Missing $source in $context")
            val (build, tag) = calls(context).takeLast(2)
            assertEquals(listOf(engine, "build"), build.take(2))
            assertEquals(if (direct) projectDir.absolutePath else ".", build.last())
            assertEquals(listOf(engine, "tag", "localhost/example/app:local", "localhost/example/app:rc"), tag)
        }
    }

    @Test
    fun `classic Docker push uses the selected engine for every step including digest inspection on cache reuse`() {
        val engine = recorder("docker")
        file("Dockerfile").writeText("FROM scratch\n")
        buildFile.writeText(
            """
            plugins { id 'com.corevaultsolutions.docker' }
            docker {
                imageName = 'registry.invalid/app:local'
                tags = ['rc']
                buildArgs = [MESSAGE: 'two words']
            }
            """.trimIndent(),
        )
        val expected = listOf(
            listOf("docker", "build", "--build-arg", "MESSAGE=two words", "-t", "registry.invalid/app:local", "."),
            listOf("docker", "tag", "registry.invalid/app:local", "registry.invalid/app:rc"),
            listOf("docker", "push", "registry.invalid/app:rc"),
            listOf("docker", "inspect", "--format", "{{range .RepoDigests}}{{println .}}{{end}}", "registry.invalid/app:rc"),
        )
        repeat(2) { attempt ->
            val result = gradleRunner(
                "dockerPushRc", "-PcontainerEngine=$engine", "--configuration-cache", "--configuration-cache-problems=fail",
            ).build()
            assertEquals(TaskOutcome.SUCCESS, result.task(":dockerPushRc")?.outcome)
            if (attempt == 1) assertTrue(result.output.contains("Configuration cache entry reused"), result.output)
            assertEquals(expected, calls(file("build/docker")).takeLast(4))
            val metadata = JsonSlurper().parse(file("build/docker/metadata-Rc.json")) as Map<*, *>
            assertEquals("sha256:" + "a".repeat(64), metadata["containerimage.digest"])
            assertEquals("registry.invalid/app:rc", metadata["image.name"])
        }
        assertEquals(expected + expected, calls(file("build/docker")))
    }

    @Test
    fun `Podman writes one digest per tag and never inspects local image state`() {
        val engine = recorder("podman")
        val context = directory("image source")
        val source = file("image source/Containerfile").apply { writeText("FROM scratch\n") }
        buildFile.writeText(
            """
            plugins { id 'com.corevaultsolutions.docker' }
            version = 'rc'
            layout.buildDirectory = file('output dir')
            docker {
                imageName = 'registry.invalid/app:local'
                contextDir = file('image source')
                tag 'mirror', 'registry.invalid/mirror:dev'
            }
            """.trimIndent(),
        )
        val tags = mapOf("Rc" to "registry.invalid/app:rc", "Mirror" to "registry.invalid/mirror:dev")
        repeat(2) { attempt ->
            val result = gradleRunner(
                "dockerPush", "-PcontainerEngine=$engine", "--configuration-cache", "--configuration-cache-problems=fail",
            ).build()
            if (attempt == 1) assertTrue(result.output.contains("Configuration cache entry reused"), result.output)
            val commands = calls(context).drop(attempt * 5)
            assertEquals(5, commands.size)
            assertEquals(
                listOf("podman", "build", "-t", "registry.invalid/app:local", "-f", source.absolutePath, context.absolutePath),
                commands.first(),
            )
            for ((tag, target) in tags) {
                val digest = projectDir.resolve("output dir/tmp/dockerPush$tag/podman.digest")
                assertTrue(listOf("podman", "tag", "registry.invalid/app:local", target) in commands)
                assertTrue(listOf("podman", "push", "--digestfile", digest.absolutePath, target) in commands)
                assertFalse(digest.exists())
                val metadata = JsonSlurper().parse(file("output dir/docker/metadata-$tag.json")) as Map<*, *>
                assertEquals("sha256:" + "b".repeat(64), metadata["containerimage.digest"])
                assertEquals(target, metadata["image.name"])
            }
            assertEquals(listOf("Containerfile"), context.list()!!.toList())
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["empty", "malformed", "fail"])
    fun `Podman push errors leave no digest or new metadata`(tag: String) {
        val engine = recorder("podman")
        file("Containerfile").writeText("FROM scratch\n")
        buildFile.writeText(
            """
            plugins { id 'com.corevaultsolutions.docker' }
            version = '$tag'
            docker { imageName = 'registry.invalid/app:dev' }
            """.trimIndent(),
        )
        val result = gradleRunner("dockerPush", "-PcontainerEngine=$engine").buildAndFail()
        val expected = if (tag == "fail") "exit value 18" else "valid SHA-256 digest"
        assertTrue(result.output.contains(expected), result.output)
        assertEquals("FROM scratch\n", file("build/docker/Dockerfile").readText())
        val suffix = tag.replaceFirstChar { it.uppercase() }
        assertFalse(projectDir.resolve("build/tmp/dockerPush$suffix/podman.digest").exists())
        assertFalse(projectDir.resolve("build/docker/metadata-$suffix.json").exists())
        val commands = calls(file("build/docker"))
        assertEquals(listOf("build", "tag", "push"), commands.map { it[1] })
        assertEquals(listOf("-f", "Dockerfile", "."), commands.first().takeLast(3))
    }

    @ParameterizedTest
    @ValueSource(strings = ["dockerRunStatus", "dockerNetworkModeStatus", "dockerStop", "dockerRemoveContainer"])
    fun `Podman connection errors are reported by inspection and cleanup tasks`(name: String) {
        val engine = recorder("podman")
        buildFile.writeText("plugins { id 'com.corevaultsolutions.docker-run' }\ndockerRun { name = 'offline' }")
        val result = gradleRunner(name, "-PcontainerEngine=$engine").buildAndFail()
        assertTrue(result.output.contains("Cannot connect to Podman"), result.output)
        assertFalse(result.output.contains("is STOPPED."))
    }

    @Test
    fun `switching engines with the configuration cache updates both direct builds and Run`() {
        val docker = recorder("docker")
        val podman = recorder("podman")
        file("gradle.properties").writeText("containerEngine=${docker.invariantSeparatorsPath}\n")
        val dockerfile = file("Dockerfile").apply { writeText("FROM scratch\n") }
        file(".containerignore").writeText("**\n")
        buildFile.writeText(
            """
            plugins {
                id 'com.corevaultsolutions.docker'
                id 'com.corevaultsolutions.docker-run'
            }
            docker {
                imageName = 'app:dev'
                contextDir = projectDir
            }
            dockerRun { name = 'app' }
            tasks.named('dockerRunStatus') { dependsOn 'docker' }
            """.trimIndent(),
        )
        fun status(vararg options: String) = gradleRunner(
            "dockerRunStatus", "--configuration-cache", "--configuration-cache-problems=fail", *options,
        ).build()
        assertTrue(status().output.contains("No .dockerignore"))
        val switched = status("-PcontainerEngine=$podman")
        assertFalse(switched.output.contains("No .dockerignore"))
        assertTrue(switched.output.contains("Podman container 'app' is RUNNING."), switched.output)
        val expected = listOf("docker", "podman").flatMap { engine ->
            listOf(
                listOf(engine, "build", "-t", "app:dev", "-f", dockerfile.absolutePath, projectDir.absolutePath),
                listOf(engine) + (if (engine == "podman") listOf("container") else emptyList()) +
                    listOf("inspect", "--format={{.State.Running}}", "app"),
            )
        }
        assertEquals(expected, calls())
    }

    @Test
    fun `standalone Run uses the selected CLI for run finalizer network stop and removal`() {
        val engine = recorder("podman")
        val host = directory("local volume")
        buildFile.writeText(
            """
            plugins { id 'com.corevaultsolutions.docker-run' }
            dockerRun {
                name = 'fixture'
                image = 'sample:local'
                network = 'bridge'
                ports '8080:80'
                volumes 'local volume': '/data'
                env 'MESSAGE': 'two words'
                arguments '--read-only'
                command 'echo', 'hello world'
            }
            """.trimIndent(),
        )
        fun runTask(name: String) = gradleRunner(
            name, "-PcontainerEngine=$engine", "--configuration-cache", "--configuration-cache-problems=fail",
        ).build()
        val result = runTask("dockerRun")
        assertTrue(result.output.contains("Podman container 'fixture' is RUNNING."), result.output)
        val network = runTask("dockerNetworkModeStatus")
        assertTrue(network.output.contains("'bridge' network mode"), network.output)
        runTask("dockerStop")
        runTask("dockerRemoveContainer")
        val actual = calls()
        assertEquals(5, actual.size)
        assertEquals(
            listOf(
                listOf(
                    "podman", "run", "-d", "--network", "bridge", "-p", "8080:80", "-v", "$host:/data",
                    "-e", "MESSAGE=two words", "--name", "fixture", "--read-only", "sample:local", "echo", "hello world",
                ),
                listOf("podman", "container", "inspect", "--format={{.State.Running}}", "fixture"),
                listOf("podman", "container", "inspect", "--format={{.HostConfig.NetworkMode}}", "fixture"),
                listOf("podman", "stop", "--ignore", "fixture"),
                listOf("podman", "rm", "--ignore", "fixture"),
            ),
            actual,
        )
    }

    @Test
    fun `standalone Compose honors gradle properties and works with a hand-written file`() {
        val engine = recorder("podman")
        file("gradle.properties").writeText("containerEngine=${engine.invariantSeparatorsPath}\n")
        val compose = file("stack folder/stack.yml").apply { writeText("services: {}\n") }
        buildFile.writeText(
            """
            plugins { id 'com.corevaultsolutions.docker-compose' }
            dockerCompose { dockerComposeFile 'stack folder/stack.yml' }
            """.trimIndent(),
        )
        for (name in listOf("dockerComposeUp", "dockerComposeDown")) {
            val result = gradleRunner(name, "--configuration-cache", "--configuration-cache-problems=fail").build()
            assertNull(result.task(":generateDockerCompose"))
        }
        assertEquals(
            listOf(
                listOf("podman", "compose", "-f", compose.absolutePath, "up", "-d"),
                listOf("podman", "compose", "-f", compose.absolutePath, "down"),
            ),
            calls(),
        )
        assertEquals("services: {}\n", compose.readText())
    }

    @Test
    fun `direct Buildx push preserves Exec options arguments and execution result`() {
        val engine = recorder("docker")
        val dir = directory("image source")
        val dockerfile = file("image source/Dockerfile").apply { writeText("FROM scratch\n") }
        file("image source/.dockerignore").writeText("ignored\n")
        buildFile.writeText(
            """
            plugins { id 'com.corevaultsolutions.docker' }
            docker {
                imageName = 'registry.invalid/app:dev'
                contextDir = file('image source')
                tags = ['rc']
                buildx = true
                load = true
            }
            tasks.withType(Exec).configureEach { t ->
                t.environment 'GRADLE_DOCKER_RECORD_MARKER', 'custom'
                t.argumentProviders.add({ ['--progress=plain'] } as CommandLineArgumentProvider)
                t.doLast { completed -> assert completed.executionResult.get().exitValue == 0 }
            }
            """.trimIndent(),
        )
        val result = gradleRunner("dockerPushRc", "-PcontainerEngine=$engine").build()
        val metadata = file("build/docker/metadata-Rc.json")
        assertTrue(result.output.contains("marker=custom"), result.output)
        assertEquals(
            listOf(
                "docker", "buildx", "build", "--push", "-t", "registry.invalid/app:rc",
                "--metadata-file", metadata.absolutePath, "-f", dockerfile.absolutePath, dir.absolutePath, "--progress=plain",
            ),
            calls(dir).single(),
        )
        assertEquals("sha256:" + "c".repeat(64), (JsonSlurper().parse(metadata) as Map<*, *>)["containerimage.digest"])
    }

    @Test
    fun `a failing push never runs inspection or publishes metadata`() {
        val engine = recorder("docker")
        file("Dockerfile").writeText("FROM scratch\n")
        buildFile.writeText(
            """
            plugins { id 'com.corevaultsolutions.docker' }
            docker {
                imageName = 'registry.invalid/app:local'
                tags = ['fail']
            }
            """.trimIndent(),
        )
        val result = gradleRunner("dockerPushFail", "-PcontainerEngine=$engine").buildAndFail()
        assertEquals(TaskOutcome.FAILED, result.task(":dockerPushFail")?.outcome)
        assertTrue(result.output.contains("exit value 18"), result.output)
        assertEquals(listOf("build", "tag", "push"), calls(file("build/docker")).map { it[1] })
        assertFalse(file("build/docker/metadata-Fail.json").exists())
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `aggregate Buildx pushes build once and preserve per-tag metadata on cache reuse`(direct: Boolean) {
        val engine = recorder("docker")
        val context = if (direct) directory("image source") else projectDir
        val working = if (direct) context else file("out dir/docker")
        file("Dockerfile", context).writeText("FROM scratch\n")
        val inputs = if (direct) "contextDir = file('image source')" else ""
        buildFile.writeText(
            """
            plugins { id 'com.corevaultsolutions.docker' }
            layout.buildDirectory = file('out dir')
            task produceInput { doLast { println 'producer ran' } }
            docker {
                imageName = 'registry.invalid/app:local'
                dependsOn tasks.produceInput
                $inputs
                tags = ['rc']
                tag 'mirror', 'registry.invalid/other:preview'
                buildx = true
                load = true
                platform = ['linux/amd64', 'linux/arm64']
                builder = 'my-builder'
                sbom = true
                provenance 'max'
                buildArgs = [MESSAGE: 'two words']
            }
            """.trimIndent(),
        )
        val targets = linkedMapOf(
            "Mirror" to "registry.invalid/other:preview",
            "Rc" to "registry.invalid/app:rc",
            "Unspecified" to "registry.invalid/app:unspecified",
        )
        val task = if (direct) "dockerPush" else "dockerTagsPush"
        val metadata = file("out dir/docker/metadata-Mirror.json")
        val expected = listOf(
            "docker", "buildx", "build", "--platform", "linux/amd64,linux/arm64", "--push", "--builder", "my-builder",
            "--attest", "type=sbom", "--attest", "type=provenance,mode=max", "--build-arg", "MESSAGE=two words",
        ) + targets.values.flatMap { listOf("-t", it) } +
            listOf("--metadata-file", if (direct) metadata.absolutePath else metadata.name) +
            if (direct) listOf("-f", context.resolve("Dockerfile").absolutePath, context.absolutePath) else listOf(".")
        repeat(2) { attempt ->
            val result = gradleRunner(
                task, "-PcontainerEngine=$engine", "--configuration-cache", "--configuration-cache-problems=fail",
            ).build()
            assertTrue(result.output.contains("producer ran"), result.output)
            assertTrue(result.output.contains("Pushing 'registry.invalid/app:unspecified'"), result.output)
            if (attempt == 1) assertTrue(result.output.contains("Configuration cache entry reused"), result.output)
            assertEquals(List(attempt + 1) { expected }, calls(working))
            assertNull(result.task(":docker"))
            if (direct) {
                assertNull(result.task(":dockerPrepare"))
                assertEquals(listOf("Dockerfile"), context.list()!!.toList())
            }
            for ((suffix, image) in targets) {
                val record = JsonSlurper().parse(file("out dir/docker/metadata-$suffix.json")) as Map<*, *>
                assertEquals(image, record["image.name"])
                val digest = "sha256:" + "c".repeat(64)
                assertEquals(digest, record["containerimage.digest"])
                assertEquals("test/builder/recorded", record["buildx.build.ref"])
                assertEquals(mapOf("digest" to digest), record["containerimage.descriptor"])
                assertEquals(mapOf("labels" to listOf("a", "b"), "value" to true), record["buildx.build.provenance"])
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["excluded", "disabled", "condition", "custom", "explicit", "hook"])
    fun `Buildx respects excluded or customized per-tag tasks`(case: String) {
        val engine = recorder("docker")
        file("Dockerfile").writeText("FROM scratch\n")
        val customize = when (case) {
            "disabled" -> "enabled = false"
            "condition" -> "onlyIf { false }"
            "custom" -> "environment 'GRADLE_DOCKER_RECORD_MARKER', 'special'"
            else -> ""
        }
        val hook = if (case == "hook") {
            "tasks.withType(Exec).configureEach { doFirst { t -> println 'Before ' + t.name } }"
        } else ""
        buildFile.writeText(
            """
            plugins { id 'com.corevaultsolutions.docker' }
            version = 'dev'
            docker { imageName = 'repo:local'; tags = ['rc']; buildx = true }
            afterEvaluate { tasks.named('dockerPushRc') { $customize } }
            $hook
            """.trimIndent(),
        )
        val arguments = when (case) {
            "excluded" -> arrayOf("-x", "dockerPushRc")
            "explicit" -> arrayOf("dockerPushRc")
            else -> emptyArray()
        }
        val result = gradleRunner("dockerPush", "-PcontainerEngine=$engine", *arguments).build()
        val expected = if (case in listOf("custom", "explicit", "hook")) listOf("repo:dev", "repo:rc") else listOf("repo:dev")
        if (case == "custom") assertTrue(result.output.contains("marker=special"), result.output)
        if (case == "hook") assertTrue(result.output.contains("Before dockerPushRc"), result.output)
        val tags = calls(file("build/docker")).map { command ->
            assertEquals(1, command.count { it == "-t" })
            command[command.indexOf("-t") + 1]
        }
        assertEquals(expected, tags.sorted())
    }

    @ParameterizedTest
    @ValueSource(strings = ["fail", "missing", "invalid"])
    fun `an incomplete Buildx push cannot leave stale or partial per-tag outputs`(tag: String) {
        val engine = recorder("docker")
        file("Dockerfile").writeText("FROM scratch\n")
        buildFile.writeText(
            """
            plugins { id 'com.corevaultsolutions.docker' }
            version = 'dev'
            docker { imageName = 'repo:local'; contextDir = projectDir; tags = ['$tag']; buildx = true }
            """.trimIndent(),
        )
        val files = listOf("Dev", tag.replaceFirstChar { it.uppercase() }).map { file("build/docker/metadata-$it.json") }
        files.forEach { it.writeText("""{"containerimage.digest":"sha256:${"a".repeat(64)}"}""") }
        gradleRunner("dockerPush", "-PcontainerEngine=$engine").buildAndFail()
        assertEquals(1, calls().size)
        files.forEach { assertFalse(it.exists(), it.path) }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `Podman checks a fresh manifest before tagging and cleans it up on failure`(incomplete: Boolean) {
        val engine = recorder("podman")
        file("Containerfile").writeText("FROM scratch\n")
        buildFile.writeText(
            """
            plugins { id 'com.corevaultsolutions.docker' }
            version = 'rc'
            docker {
                imageName = 'registry.invalid/app:dev'
                platform = ['linux/amd64', 'linux/arm64']
            }
            tasks.named('docker') { environment 'GRADLE_DOCKER_INCOMPLETE', '$incomplete' }
            """.trimIndent(),
        )
        val runner = gradleRunner(
            "dockerPushRc", "-PcontainerEngine=$engine", "--configuration-cache", "--configuration-cache-problems=fail",
        )
        val result = if (incomplete) runner.buildAndFail() else runner.build()
        val commands = calls(file("build/docker"))
        val temporary = commands.first().last()
        assertTrue(temporary.startsWith("localhost/gradle-docker-"))
        val common = listOf(
            listOf("podman", "manifest", "create", temporary),
            listOf("podman", "build", "--platform", "linux/amd64,linux/arm64", "--manifest", temporary, "-f", "Dockerfile", "."),
            listOf("podman", "manifest", "inspect", temporary),
        )
        val remove = listOf("podman", "manifest", "rm", temporary)
        val metadata = file("build/docker/metadata-Rc.json")
        if (incomplete) {
            assertEquals(common + listOf(remove), commands)
            assertTrue(result.output.contains("noCache = true"), result.output)
            assertFalse(metadata.exists())
            return
        }
        val source = "registry.invalid/app:dev"
        val target = "registry.invalid/app:rc"
        val digestFile = file("build/tmp/dockerPushRc/podman.digest")
        assertEquals(
            common + listOf(
                listOf("podman", "tag", temporary, source),
                remove,
                listOf("podman", "tag", source, target),
                listOf("podman", "manifest", "push", "--all", "--digestfile", digestFile.absolutePath, target, "docker://$target"),
            ),
            commands,
        )
        assertEquals("sha256:" + "b".repeat(64), (JsonSlurper().parse(metadata) as Map<*, *>)["containerimage.digest"])
        assertFalse(digestFile.exists())
        val next = runner.build()
        assertTrue(next.output.contains("Configuration cache entry reused"), next.output)
        assertFalse(calls(file("build/docker")).drop(commands.size).any { temporary in it })
    }

    @Test
    fun `separate native Podman scans keep reports out of subsequent staged builds`() {
        val engine = recorder("podman")
        file("Dockerfile").writeText("FROM scratch\nCOPY . /context\n")
        buildFileKts.writeText(
            """
            plugins { id("com.corevaultsolutions.docker") }
            layout.buildDirectory.set(file("out dir"))
            docker {
                imageName = "localhost/demo:dev"
                platform = setOf("linux/amd64", "linux/arm/v7")
                sbom = true
            }
            """.trimIndent(),
        )
        val result = gradleRunner("docker", "-PcontainerEngine=$engine", "--configuration-cache").buildAndFail()
        val output = file("out dir/docker")
        val commands = calls(output)
        val scans = commands.filter { "--sbom-output" in it }
        assertEquals(2, scans.size)
        for (scan in scans) {
            assertEquals("syft", scan[scan.indexOf("--sbom") + 1])
            val path = File(scan[scan.indexOf("--sbom-output") + 1])
            assertTrue(path.isAbsolute && path.parentFile != output && !path.exists())
        }
        assertTrue(result.output.contains("expected [linux/amd64, linux/arm/v7]"), result.output)
        assertTrue(output.list()!!.none { it.startsWith("sbom-") })
        assertEquals("rm", commands.last()[2])
    }
}
