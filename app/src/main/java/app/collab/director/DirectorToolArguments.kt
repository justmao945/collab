package app.collab.director

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull

internal fun JsonObject.raw(name: String): JsonElement? = this[name]

internal fun JsonObject.rejectUnknownKeys(allowed: Set<String>) {
    val extra = keys - allowed
    if (extra.isNotEmpty()) {
        throw IllegalArgumentException("Unsupported argument(s): ${extra.sorted().joinToString(", ")}.")
    }
}

internal fun JsonObject.requireAction(allowed: List<String>): String {
    val action = requireString("action")
    if (action !in allowed) {
        throw IllegalArgumentException(
            "Unsupported action '$action'; allowed: ${allowed.joinToString(", ")}.",
        )
    }
    return action
}

internal fun JsonObject.optionalDouble(name: String): Double? {
    val element = raw(name) ?: return null
    if (element is JsonNull) return null
    val primitive = element as? JsonPrimitive
        ?: throw IllegalArgumentException("$name must be a number.")
    if (primitive.isString) throw IllegalArgumentException("$name must be a number.")
    return primitive.doubleOrNull ?: throw IllegalArgumentException("$name must be a number.")
}

internal fun JsonObject.optionalStringArray(name: String, maxItems: Int): List<String>? {
    val element = raw(name) ?: return null
    if (element is JsonNull) return null
    val array = element as? JsonArray ?: throw IllegalArgumentException("$name must be an array.")
    if (array.size > maxItems) {
        throw IllegalArgumentException("$name must have at most $maxItems items.")
    }
    return array.mapIndexed { index, item ->
        val primitive = item as? JsonPrimitive
            ?: throw IllegalArgumentException("$name[$index] must be a string.")
        if (item is JsonNull || !primitive.isString) {
            throw IllegalArgumentException("$name[$index] must be a string.")
        }
        primitive.content
    }
}

internal fun JsonObject.optionalString(name: String): String? {
        val element = raw(name) ?: return null
        if (element is JsonNull) return null
        val primitive = element as? JsonPrimitive
            ?: throw IllegalArgumentException("$name must be a string.")
        if (!primitive.isString) throw IllegalArgumentException("$name must be a string.")
        return primitive.content
    }

internal fun JsonObject.requireString(name: String, allowEmpty: Boolean = false): String {
        val value = optionalString(name)
            ?: throw IllegalArgumentException("$name is required.")
        if (!allowEmpty && value.isBlank()) throw IllegalArgumentException("$name must not be blank.")
        return value
    }

internal fun JsonObject.optionalInt(name: String): Int? {
        val element = raw(name) ?: return null
        if (element is JsonNull) return null
        val primitive = element as? JsonPrimitive
            ?: throw IllegalArgumentException("$name must be an integer.")
        if (primitive.isString) return primitive.content.toIntOrNull()
            ?: throw IllegalArgumentException("$name must be an integer.")
        return primitive.intOrNull ?: throw IllegalArgumentException("$name must be an integer.")
    }

internal fun JsonObject.requireStringArray(name: String, maxItems: Int = Int.MAX_VALUE): List<String> {
    val element = raw(name) ?: throw IllegalArgumentException("$name is required.")
    val array = element as? JsonArray ?: throw IllegalArgumentException("$name must be an array.")
    if (array.size > maxItems) throw IllegalArgumentException("$name must have at most $maxItems items.")
    return array.mapIndexed { index, item ->
        val primitive = item as? JsonPrimitive
            ?: throw IllegalArgumentException("$name[$index] must be a string.")
        if (item is JsonNull || !primitive.isString) {
            throw IllegalArgumentException("$name[$index] must be a string.")
        }
        primitive.content
    }
}

internal fun JsonObject.optionalStrictInt(name: String): Int? {
    val element = raw(name) ?: return null
    if (element is JsonNull) return null
    val primitive = element as? JsonPrimitive
        ?: throw IllegalArgumentException("$name must be an integer.")
    if (primitive.isString) throw IllegalArgumentException("$name must be an integer.")
    return primitive.intOrNull ?: throw IllegalArgumentException("$name must be an integer.")
}

internal fun JsonObject.optionalBoolean(name: String): Boolean? {
        val element = raw(name) ?: return null
        if (element is JsonNull) return null
        val primitive = element as? JsonPrimitive
            ?: throw IllegalArgumentException("$name must be a boolean.")
        if (!primitive.isString) {
            return when (primitive.content.lowercase()) {
                "true" -> true
                "false" -> false
                else -> throw IllegalArgumentException("$name must be a boolean.")
            }
        }
        return when (primitive.content.lowercase()) {
            "true" -> true
            "false" -> false
            else -> throw IllegalArgumentException("$name must be a boolean.")
        }
    }

