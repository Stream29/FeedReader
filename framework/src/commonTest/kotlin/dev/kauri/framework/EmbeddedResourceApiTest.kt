package dev.kauri.framework

import kotlinx.io.readString
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertNotNull

class EmbeddedResourceApiTest {
    @Test
    fun opensLinkedIndexThroughPublicApi() {
        assertNotNull(openEmbeddedResource("index.html")).use { source ->
            assertContains(source.readString(), "<title>Kodex embedded-resource fixture</title>")
        }
    }
}
