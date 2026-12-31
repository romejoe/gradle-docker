/*
 * (c) Copyright 2025-2026 CoreVault Solutions.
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

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ConfigurationCacheTests : AbstractPluginTest() {

    private fun assertCacheReuse(vararg tasks: String) {
        val args = arrayOf(*tasks, "--configuration-cache", "--configuration-cache-problems=fail")
        val first = gradleRunner(*args).build()
        assertTrue(first.output.contains("Configuration cache entry stored"), first.output)
        val second = gradleRunner(*args).build()
        assertTrue(second.output.contains("Configuration cache entry reused"), second.output)
    }

    @Test
    fun `docker and dockerTag tasks are configuration-cache compatible`() {
        file("Dockerfile").writeText("FROM alpine:3.2\n")
        buildFile.writeText(
            """
            plugins { id 'com.corevaultsolutions.docker' }
            docker {
                imageName = 'cc-image'
                tags = ['latest', 'v1']
                labels['owner'] = 'corevault'
            }
            """.trimIndent(),
        )
        assertCacheReuse("docker", "dockerTag", "--dry-run")
    }

    @Test
    fun `dockerTagsPush tasks are configuration-cache compatible`() {
        file("Dockerfile").writeText("FROM alpine:3.2\n")
        buildFile.writeText(
            """
            plugins { id 'com.corevaultsolutions.docker' }
            docker {
                imageName = 'cc-image'
                tags = ['latest']
            }
            """.trimIndent(),
        )
        assertCacheReuse("dockerTagsPush", "--dry-run")
    }

    @Test
    fun `docker-run tasks are configuration-cache compatible`() {
        buildFile.writeText(
            """
            plugins { id 'com.corevaultsolutions.docker-run' }
            dockerRun {
                name = 'cc-bar'
                image = 'alpine:3.2'
                ports '8080'
                network = 'host'
            }
            """.trimIndent(),
        )
        assertCacheReuse(
            "dockerRun",
            "dockerRunStatus",
            "dockerNetworkModeStatus",
            "dockerStop",
            "dockerRemoveContainer",
            "--dry-run",
        )
    }

    @Test
    fun `generateDockerCompose is configuration-cache compatible`() {
        file("docker-compose.yml.template").writeText("svc:\n  image: '{{currentImageName}}'\n")
        buildFile.writeText(
            """
            plugins { id 'com.corevaultsolutions.docker-compose' }
            repositories { mavenCentral() }
            dockerCompose {
                templateTokens(['currentImageName': 'repo/svc:1.0.0'])
            }
            """.trimIndent(),
        )
        assertCacheReuse("generateDockerCompose")
        assertTrue(file("docker-compose.yml").readText().contains("repo/svc:1.0.0"))
    }
}
