package com.pockref.app.core

import android.util.JsonReader
import android.util.JsonToken
import java.io.StringReader
import java.math.BigDecimal
import java.math.BigInteger
import org.json.JSONArray
import org.json.JSONObject

/** Android's JSONObject(String) rounds u64 numbers above Long.MAX_VALUE through Double. */
internal object CoreJson {
    fun objectFrom(text: String): JSONObject = JsonReader(StringReader(text)).use { reader ->
        val value = read(reader)
        require(reader.peek() == JsonToken.END_DOCUMENT) { "Trailing scene JSON content" }
        value as? JSONObject ?: error("Expected a JSON object")
    }

    fun arrayFrom(text: String): JSONArray = JsonReader(StringReader(text)).use { reader ->
        val value = read(reader)
        require(reader.peek() == JsonToken.END_DOCUMENT) { "Trailing array JSON content" }
        value as? JSONArray ?: error("Expected a JSON array")
    }

    fun copy(value: JSONObject): JSONObject = objectFrom(value.toString())

    fun equal(first: Any?, second: Any?): Boolean {
        if (first is JSONObject && second is JSONObject) {
            val keys = first.keys().asSequence().toSet()
            return keys == second.keys().asSequence().toSet() && keys.all { equal(first.get(it), second.get(it)) }
        }
        if (first is JSONArray && second is JSONArray) {
            return first.length() == second.length() && (0 until first.length()).all { equal(first.get(it), second.get(it)) }
        }
        if (first is Number && second is Number) return BigDecimal(first.toString()).compareTo(BigDecimal(second.toString())) == 0
        return first == second
    }

    fun nearEqual(first: Any?, second: Any?): Boolean {
        if (first is JSONObject && second is JSONObject) {
            val keys = first.keys().asSequence().toSet()
            return keys == second.keys().asSequence().toSet() && keys.all { nearEqual(first.get(it), second.get(it)) }
        }
        if (first is JSONArray && second is JSONArray) {
            return first.length() == second.length() && (0 until first.length()).all { nearEqual(first.get(it), second.get(it)) }
        }
        if (first is Number && second is Number) {
            val a = BigDecimal(first.toString())
            val b = BigDecimal(second.toString())
            // Integers include IDs, ARGB and u64 source ranges. Compare those exactly.
            if (a.scale() <= 0 && b.scale() <= 0) return a.compareTo(b) == 0
            val tolerance = a.abs().max(b.abs()).multiply(BigDecimal("0.000001")).max(BigDecimal("0.00001"))
            return a.subtract(b).abs() <= tolerance
        }
        return first == second
    }

    /** Known arrays define membership and order, while nested object extensions survive edits. */
    fun merge(previous: JSONObject?, known: JSONObject): JSONObject {
        val result = previous?.let(::copy) ?: JSONObject()
        known.keys().forEach { key ->
            val value = known.get(key)
            val old = result.opt(key)
            result.put(key, when {
                value is JSONObject -> merge(old as? JSONObject, value)
                value is JSONArray -> mergeArray(old as? JSONArray, value)
                else -> value
            })
        }
        return result
    }

    private fun mergeArray(previous: JSONArray?, known: JSONArray): JSONArray {
        val oldById = mutableMapOf<String, JSONObject>()
        if (previous != null) for (index in 0 until previous.length()) {
            previous.optJSONObject(index)?.takeIf { it.has("id") }?.let { oldById[it.getString("id")] = it }
        }
        return JSONArray().apply {
            for (index in 0 until known.length()) {
                val value = known.get(index)
                put(if (value is JSONObject) {
                    val old = if (value.has("id")) oldById[value.getString("id")] else previous?.optJSONObject(index)
                    merge(old, value)
                } else value)
            }
        }
    }

    private fun read(reader: JsonReader): Any = when (reader.peek()) {
        JsonToken.BEGIN_OBJECT -> JSONObject().apply {
            reader.beginObject()
            while (reader.hasNext()) put(reader.nextName(), read(reader))
            reader.endObject()
        }
        JsonToken.BEGIN_ARRAY -> JSONArray().apply {
            reader.beginArray()
            while (reader.hasNext()) put(read(reader))
            reader.endArray()
        }
        JsonToken.STRING -> reader.nextString()
        JsonToken.NUMBER -> reader.nextString().let { number ->
            if (number.contains('.') || number.contains('e', true)) BigDecimal(number)
            else BigInteger(number).let { if (it.bitLength() < 64) it.toLong() else it }
        }
        JsonToken.BOOLEAN -> reader.nextBoolean()
        JsonToken.NULL -> { reader.nextNull(); JSONObject.NULL }
        else -> error("Unexpected JSON token ${reader.peek()}")
    }
}
