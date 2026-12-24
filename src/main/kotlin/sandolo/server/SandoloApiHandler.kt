package sandolo.server

import org.nanohttpd.protocols.http.response.Response
import r3.content.Content
import r3.content.FileContent
import r3.content.JsonContent
import r3.http.ContentHandler
import r3.org.json.JSONArray
import r3.org.json.JSONObject
import r3.source.readString
import sandolo.api.BinaryRetrieveResult
import sandolo.api.DeprecationWarning
import sandolo.api.VeniceApiException
import sandolo.api.VeniceClient
import sandolo.config.PreferenceStore
import sandolo.config.SandoloConfig
import sandolo.models.ModelCatalog
import sandolo.session.ActiveJob
import sandolo.session.CellRecord
import sandolo.session.SandoloSession
import java.awt.Desktop
import java.io.File
import java.net.URI
import java.util.Base64
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class SandoloApiHandler(
	private val config: SandoloConfig,
	private val prefs: PreferenceStore,
	private val catalog: ModelCatalog,
	private val client: VeniceClient,
	private val session: SandoloSession,
	private val openNativeWindow: ((urlPath: String, title: String) -> Boolean)? = null,
	private val sendToAll: (JSONObject) -> Unit
) : ContentHandler {

	private val pool = Executors.newCachedThreadPool { r ->
		Thread(r, "sandolo-worker").apply { isDaemon = true }
	}
	private val catalogRefreshing = AtomicBoolean(false)

	init {
		session.onJobsChanged = { count ->
			sendToAll(
				JSONObject()
					.put("event", "jobs_changed")
					.put("runningJobs", count)
					.put("jobs", JSONArray(session.listActiveJobs().map { it.toJson() }))
			)
		}
	}

	private fun jsonOk(build: JSONObject.() -> Unit = {}): Content =
		JsonContent(JSONObject().put("ok", true).apply(build).toString())

	private fun jsonErr(message: String, extra: JSONObject? = null): Content {
		val obj = JSONObject().put("ok", false).put("error", message)
		if (extra != null) {
			for (k in extra.keys()) obj.put(k, extra.get(k))
		}
		return JsonContent(obj.toString())
	}

	override fun handle(header: JSONObject, content: Content?): Content? {
		if (header.optString("type") == "websocket") {
			return handleWebSocket(content)
		}
		val path = header.optString("path", "")
		return try {
			when (path) {
				"/api/init" -> handleInit()
				"/api/models" -> jsonOk { put("catalog", catalog.toPayloadJson(prefs)) }
				"/api/models/refresh" -> handleRefreshModels()
				"/api/prefs" -> handleUpdatePrefs(content)
				"/api/prefs/favorite" -> handleToggleFavorite(content)
				"/api/settings" -> handleSettings(content)
				"/api/balance" -> handleBalance()
				"/api/characters" -> handleCharacters(header)
				"/api/quote" -> handleQuote(content)
				"/api/upload" -> handleUpload(content)
				"/api/voice/clone" -> handleCloneVoice(content)
				"/api/run" -> handleRun(content)
				"/api/job/resume" -> handleResumeJob(content)
				"/api/cancel" -> handleCancel(content)
				"/api/cell" -> handleGetCell(header)
				"/api/cell/delete" -> handleDeleteCell(content)
				"/api/cell/popout" -> handlePopout(content)
				"/api/prompt/insert" -> handlePromptInsert(content)
				"/api/clear" -> {
					session.clearCells()
					jsonOk()
				}
				"/api/open-file" -> handleOpenFile(content)
				"/api/open-url" -> handleOpenUrl(content)
				"/api/media" -> handleMedia(header)
				else -> null
			}
		} catch (e: VeniceApiException) {
			jsonErr(e.message ?: "Venice API error", e.toJson())
		} catch (e: Exception) {
			jsonErr(e.message ?: e::class.simpleName ?: "Server error")
		}
	}

	private fun handleWebSocket(content: Content?): Content? {
		val text = content?.readString() ?: return null
		val msg = runCatching { JSONObject(text) }.getOrNull() ?: return null
		return when (msg.optString("action")) {
			"cancel" -> {
				val cellId = msg.optInt("cellId", -1)
				jsonOk { put("cancelled", session.cancelJob(cellId)) }
			}
			else -> null
		}
	}

	override fun onResponse(header: JSONObject, response: Response) {
		val path = header.optString("path", "")
		if (path == "/api/media") {
			response.addHeader("Cache-Control", "private, max-age=3600")
		} else if (path.startsWith("/api/")) {
			response.addHeader("Cache-Control", "no-store")
		}
	}

	// ── Init / Settings / Prefs / Catalog ───────────────────────────────────

	private fun handleInit(): Content {
		val cellsArr = JSONArray()
		for (c in session.listCells()) cellsArr.put(c.toJson())
		return jsonOk {
			put("apiKey", config.apiKeyStatusJson())
			put("outputsDir", config.outputsDir().path)
			put("prefs", prefs.snapshot())
			put("catalog", catalog.toPayloadJson(prefs))
			put("history", JSONArray(session.listHistory()))
			put("runningJobs", session.listActiveJobs().size)
			put("jobs", JSONArray(session.listActiveJobs().map { it.toJson() }))
			put("cells", cellsArr)
		}
	}

	fun refreshCatalogAsync() {
		if (!catalogRefreshing.compareAndSet(false, true)) return
		try {
			val live = client.fetchLiveCatalog()
			if (live.models.isNotEmpty()) {
				catalog.updateLive(live.models, live.traits, live.compat, live.styles)
				sendToAll(
					JSONObject()
						.put("event", "catalog_updated")
						.put("catalog", catalog.toPayloadJson(prefs))
						.put("warnings", JSONArray(live.warnings))
				)
			}
		} catch (_: Throwable) {
			// Fallback catalog from models.txt / cache remains active
		} finally {
			catalogRefreshing.set(false)
		}
	}

	private fun handleRefreshModels(): Content {
		val live = client.fetchLiveCatalog()
		catalog.updateLive(live.models, live.traits, live.compat, live.styles)
		val payload = catalog.toPayloadJson(prefs)
		sendToAll(
			JSONObject()
				.put("event", "catalog_updated")
				.put("catalog", payload)
				.put("warnings", JSONArray(live.warnings))
		)
		return jsonOk {
			put("catalog", payload)
			put("warnings", JSONArray(live.warnings))
		}
	}

	private fun handleUpdatePrefs(content: Content?): Content {
		val body = parseBody(content)
		val updated = prefs.patch(body)
		return jsonOk { put("prefs", updated) }
	}

	private fun handleToggleFavorite(content: Content?): Content {
		val body = parseBody(content)
		val modelId = body.optString("modelId", "").trim()
		if (modelId.isEmpty()) return jsonErr("Missing modelId")
		val isFav = prefs.toggleFavorite(modelId)
		return jsonOk {
			put("modelId", modelId)
			put("favorite", isFav)
			put("prefs", prefs.snapshot())
		}
	}

	private fun handleSettings(content: Content?): Content {
		val body = parseBody(content)
		if (body.has("apiKey")) {
			val raw = if (body.isNull("apiKey")) null else body.optString("apiKey", "")
			config.setApiKey(raw)
		}
		if (body.has("outputsDir")) {
			val raw = if (body.isNull("outputsDir")) null else body.optString("outputsDir", "")
			config.setOutputsDir(raw)
		}
		if (body.has("maxUsdCap") || body.has("autoCleanupRemote") || body.has("privacyOnly")) {
			prefs.patch(body)
		}
		return jsonOk {
			put("apiKey", config.apiKeyStatusJson())
			put("outputsDir", config.outputsDir().path)
			put("prefs", prefs.snapshot())
		}
	}

	private fun fetchBalancePayload(): JSONObject {
		val limits = runCatching { client.getRateLimits().json.optJSONObject("data") }.getOrNull()
		var billingErr: VeniceApiException? = null
		val bal: JSONObject? = try {
			client.getBalance().json
		} catch (e: VeniceApiException) {
			if (e.statusCode == 401 || e.statusCode == 403) {
				billingErr = e
				null
			} else {
				throw e
			}
		}

		if (bal != null) {
			return JSONObject()
				.put("source", "billing")
				.put("balance", bal)
				.apply { if (limits != null) put("rateLimits", limits) }
		}

		if (limits != null) {
			val rawBalances = limits.optJSONObject("balances") ?: JSONObject()
			val normalizedBalances = JSONObject()
			if (rawBalances.has("USD") && !rawBalances.isNull("USD")) {
				normalizedBalances.put("usd", rawBalances.get("USD"))
			}
			if (rawBalances.has("DIEM") && !rawBalances.isNull("DIEM")) {
				normalizedBalances.put("diem", rawBalances.get("DIEM"))
			}
			val fallbackBal = JSONObject().put("balances", normalizedBalances)
			return JSONObject()
				.put("source", "rate_limits")
				.put("balance", fallbackBal)
				.put("rateLimits", limits)
				.put("note", "Showing balances from /api_keys/rate_limits (your key is an Inference key; full billing details require an Admin key).")
		}

		throw billingErr ?: VeniceApiException("Unable to fetch balance or rate limits.")
	}

	private fun handleBalance(): Content {
		val payload = fetchBalancePayload()
		return jsonOk {
			for (k in payload.keys()) put(k, payload.get(k))
		}
	}

	private fun handleCharacters(header: JSONObject): Content {
		val search = queryParam(header, "search").takeIf { it.isNotBlank() }
		val sortBy = queryParam(header, "sortBy").ifBlank { "featured" }
		val limit = queryParam(header, "limit").toIntOrNull() ?: 40
		val offset = queryParam(header, "offset").toIntOrNull() ?: 0
		val isAdultRaw = queryParam(header, "isAdult")
		val isAdult = when (isAdultRaw.lowercase()) {
			"true" -> true
			"false" -> false
			else -> null
		}
		val resp = client.listCharacters(search = search, sortBy = sortBy, limit = limit, offset = offset, isAdult = isAdult).json
		return jsonOk {
			put("characters", resp.optJSONArray("data") ?: JSONArray())
		}
	}

	// ── Quotes / Upload / Voice Clone ───────────────────────────────────────

	private fun handleQuote(content: Content?): Content {
		val body = parseBody(content)
		val mode = body.optString("mode", "")
		val subMode = body.optString("subMode", "")
		val model = body.optString("model", "").trim()
		val params = body.optJSONObject("params") ?: JSONObject()
		val prompt = body.optString("prompt", "")
		if (model.isEmpty()) return jsonErr("Missing model")

		return when {
			mode == "video" -> {
				val q = JSONObject().put("model", model)
				if (subMode == "upscale") {
					q.put("upscale_factor", params.optInt("upscaleFactor", 2))
					val srcUrl = params.optString("videoUrl", "").trim()
					if (srcUrl.startsWith("http")) q.put("video_url", srcUrl)
				} else {
					params.optString("duration").takeIf { it.isNotBlank() }?.let { q.put("duration", it) }
					params.optString("aspectRatio").takeIf { it.isNotBlank() }?.let { q.put("aspect_ratio", it) }
					params.optString("resolution").takeIf { it.isNotBlank() }?.let { q.put("resolution", it) }
					if (params.has("audio") && !params.isNull("audio")) q.put("audio", params.optBoolean("audio"))
				}
				val res = client.quoteVideo(q).json
				jsonOk { put("quote", res.optDouble("quote", Double.NaN)) }
			}
			mode == "audio" && subMode == "music" -> {
				val q = JSONObject().put("model", model)
				val dur = params.optInt("durationSeconds", 0)
				if (dur > 0) q.put("duration_seconds", dur)
				val spec = catalog.find(model)
				val pricing = spec?.pricing
				if (pricing != null && pricing.has("per_thousand_characters")) {
					q.put("character_count", prompt.length.coerceAtLeast(1))
				} else if (prompt.isNotEmpty() && dur <= 0) {
					q.put("character_count", prompt.length)
				}
				val res = client.quoteAudio(q).json
				jsonOk { put("quote", res.optDouble("quote", Double.NaN)) }
			}
			else -> jsonErr("Quotes are supported for video and music/SFX modes")
		}
	}

	private fun handleUpload(content: Content?): Content {
		val body = parseBody(content)
		val localPath = body.optString("localPath", "").trim()
		if (localPath.isNotEmpty()) {
			val file = File(localPath)
			if (!file.isFile) return jsonErr("File not found: $localPath")
			val id = session.registerMedia(file)
			return jsonOk {
				put("mediaId", id)
				put("mediaUrl", "/api/media?id=$id")
				put("filePath", file.absolutePath)
				put("name", file.name)
				put("mimeType", VeniceClient.mimeForFile(file))
				put("kind", mediaKindOf(file))
				put("sizeBytes", file.length())
			}
		}

		val filename = body.optString("name", "upload.bin").replace(Regex("""[^a-zA-Z0-9._-]"""), "_")
		val dataUrl = body.optString("dataBase64", "")
		if (dataUrl.isBlank()) return jsonErr("Missing upload data")
		val cleanB64 = dataUrl.substringAfter(",", dataUrl).trim()
		val bytes = Base64.getDecoder().decode(cleanB64)
		val ext = filename.substringAfterLast('.', "bin").lowercase()
		val saved = session.saveOutputBytes("upload", ext, bytes, subdir = "_uploads")
		val id = session.registerMedia(saved)
		return jsonOk {
			put("mediaId", id)
			put("mediaUrl", "/api/media?id=$id")
			put("filePath", saved.absolutePath)
			put("name", filename)
			put("mimeType", VeniceClient.mimeForFile(saved))
			put("kind", mediaKindOf(saved))
			put("sizeBytes", saved.length())
		}
	}

	private fun handleCloneVoice(content: Content?): Content {
		val body = parseBody(content)
		val model = body.optString("model", "tts-chatterbox-hd").ifBlank { "tts-chatterbox-hd" }
		val mediaId = body.optString("mediaId", "")
		val label = body.optString("label", "Cloned voice").trim()
		val file = session.mediaFile(mediaId) ?: return jsonErr("Reference audio file not found")
		val resp = client.cloneVoice(model, file).json
		val voiceId = resp.optString("id", "").ifBlank { return jsonErr("API did not return a cloned voice id") }
		prefs.recordClonedVoice(model, voiceId, label)
		return jsonOk {
			put("voiceId", voiceId)
			put("model", resp.optString("model", model))
			put("prefs", prefs.snapshot())
		}
	}

	// ── Unified Cell Execution & Slash Commands ─────────────────────────────

	private fun handleRun(content: Content?): Content {
		val body = parseBody(content)
		val rawPrompt = body.optString("prompt", "")
		var mode = body.optString("mode", "chat").lowercase().ifBlank { "chat" }
		var subMode = body.optString("subMode", "").lowercase()
		var model = body.optString("model", "").trim()
		var prompt = rawPrompt
		val params = JSONObject((body.optJSONObject("params") ?: JSONObject()).toString())
		val attachments = body.optJSONArray("attachments") ?: JSONArray()
		val parentCellId = if (body.has("parentCellId") && !body.isNull("parentCellId")) body.optInt("parentCellId") else null

		// Intercept slash commands for Mathematica-style console speed
		val slash = parseSlashCommand(rawPrompt.trim())
		if (slash != null) {
			val (cmd, rest) = slash
			when (cmd) {
				"clear" -> {
					session.clearCells()
					sendToAll(JSONObject().put("event", "notebook_cleared"))
					return jsonOk { put("cleared", true) }
				}
				"help" -> {
					session.recordHistory(rawPrompt)
					val id = runImmediateCell("tools", "help", "", rawPrompt) {
						JSONObject().put("kind", "help")
					}
					return jsonOk { put("cellId", id) }
				}
				"img", "image" -> { mode = "image"; subMode = "generate"; prompt = rest; model = "" }
				"edit" -> { mode = "edit"; subMode = if (attachments.length() > 1) "multi_edit" else "edit"; prompt = rest; model = "" }
				"multiedit" -> { mode = "edit"; subMode = "multi_edit"; prompt = rest; model = "" }
				"upscale" -> { mode = "edit"; subMode = "upscale"; prompt = rest; model = "" }
				"bg", "bgremove" -> { mode = "edit"; subMode = "bg_remove"; prompt = rest; model = "" }
				"vid", "video", "t2v" -> { mode = "video"; subMode = "t2v"; prompt = rest; model = "" }
				"i2v" -> { mode = "video"; subMode = "i2v"; prompt = rest; model = "" }
				"r2v" -> { mode = "video"; subMode = "r2v"; prompt = rest; model = "" }
				"v2v" -> { mode = "video"; subMode = "v2v"; prompt = rest; model = "" }
				"extend" -> { mode = "video"; subMode = "extend"; prompt = rest; model = "" }
				"vupscale" -> { mode = "video"; subMode = "upscale"; prompt = rest; model = "" }
				"tts", "speak" -> { mode = "audio"; subMode = "tts"; prompt = rest; model = "" }
				"music", "sfx" -> { mode = "audio"; subMode = "music"; prompt = rest; model = "" }
				"stt", "transcribe" -> { mode = "audio"; subMode = "stt"; prompt = rest; model = "" }
				"search" -> { mode = "tools"; subMode = "search"; prompt = rest; model = "" }
				"scrape" -> { mode = "tools"; subMode = "scrape"; prompt = rest; model = "" }
				"parse" -> { mode = "tools"; subMode = "parse"; prompt = rest; model = "" }
				"embed", "embeddings" -> { mode = "tools"; subMode = "embed"; prompt = rest; model = "" }
				"responses", "resp" -> { mode = "tools"; subMode = "responses"; prompt = rest; model = "" }
				"balance", "billing" -> { mode = "tools"; subMode = "balance"; prompt = rest; model = "" }
				"usage" -> { mode = "tools"; subMode = "usage"; prompt = rest; model = "" }
				"characters", "char" -> { mode = "tools"; subMode = "characters"; prompt = rest; model = "" }
				"models" -> { mode = "tools"; subMode = "models"; prompt = rest; model = "" }
				"traits" -> { mode = "tools"; subMode = "traits"; prompt = rest; model = "" }
				"compat" -> { mode = "tools"; subMode = "compat"; prompt = rest; model = "" }
				"crypto", "rpc" -> { mode = "tools"; subMode = "crypto"; prompt = rest; model = "" }
			}
		}

		if (subMode.isEmpty()) {
			subMode = when (mode) {
				"chat" -> "chat"
				"image" -> "generate"
				"edit" -> "edit"
				"video" -> "t2v"
				"audio" -> "tts"
				"tools" -> "search"
				else -> "chat"
			}
		}

		// Expand @N cell references inside prompt for attachment-requiring modes if none explicitly attached
		val resolvedAttachments = resolveAttachments(attachments, prompt, mode, subMode)

		// Remember active model preference when chosen explicitly
		val modeKey = modeKeyFor(mode, subMode)
		if (model.isBlank() && modeKey != null) {
			model = catalog.defaultModelFor(modeKey, prefs).orEmpty()
		}
		if (model.isNotBlank() && modeKey != null) {
			prefs.setModelFor(modeKey, model)
		}

		// Basic validation before spawning cell
		if (mode == "chat" && prompt.isBlank() && resolvedAttachments.isEmpty()) {
			return jsonErr("Enter a message or attach a file.")
		}
		if (mode == "image" && prompt.isBlank()) {
			return jsonErr("Enter an image prompt.")
		}
		if (mode == "audio" && subMode == "tts" && prompt.isBlank()) {
			return jsonErr("Enter text to speak.")
		}
		if (mode == "audio" && subMode == "music" && prompt.isBlank()) {
			return jsonErr("Enter a music or sound effect prompt.")
		}

		session.recordHistory(rawPrompt.ifBlank { "/$subMode" })

		val cellId = session.allocateCellId()
		val job = ActiveJob("job-$cellId", cellId, "$mode/$subMode", prompt.take(80).ifBlank { subMode })
		session.registerJob(job)

		val initial = CellRecord(
			id = cellId,
			mode = mode,
			subMode = subMode,
			model = model,
			prompt = prompt,
			status = "running",
			view = JSONObject().put("kind", if (mode == "chat") "chat" else "running").put("content", ""),
			parentCellId = parentCellId,
			params = params
		)
		session.upsertCell(initial, persist = false)
		sendToAll(JSONObject().put("event", "cell_started").put("cell", initial.toJson()))

		pool.submit {
			val startMs = System.currentTimeMillis()
			try {
				val outcome = executeCell(
					cellId = cellId,
					mode = mode,
					subMode = subMode,
					model = model,
					prompt = prompt,
					params = params,
					attachments = resolvedAttachments,
					parentCellId = parentCellId,
					job = job
				)
				val elapsed = System.currentTimeMillis() - startMs
				val done = initial.copy(
					model = outcome.effectiveModel ?: model,
					status = if (job.cancelFlag.get()) "cancelled" else "ok",
					durationMs = elapsed,
					view = outcome.view,
					warnings = outcome.warnings,
					pendingJob = null
				)
				session.upsertCell(done, persist = true)
				sendToAll(JSONObject().put("event", "cell_completed").put("cell", done.toJson()))
			} catch (e: VeniceApiException) {
				val elapsed = System.currentTimeMillis() - startMs
				val errRec = initial.copy(
					status = if (job.cancelFlag.get()) "cancelled" else "error",
					durationMs = elapsed,
					error = e.toJson(),
					pendingJob = null
				)
				session.upsertCell(errRec, persist = true)
				sendToAll(JSONObject().put("event", "cell_error").put("cell", errRec.toJson()))
			} catch (e: Throwable) {
				val elapsed = System.currentTimeMillis() - startMs
				val errRec = initial.copy(
					status = if (job.cancelFlag.get()) "cancelled" else "error",
					durationMs = elapsed,
					error = JSONObject().put("message", e.message ?: e::class.simpleName ?: "Unexpected error"),
					pendingJob = null
				)
				session.upsertCell(errRec, persist = true)
				sendToAll(JSONObject().put("event", "cell_error").put("cell", errRec.toJson()))
			} finally {
				session.unregisterJob(cellId)
			}
		}

		return jsonOk { put("cellId", cellId) }
	}

	private fun runImmediateCell(
		mode: String,
		subMode: String,
		model: String,
		prompt: String,
		buildView: () -> JSONObject
	): Int {
		val id = session.allocateCellId()
		val rec = CellRecord(
			id = id,
			mode = mode,
			subMode = subMode,
			model = model,
			prompt = prompt,
			status = "ok",
			durationMs = 0L,
			view = buildView()
		)
		session.upsertCell(rec, persist = true)
		sendToAll(JSONObject().put("event", "cell_completed").put("cell", rec.toJson()))
		return id
	}

	private data class Attachment(
		val kind: String, // image | video | audio | file
		val file: File?,
		val url: String?,
		val name: String,
		val mimeType: String,
		val role: String = "primary" // primary | end_image | ref_image | ref_video | ref_audio | style_ref
	)

	private fun resolveAttachments(
		arr: JSONArray,
		prompt: String,
		mode: String,
		subMode: String
	): List<Attachment> {
		val out = mutableListOf<Attachment>()
		for (i in 0 until arr.length()) {
			val o = arr.optJSONObject(i) ?: continue
			val mediaId = o.optString("mediaId", "")
			val url = o.optString("url", "").takeIf { it.startsWith("http://") || it.startsWith("https://") }
			val cellRef = if (o.has("cellId") && !o.isNull("cellId")) o.optInt("cellId", -1) else -1
			val itemIndex = o.optInt("itemIndex", 0)
			val role = o.optString("role", "primary").ifBlank { "primary" }
			val file: File? = when {
				mediaId.isNotBlank() -> session.mediaFile(mediaId)
				cellRef > 0 -> session.findMediaFileForCell(cellRef, itemIndex)?.first
				o.optString("filePath").isNotBlank() -> File(o.optString("filePath")).takeIf { it.isFile }
				else -> null
			}
			if (file != null) {
				out += Attachment(
					kind = o.optString("kind").ifBlank { mediaKindOf(file) },
					file = file,
					url = null,
					name = o.optString("name").ifBlank { file.name },
					mimeType = VeniceClient.mimeForFile(file),
					role = role
				)
			} else if (url != null) {
				out += Attachment(
					kind = o.optString("kind", "image"),
					file = null,
					url = url,
					name = url.substringAfterLast('/').ifBlank { url },
					mimeType = o.optString("mimeType", "application/octet-stream"),
					role = role
				)
			}
		}

		// Smart Mathematica-style fallback: if user typed @3 in Edit/Upscale/BG/I2V/STT without attaching explicitly
		val needsFile = (mode == "edit") ||
			(mode == "video" && subMode in setOf("i2v", "r2v", "v2v", "extend", "upscale")) ||
			(mode == "audio" && subMode == "stt") ||
			(mode == "tools" && subMode == "parse")
		if (out.isEmpty() && needsFile) {
			val refs = Regex("""@(\d+)""").findAll(prompt).mapNotNull { it.groupValues[1].toIntOrNull() }.toList()
			for (cid in refs) {
				val found = session.findMediaFileForCell(cid) ?: continue
				out += Attachment(
					kind = found.second,
					file = found.first,
					url = null,
					name = "@$cid (${found.first.name})",
					mimeType = VeniceClient.mimeForFile(found.first),
					role = "primary"
				)
			}
		}
		return out
	}

	private data class CellOutcome(
		val view: JSONObject,
		val warnings: JSONArray = JSONArray(),
		val effectiveModel: String? = null
	)

	private fun executeCell(
		cellId: Int,
		mode: String,
		subMode: String,
		model: String,
		prompt: String,
		params: JSONObject,
		attachments: List<Attachment>,
		parentCellId: Int?,
		job: ActiveJob
	): CellOutcome = when (mode) {
		"chat" -> executeChat(cellId, model, prompt, params, attachments, parentCellId, job)
		"image" -> executeImageGenerate(model, prompt, params, attachments)
		"edit" -> when (subMode) {
			"multi_edit" -> executeImageMultiEdit(model, prompt, params, attachments)
			"bg_remove" -> executeBgRemove(attachments)
			"upscale" -> executeImageUpscale(model, params, attachments)
			else -> executeImageEdit(model, prompt, params, attachments)
		}
		"video" -> executeVideo(cellId, subMode, model, prompt, params, attachments, job)
		"audio" -> when (subMode) {
			"music" -> executeMusic(cellId, model, prompt, params, job)
			"stt" -> executeTranscribe(model, params, attachments)
			else -> executeTts(model, prompt, params)
		}
		"tools" -> executeTool(subMode, model, prompt, params, attachments)
		else -> throw VeniceApiException("Unknown mode: $mode")
	}

	// ── Chat Execution ──────────────────────────────────────────────────────

	private fun executeChat(
		cellId: Int,
		model: String,
		prompt: String,
		params: JSONObject,
		attachments: List<Attachment>,
		parentCellId: Int?,
		job: ActiveJob
	): CellOutcome {
		val effectiveModel = model.ifBlank { catalog.defaultModelFor("chat", prefs) ?: "deepseek-v4-1-flash-1017-uncensored" }
		val modelInfo = catalog.find(effectiveModel)
		val messages = JSONArray()
		val systemPrompt = params.optString("systemPrompt", "").trim()
		if (systemPrompt.isNotEmpty()) {
			messages.put(JSONObject().put("role", "system").put("content", systemPrompt))
		}
		for ((role, text) in session.buildChatHistory(parentCellId)) {
			messages.put(JSONObject().put("role", role).put("content", text))
		}

		val attViews = JSONArray()
		if (attachments.isEmpty()) {
			messages.put(JSONObject().put("role", "user").put("content", prompt))
		} else {
			val parts = JSONArray()
			if (prompt.isNotBlank()) parts.put(JSONObject().put("type", "text").put("text", prompt))
			for (att in attachments) {
				val urlOrData = att.url ?: fileToDataUrl(att.file!!, att.mimeType)
				when (att.kind) {
					"image" -> parts.put(JSONObject().put("type", "image_url").put("image_url", JSONObject().put("url", urlOrData)))
					"video" -> parts.put(JSONObject().put("type", "video_url").put("video_url", JSONObject().put("url", urlOrData)))
					"audio" -> {
						val fmt = att.file?.extension?.lowercase() ?: "wav"
						val b64 = if (att.file != null) Base64.getEncoder().encodeToString(att.file.readBytes()) else ""
						if (b64.isNotEmpty()) {
							parts.put(
								JSONObject().put("type", "input_audio")
									.put("input_audio", JSONObject().put("data", b64).put("format", fmt))
							)
						}
					}
					else -> parts.put(
						JSONObject().put("type", "file")
							.put("file", JSONObject().put("file_data", urlOrData).put("filename", att.name))
					)
				}
				att.file?.let { f ->
					val mid = session.registerMedia(f)
					attViews.put(
						JSONObject()
							.put("name", att.name)
							.put("kind", att.kind)
							.put("filePath", f.absolutePath)
							.put("mediaId", mid)
							.put("mediaUrl", "/api/media?id=$mid")
					)
				}
			}
			messages.put(JSONObject().put("role", "user").put("content", parts))
		}

		val body = JSONObject()
			.put("model", effectiveModel)
			.put("messages", messages)

		if (params.has("temperature") && !params.isNull("temperature")) {
			val t = params.optDouble("temperature", Double.NaN)
			if (t.isFinite()) body.put("temperature", t)
		}
		if (params.has("topP") && !params.isNull("topP")) {
			val tp = params.optDouble("topP", Double.NaN)
			if (tp.isFinite()) body.put("top_p", tp)
		}
		val maxTok = params.optInt("maxTokens", 0)
		if (maxTok > 0) body.put("max_completion_tokens", maxTok)

		val reasoningEffort = params.optString("reasoningEffort", "").trim()
		if (reasoningEffort.isNotEmpty() && reasoningEffort != "auto") {
			body.put("reasoning_effort", reasoningEffort)
		}
		if (params.optBoolean("jsonMode", false)) {
			body.put("response_format", JSONObject().put("type", "json_object"))
		}
		val cacheKey = params.optString("promptCacheKey", "").trim()
		if (cacheKey.isNotEmpty()) body.put("prompt_cache_key", cacheKey)
		val cacheRet = params.optString("promptCacheRetention", "").trim()
		if (cacheRet.isNotEmpty() && cacheRet != "auto") body.put("prompt_cache_retention", cacheRet)

		val vp = JSONObject()
		val charSlug = params.optString("characterSlug", "").trim()
		if (charSlug.isNotEmpty()) vp.put("character_slug", charSlug)
		if (params.optBoolean("xSearch", false)) {
			vp.put("enable_x_search", true)
		} else {
			val ws = params.optString("webSearch", "off")
			if (ws == "on" || ws == "auto") {
				vp.put("enable_web_search", ws)
				if (params.optBoolean("webCitations", true)) vp.put("enable_web_citations", true)
				if (params.optBoolean("webScraping", false)) vp.put("enable_web_scraping", true)
				if (params.optBoolean("streamSearchResults", true)) vp.put("include_search_results_in_stream", true)
				val maxRes = params.optInt("webSearchMaxResults", 0)
				if (maxRes > 0) vp.put("web_search_max_results", maxRes)
			}
		}
		if (params.optBoolean("disableThinking", false)) vp.put("disable_thinking", true)
		if (params.optBoolean("stripThinking", false)) vp.put("strip_thinking_response", true)
		if (params.has("includeVeniceSystemPrompt") && !params.optBoolean("includeVeniceSystemPrompt", true)) {
			vp.put("include_venice_system_prompt", false)
		}
		// User opted out of E2EE/attestation for now: run e2ee-* models in TEE proxy mode
		val teeDowngrade = modelInfo?.isE2EE == true || effectiveModel.contains("e2ee", ignoreCase = true)
		if (teeDowngrade) {
			vp.put("enable_e2ee", false)
		}
		if (vp.length() > 0) body.put("venice_parameters", vp)

		val shouldStream = params.optBoolean("stream", true) && !params.optBoolean("jsonMode", false)
		val contentAcc = StringBuilder()
		val reasoningAcc = StringBuilder()
		var usage: JSONObject? = null
		var finishReason: String? = null
		var completionId: String? = null
		var citations: JSONArray? = null
		val warnings = JSONArray()

		val dep: DeprecationWarning? = if (shouldStream) {
			var lastFlush = System.currentTimeMillis()
			val pendingContent = StringBuilder()
			val pendingReasoning = StringBuilder()

			fun flushDeltas(force: Boolean) {
				val now = System.currentTimeMillis()
				if (!force && now - lastFlush < 35) return
				if (pendingContent.isEmpty() && pendingReasoning.isEmpty()) return
				val ev = JSONObject().put("event", "cell_delta").put("cellId", cellId)
				if (pendingContent.isNotEmpty()) ev.put("contentDelta", pendingContent.toString())
				if (pendingReasoning.isNotEmpty()) ev.put("reasoningDelta", pendingReasoning.toString())
				pendingContent.setLength(0)
				pendingReasoning.setLength(0)
				lastFlush = now
				sendToAll(ev)
			}

			val w = client.streamChatCompletion(body, { job.cancelFlag.get() }) { chunk ->
				chunk.content?.let {
					contentAcc.append(it)
					pendingContent.append(it)
				}
				chunk.reasoningContent?.let {
					reasoningAcc.append(it)
					pendingReasoning.append(it)
				}
				chunk.usage?.let { usage = it }
				chunk.finishReason?.let { finishReason = it }
				chunk.completionId?.let { completionId = it }
				chunk.searchResults?.let { citations = it }
				flushDeltas(false)
			}
			flushDeltas(true)
			w
		} else {
			val res = client.chatCompletion(body)
			val choice = res.json.optJSONArray("choices")?.optJSONObject(0)
			val msg = choice?.optJSONObject("message")
			contentAcc.append(msg?.optString("content", "").orEmpty())
			reasoningAcc.append(msg?.optString("reasoning_content", "").orEmpty())
			usage = res.json.optJSONObject("usage")
			finishReason = choice?.optString("finish_reason", "")?.takeIf { it.isNotBlank() }
			completionId = res.json.optString("id", "").takeIf { it.isNotBlank() }
			citations = res.json.optJSONObject("venice_parameters")?.optJSONArray("web_search_citations")
			res.warning
		}

		dep?.let { warnings.put(it.toJson()) }

		val view = JSONObject().apply {
			put("kind", "chat")
			put("content", contentAcc.toString())
			if (reasoningAcc.isNotEmpty()) put("reasoning", reasoningAcc.toString())
			if (usage != null) put("usage", usage)
			if (finishReason != null) put("finishReason", finishReason)
			if (completionId != null) put("completionId", completionId)
			val cits = citations
			if (cits != null && cits.length() > 0) put("citations", cits)
			if (charSlug.isNotEmpty()) put("characterSlug", charSlug)
			if (attViews.length() > 0) put("attachments", attViews)
			if (teeDowngrade) put("teeNotice", "Running in TEE proxy mode (E2EE disabled)")
			if (params.optBoolean("jsonMode", false)) put("isJson", true)
		}
		return CellOutcome(view, warnings, effectiveModel)
	}

	// ── Image Generation / Edit / Multi-Edit / BG-Remove / Upscale ──────────

	private fun executeImageGenerate(
		model: String,
		prompt: String,
		params: JSONObject,
		attachments: List<Attachment>
	): CellOutcome {
		val effectiveModel = model.ifBlank { catalog.defaultModelFor("image", prefs) ?: "flux-2-pro" }
		val requestedFmt = params.optString("format", "png").lowercase().ifBlank { "png" }
		val body = JSONObject()
			.put("model", effectiveModel)
			.put("prompt", prompt)
			.put("format", requestedFmt)

		val variants = params.optInt("variants", 1).coerceIn(1, 4)
		if (variants > 1) body.put("variants", variants)

		val sizingMode = params.optString("sizingMode", "ratio")
		if (sizingMode == "pixels") {
			val w = params.optInt("width", 1024)
			val h = params.optInt("height", 1024)
			if (w > 0 && h > 0) body.put("width", w).put("height", h)
		} else {
			params.optString("aspectRatio").takeIf { it.isNotBlank() }?.let { body.put("aspect_ratio", it) }
			params.optString("resolution").takeIf { it.isNotBlank() && it != "default" }?.let { body.put("resolution", it) }
		}

		params.optString("quality").takeIf { it.isNotBlank() && it != "default" }?.let { body.put("quality", it) }
		params.optString("stylePreset").takeIf { it.isNotBlank() }?.let { body.put("style_preset", it) }
		params.optString("negativePrompt").takeIf { it.isNotBlank() }?.let { body.put("negative_prompt", it) }

		if (params.has("seed") && !params.isNull("seed") && params.optString("seed").isNotBlank()) {
			params.optInt("seed", Int.MIN_VALUE).takeIf { it != Int.MIN_VALUE }?.let { body.put("seed", it) }
		}
		if (params.has("cfgScale") && !params.isNull("cfgScale")) {
			val cfg = params.optDouble("cfgScale", Double.NaN)
			if (cfg.isFinite() && cfg > 0) body.put("cfg_scale", cfg)
		}
		val steps = params.optInt("steps", 0)
		if (steps > 0) body.put("steps", steps)
		if (params.has("loraStrength") && !params.isNull("loraStrength")) {
			body.put("lora_strength", params.optInt("loraStrength", 100).coerceIn(0, 100))
		}
		if (params.has("hideWatermark")) body.put("hide_watermark", params.optBoolean("hideWatermark"))
		if (params.has("safeMode")) body.put("safe_mode", params.optBoolean("safeMode"))
		if (params.has("embedExifMetadata")) body.put("embed_exif_metadata", params.optBoolean("embedExifMetadata"))
		if (params.optBoolean("enhancePrompt", false)) body.put("enhance_prompt", true)
		if (params.optBoolean("enableWebSearch", false)) body.put("enable_web_search", true)
		if (params.optBoolean("disablePromptThinking", false)) body.put("disable_prompt_optimization_thinking", true)

		// Optional style references
		val styleRefs = attachments.filter { it.kind == "image" }
		if (styleRefs.isNotEmpty()) {
			val refsArr = JSONArray()
			for (att in styleRefs) {
				val imgStr = att.url ?: Base64.getEncoder().encodeToString(att.file!!.readBytes())
				val ref = JSONObject().put("image", imgStr)
				val strength = params.optDouble("styleRefStrength", Double.NaN)
				if (strength.isFinite() && strength in 0.1..1.0) ref.put("strength", strength)
				refsArr.put(ref)
			}
			body.put("style_references", refsArr)
		}

		val res = client.generateImage(body)
		val b64Arr = res.json.optJSONArray("images") ?: JSONArray()
		if (b64Arr.length() == 0) throw VeniceApiException("Image API returned no images.")

		val imagesOut = JSONArray()
		for (i in 0 until b64Arr.length()) {
			val bytes = Base64.getDecoder().decode(b64Arr.getString(i))
			val ext = VeniceClient.detectImageExtension(bytes, requestedFmt)
			val file = session.saveOutputBytes("img", ext, bytes, subdir = "images")
			val mid = session.registerMedia(file)
			imagesOut.put(
				JSONObject()
					.put("mediaId", mid)
					.put("mediaUrl", "/api/media?id=$mid")
					.put("filePath", file.absolutePath)
					.put("fileName", file.name)
					.put("sizeBytes", file.length())
					.put("format", ext)
			)
		}

		val warnings = JSONArray().apply { res.warning?.let { put(it.toJson()) } }
		val view = JSONObject()
			.put("kind", "image")
			.put("op", "generate")
			.put("images", imagesOut)
			.put("seed", body.opt("seed") ?: JSONObject.NULL)
			.put("stylePreset", body.optString("style_preset", ""))
		return CellOutcome(view, warnings, effectiveModel)
	}

	private fun executeImageEdit(
		model: String,
		prompt: String,
		params: JSONObject,
		attachments: List<Attachment>
	): CellOutcome {
		val src = attachments.firstOrNull { it.kind == "image" && it.file != null }
			?: throw VeniceApiException("Attach a source image (or reference @N) to edit.")
		val effectiveModel = model.ifBlank { catalog.defaultModelFor("image_edit", prefs) ?: "flux-2-max-edit" }
		val body = JSONObject()
			.put("image", Base64.getEncoder().encodeToString(src.file!!.readBytes()))
			.put("prompt", prompt)
			.put("model", effectiveModel)
		params.optString("aspectRatio").takeIf { it.isNotBlank() && it != "default" }?.let { body.put("aspect_ratio", it) }
		params.optString("resolution").takeIf { it.isNotBlank() && it != "default" }?.let { body.put("resolution", it) }
		params.optString("outputFormat").takeIf { it.isNotBlank() }?.let { body.put("output_format", it) }
		if (params.optBoolean("enhancePrompt", false)) body.put("enhance_prompt", true)
		if (params.has("safeMode") && !params.optBoolean("safeMode", true)) body.put("safe_mode", false)

		val res = client.editImage(body)
		val ext = VeniceClient.detectImageExtension(res.bytes, params.optString("outputFormat", "png"))
		val file = session.saveOutputBytes("edit", ext, res.bytes, subdir = "images")
		val mid = session.registerMedia(file)
		val warnings = JSONArray().apply { res.warning?.let { put(it.toJson()) } }
		val view = JSONObject()
			.put("kind", "image")
			.put("op", "edit")
			.put(
				"images",
				JSONArray().put(
					JSONObject()
						.put("mediaId", mid)
						.put("mediaUrl", "/api/media?id=$mid")
						.put("filePath", file.absolutePath)
						.put("fileName", file.name)
						.put("sizeBytes", file.length())
						.put("format", ext)
				)
			)
		return CellOutcome(view, warnings, effectiveModel)
	}

	private fun executeImageMultiEdit(
		model: String,
		prompt: String,
		params: JSONObject,
		attachments: List<Attachment>
	): CellOutcome {
		val srcs = attachments.filter { it.kind == "image" && it.file != null }.take(3)
		if (srcs.isEmpty()) throw VeniceApiException("Attach 1 to 3 images for multi-edit.")
		val effectiveModel = model.ifBlank { catalog.defaultModelFor("image_edit", prefs) ?: "flux-2-max-edit" }
		val imgs = JSONArray()
		for (s in srcs) imgs.put(Base64.getEncoder().encodeToString(s.file!!.readBytes()))

		// Note Venice API quirk: /image/multi-edit expects "modelId", NOT "model"
		val body = JSONObject()
			.put("images", imgs)
			.put("prompt", prompt)
			.put("modelId", effectiveModel)
		params.optString("aspectRatio").takeIf { it.isNotBlank() && it != "default" }?.let { body.put("aspect_ratio", it) }
		params.optString("resolution").takeIf { it.isNotBlank() && it != "default" }?.let { body.put("resolution", it) }
		params.optString("quality").takeIf { it.isNotBlank() && it != "default" }?.let { body.put("quality", it) }
		params.optString("outputFormat").takeIf { it.isNotBlank() }?.let { body.put("output_format", it) }
		if (params.optBoolean("enhancePrompt", false)) body.put("enhance_prompt", true)
		if (params.has("safeMode") && !params.optBoolean("safeMode", true)) body.put("safe_mode", false)

		val res = client.multiEditImage(body)
		val ext = VeniceClient.detectImageExtension(res.bytes, params.optString("outputFormat", "png"))
		val file = session.saveOutputBytes("multiedit", ext, res.bytes, subdir = "images")
		val mid = session.registerMedia(file)
		val warnings = JSONArray().apply { res.warning?.let { put(it.toJson()) } }
		val view = JSONObject()
			.put("kind", "image")
			.put("op", "multi_edit")
			.put(
				"images",
				JSONArray().put(
					JSONObject()
						.put("mediaId", mid)
						.put("mediaUrl", "/api/media?id=$mid")
						.put("filePath", file.absolutePath)
						.put("fileName", file.name)
						.put("sizeBytes", file.length())
						.put("format", ext)
				)
			)
		return CellOutcome(view, warnings, effectiveModel)
	}

	private fun executeBgRemove(attachments: List<Attachment>): CellOutcome {
		val src = attachments.firstOrNull { it.kind == "image" && it.file != null }
			?: throw VeniceApiException("Attach an image (or reference @N) for background removal.")
		val res = client.removeBackground(Base64.getEncoder().encodeToString(src.file!!.readBytes()))
		val file = session.saveOutputBytes("cutout", "png", res.bytes, subdir = "images")
		val mid = session.registerMedia(file)
		val view = JSONObject()
			.put("kind", "image")
			.put("op", "bg_remove")
			.put(
				"images",
				JSONArray().put(
					JSONObject()
						.put("mediaId", mid)
						.put("mediaUrl", "/api/media?id=$mid")
						.put("filePath", file.absolutePath)
						.put("fileName", file.name)
						.put("sizeBytes", file.length())
						.put("format", "png")
				)
			)
		return CellOutcome(view, effectiveModel = "background-remove")
	}

	private fun executeImageUpscale(
		model: String,
		params: JSONObject,
		attachments: List<Attachment>
	): CellOutcome {
		val src = attachments.firstOrNull { it.kind == "image" && it.file != null }
			?: throw VeniceApiException("Attach an image (or reference @N) to upscale.")
		val scale = if (params.optInt("scale", 2) == 4) 4 else 2
		val effectiveModel = model.ifBlank { "upscaler" }
		val body = JSONObject()
			.put("image", Base64.getEncoder().encodeToString(src.file!!.readBytes()))
			.put("scale", scale)
			.put("model", effectiveModel)
		if (params.has("creativity") && !params.isNull("creativity")) {
			val cr = params.optDouble("creativity", Double.NaN)
			if (cr.isFinite() && cr in 0.0..0.02) body.put("creativity", cr)
		}
		val res = client.upscaleImage(body)
		val ext = VeniceClient.detectImageExtension(res.bytes, "png")
		val file = session.saveOutputBytes("upscale_${scale}x", ext, res.bytes, subdir = "images")
		val mid = session.registerMedia(file)
		val warnings = JSONArray().apply { res.warning?.let { put(it.toJson()) } }
		val view = JSONObject()
			.put("kind", "image")
			.put("op", "upscale")
			.put("scale", scale)
			.put(
				"images",
				JSONArray().put(
					JSONObject()
						.put("mediaId", mid)
						.put("mediaUrl", "/api/media?id=$mid")
						.put("filePath", file.absolutePath)
						.put("fileName", file.name)
						.put("sizeBytes", file.length())
						.put("format", ext)
				)
			)
		return CellOutcome(view, warnings, effectiveModel)
	}

	// ── Video Async Queue (Quote → Queue → Poll → Save → Complete) ─────────

	private fun executeVideo(
		cellId: Int,
		subMode: String,
		model: String,
		prompt: String,
		params: JSONObject,
		attachments: List<Attachment>,
		job: ActiveJob
	): CellOutcome {
		val modeKey = "video_$subMode"
		val effectiveModel = model.ifBlank { catalog.defaultModelFor(modeKey, prefs) ?: "wan-2.6-text-to-video" }
		val spec = catalog.find(effectiveModel)
		val constraints = spec?.constraints ?: JSONObject()

		val body = JSONObject().put("model", effectiveModel)
		val quoteBody = JSONObject().put("model", effectiveModel)

		if (subMode == "upscale") {
			val srcVid = attachments.firstOrNull { it.kind == "video" }
			val vidUrl = srcVid?.url ?: srcVid?.file?.let { fileToDataUrl(it, it.let(VeniceClient::mimeForFile)) }
				?: params.optString("videoUrl", "").takeIf { it.isNotBlank() }
				?: throw VeniceApiException("Attach a video (or reference @N) to upscale.")
			val factor = params.optInt("upscaleFactor", 2).let { if (it in listOf(1, 2, 4)) it else 2 }
			body.put("video_url", vidUrl).put("upscale_factor", factor)
			quoteBody.put("upscale_factor", factor)
			if (prompt.isNotBlank()) body.put("prompt", prompt)
		} else {
			if (prompt.isNotBlank()) body.put("prompt", prompt)
			val duration = params.optString("duration", "").ifBlank {
				constraints.optJSONArray("durations")?.optString(0, "").orEmpty()
			}
			val aspectRatio = params.optString("aspectRatio", "").ifBlank {
				val listed = constraints.optJSONArray("aspect_ratios")
				if (listed != null && listed.length() > 0) {
					val first = listed.optString(0)
					if (first == "auto" || first == "adaptive") first
					else (0 until listed.length()).map { listed.optString(it) }.firstOrNull { it == "16:9" } ?: first
				} else ""
			}
			val resolution = params.optString("resolution", "")
			if (duration.isNotBlank()) { body.put("duration", duration); quoteBody.put("duration", duration) }
			if (aspectRatio.isNotBlank()) { body.put("aspect_ratio", aspectRatio); quoteBody.put("aspect_ratio", aspectRatio) }
			if (resolution.isNotBlank() && resolution != "default") { body.put("resolution", resolution); quoteBody.put("resolution", resolution) }
			if (params.has("audio") && !params.isNull("audio")) {
				val a = params.optBoolean("audio")
				body.put("audio", a); quoteBody.put("audio", a)
			}
			params.optString("negativePrompt").takeIf { it.isNotBlank() }?.let { body.put("negative_prompt", it) }
			params.optString("taskType").takeIf { it.isNotBlank() && it != "auto" }?.let { body.put("omni_reference_task_type", it) }

			// Wire attachments according to role or smart fallback
			val primaryImg = attachments.firstOrNull { it.kind == "image" && it.role == "primary" }
				?: if (subMode == "i2v") attachments.firstOrNull { it.kind == "image" } else null
			val endImg = attachments.firstOrNull { it.role == "end_image" }
			val srcVid = attachments.firstOrNull { it.kind == "video" && it.role == "primary" }
				?: if (subMode in setOf("v2v", "extend")) attachments.firstOrNull { it.kind == "video" } else null
			val srcAudio = attachments.firstOrNull { it.kind == "audio" && it.role == "primary" }

			primaryImg?.let { body.put("image_url", attUrlOrData(it)) }
			endImg?.let { body.put("end_image_url", attUrlOrData(it)) }
			srcVid?.let { body.put("video_url", attUrlOrData(it)) }
			srcAudio?.let { body.put("audio_url", attUrlOrData(it)) }

			val refImgs = attachments.filter { it.role == "ref_image" || (subMode == "r2v" && it.kind == "image" && it != primaryImg) }
			val refVids = attachments.filter { it.role == "ref_video" || (subMode == "r2v" && it.kind == "video" && it != srcVid) }
			val refAuds = attachments.filter { it.role == "ref_audio" || (subMode == "r2v" && it.kind == "audio" && it != srcAudio) }
			if (refImgs.isNotEmpty()) body.put("reference_image_urls", JSONArray(refImgs.map(::attUrlOrData)))
			if (refVids.isNotEmpty()) body.put("reference_video_urls", JSONArray(refVids.map(::attUrlOrData)))
			if (refAuds.isNotEmpty()) body.put("reference_audio_urls", JSONArray(refAuds.map(::attUrlOrData)))

			val trajRaw = params.optString("cameraTrajectory", "").trim()
			if (trajRaw.isNotEmpty()) {
				runCatching { JSONArray(trajRaw) }.getOrNull()?.let { body.put("camera_trajectory", it) }
			}
		}

		// Pre-flight quote & spend cap guard
		val quoteUsd: Double? = runCatching { client.quoteVideo(quoteBody).json.optDouble("quote", Double.NaN) }
			.getOrNull()?.takeIf { it.isFinite() }
		val cap = prefs.maxUsdCap()
		if (cap != null && quoteUsd != null && quoteUsd > cap) {
			throw VeniceApiException(
				"Estimated cost $${"%.2f".format(Locale.US, quoteUsd)} exceeds your configured spend cap of $${"%.2f".format(Locale.US, cap)}. Raise the cap in Settings to proceed."
			)
		}

		emitProgress(cellId, "Queueing video ($effectiveModel)..." + if (quoteUsd != null) " est. $${"%.2f".format(Locale.US, quoteUsd)}" else "", 5)
		val queuedRes = client.queueVideo(body)
		val queueId = queuedRes.json.optString("queue_id", "").ifBlank {
			throw VeniceApiException("Video queue response missing queue_id.")
		}
		val queuedModel = queuedRes.json.optString("model", effectiveModel).ifBlank { effectiveModel }
		val oneTimeDownloadUrl = queuedRes.json.optString("download_url", "").takeIf { it.isNotBlank() }

		// Persist pendingJob immediately so one-time download_url / queue_id are never lost
		val pending = JSONObject()
			.put("kind", "video")
			.put("queueId", queueId)
			.put("model", queuedModel)
			.put("quoteUsd", quoteUsd ?: JSONObject.NULL)
		if (oneTimeDownloadUrl != null) pending.put("downloadUrl", oneTimeDownloadUrl)
		session.getCell(cellId)?.let { cur ->
			session.upsertCell(cur.copy(pendingJob = pending), persist = true)
		}

		val warnings = JSONArray().apply { queuedRes.warning?.let { put(it.toJson()) } }
		return pollAndSaveVideo(cellId, queueId, queuedModel, oneTimeDownloadUrl, quoteUsd, warnings, job)
	}

	private fun pollAndSaveVideo(
		cellId: Int,
		queueId: String,
		model: String,
		oneTimeDownloadUrl: String?,
		quoteUsd: Double?,
		warnings: JSONArray,
		job: ActiveJob
	): CellOutcome {
		val destFile = session.allocateOutputFile("vid", "mp4", subdir = "videos")
		val maxWaitMs = 20 * 60 * 1000L
		val startMs = System.currentTimeMillis()
		var lastStatus = "QUEUED"

		while (System.currentTimeMillis() - startMs < maxWaitMs) {
			if (job.cancelFlag.get()) {
				throw VeniceApiException("Stopped polling locally (job $queueId is still on Venice — use Resume to check again).")
			}
			val result = client.retrieveVideo(queueId, model, destFile)
			when (result) {
				is BinaryRetrieveResult.Saved -> {
					var cleaned = false
					if (prefs.autoCleanupRemote()) {
						cleaned = runCatching { client.completeVideo(queueId, model).json.optBoolean("success", false) }.getOrDefault(false)
					}
					val mid = session.registerMedia(result.file)
					return CellOutcome(
						view = JSONObject()
							.put("kind", "video")
							.put("queueId", queueId)
							.put("mediaId", mid)
							.put("mediaUrl", "/api/media?id=$mid")
							.put("filePath", result.file.absolutePath)
							.put("fileName", result.file.name)
							.put("sizeBytes", result.sizeBytes)
							.put("contentType", result.contentType)
							.put("quoteUsd", quoteUsd ?: JSONObject.NULL)
							.put("remoteCleaned", cleaned),
						warnings = warnings,
						effectiveModel = model
					)
				}
				is BinaryRetrieveResult.Status -> {
					val st = result.json
					lastStatus = st.optString("status", "PROCESSING").uppercase()
					val avgMs = st.optLong("average_execution_time", 0L)
					val execMs = st.optLong("execution_duration", System.currentTimeMillis() - startMs)
					val pct = if (avgMs > 0) ((execMs * 90) / avgMs).toInt().coerceIn(8, 95) else 25
					val dlUrl = st.optString("video_url", "")
						.ifBlank { st.optString("url", "") }
						.ifBlank { st.optString("download_url", "") }
						.ifBlank { oneTimeDownloadUrl.orEmpty() }

					if (lastStatus in setOf("FAILED", "ERROR", "CANCELLED", "CANCELED")) {
						throw VeniceApiException(st.optString("error", "Video job ended with status $lastStatus."))
					}
					if (lastStatus == "COMPLETED" && dlUrl.isNotBlank()) {
						emitProgress(cellId, "Downloading finished video...", 95)
						val (ct, size) = client.downloadUrlToFile(dlUrl, destFile)
						var cleaned = false
						if (prefs.autoCleanupRemote()) {
							cleaned = runCatching { client.completeVideo(queueId, model).json.optBoolean("success", false) }.getOrDefault(false)
						}
						val mid = session.registerMedia(destFile)
						return CellOutcome(
							view = JSONObject()
								.put("kind", "video")
								.put("queueId", queueId)
								.put("mediaId", mid)
								.put("mediaUrl", "/api/media?id=$mid")
								.put("filePath", destFile.absolutePath)
								.put("fileName", destFile.name)
								.put("sizeBytes", size)
								.put("contentType", ct)
								.put("quoteUsd", quoteUsd ?: JSONObject.NULL)
								.put("remoteCleaned", cleaned),
							warnings = warnings,
							effectiveModel = model
						)
					}
					val remTxt = if (avgMs > execMs) " · ~${(avgMs - execMs) / 1000}s left" else ""
					emitProgress(cellId, "$lastStatus (${execMs / 1000}s$remTxt) — queue $queueId", pct)
				}
			}
			Thread.sleep(4500)
		}
		throw VeniceApiException("Timed out waiting for video job $queueId (last status: $lastStatus). Use Resume to continue polling.")
	}

	// ── Audio TTS / Music / STT ─────────────────────────────────────────────

	private fun executeTts(model: String, prompt: String, params: JSONObject): CellOutcome {
		val effectiveModel = model.ifBlank { catalog.defaultModelFor("audio_tts", prefs) ?: "tts-kokoro" }
		val spec = catalog.find(effectiveModel)
		val voice = params.optString("voice", "").ifBlank { spec?.defaultVoice ?: "af_sky" }
		val format = params.optString("format", "").ifBlank { spec?.supportedFormats?.firstOrNull() ?: "mp3" }
		val body = JSONObject()
			.put("model", effectiveModel)
			.put("input", prompt)
			.put("voice", voice)
			.put("response_format", format)
		if (params.has("speed") && !params.isNull("speed")) {
			val sp = params.optDouble("speed", Double.NaN)
			if (sp.isFinite() && sp in 0.25..4.0) body.put("speed", sp)
		}
		if (params.has("temperature") && !params.isNull("temperature")) {
			val t = params.optDouble("temperature", Double.NaN)
			if (t.isFinite() && t in 0.0..2.0) body.put("temperature", t)
		}
		if (params.optBoolean("streaming", false)) body.put("streaming", true)

		val res = client.textToSpeech(body)
		val ext = VeniceClient.extensionForAudioContentType(res.contentType, format)
		val file = session.saveOutputBytes("tts", ext, res.bytes, subdir = "audio")
		val mid = session.registerMedia(file)
		val warnings = JSONArray().apply { res.warning?.let { put(it.toJson()) } }
		val view = JSONObject()
			.put("kind", "audio")
			.put("op", "tts")
			.put("voice", voice)
			.put("format", ext)
			.put("mediaId", mid)
			.put("mediaUrl", "/api/media?id=$mid")
			.put("filePath", file.absolutePath)
			.put("fileName", file.name)
			.put("sizeBytes", file.length())
			.put("contentType", res.contentType)
		return CellOutcome(view, warnings, effectiveModel)
	}

	private fun executeMusic(
		cellId: Int,
		model: String,
		prompt: String,
		params: JSONObject,
		job: ActiveJob
	): CellOutcome {
		val effectiveModel = model.ifBlank { catalog.defaultModelFor("audio_music", prefs) ?: "elevenlabs-music" }
		val body = JSONObject().put("model", effectiveModel).put("prompt", prompt)
		val quoteBody = JSONObject().put("model", effectiveModel)
		val dur = params.optInt("durationSeconds", 0)
		if (dur > 0) {
			body.put("duration_seconds", dur)
			quoteBody.put("duration_seconds", dur)
		}
		if (prompt.isNotEmpty()) quoteBody.put("character_count", prompt.length)
		val lyrics = params.optString("lyrics", "").trim()
		if (params.optBoolean("lyricsOptimizer", false)) {
			body.put("lyrics_optimizer", true)
		} else if (lyrics.isNotEmpty()) {
			body.put("lyrics_prompt", lyrics)
		}
		if (params.optBoolean("forceInstrumental", false)) body.put("force_instrumental", true)
		if (params.optBoolean("loop", false)) body.put("loop", true)
		params.optString("voice").takeIf { it.isNotBlank() }?.let { body.put("voice", it) }
		if (params.has("speed") && !params.isNull("speed")) {
			val sp = params.optDouble("speed", Double.NaN)
			if (sp.isFinite() && sp > 0) body.put("speed", sp)
		}

		val quoteUsd = runCatching { client.quoteAudio(quoteBody).json.optDouble("quote", Double.NaN) }
			.getOrNull()?.takeIf { it.isFinite() }
		val cap = prefs.maxUsdCap()
		if (cap != null && quoteUsd != null && quoteUsd > cap) {
			throw VeniceApiException(
				"Estimated cost $${"%.2f".format(Locale.US, quoteUsd)} exceeds spend cap $${"%.2f".format(Locale.US, cap)}."
			)
		}

		emitProgress(cellId, "Queueing music/SFX ($effectiveModel)...", 8)
		val queuedRes = client.queueAudio(body)
		val queueId = queuedRes.json.optString("queue_id", "").ifBlank {
			throw VeniceApiException("Audio queue response missing queue_id.")
		}
		val queuedModel = queuedRes.json.optString("model", effectiveModel).ifBlank { effectiveModel }
		val warnings = JSONArray().apply { queuedRes.warning?.let { put(it.toJson()) } }

		val pending = JSONObject()
			.put("kind", "music")
			.put("queueId", queueId)
			.put("model", queuedModel)
			.put("quoteUsd", quoteUsd ?: JSONObject.NULL)
		session.getCell(cellId)?.let { cur ->
			session.upsertCell(cur.copy(pendingJob = pending), persist = true)
		}

		return pollAndSaveMusic(cellId, queueId, queuedModel, quoteUsd, warnings, job)
	}

	private fun pollAndSaveMusic(
		cellId: Int,
		queueId: String,
		model: String,
		quoteUsd: Double?,
		warnings: JSONArray,
		job: ActiveJob
	): CellOutcome {
		val tmpTarget = session.allocateOutputFile("music", "mp3", subdir = "audio")
		val maxWaitMs = 15 * 60 * 1000L
		val startMs = System.currentTimeMillis()
		var lastStatus = "QUEUED"

		while (System.currentTimeMillis() - startMs < maxWaitMs) {
			if (job.cancelFlag.get()) {
				throw VeniceApiException("Stopped polling locally (job $queueId is still on Venice — use Resume).")
			}
			when (val result = client.retrieveAudio(queueId, model, tmpTarget)) {
				is BinaryRetrieveResult.Saved -> {
					val ext = VeniceClient.extensionForAudioContentType(result.contentType, "mp3")
					val finalFile = if (!result.file.name.endsWith(".$ext")) {
						val renamed = File(result.file.parentFile, result.file.nameWithoutExtension + ".$ext")
						if (result.file.renameTo(renamed)) renamed else result.file
					} else result.file
					var cleaned = false
					if (prefs.autoCleanupRemote()) {
						cleaned = runCatching { client.completeAudio(queueId, model).json.optBoolean("success", false) }.getOrDefault(false)
					}
					val mid = session.registerMedia(finalFile)
					return CellOutcome(
						view = JSONObject()
							.put("kind", "audio")
							.put("op", "music")
							.put("queueId", queueId)
							.put("format", ext)
							.put("mediaId", mid)
							.put("mediaUrl", "/api/media?id=$mid")
							.put("filePath", finalFile.absolutePath)
							.put("fileName", finalFile.name)
							.put("sizeBytes", finalFile.length())
							.put("contentType", result.contentType)
							.put("quoteUsd", quoteUsd ?: JSONObject.NULL)
							.put("remoteCleaned", cleaned),
						warnings = warnings,
						effectiveModel = model
					)
				}
				is BinaryRetrieveResult.Status -> {
					lastStatus = result.json.optString("status", "PROCESSING").uppercase()
					if (lastStatus in setOf("FAILED", "ERROR", "CANCELLED", "CANCELED")) {
						throw VeniceApiException(result.json.optString("error", "Audio job ended with status $lastStatus."))
					}
					val elapsedS = (System.currentTimeMillis() - startMs) / 1000
					emitProgress(cellId, "$lastStatus (${elapsedS}s) — queue $queueId", 35)
				}
			}
			Thread.sleep(4000)
		}
		throw VeniceApiException("Timed out waiting for audio job $queueId (status: $lastStatus).")
	}

	private fun executeTranscribe(model: String, params: JSONObject, attachments: List<Attachment>): CellOutcome {
		val src = attachments.firstOrNull { (it.kind == "audio" || it.kind == "video") && it.file != null }
			?: throw VeniceApiException("Attach an audio or MP4/WebM video file (or reference @N) to transcribe.")
		val effectiveModel = model.ifBlank { catalog.defaultModelFor("audio_stt", prefs) ?: "nvidia/parakeet-tdt-0.6b-v3" }
		val language = params.optString("language", "").takeIf { it.isNotBlank() }
		val timestamps = params.optBoolean("timestamps", true)
		val respFmt = if (timestamps) "json" else params.optString("responseFormat", "json").ifBlank { "json" }
		val res = client.transcribe(src.file!!, effectiveModel, language, timestamps, respFmt)
		val warnings = JSONArray().apply { res.warning?.let { put(it.toJson()) } }
		val view = JSONObject()
			.put("kind", "transcript")
			.put("sourceName", src.name)
			.put("text", res.json.optString("text", ""))
			.put("duration", res.json.opt("duration") ?: JSONObject.NULL)
			.put("timestamps", res.json.optJSONObject("timestamps") ?: JSONObject.NULL)
		return CellOutcome(view, warnings, effectiveModel)
	}

	// ── Tools / Extras ──────────────────────────────────────────────────────

	private fun executeTool(
		subMode: String,
		model: String,
		prompt: String,
		params: JSONObject,
		attachments: List<Attachment>
	): CellOutcome = when (subMode) {
		"search" -> {
			if (prompt.isBlank()) throw VeniceApiException("Enter a search query.")
			val limit = params.optInt("limit", 8).coerceIn(1, 30)
			val provider = params.optString("provider", "exa").ifBlank { "exa" }
			val res = client.search(prompt, limit, provider).json
			CellOutcome(
				JSONObject()
					.put("kind", "search")
					.put("query", res.optString("query", prompt))
					.put("provider", provider)
					.put("results", res.optJSONArray("results") ?: JSONArray())
			)
		}
		"scrape" -> {
			val url = prompt.trim()
			if (!url.startsWith("http://") && !url.startsWith("https://")) {
				throw VeniceApiException("Enter an http(s) URL to scrape.")
			}
			val res = client.scrape(url).json
			CellOutcome(
				JSONObject()
					.put("kind", "scrape")
					.put("url", res.optString("url", url))
					.put("content", res.optString("content", ""))
			)
		}
		"parse" -> {
			val src = attachments.firstOrNull { it.file != null }
				?: prompt.trim().takeIf { it.isNotEmpty() }?.let { File(it).takeIf(File::isFile) }
					?.let { Attachment("file", it, null, it.name, VeniceClient.mimeForFile(it)) }
				?: throw VeniceApiException("Attach a PDF/DOCX/PPTX/XLSX/TXT document (or enter a local file path) to parse.")
			val res = client.parseDocument(src.file!!).json
			CellOutcome(
				JSONObject()
					.put("kind", "parsed_doc")
					.put("fileName", src.name)
					.put("tokens", res.optInt("tokens", 0))
					.put("text", res.optString("text", ""))
			)
		}
		"embed" -> {
			if (prompt.isBlank()) throw VeniceApiException("Enter text to embed.")
			val effectiveModel = model.ifBlank { catalog.defaultModelFor("embedding", prefs) ?: "text-embedding-3-small" }
			val encFmt = params.optString("encodingFormat", "float").ifBlank { "float" }
			val res = client.embeddings(
				JSONObject()
					.put("model", effectiveModel)
					.put("input", JSONArray().put(prompt))
					.put("encoding_format", encFmt)
			)
			val data = res.json.optJSONArray("data") ?: JSONArray()
			val first = data.optJSONObject(0)
			val emb = first?.opt("embedding")
			val dims = when (emb) {
				is JSONArray -> emb.length()
				is String -> emb.length
				else -> 0
			}
			val preview = JSONArray()
			if (emb is JSONArray) {
				for (i in 0 until minOf(12, emb.length())) preview.put(emb.get(i))
			}
			CellOutcome(
				view = JSONObject()
					.put("kind", "embedding")
					.put("encodingFormat", encFmt)
					.put("dimensions", dims)
					.put("preview", preview)
					.put("raw", if (emb is String) emb.take(300) else JSONObject.NULL)
					.put("fullCount", data.length()),
				warnings = JSONArray().apply { res.warning?.let { put(it.toJson()) } },
				effectiveModel = effectiveModel
			)
		}
		"responses" -> {
			val effectiveModel = model.ifBlank { catalog.defaultModelFor("chat", prefs) ?: "deepseek-v4-1-flash-1017-uncensored" }
			val body = JSONObject().put("model", effectiveModel)
			val imgAtts = attachments.filter { it.kind == "image" }
			if (imgAtts.isEmpty()) {
				body.put("input", prompt)
			} else {
				val parts = JSONArray()
				if (prompt.isNotBlank()) parts.put(JSONObject().put("type", "input_text").put("text", prompt))
				for (a in imgAtts) parts.put(JSONObject().put("type", "input_image").put("image_url", attUrlOrData(a)))
				body.put("input", JSONArray().put(JSONObject().put("role", "user").put("content", parts)))
			}
			val maxOut = params.optInt("maxTokens", 0)
			if (maxOut > 0) body.put("max_output_tokens", maxOut)
			val effort = params.optString("reasoningEffort", "")
			if (effort.isNotBlank() && effort != "auto") body.put("reasoning", JSONObject().put("effort", effort))
			val res = client.createResponse(body)
			val outText = res.json.optString("output_text", "").ifBlank {
				buildString {
					val arr = res.json.optJSONArray("output") ?: return@buildString
					for (i in 0 until arr.length()) {
						val item = arr.optJSONObject(i) ?: continue
						if (item.optString("type") == "message") {
							val cArr = item.optJSONArray("content") ?: continue
							for (j in 0 until cArr.length()) {
								val part = cArr.optJSONObject(j) ?: continue
								if (part.optString("type") == "output_text") append(part.optString("text", ""))
							}
						}
					}
				}
			}
			CellOutcome(
				view = JSONObject()
					.put("kind", "chat")
					.put("op", "responses")
					.put("content", outText)
					.put("usage", res.json.optJSONObject("usage") ?: JSONObject.NULL)
					.put("finishReason", res.json.optString("status", "")),
				warnings = JSONArray().apply { res.warning?.let { put(it.toJson()) } },
				effectiveModel = effectiveModel
			)
		}
		"balance" -> {
			val payload = fetchBalancePayload()
			CellOutcome(
				JSONObject().put("kind", "balance").apply {
					for (k in payload.keys()) put(k, payload.get(k))
				}
			)
		}
		"usage" -> {
			val usage = client.getUsageHistory(50).json
			CellOutcome(
				JSONObject()
					.put("kind", "usage")
					.put("entries", usage.optJSONArray("data") ?: JSONArray())
			)
		}
		"characters" -> {
			val q = prompt.trim().takeIf { it.isNotEmpty() }
			val res = client.listCharacters(search = q, limit = 40).json
			CellOutcome(
				JSONObject()
					.put("kind", "characters")
					.put("query", q ?: "")
					.put("characters", res.optJSONArray("data") ?: JSONArray())
			)
		}
		"models" -> {
			val filter = prompt.trim().lowercase()
			val arr = JSONArray()
			for (m in catalog.listAll()) {
				if (filter.isEmpty() ||
					m.id.lowercase().contains(filter) ||
					m.category.contains(filter) ||
					m.subMode.contains(filter) ||
					m.description.lowercase().contains(filter)
				) {
					arr.put(m.toJson())
				}
			}
			CellOutcome(
				JSONObject()
					.put("kind", "models")
					.put("filter", filter)
					.put("source", catalog.sourceName())
					.put("models", arr)
			)
		}
		"traits" -> {
			val obj = JSONObject()
			for ((t, map) in catalog.allTraits()) obj.put(t, JSONObject(map))
			CellOutcome(JSONObject().put("kind", "mapping").put("title", "Model Traits").put("mappings", obj))
		}
		"compat" -> {
			val obj = JSONObject()
			for ((t, map) in catalog.allCompat()) obj.put(t, JSONObject(map))
			CellOutcome(JSONObject().put("kind", "mapping").put("title", "Compatibility Mapping").put("mappings", obj))
		}
		"crypto" -> {
			val res = client.listCryptoNetworks().json
			CellOutcome(
				JSONObject()
					.put("kind", "json")
					.put("title", "Venice Crypto RPC Networks")
					.put("data", res)
			)
		}
		else -> throw VeniceApiException("Unknown tool sub-mode: $subMode")
	}

	// ── Resume / Cancel / Cell Ops / Media ──────────────────────────────────

	private fun handleResumeJob(content: Content?): Content {
		val body = parseBody(content)
		val cellId = body.optInt("cellId", -1)
		val rec = session.getCell(cellId) ?: return jsonErr("Cell @$cellId not found")
		val pending = rec.pendingJob ?: return jsonErr("Cell @$cellId has no pending async job")
		val kind = pending.optString("kind")
		val queueId = pending.optString("queueId")
		val model = pending.optString("model")
		val dlUrl = pending.optString("downloadUrl", "").takeIf { it.isNotBlank() }
		val quoteUsd = pending.optDouble("quoteUsd", Double.NaN).takeIf { it.isFinite() }

		val job = ActiveJob("job-$cellId", cellId, kind, "Resuming $queueId")
		session.registerJob(job)
		val running = rec.copy(status = "running", error = null)
		session.upsertCell(running, persist = false)
		sendToAll(JSONObject().put("event", "cell_started").put("cell", running.toJson()))

		pool.submit {
			val startMs = System.currentTimeMillis()
			try {
				val outcome = if (kind == "music") {
					pollAndSaveMusic(cellId, queueId, model, quoteUsd, JSONArray(), job)
				} else {
					pollAndSaveVideo(cellId, queueId, model, dlUrl, quoteUsd, JSONArray(), job)
				}
				val done = running.copy(
					status = "ok",
					durationMs = System.currentTimeMillis() - startMs,
					view = outcome.view,
					pendingJob = null
				)
				session.upsertCell(done, persist = true)
				sendToAll(JSONObject().put("event", "cell_completed").put("cell", done.toJson()))
			} catch (e: Throwable) {
				val errRec = running.copy(
					status = "error",
					durationMs = System.currentTimeMillis() - startMs,
					error = (e as? VeniceApiException)?.toJson() ?: JSONObject().put("message", e.message ?: "Resume failed")
				)
				session.upsertCell(errRec, persist = true)
				sendToAll(JSONObject().put("event", "cell_error").put("cell", errRec.toJson()))
			} finally {
				session.unregisterJob(cellId)
			}
		}
		return jsonOk { put("cellId", cellId) }
	}

	private fun handleCancel(content: Content?): Content {
		val cellId = parseBody(content).optInt("cellId", -1)
		return jsonOk { put("cancelled", session.cancelJob(cellId)) }
	}

	private fun handleGetCell(header: JSONObject): Content {
		val id = queryParam(header, "id").toIntOrNull() ?: return jsonErr("Missing cell id")
		val rec = session.getCell(id) ?: return jsonErr("Cell @$id not found")
		return jsonOk { put("cell", rec.toJson()) }
	}

	private fun handleDeleteCell(content: Content?): Content {
		val id = parseBody(content).optInt("cellId", -1)
		return jsonOk { put("deleted", session.removeCell(id)) }
	}

	private fun handlePopout(content: Content?): Content {
		val id = parseBody(content).optInt("cellId", -1)
		val rec = session.getCell(id) ?: return jsonErr("Cell @$id not found")
		val url = "/popout.html?cellId=$id"
		val title = "sandolo — @$id (${rec.mode})"
		val mode = if (openNativeWindow?.invoke(url, title) == true) "webview" else "browser"
		return jsonOk { put("mode", mode).put("url", url).put("title", title) }
	}

	private fun handlePromptInsert(content: Content?): Content {
		val text = parseBody(content).optString("text", "")
		if (text.isNotEmpty()) {
			sendToAll(JSONObject().put("event", "prompt_insert").put("text", text))
		}
		return jsonOk()
	}

	private fun handleOpenUrl(content: Content?): Content {
		val url = parseBody(content).optString("url", "").trim()
		val uri = runCatching { URI.create(url) }.getOrNull()
			?: return jsonErr("Invalid URL")
		val host = uri.host?.lowercase().orEmpty()
		if (uri.scheme != "https" || (host != "venice.ai" && !host.endsWith(".venice.ai"))) {
			return jsonErr("Only https://venice.ai links can be opened.")
		}
		if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) {
			Desktop.getDesktop().browse(uri)
			return jsonOk { put("url", url) }
		}
		return jsonErr("Opening browser is not supported on this platform.")
	}

	private fun handleOpenFile(content: Content?): Content {
		val body = parseBody(content)
		val mediaId = body.optString("mediaId", "")
		val reveal = body.optBoolean("reveal", false)
		val file = if (mediaId.isNotBlank()) {
			session.mediaFile(mediaId)
		} else {
			body.optString("filePath", "").takeIf { it.isNotBlank() }?.let(::File)?.takeIf { it.exists() && session.isAllowedLocalFile(it) }
		} ?: return jsonErr("File not found or not accessible.")

		if (reveal && System.getProperty("os.name").lowercase().contains("win")) {
			ProcessBuilder("explorer.exe", "/select,${file.absolutePath}").start()
		} else if (Desktop.isDesktopSupported()) {
			Desktop.getDesktop().open(file)
		}
		return jsonOk { put("filePath", file.absolutePath) }
	}

	private fun handleMedia(header: JSONObject): Content? {
		val id = queryParam(header, "id")
		val file = session.mediaFile(id) ?: return null
		return FileContent(file)
	}

	// ── Helpers ─────────────────────────────────────────────────────────────

	private fun emitProgress(cellId: Int, message: String, percent: Int) {
		sendToAll(
			JSONObject()
				.put("event", "cell_progress")
				.put("cellId", cellId)
				.put("message", message)
				.put("percent", percent)
		)
	}

	private fun attUrlOrData(att: Attachment): String =
		att.url ?: fileToDataUrl(att.file!!, att.mimeType)

	private fun fileToDataUrl(file: File, mime: String): String =
		"data:$mime;base64,${Base64.getEncoder().encodeToString(file.readBytes())}"

	private fun parseSlashCommand(text: String): Pair<String, String>? {
		if (!text.startsWith("/")) return null
		val space = text.indexOfAny(charArrayOf(' ', '\n', '\t'))
		val cmd = (if (space < 0) text.substring(1) else text.substring(1, space)).lowercase()
		val rest = if (space < 0) "" else text.substring(space + 1).trim()
		return if (cmd.matches(Regex("[a-z0-9]+"))) cmd to rest else null
	}

	private fun modeKeyFor(mode: String, subMode: String): String? = when (mode) {
		"chat" -> "chat"
		"image" -> "image"
		"edit" -> when (subMode) {
			"bg_remove" -> null
			"upscale" -> "image_upscale"
			else -> "image_edit"
		}
		"video" -> "video_$subMode"
		"audio" -> "audio_$subMode"
		"tools" -> when (subMode) {
			"embed" -> "embedding"
			"responses" -> "chat"
			else -> null
		}
		else -> null
	}

	private fun mediaKindOf(file: File): String = when (file.extension.lowercase()) {
		"png", "jpg", "jpeg", "webp", "gif" -> "image"
		"mp4", "mov", "webm", "mkv" -> "video"
		"mp3", "wav", "wave", "flac", "ogg", "oga", "opus", "m4a", "aac" -> "audio"
		else -> "file"
	}

	private fun queryParam(header: JSONObject, name: String): String =
		header.optString(name, "").ifEmpty { header.optJSONObject("param")?.optString(name, "") ?: "" }

	private fun parseBody(content: Content?): JSONObject {
		val raw = content?.readString() ?: return JSONObject()
		return if (raw.isBlank()) JSONObject() else runCatching { JSONObject(raw) }.getOrDefault(JSONObject())
	}
}
