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
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.zip.ZipFile
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.xpath.XPathFactory

class DockerPublicationTests : AbstractPluginTest() {
    @Test
    fun `a Java project exposes its JAR by default and its ZIP through the docker configuration`() {
        file("settings.gradle").writeText("rootProject.name = 'consumer'\ninclude 'producer'")
        file("producer/Dockerfile").writeText("FROM scratch\n")
        file("producer/build.gradle").writeText(
            """
            plugins {
                id 'com.corevaultsolutions.docker'
                id 'java-library'
                id 'com.corevaultsolutions.docker-compose'
            }
            version = '1.0'
            docker { imageName = 'org/producer' }
            """.trimIndent(),
        )
        buildFile.writeText(
            """
            plugins { id 'java' }
            configurations { dockerFiles }
            dependencies {
                implementation project(':producer')
                dockerFiles project(path: ':producer', configuration: 'docker')
            }
            tasks.register('collect', Copy) {
                from(configurations.runtimeClasspath) { into 'libraries' }
                from(configurations.dockerFiles) { into 'images' }
                into layout.buildDirectory.dir('collected')
            }
            """.trimIndent(),
        )

        gradleRunner("collect", "--offline").build()
        assertEquals(listOf("producer-1.0.jar"), file("build/collected/libraries").list()?.toList())
        assertEquals(listOf("producer-1.0.zip"), file("build/collected/images").list()?.toList())
    }

    @Test
    fun `publishes only the selected build file with runtime dependencies and exclusions`() {
        file("settings.gradle").writeText("rootProject.name = 'app'\ninclude 'lib'")
        file("lib/build.gradle").writeText(
            """
            plugins { id 'java-library'; id 'maven-publish' }
            group = 'org.example'
            version = '2.0'
            publishing.publications.create('library', MavenPublication) { from components.java }
            """.trimIndent(),
        )
        file("image/Containerfile").writeText("FROM scratch\n")
        file("extra.txt").writeText("not part of the publication")
        buildFile.writeText(
            """
            plugins {
                id 'java'
                id 'com.corevaultsolutions.docker-compose'
                id 'com.corevaultsolutions.docker'
                id 'maven-publish'
            }
            group = 'org.example'
            version = '1.0'
            docker {
                imageName = 'org/app'
                contextDir = file('image')
            }
            configurations {
                imageBase
                docker.extendsFrom(imageBase)
            }
            artifacts { docker file('extra.txt') }
            dependencies {
                docker project(':lib')
                imageBase('org.example:server:3.0') { exclude group: 'org.example', module: 'other' }
            }
            publishing {
                publications {
                    image(MavenPublication) {
                        from components.docker
                        artifactId = 'app-docker'
                    }
                }
                repositories { maven { url = layout.buildDirectory.dir('repo') } }
            }
            """.trimIndent(),
        )

        // Use the daemon's module access to serialize Maven repository URIs and module metadata.
        val runner = gradleRunner(
            ":publish", "-PcontainerEngine=podman", "--offline", "--configuration-cache", "--configuration-cache-problems=fail",
        ).withDebug(false)
        assertEquals(TaskOutcome.SUCCESS, runner.build().task(":dockerfileZip")?.outcome)
        val second = runner.build()
        assertTrue(second.output.contains("Configuration cache entry reused"), second.output)

        val path = "build/repo/org/example/app-docker/1.0/app-docker-1.0"
        ZipFile(file("$path.zip")).use { zip ->
            assertEquals(1, zip.size())
            val contents = zip.getInputStream(zip.getEntry("Containerfile")).bufferedReader().use { it.readText() }
            assertEquals("FROM scratch\n", contents)
        }

        val document = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file("$path.pom"))
        val xpath = XPathFactory.newInstance().newXPath()
        fun pom(path: String) = xpath.evaluate("/project/$path", document)
        assertEquals("zip", pom("packaging"))
        val deps = "dependencies/dependency"
        assertEquals(2, document.getElementsByTagName("dependency").length)
        val expected = mapOf("lib" to "2.0", "server" to "3.0")
        expected.forEach { (name, version) ->
            val dependency = "$deps[groupId='org.example' and artifactId='$name']"
            assertEquals(version, pom("$dependency/version"))
            assertEquals("runtime", pom("$dependency/scope"))
        }
        assertEquals("other", pom("$deps[artifactId='server']/exclusions/exclusion/artifactId"))

        val module = JsonSlurper().parse(file("$path.module")) as Map<*, *>
        val variant = (module["variants"] as List<*>).single() as Map<*, *>
        assertEquals(mapOf("org.gradle.usage" to "java-runtime"), variant["attributes"])
        val artifact = (variant["files"] as List<*>).single() as Map<*, *>
        assertEquals("app-docker-1.0.zip", artifact["name"])
        val dependencies = (variant["dependencies"] as List<*>).map { it as Map<*, *> }
        assertEquals(expected, dependencies.associate {
            assertEquals("org.example", it["group"])
            it["module"] to (it["version"] as Map<*, *>)["requires"]
        })
        val excludes = dependencies.single { it["module"] == "server" }["excludes"]
        assertEquals(listOf(mapOf("group" to "org.example", "module" to "other")), excludes)
    }

    @Test
    fun `Kotlin publications resolve transitively in Compose via Gradle metadata and Maven POMs`() {
        file("settings.gradle.kts").writeText("rootProject.name = \"app\"\ninclude(\"base\")")
        fun producer(version: String) = """
            plugins {
                id("com.corevaultsolutions.docker")
                `maven-publish`
            }
            group = "org.example"
            version = "$version"
            docker { imageName = "org/" + project.name }
            publishing {
                publications.create<MavenPublication>("image") { from(components["docker"]) }
                repositories { maven { url = uri(rootProject.file("repo")) } }
            }
        """.trimIndent()
        file("base/build.gradle.kts").writeText(producer("2.0"))
        buildFileKts.writeText(producer("1.2.3") + "\ndependencies { \"docker\"(project(\":base\")) }")
        file("base/Dockerfile").writeText("FROM scratch\n")
        file("Dockerfile").writeText("FROM org/base:2.0\n")
        gradleRunner("publish", "--offline").build()

        file("consumer/settings.gradle").writeText("rootProject.name = 'consumer'")
        file("consumer/docker-compose.yml.template").writeText("{{org.example:app}} / {{org.example:base}}")
        for (source in listOf("gradleMetadata()", "mavenPom(); ignoreGradleMetadataRedirection()")) {
            file("consumer/build.gradle").writeText(
                """
                plugins { id 'com.corevaultsolutions.docker-compose' }
                repositories { maven { url = uri('../repo'); metadataSources { $source } } }
                dependencies { docker 'org.example:app:1.2.3' }
                """.trimIndent(),
            )
            gradleRunner("generateDockerCompose", "--offline", "--rerun-tasks").withProjectDir(directory("consumer")).build()
            assertEquals("1.2.3 / 2.0", file("consumer/docker-compose.yml").readText().trim(), source)
        }
    }
}
