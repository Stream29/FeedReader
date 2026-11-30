package io.github.stream29.feedreader.shared

import kotlinx.rpc.descriptor.serviceDescriptorOf
import kotlinx.rpc.internal.utils.ExperimentalRpcApi
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.serializer
import kotlin.reflect.typeOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class FeedReaderServiceTest {
    @OptIn(ExperimentalRpcApi::class)
    @Test
    fun generatedDescriptorExposesAllMethodsAndTheChangeStream() {
        val descriptor = serviceDescriptorOf<FeedReaderService>()
        assertEquals("io.github.stream29.feedreader.shared.FeedReaderService", descriptor.fqName)
        assertEquals(
            setOf(
                "getFeedSnapshot", "searchFeeds", "getArticle", "setArchived", "updateReadingProgress",
                "getPreferences", "savePreferences", "openExternalUrl", "refreshIndex", "observeChanges",
            ),
            descriptor.callables.keys,
        )
        val stream = assertNotNull(descriptor.getCallable("observeChanges"))
        assertTrue(stream.isNonSuspendFunction)
        // A server-streaming descriptor reports the Flow element, not the Flow wrapper.
        assertEquals(typeOf<FeedChangeEvent>(), stream.returnType.kType)
    }

    @OptIn(ExperimentalRpcApi::class, ExperimentalSerializationApi::class)
    @Test
    fun sharedJsonResolvesTheChangePayloadFromTheGeneratedDescriptor() {
        val stream = assertNotNull(serviceDescriptorOf<FeedReaderService>().getCallable("observeChanges"))
        val json = FeedJson.instance
        assertNotNull(json.serializersModule.getContextual(FeedChangeEvent::class))
        val serializer = json.serializersModule.serializer(stream.returnType.kType)
        val event = FeedChangeEvent.ArticleRemoved("note.md")
        val text = json.encodeToString(serializer, event)
        assertEquals("""{"type":"articleRemoved","id":"note.md"}""", text)
        assertEquals(event, json.decodeFromString(serializer, text))
    }
}
