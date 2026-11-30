package io.github.stream29.feedreader.shared

import kotlinx.serialization.json.Json
import kotlinx.serialization.modules.SerializersModule

object FeedJson {
    /** Use as the base format on both kRPC peers: `serialization { json(FeedJson.instance) }`. */
    val instance: Json = Json {
        encodeDefaults = true
        explicitNulls = true
        ignoreUnknownKeys = true
        isLenient = false
        allowSpecialFloatingPointValues = false
        classDiscriminator = "type"
        serializersModule = SerializersModule {
            // kRPC looks up payload serializers by KType; production Wasm may lose associated-object lookup.
            contextual(FeedSnapshot::class, FeedSnapshot.serializer())
            contextual(FeedItemSummary::class, FeedItemSummary.serializer())
            contextual(FeedItemDetail::class, FeedItemDetail.serializer())
            contextual(FeedQuery::class, FeedQuery.serializer())
            contextual(AppPreferences::class, AppPreferences.serializer())
            contextual(FeedChangeEvent::class, FeedChangeEvent.serializer())
        }
    }
}
