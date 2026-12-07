package com.espressonotify.android.testing

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals

/**
 * Compares two JSON texts by value, the way a server reads them: the order of the keys does not matter, a number is a
 * number whatever its text. `org.json` has no `equals`, so both sides become plain maps and lists first.
 */
internal object JsonAssertions {

    /** The JSON [text] as nested `Map`, `List` and scalars. */
    fun plain(text: String): Any? = plain(JSONObject(text))

    /** [value] with `JSONObject` and `JSONArray` replaced by `Map` (sorted by key) and `List`, recursively. */
    fun plain(value: Any?): Any? = when (value) {
        is JSONObject -> value.keys().asSequence().sorted().associateWith { plain(value.get(it)) }
        is JSONArray -> (0 until value.length()).map { plain(value.get(it)) }
        JSONObject.NULL -> null
        is Number -> value.toDouble()
        else -> value
    }

    /** Asserts that [actual] has exactly the content of [expected], after dropping the top-level keys named in [ignoring] from [expected]. */
    fun assertSameJson(expected: String, actual: String, ignoring: Set<String> = emptySet(), message: String = "JSON body") {
        val want = (plain(expected) as Map<*, *>).filterKeys { it !in ignoring }
        assertEquals(message, want, plain(actual))
    }
}
