package slopsoft.slopify

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject

internal fun readStorageJson(file: AppFile): JsonObject =
    runCatching { Json.parseToJsonElement(file.readText()).jsonObject }.getOrElse { JsonObject(emptyMap()) }

internal fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
