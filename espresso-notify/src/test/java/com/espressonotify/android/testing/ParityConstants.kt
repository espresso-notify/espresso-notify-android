package com.espressonotify.android.testing

import org.json.JSONObject

/**
 * The shared behaviour numbers of the SDKs (sdk-parity T48, PAR-46, PAR-47), read from the copy of
 * `sdk-parity/constants.json` that lives in this tree (`src/test/resources/parity/constants.json`). The module is mirrored
 * alone, so a test cannot read the repository root.
 */
internal object ParityConstants {

    private const val SDK = "android"

    private val constants: JSONObject by lazy {
        val stream = ParityConstants::class.java.classLoader!!.getResourceAsStream("parity/constants.json")
            ?: error("parity/constants.json is missing from the test resources")
        JSONObject(stream.bufferedReader().use { it.readText() }).getJSONObject("constants")
    }

    /** Every key that applies to this SDK, sorted. */
    fun keys(): List<String> =
        constants.keys().asSequence().filter { appliesTo(it) }.sorted().toList()

    private fun appliesTo(key: String): Boolean {
        val list = constants.getJSONObject(key).getJSONArray("applies_to")
        return (0 until list.length()).any { list.getString(it) == SDK }
    }

    /** The value of [key] for Android: its exception when it has one, else the shared value. */
    private fun effective(key: String): Any {
        val entry = constants.optJSONObject(key) ?: error("unknown parity constant $key")
        check(appliesTo(key)) { "parity constant $key does not apply to $SDK" }
        return entry.optJSONObject("exceptions")?.optJSONObject(SDK)?.get("value") ?: entry.get("value")
    }

    /** A list of strings that every SDK shares (`applies_to` is empty), like `capabilities.keys`. */
    fun strings(key: String): List<String> {
        val list = constants.getJSONObject(key).getJSONArray("value")
        return (0 until list.length()).map { list.getString(it) }
    }

    fun int(key: String): Int = (effective(key) as Number).toInt()

    fun long(key: String): Long = (effective(key) as Number).toLong()

    fun double(key: String): Double = (effective(key) as Number).toDouble()

    /** `gesture_events`: the event names of the body, a button and a dismissal. */
    fun gestures(): Map<String, String> {
        val value = effective("gesture_events") as JSONObject
        return value.keys().asSequence().associateWith { value.getString(it) }
    }
}
