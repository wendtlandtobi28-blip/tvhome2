package de.tobi.jarvis

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Zweites kostenloses Gehirn: Groq (api.groq.com). Sehr schnell, kostenloser Tarif mit Limits pro Modell.
 * Spricht die OpenAI-kompatible Schnittstelle. Bei einem Problem wird eine Ausnahme geworfen,
 * damit Anna sofort auf Gemini ausweichen kann.
 */
class GroqBrain(private val store: Store, private val tools: Tools) {
    private val api = "https://api.groq.com/openai/v1/"
    @Volatile private var deadline = 0L
    @Volatile var lastGood = ""
    private var cachedModels: List<String>? = null

    companion object {
        /** Bewährte Modelle, zuverlässigste zuerst (gutes Deutsch, sauberes Werkzeug-Benutzen). */
        val PREFERRED = listOf(
            "llama-3.3-70b-versatile",
            "moonshotai/kimi-k2-instruct-0905",
            "moonshotai/kimi-k2-instruct",
            "openai/gpt-oss-120b",
            "meta-llama/llama-4-maverick-17b-128e-instruct",
            "meta-llama/llama-4-scout-17b-16e-instruct",
            "openai/gpt-oss-20b",
            "llama-3.1-8b-instant",
        )
    }

    private val internetSearch = ToolSpec(
        "internet_search",
        "Sucht aktuelle Informationen im Internet. Nur benutzen, wenn weather, news und wikipedia nicht reichen.",
        mapOf("query" to mapOf("type" to "string", "description" to "Wonach gesucht wird, als vollständige Frage")),
        listOf("query")
    )

    /** Beantwortet die Frage innerhalb von [budgetMs]. Wirft bei Problemen eine Ausnahme. */
    fun ask(history: List<Turn>, question: String, conversationId: Long, budgetMs: Long): String {
        deadline = System.currentTimeMillis() + budgetMs
        var searchesLeft = 1
        val messages = JSONArray()
        messages.put(JSONObject().put("role", "system").put("content", systemPrompt(store)))
        history.takeLast(10).forEach { t ->
            messages.put(JSONObject().put("role", if (t.role == "user") "user" else "assistant").put("content", t.text))
        }
        messages.put(JSONObject().put("role", "user").put("content", withDate(question)))
        val toolList = JSONArray()
        val decl = tools.geminiDeclarations(listOf(internetSearch))
        for (i in 0 until decl.length()) toolList.put(JSONObject().put("type", "function").put("function", decl.getJSONObject(i)))

        for (round in 0 until 3) {
            val body = JSONObject()
                .put("messages", messages)
                .put("tools", toolList)
                // In der letzten Runde keine Werkzeuge mehr: dann muss eine Antwort kommen
                .put("tool_choice", if (round == 2) "none" else "auto")
                .put("max_completion_tokens", 500)
                .put("temperature", 0.6)
            val res = generate(body)
            val msg = res.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")
                ?: throw IllegalStateException("leere Antwort")
            val calls = msg.optJSONArray("tool_calls")
            if (calls == null || calls.length() == 0) {
                val text = msg.optString("content").replace(Regex("(?s)<think>.*?</think>"), "").trim()
                if (text.isBlank()) throw IllegalStateException("leere Antwort")
                return text
            }
            val assistant = JSONObject().put("role", "assistant").put("tool_calls", calls)
            if (!msg.isNull("content")) assistant.put("content", msg.optString("content"))
            messages.put(assistant)
            for (i in 0 until calls.length()) {
                val call = calls.getJSONObject(i)
                val fn = call.optJSONObject("function") ?: continue
                val name = fn.optString("name")
                val args = try { JSONObject(fn.optString("arguments").ifBlank { "{}" }) } catch (e: Exception) { JSONObject() }
                val result = if (name == internetSearch.name) {
                    if (searchesLeft-- > 0) { tools.status("Suche kurz im Internet …"); search(args.optString("query")) }
                    else "Keine weitere Suche. Antworte jetzt mit dem, was du weißt."
                } else tools.run(name, toMap(args), conversationId)
                messages.put(JSONObject().put("role", "tool").put("tool_call_id", call.optString("id")).put("content", result))
            }
        }
        throw TooSlow()
    }

    /** Internetsuche über Groqs eigenes Such-Modell (kostenlos, mit eigenem Limit). */
    private fun search(query: String): String {
        val outer = deadline
        deadline = minOf(outer, System.currentTimeMillis() + 10_000)
        return try {
            for (model in listOf("groq/compound-mini", "groq/compound")) {
                if (System.currentTimeMillis() > store.modelBlockedUntil("groq:$model")) {
                    val body = JSONObject()
                        .put("model", model)
                        .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content",
                            "Heute ist ${todayText()}. Suche kurz im Internet nach dem aktuellsten Stand und nenne auf Deutsch in höchstens drei Sätzen die wichtigsten Fakten: $query")))
                        .put("max_completion_tokens", 400)
                    val (code, text) = request("chat/completions", body.toString())
                    if (code == 200) {
                        val answer = JSONObject(text).optJSONArray("choices")?.optJSONObject(0)
                            ?.optJSONObject("message")?.optString("content").orEmpty().trim()
                        if (answer.isNotBlank()) return answer
                    } else {
                        store.blockModel("groq:$model", System.currentTimeMillis() + if (code == 429) 60_000L else 3600_000L)
                    }
                }
            }
            "Die Internetsuche ist gerade nicht verfügbar."
        } catch (e: Exception) {
            "Die Internetsuche ist gerade nicht verfügbar."
        } finally {
            deadline = outer
        }
    }

    /** Probiert die Modelle der Reihe nach, bis eins antwortet. */
    private fun generate(base: JSONObject): JSONObject {
        var limit = false
        var overload = false
        var lastError = "kein Groq-Modell verfügbar"
        val now = System.currentTimeMillis()
        val list = models().filter { store.modelBlockedUntil("groq:$it") < now }
        for (model in list) {
            if (deadline - System.currentTimeMillis() < 2000) throw TooSlow()
            val body = JSONObject(base.toString()).put("model", model)
            if (model.startsWith("openai/gpt-oss")) body.put("reasoning_effort", "low")
            val (code, text) = try {
                request("chat/completions", body.toString())
            } catch (e: java.net.SocketTimeoutException) {
                throw TooSlow()
            }
            when {
                code == 200 -> { lastGood = model; return JSONObject(text) }
                code == 401 || code == 403 -> throw BadKey()
                code == 429 -> {
                    limit = true
                    val perDay = text.contains("per day", true) || text.contains("(RPD)") || text.contains("(TPD)")
                    store.blockModel("groq:$model", System.currentTimeMillis() + if (perDay) 3 * 3600_000L else 30_000L)
                }
                code == 404 || text.contains("model_not_found") || text.contains("decommissioned") -> {
                    store.blockModel("groq:$model", System.currentTimeMillis() + 7 * 24 * 3600_000L)
                    cachedModels = null
                }
                code >= 500 -> {
                    overload = true
                    store.blockModel("groq:$model", System.currentTimeMillis() + 2 * 60_000L)
                }
                // Zu große Anfrage oder fehlerhafter Werkzeug-Aufruf: nächstes Modell versuchen
                else -> lastError = "Groq-Fehler $code bei $model: " +
                    Regex("\"message\":\\s*\"([^\"]{0,140})").find(text)?.groupValues?.get(1).orEmpty()
            }
        }
        if (overload) throw Overloaded()
        if (limit) throw FreeLimitReached()
        throw IllegalStateException(lastError)
    }

    /** Verfügbare Modelle bei Groq, die bewährten zuerst. */
    private fun models(): List<String> {
        val found = cachedModels ?: try {
            val (code, text) = request("models", null)
            if (code != 200) emptyList() else {
                val arr = JSONObject(text).optJSONArray("data") ?: JSONArray()
                (0 until arr.length()).map { arr.getJSONObject(it).optString("id") }
            }
        } catch (e: Exception) { emptyList() }.also { if (it.isNotEmpty()) cachedModels = it }
        if (found.isEmpty()) return PREFERRED
        val good = PREFERRED.filter { it in found }
        return good.ifEmpty { PREFERRED }
    }

    /** Kurze Testanfrage für den Knopf in den Einstellungen. */
    fun test(): String {
        if (store.groqKey.isBlank()) return ""
        deadline = System.currentTimeMillis() + 20_000
        return try {
            generate(JSONObject()
                .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", "Antworte nur mit dem Wort: Bereit")))
                .put("max_completion_tokens", 20))
            "✓ Groq funktioniert kostenlos (Modell: $lastGood)."
        } catch (e: BadKey) {
            "✗ Groq lehnt den Schlüssel ab. Bitte neu kopieren (beginnt mit gsk_)."
        } catch (e: FreeLimitReached) {
            "✗ Groq meldet gerade ein Limit. In ein paar Minuten erneut testen."
        } catch (e: Overloaded) {
            "✗ Groq ist gerade überlastet. Später erneut testen."
        } catch (e: TooSlow) {
            "✗ Groq antwortet gerade nicht rechtzeitig."
        } catch (e: java.io.IOException) {
            "✗ Groq nicht erreichbar (Internet?)."
        } catch (e: Exception) {
            "✗ Groq: ${e.message}"
        }
    }

    private fun toMap(o: JSONObject): Map<String, Any?> =
        o.keys().asSequence().associateWith { k -> o.get(k).let { if (it == JSONObject.NULL) null else it } }

    private fun request(path: String, body: String?): Pair<Int, String> {
        val remaining = (deadline - System.currentTimeMillis()).toInt()
        if (remaining < 1000) throw TooSlow()
        val c = URL(api + path).openConnection() as HttpURLConnection
        c.connectTimeout = minOf(6_000, remaining)
        c.readTimeout = remaining
        c.setRequestProperty("Authorization", "Bearer ${store.groqKey}")
        c.setRequestProperty("User-Agent", "AnnaTabletApp/1.0")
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
