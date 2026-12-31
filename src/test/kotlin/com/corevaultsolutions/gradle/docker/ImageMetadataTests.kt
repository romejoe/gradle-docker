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
import org.gradle.api.GradleException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

class ImageMetadataTests {
    private val digest = "sha256:" + "a".repeat(64)
    private val other = "sha256:" + "b".repeat(64)

    @Test
    fun `Docker matches the pushed repository across short names and registry ports`() {
        val repositories = mapOf(
            "alpine:latest" to "docker.io/library/alpine",
            "docker.io/team/demo:v1" to "team/demo",
            "index.docker.io/library/alpine:3" to "alpine",
            "localhost:5000/team/app:dev" to "localhost:5000/team/app",
        )
        for ((image, repo) in repositories) {
            val output = CommandOutput(0, "localhost:5001/team/app@$other\r\n$repo@$digest", "")
            val docker = ImageMetadata.fromDocker(image, output)
            val podman = ImageMetadata.fromPodman(image, "$digest\n")
            for (record in listOf(docker, podman)) {
                assertEquals(
                    mapOf("image.name" to image, "containerimage.digest" to digest),
                    JsonSlurper().parseText(record.forTag(image)),
                )
            }
        }
    }

    @Test
    fun `Docker refuses unrelated malformed and ambiguous repository digests`() {
        listOf("other@$digest", "demo@sha256:0123", "demo@$digest\ndemo@$other").forEach {
            assertThrows(GradleException::class.java) {
                ImageMetadata.fromDocker("demo:latest", CommandOutput(0, it, ""))
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["{}", "[]", "not JSON", """{"manifests":[{},{}]}"""])
    fun `Podman requires a list with platform descriptors`(json: String) {
        assertThrows(GradleException::class.java) {
            verifyManifestPlatforms(json, setOf("linux/amd64", "linux/arm64"))
        }
    }

    @Test
    fun `Podman rejects duplicate and unexpected variants without relying on list order`() {
        val arm = """{"platform":{"os":"linux","architecture":"arm","variant":"v7"}}"""
        val amd64 = """{"platform":{"os":"linux","architecture":"amd64"}}"""
        val expected = setOf("linux/amd64", "linux/arm/v7")
        verifyManifestPlatforms("""{"manifests":[$arm,$amd64]}""", expected)
        for (entries in listOf("$arm,$amd64,$amd64", "$arm,$arm", "$amd64,${arm.replace("v7", "v6")}")) {
            assertThrows(GradleException::class.java) {
                verifyManifestPlatforms("""{"manifests":[$entries]}""", expected)
            }
        }
    }
}
