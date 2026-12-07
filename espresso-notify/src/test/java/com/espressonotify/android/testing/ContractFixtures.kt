package com.espressonotify.android.testing

import android.os.Bundle
import com.google.firebase.messaging.RemoteMessage
import okhttp3.mockwebserver.MockResponse
import org.json.JSONObject
import java.io.File

/**
 * The wire shapes the SDK tests may use (design.md C1, AD-208). The files in `src/test/resources/contract/` are generated from
 * the backend's own code (`go test ./internal/contract/nativesdk -update`), so a test that reads them cannot drift from the
 * server the way a hand-written stub does.
 *
 * A response fixture is `{"status": 200, "headers": {...}?, "body": ...}`; a request fixture is the body itself.
 */
internal object ContractFixtures {

    private val directory: File by lazy {
        val url = ContractFixtures::class.java.classLoader!!.getResource("contract/register_request.json")
            ?: error("contract fixtures are missing from the test resources")
        File(url.toURI()).parentFile
    }

    /** The names (without `.json`) of the fixtures whose file name starts with [prefix], sorted. */
    fun names(prefix: String): List<String> =
        directory.list { _, file -> file.startsWith(prefix) && file.endsWith(".json") }!!
            .map { it.removeSuffix(".json") }
            .sorted()

    /** The text of a request fixture, as the backend accepts it. */
    fun request(name: String): String = File(directory, "$name.json").readText()

    /**
     * The push of an `fcm_*` fixture (the `message` the backend hands to FCM) as the FCM client library hands it to the app: a
     * [RemoteMessage]. FCM turns the message into the extras of a bundle, and this does the same for the fields the SDK
     * reads: the `data` map as plain extras, `android.collapse_key` and `android.priority` as `collapse_key` and
     * `google.delivered_priority`, and the `notification` block (title, body, and the image of `notification.image` or of
     * `android.notification.image`) as the `gcm.n.*` extras that [RemoteMessage.getNotification] reads.
     */
    fun remoteMessage(name: String): RemoteMessage {
        val message = JSONObject(File(directory, "$name.json").readText()).getJSONObject("message")
        val bundle = Bundle()
        bundle.putString("from", "1234567890")
        bundle.putString("google.message_id", "0:1700000000000000%contract")
        message.optJSONObject("data")?.let { data -> data.keys().forEach { bundle.putString(it, data.getString(it)) } }
        val android = message.optJSONObject("android")
        android?.optString("collapse_key")?.takeIf { it.isNotEmpty() }?.let { bundle.putString("collapse_key", it) }
        android?.optString("priority")?.takeIf { it.isNotEmpty() }?.let { bundle.putString("google.delivered_priority", it.lowercase()) }
        message.optJSONObject("notification")?.let { notification ->
            bundle.putString("gcm.n.e", "1")
            bundle.putString("gcm.n.title", notification.optString("title"))
            bundle.putString("gcm.n.body", notification.optString("body"))
            val image = notification.optString("image").ifEmpty { android?.optJSONObject("notification")?.optString("image").orEmpty() }
            if (image.isNotEmpty()) bundle.putString("gcm.n.image", image)
        }
        return RemoteMessage(bundle)
    }

    /** A push as FCM hands it over with exactly [data] as its `data` map (a fixture's data with a key changed or left out). */
    fun remoteMessageFromData(data: Map<String, String>): RemoteMessage {
        val bundle = Bundle()
        bundle.putString("from", "1234567890")
        bundle.putString("google.message_id", "0:1700000000000000%contract")
        data.forEach { (key, value) -> bundle.putString(key, value) }
        return RemoteMessage(bundle)
    }

    /** The `data` map of an `fcm_*` fixture, as strings. */
    fun fcmData(name: String): Map<String, String> {
        val data = JSONObject(File(directory, "$name.json").readText()).getJSONObject("message").getJSONObject("data")
        return data.keys().asSequence().associateWith { data.getString(it) }
    }

    /**
     * A register request fixture as the Android SDK sends it (PAR-06): the SDK merges `locale` (the fixture's `language`),
     * `timezone`, `app_version` and `os_version` into `metadata` under the app's own keys, which the backend request struct
     * behind the fixture does not list. The result is [register] with those four added where the app did not set them; a
     * fixture with no `metadata` gets an object holding just the four. The top-level `language` of the fixture is left out:
     * the SDK writes it only when the app chose a language (`setLanguage`), and the device language travels in `locale`.
     */
    fun withAutomaticMetadata(register: JSONObject): JSONObject {
        val result = JSONObject(register.toString())
        result.remove("language")
        val metadata = result.optJSONObject("metadata") ?: JSONObject().also { result.put("metadata", it) }
        val automatic = linkedMapOf(
            "locale" to register.getString("language"),
            "timezone" to register.getString("timezone"),
            "app_version" to register.optString("app_version"),
            "os_version" to register.getString("os_version"),
        )
        automatic.forEach { (key, value) -> if (!metadata.has(key) && value.isNotEmpty()) metadata.put(key, value) }
        return result
    }

    /** A response fixture: the status, the headers and the body the backend answers with. */
    fun response(name: String): ContractResponse {
        val root = JSONObject(File(directory, "$name.json").readText())
        val headers = root.optJSONObject("headers")?.let { h -> h.keys().asSequence().associateWith { h.getString(it) } }.orEmpty()
        return ContractResponse(name, root.getInt("status"), headers, root.get("body").toString(), root.get("body") as? JSONObject)
    }
}

internal class ContractResponse(
    val name: String,
    val status: Int,
    val headers: Map<String, String>,
    /** The body as JSON text. */
    val body: String,
    /** The body when it is a JSON object (the error fixtures are), else null. */
    val bodyObject: JSONObject?,
) {
    /** The `code` of the body, else its `error`: what a client branches on. */
    val code: String? get() = bodyObject?.let { it.optString("code").ifEmpty { it.optString("error") }.ifEmpty { null } }

    fun toMockResponse(): MockResponse =
        MockResponse().setResponseCode(status).setBody(body).also { r -> headers.forEach { (k, v) -> r.addHeader(k, v) } }
}
