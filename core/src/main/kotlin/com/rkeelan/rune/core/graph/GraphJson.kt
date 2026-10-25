package com.rkeelan.rune.core.graph

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal val graphJson = Json { ignoreUnknownKeys = true }

/** [body] read as a [T], or [UnreadableAnswerException] if it is not one. */
internal inline fun <reified T> decode(body: ByteArray): T = try {
    graphJson.decodeFromString<T>(body.decodeToString())
} catch (e: IllegalArgumentException) {
    // SerializationException is one, and so is a missing field's.
    throw UnreadableAnswerException("Unreadable answer: ${e.javaClass.simpleName}")
}

/**
 * The code of the error [body] describes, if it describes one: Graph's `{"error": {"code": ...}}`, or the token endpoint's
 * `{"error": ...}`.
 */
internal fun errorCode(body: ByteArray): String? = try {
    when (val error = (graphJson.parseToJsonElement(body.decodeToString()) as? JsonObject)?.get("error")) {
        is JsonPrimitive -> error.content
        is JsonObject -> (error["code"] as? JsonPrimitive)?.content
        else -> null
    }
} catch (_: SerializationException) {
    null
}
