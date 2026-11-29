package ca.taibo.mediaplayer.model

import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonEncoder
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Where audio comes from. `url` and `file` play directly. Any other kind,
 * such as `torrent`, is opened by a transport plugin that declares that kind.
 */
@Serializable(with = SourceSerializer::class)
sealed interface Source {
    val kind: String

    data class Url(val url: String, val headers: Map<String, String> = emptyMap()) : Source {
        override val kind get() = "url"
    }

    data class File(val uri: String) : Source {
        override val kind get() = "file"
    }

    /** Everything a transport plugin needs, kept as the JSON the stream plugin sent. */
    data class Transported(override val kind: String, val params: JsonObject) : Source
}

val Source.Transported.infoHash: String? get() = params["infoHash"]?.jsonPrimitive?.contentOrNull

/** A playable option a stream plugin found for a song. */
@Serializable
data class StreamCandidate(
    val source: Source,
    val quality: String? = null,
    val sizeBytes: Long? = null,
    val pluginId: String = "",
)

object SourceSerializer : KSerializer<Source> {
    override val descriptor: SerialDescriptor = JsonObject.serializer().descriptor

    override fun deserialize(decoder: Decoder): Source {
        val json = (decoder as? JsonDecoder)?.decodeJsonElement()?.jsonObject
            ?: throw SerializationException("Sources can only be read from JSON")
        val kind = json["kind"]?.jsonPrimitive?.contentOrNull
            ?: throw SerializationException("Source has no kind")
        return when (kind) {
            "url" -> Source.Url(
                url = json["url"]?.jsonPrimitive?.contentOrNull ?: throw SerializationException("url source has no url"),
                headers = json["headers"]?.jsonObject?.mapValues { it.value.jsonPrimitive.content } ?: emptyMap(),
            )
            "file" -> Source.File(
                json["uri"]?.jsonPrimitive?.contentOrNull ?: throw SerializationException("file source has no uri"),
            )
            else -> Source.Transported(kind, json)
        }
    }

    override fun serialize(encoder: Encoder, value: Source) {
        val json = when (value) {
            is Source.Url -> JsonObject(
                mapOf(
                    "kind" to JsonPrimitive("url"),
                    "url" to JsonPrimitive(value.url),
                    "headers" to JsonObject(value.headers.mapValues { JsonPrimitive(it.value) }),
                ),
            )
            is Source.File -> JsonObject(mapOf("kind" to JsonPrimitive("file"), "uri" to JsonPrimitive(value.uri)))
            is Source.Transported -> JsonObject(value.params + ("kind" to JsonPrimitive(value.kind)))
        }
        (encoder as? JsonEncoder)?.encodeJsonElement(json)
            ?: throw SerializationException("Sources can only be written as JSON")
    }
}
