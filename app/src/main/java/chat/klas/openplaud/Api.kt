package chat.klas.openplaud

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** One transcript line with its time offsets (seconds) — powers tap-to-seek playback. */
data class Segment(
    val start: Double,
    val end: Double,
    val text: String,
    val speaker: String?
)

/** Structured AI note (Plaud-style): short TL;DR + action items + key topics. */
data class Note(
    val tldr: String,
    val actionItems: List<String>,
    val topics: List<String>,
    val template: String
)

data class Recording(
    val id: String,
    val timestamp: String,
    val duration: Int,
    val numSpeakers: Int,
    val direction: String,
    val transcript: String,
    val summary: String?,
    val note: Note?,
    val template: String?,
    val inMemory: Boolean,
    val reviewed: Boolean,
    val pii: List<String>,
    val filename: String?,
    val segments: List<Segment>? = null
)

private fun JSONArray.toStrList() = (0 until length()).map { getString(it) }
private fun JSONObject.toNote() = Note(
    tldr = optString("tldr"),
    actionItems = optJSONArray("action_items")?.toStrList() ?: emptyList(),
    topics = optJSONArray("topics")?.toStrList() ?: emptyList(),
    template = optString("template")
)

private fun JSONObject.rec() = Recording(
    id = optString("id"),
    timestamp = optString("timestamp"),
    duration = optInt("duration"),
    numSpeakers = optInt("num_speakers"),
    direction = optString("direction"),
    filename = if (isNull("filename")) null else optString("filename"),
    transcript = optString("transcript"),
    summary = if (isNull("summary")) null else optString("summary"),
    note = optJSONObject("note")?.toNote(),
    template = if (isNull("template")) null else optString("template"),
    inMemory = optBoolean("in_memory", true),
    reviewed = optBoolean("reviewed", false),
    pii = optJSONArray("pii")?.let { a -> (0 until a.length()).map { a.getString(it) } } ?: emptyList(),
    segments = optJSONArray("segments")?.let { a ->
        (0 until a.length()).mapNotNull { i ->
            a.optJSONObject(i)?.let { s ->
                Segment(
                    start = s.optDouble("start", 0.0),
                    end = s.optDouble("end", 0.0),
                    text = s.optString("text"),
                    speaker = if (s.isNull("speaker")) null else s.optString("speaker")
                )
            }
        }
    }
)

class Api(private val baseUrl: String, private val token: String) {
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .build()

    private fun req(path: String) = Request.Builder()
        .url(baseUrl.trimEnd('/') + path)
        .header("Authorization", "Bearer $token")

    val audioBase get() = baseUrl.trimEnd('/')
    val bearer get() = token

    suspend fun listRecordings(query: String = ""): List<Recording> = withContext(Dispatchers.IO) {
        val q = if (query.isBlank()) "" else "&q=" + java.net.URLEncoder.encode(query.trim(), "UTF-8")
        client.newCall(req("/api/mobile/recordings?limit=100$q").build()).execute().use { r ->
            if (!r.isSuccessful) throw RuntimeException("HTTP ${r.code}")
            val arr = JSONArray(r.body!!.string())
            (0 until arr.length()).map { arr.getJSONObject(it).rec() }
        }
    }

    suspend fun ask(id: String, question: String): String = withContext(Dispatchers.IO) {
        val body = JSONObject().put("question", question).toString()
            .toRequestBody("application/json".toMediaType())
        client.newCall(req("/api/mobile/recordings/$id/ask").post(body).build())
            .execute().use { r ->
                if (!r.isSuccessful) throw RuntimeException("HTTP ${r.code}")
                JSONObject(r.body!!.string()).optString("answer")
            }
    }

    suspend fun get(id: String): Recording = withContext(Dispatchers.IO) {
        client.newCall(req("/api/mobile/recordings/$id").build()).execute().use { r ->
            if (!r.isSuccessful) throw RuntimeException("HTTP ${r.code}")
            JSONObject(r.body!!.string()).rec()
        }
    }

    /** Generate (or fetch cached) a structured note; pass a template + force to regenerate. */
    suspend fun makeNote(id: String, template: String, force: Boolean = false): Note = withContext(Dispatchers.IO) {
        val body = JSONObject().put("template", template).put("force", force).toString()
            .toRequestBody("application/json".toMediaType())
        client.newCall(req("/api/mobile/recordings/$id/summarize").post(body).build())
            .execute().use { r ->
                if (!r.isSuccessful) throw RuntimeException("HTTP ${r.code}")
                val o = JSONObject(r.body!!.string())
                o.optJSONObject("note")?.toNote()
                    ?: throw RuntimeException("žádný přepis k shrnutí")
            }
    }

    suspend fun delete(id: String) = withContext(Dispatchers.IO) {
        client.newCall(req("/api/mobile/recordings/$id").delete().build()).execute().use { r ->
            if (!r.isSuccessful) throw RuntimeException("HTTP ${r.code}")
        }
        Unit
    }

    suspend fun setReviewed(id: String, reviewed: Boolean) = withContext(Dispatchers.IO) {
        val body = JSONObject().put("reviewed", reviewed).toString()
            .toRequestBody("application/json".toMediaType())
        client.newCall(req("/api/mobile/recordings/$id/review").post(body).build())
            .execute().use { r -> if (!r.isSuccessful) throw RuntimeException("HTTP ${r.code}") }
        Unit
    }

    suspend fun uploadRecording(filename: String, mp3: ByteArray): Boolean = withContext(Dispatchers.IO) {
        val body = mp3.toRequestBody("audio/mpeg".toMediaType())
        val r = Request.Builder().url(baseUrl.trimEnd('/') + "/api/mobile/upload")
            .header("Authorization", "Bearer $token").header("X-Filename", filename)
            .post(body).build()
        client.newCall(r).execute().use { it.isSuccessful }
    }

    suspend fun uploadLog(text: String): Boolean = withContext(Dispatchers.IO) {
        val body = text.toRequestBody("text/plain".toMediaType())
        val r = Request.Builder().url(baseUrl.trimEnd('/') + "/api/mobile/log")
            .header("Authorization", "Bearer $token").post(body).build()
        client.newCall(r).execute().use { it.isSuccessful }
    }

    suspend fun uploadCalib(text: String): Boolean = withContext(Dispatchers.IO) {
        val body = text.toRequestBody("text/plain".toMediaType())
        val r = Request.Builder().url(baseUrl.trimEnd('/') + "/api/mobile/calib")
            .header("Authorization", "Bearer $token").post(body).build()
        client.newCall(r).execute().use { it.isSuccessful }
    }

    data class Version(val code: Int, val name: String, val notes: String)
    suspend fun latestVersion(): Version = withContext(Dispatchers.IO) {
        client.newCall(req("/api/mobile/version").build()).execute().use { r ->
            val o = JSONObject(r.body!!.string())
            Version(o.optInt("versionCode"), o.optString("versionName"), o.optString("notes"))
        }
    }
    val apkUrl get() = "$audioBase/api/mobile/apk"

    suspend fun ping(): Boolean = withContext(Dispatchers.IO) {
        try {
            client.newCall(req("/api/mobile/recordings?limit=1").build()).execute()
                .use { it.isSuccessful }
        } catch (e: Exception) { false }
    }
}
