package sandolo.api

import r3.org.json.JSONArray
import r3.org.json.JSONObject
import sandolo.config.SandoloConfig
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.io.SequenceInputStream
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpHeaders
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Duration
import java.util.Collections
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

data class DeprecationWarning(
	val model: String?,
	val replacement: String?,
	val message: String
) {
	fun toJson(): JSONObject = JSONObject().apply {
		put("type", "deprecated_model")
		if (model != null) put("model", model)
		if (replacement != null) put("replacement", replacement)
		put("message", message)
	}
}

class VeniceApiException(
	message: String,
	val statusCode: Int? = null,
	val code: String? = null,
	val creditsRefunded: Any? = null,
	val suggestedPrompt: String? = null,
	val recommendedModel: String? = null
) : RuntimeException(message) {
	fun toJson(): JSONObject = JSONObject().apply {
		put("message", message)
		if (statusCode != null) put("statusCode", statusCode)
		if (code != null) put("code", code)
		if (creditsRefunded != null) put("creditsRefunded", creditsRefunded)
		if (suggestedPrompt != null) put("suggestedPrompt", suggestedPrompt)
		if (recommendedModel != null) put("recommendedModel", recommendedModel)
	}
}

data class StreamChunk(
	val content: String? = null,
	val reasoningContent: String? = null,
	val searchResults: JSONArray? = null,
	val finishReason: String? = null,
	val usage: JSONObject? = null,
	val completionId: String? = null
)

sealed class BinaryRetrieveResult {
	data class Status(val json: JSONObject) : BinaryRetrieveResult()
	data class Saved(val file: File, val contentType: String, val sizeBytes: Long) : BinaryRetrieveResult()
}

data class BinaryResponse(
	val bytes: ByteArray,
	val contentType: String,
	val warning: DeprecationWarning?
)

data class JsonResult(
	val json: JSONObject,
	val warning: DeprecationWarning?
)

data class LiveCatalogPayload(
	val models: List<JSONObject>,
	val traits: Map<String, Map<String, String>>,
	val compat: Map<String, Map<String, String>>,
	val styles: List<String>,
	val warnings: List<String>
)

class VeniceClient(
	private val config: SandoloConfig,
	private val baseUrl: String = SandoloConfig.API_BASE_URL
) {
	private val http: HttpClient = HttpClient.newBuilder()
		.connectTimeout(Duration.ofSeconds(25))
		.followRedirects(HttpClient.Redirect.NEVER)
		.build()

	private fun requireKey(): String {
		return config.resolveApiKey().key?.takeIf { it.isNotBlank() }
			?: throw VeniceApiException(
				"No Venice API key configured. Set VENICE_API_KEY, add it in Settings, or configure ~/.venice/config.json.",
				statusCode = 401
			)
	}

	private fun builder(
		endpoint: String,
		authenticated: Boolean = true,
		timeout: Duration = Duration.ofMinutes(3)
	): HttpRequest.Builder {
		val b = HttpRequest.newBuilder(URI.create("$baseUrl$endpoint"))
			.timeout(timeout)
			.header("User-Agent", "sandolo/0.1.0")
		if (authenticated) {
			b.header("Authorization", "Bearer ${requireKey()}")
		}
		return b
	}

	private fun deprecationFrom(headers: HttpHeaders, model: String?): DeprecationWarning? {
		val dep = headers.firstValue("x-venice-deprecated").orElse("")
		if (!dep.equals("true", ignoreCase = true)) return null
		val replacement = headers.firstValue("x-venice-deprecated-replacement").orElse("").takeIf { it.isNotBlank() }
		val msg = "${model ?: "Requested model"} is deprecated" +
			if (replacement != null) "; switch to $replacement." else "."
		return DeprecationWarning(model, replacement, msg)
	}

	private fun parseError(status: Int, body: String): VeniceApiException {
		val trimmed = body.trim()
		if (trimmed.isEmpty()) return VeniceApiException("HTTP $status", statusCode = status)
		val json = runCatching { JSONObject(trimmed) }.getOrNull()
			?: return VeniceApiException(trimmed.take(1000), statusCode = status)
		val errVal = json.opt("error")
		val errObj = errVal as? JSONObject
		val baseMsg = when {
			errVal is String && errVal.isNotBlank() -> errVal
			errObj != null && errObj.optString("message").isNotBlank() -> errObj.optString("message")
			json.optString("message").isNotBlank() -> json.optString("message")
			else -> "HTTP $status"
		}
		val code = errObj?.optString("code")?.takeIf { it.isNotBlank() }
		val reasons = mutableListOf<String>()
		collectDetailReasons(json.opt("details"), emptyList(), reasons)
		val message = buildString {
			append(baseMsg)
			if (reasons.isNotEmpty()) {
				append(":\n")
				reasons.forEach { append("  - ").append(it).append('\n') }
			}
		}.trim().take(1200)
		val creditsRefunded = when {
			json.has("credits_refunded") && !json.isNull("credits_refunded") -> json.get("credits_refunded")
			errObj != null && errObj.has("credits_refunded") && !errObj.isNull("credits_refunded") -> errObj.get("credits_refunded")
			else -> null
		}
		val suggestedPrompt = json.optString("suggested_prompt", "").takeIf { it.isNotBlank() }
			?: errObj?.optString("suggested_prompt", "")?.takeIf { it.isNotBlank() }
		val recommendedModel = json.optString("recommended_model", "").takeIf { it.isNotBlank() }
			?: errObj?.optString("recommended_model", "")?.takeIf { it.isNotBlank() }
		val finalMsg = if (status == 503 && !message.contains("capacity", ignoreCase = true)) {
			"$message (Model temporarily unavailable / at capacity; nothing was charged.)"
		} else {
			message
		}
		return VeniceApiException(finalMsg, status, code, creditsRefunded, suggestedPrompt, recommendedModel)
	}

	private fun collectDetailReasons(node: Any?, path: List<String>, out: MutableList<String>) {
		if (node !is JSONObject || path.size > 10) return
		for (key in node.keys()) {
			val value = node.opt(key)
			if (key == "_errors" && value is JSONArray) {
				for (i in 0 until value.length()) {
					val s = value.optString(i, "").trim()
					if (s.isNotEmpty()) {
						out += if (path.isNotEmpty()) "${path.joinToString(".")}: $s" else s
					}
				}
			} else {
				collectDetailReasons(value, path + key, out)
			}
		}
	}

	private fun checkStatus(status: Int, body: String) {
		if (status in 300..399) {
			throw VeniceApiException("Venice API answered with redirect (HTTP $status); refused for security.", status)
		}
		if (status !in 200..299) {
			throw parseError(status, body)
		}
	}

	private fun getJson(
		endpoint: String,
		authenticated: Boolean = true,
		timeout: Duration = Duration.ofSeconds(60)
	): JsonResult {
		val req = builder(endpoint, authenticated, timeout).GET().build()
		val resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
		checkStatus(resp.statusCode(), resp.body())
		val json = JSONObject(resp.body())
		return JsonResult(json, deprecationFrom(resp.headers(), null))
	}

	private fun postJson(
		endpoint: String,
		body: JSONObject,
		authenticated: Boolean = true,
		timeout: Duration = Duration.ofMinutes(3)
	): JsonResult {
		val model = body.optString("model", "").ifBlank { body.optString("modelId", "") }.takeIf { it.isNotBlank() }
		val req = builder(endpoint, authenticated, timeout)
			.header("Content-Type", "application/json")
			.POST(HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8))
			.build()
		val resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
		checkStatus(resp.statusCode(), resp.body())
		val json = JSONObject(resp.body())
		return JsonResult(json, deprecationFrom(resp.headers(), model))
	}

	private fun postBinary(
		endpoint: String,
		body: JSONObject,
		timeout: Duration = Duration.ofMinutes(3)
	): BinaryResponse {
		val model = body.optString("model", "").ifBlank { body.optString("modelId", "") }.takeIf { it.isNotBlank() }
		val req = builder(endpoint, true, timeout)
			.header("Content-Type", "application/json")
			.POST(HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8))
			.build()
		val resp = http.send(req, HttpResponse.BodyHandlers.ofByteArray())
		if (resp.statusCode() !in 200..299) {
			throw parseError(resp.statusCode(), resp.body().toString(StandardCharsets.UTF_8))
		}
		val ct = resp.headers().firstValue("content-type").orElse("application/octet-stream")
			.substringBefore(';').trim().lowercase()
		return BinaryResponse(resp.body(), ct, deprecationFrom(resp.headers(), model))
	}

	private fun postMultipart(
		endpoint: String,
		fields: List<Pair<String, String>>,
		fileFieldName: String,
		file: File,
		fileMimeType: String,
		model: String?,
		timeout: Duration = Duration.ofMinutes(10)
	): HttpResponse<String> {
		if (!file.isFile) throw VeniceApiException("File not found: ${file.path}")
		val boundary = "----sandolo-${UUID.randomUUID()}"
		val crlf = "\r\n"
		val safeName = file.name.replace(Regex("""[\u0000-\u001f\u007f"\\]"""), "_")
		val prefix = buildString {
			for ((k, v) in fields) {
				append("--").append(boundary).append(crlf)
				append("Content-Disposition: form-data; name=\"").append(k.replace("\"", "\\\"")).append("\"").append(crlf).append(crlf)
				append(v).append(crlf)
			}
			append("--").append(boundary).append(crlf)
			append("Content-Disposition: form-data; name=\"").append(fileFieldName).append("\"; filename=\"").append(safeName).append("\"").append(crlf)
			append("Content-Type: ").append(fileMimeType).append(crlf).append(crlf)
		}.toByteArray(StandardCharsets.UTF_8)
		val suffix = "${crlf}--$boundary--$crlf".toByteArray(StandardCharsets.UTF_8)

		val publisher = HttpRequest.BodyPublishers.ofInputStream {
			val streams: List<InputStream> = listOf(
				ByteArrayInputStream(prefix),
				FileInputStream(file),
				ByteArrayInputStream(suffix)
			)
			SequenceInputStream(Collections.enumeration(streams))
		}
		val req = builder(endpoint, true, timeout)
			.header("Content-Type", "multipart/form-data; boundary=$boundary")
			.POST(publisher)
			.build()
		val resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
		checkStatus(resp.statusCode(), resp.body())
		return resp
	}

	// ── Catalog & Metadata ──────────────────────────────────────────────────

	fun fetchLiveCatalog(): LiveCatalogPayload {
		val warnings = mutableListOf<String>()
		val merged = LinkedHashMap<String, JSONObject>()

		// Base text catalog (first listing wins so typed extras cannot re-type text models)
		val baseResp = getJson("/models", authenticated = config.resolveApiKey().key != null, timeout = Duration.ofSeconds(45))
		val baseArr = baseResp.json.optJSONArray("data") ?: JSONArray()
		for (i in 0 until baseArr.length()) {
			val m = baseArr.optJSONObject(i) ?: continue
			val id = m.optString("id", "")
			if (id.isNotBlank() && !merged.containsKey(id)) {
				merged[id] = JSONObject(m.toString())
			}
		}

		val extraTypes = listOf("image", "inpaint", "upscale", "video", "tts", "asr", "music", "embedding")
		for (type in extraTypes) {
			runCatching {
				val resp = getJson(
					"/models?type=${enc(type)}",
					authenticated = config.resolveApiKey().key != null,
					timeout = Duration.ofSeconds(30)
				)
				val arr = resp.json.optJSONArray("data") ?: JSONArray()
				for (i in 0 until arr.length()) {
					val raw = arr.optJSONObject(i) ?: continue
					val id = raw.optString("id", "")
					if (id.isBlank() || merged.containsKey(id)) continue
					val copy = JSONObject(raw.toString())
					val existingType = copy.optString("type", "").lowercase()
					if (existingType.isEmpty() || existingType == "text") {
						copy.put("type", type)
					}
					merged[id] = copy
				}
			}.onFailure { err ->
				warnings += "models?type=$type: ${err.message}"
			}
		}

		val traits = mutableMapOf<String, Map<String, String>>()
		val compat = mutableMapOf<String, Map<String, String>>()
		for (type in listOf("text", "image", "video", "tts", "asr", "embedding", "music")) {
			runCatching {
				val t = getJson("/models/traits?type=${enc(type)}", authenticated = false, timeout = Duration.ofSeconds(20))
				t.json.optJSONObject("data")?.let { data ->
					traits[type] = data.keys().asSequence().associateWith { data.optString(it) }
				}
			}
			runCatching {
				val c = getJson("/models/compatibility_mapping?type=${enc(type)}", authenticated = false, timeout = Duration.ofSeconds(20))
				c.json.optJSONObject("data")?.let { data ->
					compat[type] = data.keys().asSequence().associateWith { data.optString(it) }
				}
			}
		}

		val styles = runCatching { listImageStyles() }.getOrElse {
			warnings += "image/styles: ${it.message}"
			emptyList()
		}

		return LiveCatalogPayload(
			models = merged.values.toList(),
			traits = traits,
			compat = compat,
			styles = styles,
			warnings = warnings
		)
	}

	fun listImageStyles(): List<String> {
		val resp = getJson("/image/styles", authenticated = false, timeout = Duration.ofSeconds(20))
		val arr = resp.json.optJSONArray("data") ?: return emptyList()
		return (0 until arr.length()).mapNotNull { arr.optString(it, "").takeIf(String::isNotBlank) }
	}

	// ── Chat (Streaming SSE + Non-Streaming) & Responses ───────────────────

	fun streamChatCompletion(
		body: JSONObject,
		isCancelled: () -> Boolean,
		onChunk: (StreamChunk) -> Unit
	): DeprecationWarning? {
		val payload = JSONObject(body.toString())
			.put("stream", true)
			.put("stream_options", JSONObject().put("include_usage", true))
		val model = payload.optString("model", "").takeIf { it.isNotBlank() }

		val req = builder("/chat/completions", true, Duration.ofMinutes(10))
			.header("Content-Type", "application/json")
			.header("Accept", "text/event-stream")
			.POST(HttpRequest.BodyPublishers.ofString(payload.toString(), StandardCharsets.UTF_8))
			.build()

		val resp = http.send(req, HttpResponse.BodyHandlers.ofInputStream())
		val warning = deprecationFrom(resp.headers(), model)
		if (resp.statusCode() !in 200..299) {
			val errBody = resp.body().use { it.readBytes().toString(StandardCharsets.UTF_8) }
			throw parseError(resp.statusCode(), errBody)
		}

		val contentType = resp.headers().firstValue("content-type").orElse("").substringBefore(';').trim().lowercase()
		if (contentType != "text/event-stream") {
			val raw = resp.body().use { it.readBytes().toString(StandardCharsets.UTF_8) }
			// Some proxies or errors reply with JSON even when stream=true
			val json = runCatching { JSONObject(raw) }.getOrNull()
				?: throw VeniceApiException("Expected text/event-stream, got '$contentType': ${raw.take(400)}")
			val choice = json.optJSONArray("choices")?.optJSONObject(0)
			val msg = choice?.optJSONObject("message")
			if (msg != null) {
				val rc = msg.optString("reasoning_content", "").takeIf { it.isNotEmpty() }
				val c = msg.optString("content", "").takeIf { it.isNotEmpty() }
				onChunk(
					StreamChunk(
						content = c,
						reasoningContent = rc,
						finishReason = choice.optString("finish_reason", "").takeIf { it.isNotEmpty() },
						usage = json.optJSONObject("usage"),
						completionId = json.optString("id", "").takeIf { it.isNotEmpty() }
					)
				)
				return warning
			}
			throw parseError(resp.statusCode(), raw)
		}

		resp.body().use { stream ->
			val reader = BufferedReader(InputStreamReader(stream, StandardCharsets.UTF_8))
			var eventType = "message"
			val dataBuf = StringBuilder()
			var sawDone = false

			fun dispatchEvent() {
				val data = dataBuf.toString().trim()
				dataBuf.setLength(0)
				val evType = eventType
				eventType = "message"
				if (data.isEmpty()) return
				if (evType == "error") {
					throw parseError(500, data)
				}
				if (data == "[DONE]") {
					sawDone = true
					return
				}
				val json = runCatching { JSONObject(data) }.getOrNull() ?: return
				if (json.has("error") && !json.isNull("error")) {
					throw parseError(500, data)
				}
				val choice = json.optJSONArray("choices")?.optJSONObject(0)
				val delta = choice?.optJSONObject("delta")
				val content = delta?.opt("content")?.takeIf { it is String } as? String
				val reasoning = delta?.opt("reasoning_content")?.takeIf { it is String } as? String
				val finishReason = choice?.opt("finish_reason")?.takeIf { it is String } as? String
				val usage = json.optJSONObject("usage")
				val completionId = json.optString("id", "").takeIf { it.isNotEmpty() }
				val searchResults = json.optJSONObject("venice_parameters")?.optJSONArray("web_search_citations")
					?: json.optJSONArray("search_results")
					?: delta?.optJSONArray("search_results")
				if (content != null || reasoning != null || finishReason != null || usage != null || searchResults != null) {
					onChunk(
						StreamChunk(
							content = content,
							reasoningContent = reasoning,
							searchResults = searchResults,
							finishReason = finishReason,
							usage = usage,
							completionId = completionId
						)
					)
				}
			}

			while (!isCancelled()) {
				val line = reader.readLine() ?: break
				if (line.isEmpty()) {
					dispatchEvent()
					if (sawDone) break
					continue
				}
				if (line.startsWith(":")) continue
				val colon = line.indexOf(':')
				val field = if (colon >= 0) line.substring(0, colon) else line
				val value = if (colon >= 0) line.substring(colon + 1).removePrefix(" ") else ""
				when (field) {
					"event" -> eventType = value.trim()
					"data" -> {
						if (dataBuf.isNotEmpty()) dataBuf.append('\n')
						dataBuf.append(value)
					}
				}
			}
			if (dataBuf.isNotEmpty() && !sawDone && !isCancelled()) {
				dispatchEvent()
			}
		}
		return warning
	}

	fun chatCompletion(body: JSONObject): JsonResult {
		val payload = JSONObject(body.toString()).put("stream", false)
		return postJson("/chat/completions", payload, timeout = Duration.ofMinutes(5))
	}

	fun createResponse(body: JSONObject): JsonResult =
		postJson("/responses", body, timeout = Duration.ofMinutes(5))

	// ── Image Generation / Edit / Multi-Edit / Upscale / BG-Remove ─────────

	fun generateImage(body: JSONObject): JsonResult =
		postJson("/image/generate", body, timeout = Duration.ofMinutes(4))

	fun editImage(body: JSONObject): BinaryResponse =
		postBinary("/image/edit", body, timeout = Duration.ofMinutes(4))

	fun multiEditImage(body: JSONObject): BinaryResponse =
		postBinary("/image/multi-edit", body, timeout = Duration.ofMinutes(4))

	fun removeBackground(imageBase64: String): BinaryResponse =
		postBinary("/image/background-remove", JSONObject().put("image", imageBase64), timeout = Duration.ofMinutes(3))

	fun upscaleImage(body: JSONObject): BinaryResponse =
		postBinary("/image/upscale", body, timeout = Duration.ofMinutes(4))

	// ── Video Async Queue ───────────────────────────────────────────────────

	fun quoteVideo(body: JSONObject): JsonResult =
		postJson("/video/quote", body, timeout = Duration.ofSeconds(30))

	fun queueVideo(body: JSONObject): JsonResult =
		postJson("/video/queue", body, timeout = Duration.ofMinutes(3))

	fun retrieveVideo(queueId: String, model: String, destFile: File): BinaryRetrieveResult {
		val payload = JSONObject()
			.put("queue_id", queueId)
			.put("model", model)
			.put("delete_media_on_completion", false)
		return retrieveQueuedBinary("/video/retrieve", payload, destFile, expectedKind = "video")
	}

	fun completeVideo(queueId: String, model: String): JsonResult =
		postJson(
			"/video/complete",
			JSONObject().put("queue_id", queueId).put("model", model),
			timeout = Duration.ofSeconds(30)
		)

	fun downloadUrlToFile(url: String, destFile: File, timeout: Duration = Duration.ofMinutes(10)): Pair<String, Long> {
		val uri = URI.create(url)
		if (!uri.scheme.equals("https", ignoreCase = true) && !uri.scheme.equals("http", ignoreCase = true)) {
			throw VeniceApiException("Refusing to download non-HTTP(S) URL.")
		}
		val req = HttpRequest.newBuilder(uri)
			.timeout(timeout)
			.header("User-Agent", "sandolo/0.1.0")
			.GET()
			.build()
		val resp = http.send(req, HttpResponse.BodyHandlers.ofInputStream())
		if (resp.statusCode() !in 200..299) {
			val body = resp.body().use { it.readBytes().take(500).toByteArray().toString(StandardCharsets.UTF_8) }
			throw VeniceApiException("Download failed (HTTP ${resp.statusCode()}): $body", resp.statusCode())
		}
		val ct = resp.headers().firstValue("content-type").orElse("video/mp4").substringBefore(';').trim()
		destFile.parentFile?.mkdirs()
		val tmp = File(destFile.parentFile, "${destFile.name}.part")
		resp.body().use { input ->
			Files.copy(input, tmp.toPath(), StandardCopyOption.REPLACE_EXISTING)
		}
		Files.move(tmp.toPath(), destFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
		return ct to destFile.length()
	}

	// ── Audio TTS / Voice Clone / STT / Music & SFX Queue ───────────────────

	fun textToSpeech(body: JSONObject): BinaryResponse =
		postBinary("/audio/speech", body, timeout = Duration.ofMinutes(3))

	fun cloneVoice(model: String, file: File): JsonResult {
		val resp = postMultipart(
			endpoint = "/audio/voices",
			fields = listOf("model" to model),
			fileFieldName = "file",
			file = file,
			fileMimeType = mimeForFile(file),
			model = model,
			timeout = Duration.ofMinutes(3)
		)
		return JsonResult(JSONObject(resp.body()), deprecationFrom(resp.headers(), model))
	}

	fun transcribe(
		file: File,
		model: String,
		language: String?,
		timestamps: Boolean,
		responseFormat: String
	): JsonResult {
		val fields = mutableListOf(
			"model" to model,
			"response_format" to responseFormat
		)
		if (!language.isNullOrBlank()) fields += "language" to language.trim()
		if (timestamps && responseFormat == "json") {
			fields += "timestamp_granularities[]" to "word"
			fields += "timestamp_granularities[]" to "segment"
		}
		val resp = postMultipart(
			endpoint = "/audio/transcriptions",
			fields = fields,
			fileFieldName = "file",
			file = file,
			fileMimeType = mimeForFile(file),
			model = model,
			timeout = Duration.ofMinutes(10)
		)
		val warning = deprecationFrom(resp.headers(), model)
		val raw = resp.body()
		val json = if (responseFormat == "text") {
			runCatching { JSONObject(raw) }.getOrElse { JSONObject().put("text", raw) }
		} else {
			runCatching { JSONObject(raw) }.getOrElse { JSONObject().put("text", raw) }
		}
		return JsonResult(json, warning)
	}

	fun quoteAudio(body: JSONObject): JsonResult =
		postJson("/audio/quote", body, timeout = Duration.ofSeconds(30))

	fun queueAudio(body: JSONObject): JsonResult =
		postJson("/audio/queue", body, timeout = Duration.ofMinutes(2))

	fun retrieveAudio(queueId: String, model: String, destFile: File): BinaryRetrieveResult {
		val payload = JSONObject()
			.put("queue_id", queueId)
			.put("model", model)
			.put("delete_media_on_completion", false)
		return retrieveQueuedBinary("/audio/retrieve", payload, destFile, expectedKind = "audio")
	}

	fun completeAudio(queueId: String, model: String): JsonResult =
		postJson(
			"/audio/complete",
			JSONObject().put("queue_id", queueId).put("model", model),
			timeout = Duration.ofSeconds(30)
		)

	private fun retrieveQueuedBinary(
		endpoint: String,
		body: JSONObject,
		destFile: File,
		expectedKind: String
	): BinaryRetrieveResult {
		val req = builder(endpoint, true, Duration.ofMinutes(10))
			.header("Content-Type", "application/json")
			.POST(HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8))
			.build()
		val resp = http.send(req, HttpResponse.BodyHandlers.ofInputStream())
		if (resp.statusCode() !in 200..299) {
			val err = resp.body().use { it.readBytes().toString(StandardCharsets.UTF_8) }
			throw parseError(resp.statusCode(), err)
		}
		val ct = resp.headers().firstValue("content-type").orElse("")
			.substringBefore(';').trim().lowercase()

		resp.body().use { stream ->
			val head = ByteArray(16)
			var read = 0
			while (read < head.size) {
				val n = stream.read(head, read, head.size - read)
				if (n <= 0) break
				read += n
			}
			val prefix = head.copyOf(read)
			val firstNonWs = prefix.firstOrNull { (it.toInt() and 0xFF) > 0x20 }
			val looksJson = ct == "application/json" || ct.endsWith("+json") || firstNonWs == '{'.code.toByte()
			if (looksJson && !isMp4Header(prefix)) {
				val rest = stream.readBytes()
				val full = String(prefix + rest, StandardCharsets.UTF_8)
				val json = JSONObject(full)
				return BinaryRetrieveResult.Status(json)
			}

			val finalCt = ct.ifEmpty { if (expectedKind == "video") "video/mp4" else "audio/mpeg" }
			destFile.parentFile?.mkdirs()
			val tmp = File(destFile.parentFile, "${destFile.name}.part")
			tmp.outputStream().use { out ->
				out.write(prefix)
				stream.copyTo(out)
			}
			Files.move(tmp.toPath(), destFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
			return BinaryRetrieveResult.Saved(destFile, finalCt, destFile.length())
		}
	}

	// ── Embeddings, Augment Utilities, Characters, Billing ──────────────────

	fun embeddings(body: JSONObject): JsonResult =
		postJson("/embeddings", body, timeout = Duration.ofMinutes(2))

	fun search(query: String, limit: Int, provider: String): JsonResult =
		postJson(
			"/augment/search",
			JSONObject()
				.put("query", query)
				.put("limit", limit.coerceIn(1, 30))
				.put("search_provider", provider),
			timeout = Duration.ofSeconds(45)
		)

	fun scrape(url: String): JsonResult =
		postJson("/augment/scrape", JSONObject().put("url", url), timeout = Duration.ofSeconds(60))

	fun parseDocument(file: File): JsonResult {
		val resp = postMultipart(
			endpoint = "/augment/text-parser",
			fields = listOf("response_format" to "json"),
			fileFieldName = "file",
			file = file,
			fileMimeType = mimeForFile(file),
			model = null,
			timeout = Duration.ofMinutes(10)
		)
		return JsonResult(JSONObject(resp.body()), null)
	}

	fun listCharacters(
		search: String? = null,
		sortBy: String = "featured",
		limit: Int = 40,
		offset: Int = 0,
		isAdult: Boolean? = null
	): JsonResult {
		val params = mutableListOf(
			"limit=${limit.coerceIn(1, 100)}",
			"offset=${offset.coerceAtLeast(0)}",
			"sortBy=${enc(sortBy)}"
		)
		if (!search.isNullOrBlank()) params += "search=${enc(search)}"
		if (isAdult != null) params += "isAdult=$isAdult"
		return getJson("/characters?${params.joinToString("&")}", timeout = Duration.ofSeconds(30))
	}

	fun getCharacter(slug: String): JsonResult =
		getJson("/characters/${enc(slug)}", timeout = Duration.ofSeconds(30))

	fun getBalance(): JsonResult =
		getJson("/billing/balance", timeout = Duration.ofSeconds(20))

	fun getUsageHistory(pageSize: Int = 50): JsonResult =
		getJson("/billing/usage-history?pageSize=${pageSize.coerceIn(1, 1000)}", timeout = Duration.ofSeconds(30))

	fun getRateLimits(): JsonResult =
		getJson("/api_keys/rate_limits", timeout = Duration.ofSeconds(20))

	fun listCryptoNetworks(): JsonResult =
		getJson("/crypto/rpc/networks", authenticated = false, timeout = Duration.ofSeconds(20))

	companion object {
		private fun enc(v: String): String = URLEncoder.encode(v, StandardCharsets.UTF_8)

		fun isMp4Header(bytes: ByteArray): Boolean {
			if (bytes.size < 8) return false
			return bytes[4] == 'f'.code.toByte() &&
				bytes[5] == 't'.code.toByte() &&
				bytes[6] == 'y'.code.toByte() &&
				bytes[7] == 'p'.code.toByte()
		}

		fun detectImageExtension(bytes: ByteArray, fallback: String = "png"): String {
			if (bytes.size >= 4 &&
				(bytes[0].toInt() and 0xFF) == 0x89 &&
				bytes[1] == 'P'.code.toByte() &&
				bytes[2] == 'N'.code.toByte() &&
				bytes[3] == 'G'.code.toByte()
			) return "png"
			if (bytes.size >= 3 &&
				(bytes[0].toInt() and 0xFF) == 0xFF &&
				(bytes[1].toInt() and 0xFF) == 0xD8 &&
				(bytes[2].toInt() and 0xFF) == 0xFF
			) return "jpg"
			if (bytes.size >= 12 &&
				bytes.copyOfRange(0, 4).toString(StandardCharsets.US_ASCII) == "RIFF" &&
				bytes.copyOfRange(8, 12).toString(StandardCharsets.US_ASCII) == "WEBP"
			) return "webp"
			return fallback
		}

		fun extensionForAudioContentType(contentType: String, fallback: String = "mp3"): String =
			when (contentType.lowercase().substringBefore(';').trim()) {
				"audio/mpeg", "audio/mp3" -> "mp3"
				"audio/wav", "audio/x-wav", "audio/wave" -> "wav"
				"audio/flac" -> "flac"
				"audio/ogg", "audio/opus" -> "opus"
				"audio/aac", "audio/mp4" -> "aac"
				"audio/pcm" -> "pcm"
				else -> fallback
			}

		fun mimeForFile(file: File): String = when (file.extension.lowercase()) {
			"png" -> "image/png"
			"jpg", "jpeg" -> "image/jpeg"
			"webp" -> "image/webp"
			"gif" -> "image/gif"
			"mp3" -> "audio/mpeg"
			"wav", "wave" -> "audio/wav"
			"flac" -> "audio/flac"
			"ogg", "oga" -> "audio/ogg"
			"opus" -> "audio/opus"
			"m4a" -> "audio/mp4"
			"aac" -> "audio/aac"
			"mp4" -> "video/mp4"
			"mov" -> "video/quicktime"
			"webm" -> "video/webm"
			"pdf" -> "application/pdf"
			"docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
			"pptx" -> "application/vnd.openxmlformats-officedocument.presentationml.presentation"
			"xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
			"txt", "md", "csv", "json", "xml", "log" -> "text/plain"
			else -> "application/octet-stream"
		}
	}
}
