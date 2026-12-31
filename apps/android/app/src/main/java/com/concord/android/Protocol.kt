package com.concord.android

import io.socket.client.IO
import io.socket.client.Socket
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

const val VERSION = 5
const val DEFAULT_HOST = "https://concord.opeixoto.com"

fun json(vararg fields: Pair<String, Any>) = JSONObject().apply {
    fields.forEach { (key, value) -> put(key, value) }
}

fun JSONArray.objects() = List(length()) { getJSONObject(it) }

data class Destination(val server: String, val code: String)

private val appLink = Regex(
    """(?:https://concord[.]opeixoto[.]com/|concord://)([a-zA-Z2-9]{8,12})/?(?:[?#].*)?""",
    RegexOption.IGNORE_CASE
)

fun inviteCode(link: String): String? = appLink.matchEntire(link)?.groupValues?.get(1)
    ?.uppercase()?.takeIf { it.matches(Regex("[ABCDEFGHJKMNPQRSTUVWXYZ23456789]{8,12}")) }

fun destination(input: String, server: String): Destination {
    inviteCode(input.trim())?.let { return Destination(DEFAULT_HOST, it) }
    val invite = input.trim().takeIf { "://" in it }?.toHttpUrl()
    val url = invite ?: server.trim().toHttpUrl()
    require(url.isHttps || (BuildConfig.DEBUG && url.host == "127.0.0.1"))
    require(url.username.isEmpty() && url.password.isEmpty())
    val path = url.pathSegments.filter(String::isNotEmpty)
    require(path.size == if (invite == null) 0 else 1)
    val code = (path.firstOrNull() ?: input).uppercase().replace(Regex("[\\s-]+"), "")
    require(code.matches(Regex("[ABCDEFGHJKMNPQRSTUVWXYZ23456789]{8,12}")))
    return Destination(url.newBuilder().encodedPath("/").query(null).fragment(null).build().toString().dropLast(1), code)
}

private val http = OkHttpClient.Builder().followRedirects(false).build()

class Api(val server: String) {
    @Volatile var token = ""

    suspend fun request(path: String, body: JSONObject? = null): JSONObject = withContext(Dispatchers.IO) {
        val builder = Request.Builder().url("$server/v1/$path")
        if (token.isNotEmpty()) builder.header("Authorization", "Bearer $token")
        if (body != null) builder.post(body.toString().toRequestBody("application/json".toMediaType()))
        http.newCall(builder.build()).execute().use {
            check(it.isSuccessful) { "HTTP ${it.code}" }
            JSONObject(it.body!!.string())
        }
    }

    suspend fun join(code: String, name: String) {
        token = request("join", json("protocol" to VERSION, "roomCode" to code,
            "displayName" to name.trim())).getString("participantToken")
    }
}

class Signaling(val api: Api) {
    // The Java client declares string values but serializes auth as a JSONObject.
    // Concord requires a JSON number for protocol, including on reconnect.
    private val auth = ConcurrentHashMap<String, Any>().apply {
        put("protocol", VERSION)
        put("token", api.token)
    }
    @Suppress("UNCHECKED_CAST")
    val socket: Socket = IO.socket(api.server, IO.Options().apply {
        path = "/v2/realtime"
        transports = arrayOf("websocket")
        forceNew = true
        reconnectionAttempts = 8
        reconnectionDelayMax = 3000
        this.auth = this@Signaling.auth as Map<String, String>
    })

    private var conversation = ""
    private var next = 1L

    fun syncRequest() = json("conversation" to conversation, "after" to 0)

    fun sync(state: JSONObject) {
        conversation = state.getString("conversation")
        next = state.getLong("nextClientSequence")
        updateCredentials(state.getJSONObject("credentials"))
    }

    fun updateCredentials(credentials: JSONObject) {
        api.token = credentials.getString("participantToken")
        auth["token"] = api.token
    }

    fun message(text: String) = json("id" to UUID.randomUUID().toString(),
        "conversation" to conversation, "clientSequence" to next++, "content" to text)
}
