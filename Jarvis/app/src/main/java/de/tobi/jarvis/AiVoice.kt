package de.tobi.jarvis

import android.content.Context
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/** Eine weibliche Stimme der Google-KI-Sprachausgabe. */
data class AiVoiceOption(val name: String, val label: String)

/**
 * Sehr menschlich klingende Sprachausgabe über die Google-Gemini-KI (kostenloser Tarif, mit Tageslimit).
 * Gibt rohe Audiodaten zurück; klappt es nicht (kein Schlüssel, Limit erreicht, kein Netz),
 * kommt null zurück und Lucia spricht mit der normalen Tablet-Stimme weiter.
 * Häufige Sätze (Begrüßung usw.) werden zwischengespeichert und verbrauchen kein Kontingent.
 */
class AiVoice(context: Context, private val store: Store) {
    private val api = "https://generativelanguage.googleapis.com/v1beta/"
    private val cacheDir = File(context.cacheDir, "stimme").apply { mkdirs() }

    /** Kurzer Hinweis für die Einstellungen, warum die KI-Stimme gerade nicht spricht. */
    @Volatile var problem: String = ""

    companion object {
        val VOICES = listOf(
            AiVoiceOption("Sulafat", "Warm"),
            AiVoiceOption("Aoede", "Locker und natürlich"),
            AiVoiceOption("Kore", "Klar und selbstbewusst"),
            AiVoiceOption("Leda", "Jung und frisch"),
            AiVoiceOption("Achernar", "Sanft"),
            AiVoiceOption("Vindemiatrix", "Ruhig und freundlich"),
            AiVoiceOption("Despina", "Weich"),
            AiVoiceOption("Zephyr", "Hell"),
        )
        private const val FALLBACK_MODEL = "gemini-2.5-flash-preview-tts"
    }

    val usable: Boolean
        get() = store.aiVoiceOn && store.geminiKey.isNotBlank() &&
            System.currentTimeMillis() > store.modelBlockedUntil("tts")

    /** Liefert (Audiodaten, Abtastrate) oder null. */
    suspend fun synth(text: String, force: Boolean = false): Pair<ByteArray, Int>? = withContext(Dispatchers.IO) {
        if (!force && !usable) return@withContext null
        if (force && store.geminiKey.isBlank()) { problem = "Kein Gemini-Schlüssel eingetragen."; return@withContext null }
        // Lange Antworten brauchen bei der KI-Stimme zu lange; die liest die Tablet-Stimme sofort vor
        if (!force && text.length > 350) return@withContext null
        val voice = store.aiVoiceName.ifBlank { VOICES.first().name }
        val key = sha1("$voice|$text")
        cacheDir.listFiles()?.firstOrNull { it.name.startsWith("$key-") }?.let { f ->
            val rate = f.name.substringAfter("-").substringBefore(".").toIntOrNull() ?: 24000
            f.setLastModified(System.currentTimeMillis())
            return@withContext f.readBytes() to rate
        }
        // Kurze Wartezeit: lieber schnell mit der Tablet-Stimme antworten als lange warten
        val deadline = System.currentTimeMillis() + if (force) 15_000 else 6_000
        for (model in models(deadline)) {
            val body = JSONObject()
                .put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", JSONArray().put(
                    JSONObject().put("text", "Sprich auf Deutsch, warm, freundlich und ganz natürlich wie ein Mensch im Gespräch: $text")))))
                .put("generationConfig", JSONObject()
                    .put("responseModalities", JSONArray().put("AUDIO"))
                    .put("speechConfig", JSONObject().put("voiceConfig", JSONObject().put("prebuiltVoiceConfig",
                        JSONObject().put("voiceName", voice)))))
            val (code, resp) = try {
                request("models/$model:generateContent", body.toString(), deadline)
            } catch (e: Exception) {
                problem = "Die KI-Stimme hat zu lange gebraucht, deshalb spricht gerade die Tablet-Stimme."
                pause(15)
                return@withContext null
            }
            when {
                code == 200 -> {
                    val part = try {
                        JSONObject(resp).getJSONArray("candidates").getJSONObject(0)
                            .getJSONObject("content").getJSONArray("parts").getJSONObject(0).getJSONObject("inlineData")
                    } catch (e: Exception) { null } ?: continue
                    val pcm = Base64.decode(part.optString("data"), Base64.DEFAULT)
                    if (pcm.isEmpty()) continue
                    val rate = Regex("rate=(\\d+)").find(part.optString("mimeType"))?.groupValues?.get(1)?.toIntOrNull() ?: 24000
                    store.ttsModel = model
                    problem = ""
                    try {
                        File(cacheDir, "$key-$rate.pcm").writeBytes(pcm)
                        trimCache()
                    } catch (_: Exception) {}
                    return@withContext pcm to rate
                }
                code == 429 -> {
                    val notFree = resp.contains("limit: 0") || resp.contains("billing", true)
                    val hours = if (notFree) 72 else if (resp.contains("PerDay", true) || resp.contains("per day", true)) 6 else 0
                    store.blockModel("tts", System.currentTimeMillis() + if (hours > 0) hours * 3_600_000L else 60_000L)
                    problem = if (notFree) "Die KI-Stimme ist bei Google gerade nicht kostenlos, deshalb spricht die Tablet-Stimme."
                    else "Das kostenlose Tageskontingent der KI-Stimme ist aufgebraucht. Bis es sich erneuert, spricht die Tablet-Stimme."
                    return@withContext null
                }
                code == 404 -> { store.ttsModel = ""; continue }
                else -> {
                    val why = try { JSONObject(resp).getJSONObject("error").optString("message") } catch (e: Exception) { "" }
                    problem = "Die KI-Stimme hat nicht geklappt (Fehler $code${if (why.isNotBlank()) ": " + why.take(140) else ""})."
                    pause(if (code == 400 || code == 403) 24 * 60 else 30)
                    return@withContext null
                }
            }
        }
        null
    }

    /** KI-Stimme eine Weile auslassen, damit Lucia nicht bei jeder Antwort erneut wartet. */
    private fun pause(minutes: Int) =
        store.blockModel("tts", System.currentTimeMillis() + minutes * 60_000L)

    /** Für den Test-Knopf: probiert die KI-Stimme einmal aus und sagt, ob sie geht. */
    suspend fun test(): String {
        if (!store.aiVoiceOn) return "KI-Stimme ist ausgeschaltet (Tablet-Stimme aktiv)."
        val start = System.currentTimeMillis()
        val ok = synth("Test ${System.currentTimeMillis()}", force = true) != null
        val secs = (System.currentTimeMillis() - start) / 100 / 10.0
        return if (ok) {
            store.blockModel("tts", 0L)
            "✓ KI-Stimme funktioniert (${secs} Sekunden)."
        } else "✗ KI-Stimme: " + problem.ifBlank { "keine Antwort von Google." } + " Lucia spricht dann mit der Tablet-Stimme."
    }

    private var cachedModels: List<String>? = null

    private fun models(deadline: Long): List<String> {
        val found = cachedModels ?: try {
            val (code, text) = request("models?pageSize=200", null, deadline)
            if (code != 200) emptyList() else {
                val arr = JSONObject(text).optJSONArray("models") ?: JSONArray()
                (0 until arr.length()).map { arr.getJSONObject(it).getString("name").removePrefix("models/") }
                    .filter { it.contains("tts") && it.startsWith("gemini") }
                    // Die günstigen "flash"-Modelle zuerst, "pro" ganz hinten
                    .sortedWith(compareBy<String> { it.contains("pro") }.thenBy { !it.contains("flash") })
            }
        } catch (e: Exception) { emptyList() }.also { if (it.isNotEmpty()) cachedModels = it }
        return (listOf(store.ttsModel).filter { it.isNotBlank() } + found + FALLBACK_MODEL).distinct().take(3)
    }

    private fun trimCache() {
        val files = cacheDir.listFiles()?.sortedByDescending { it.lastModified() } ?: return
        var total = 0L
        for (f in files) {
            total += f.length()
            if (total > 40L * 1024 * 1024) f.delete()
        }
    }

    private fun sha1(s: String): String =
        MessageDigest.getInstance("SHA-1").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }

    private fun request(path: String, body: String?, deadline: Long): Pair<Int, String> {
        val remaining = (deadline - System.currentTimeMillis()).toInt()
        if (remaining < 1000) throw IllegalStateException("zu spät")
        val c = URL(api + path).openConnection() as HttpURLConnection
        c.connectTimeout = minOf(6_000, remaining)
        c.readTimeout = remaining
        c.setRequestProperty("x-goog-api-key", store.geminiKey)
        if (body != null) {
            c.requestMethod = "POST"
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            c.outputStream.use { it.write(body.toByteArray()) }
        }
        return try {
            val code = c.responseCode
            val stream = if (code in 200..299) c.inputStream else c.errorStream
            code to (stream?.use { it.readBytes().decodeToString() } ?: "")
        } finally {
            c.disconnect()
        }
    }
}
