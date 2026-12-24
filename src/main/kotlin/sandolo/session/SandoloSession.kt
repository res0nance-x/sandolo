package sandolo.session

import r3.org.json.JSONArray
import r3.org.json.JSONObject
import sandolo.config.SandoloConfig
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

data class CellRecord(
	val id: Int,
	val mode: String,
	val subMode: String,
	val model: String,
	val prompt: String,
	val status: String, // "running" | "ok" | "error" | "cancelled"
	val durationMs: Long = 0L,
	val timestampMs: Long = System.currentTimeMillis(),
	val view: JSONObject = JSONObject(),
	val error: JSONObject? = null,
	val warnings: JSONArray = JSONArray(),
	val parentCellId: Int? = null,
	val params: JSONObject = JSONObject(),
	val pendingJob: JSONObject? = null
) {
	fun toJson(): JSONObject = JSONObject().apply {
		put("id", id)
		put("mode", mode)
		put("subMode", subMode)
		put("model", model)
		put("prompt", prompt)
		put("status", status)
		put("durationMs", durationMs)
		put("timestampMs", timestampMs)
		put("view", view)
		if (error != null) put("error", error)
		if (warnings.length() > 0) put("warnings", warnings)
		if (parentCellId != null) put("parentCellId", parentCellId)
		if (params.length() > 0) put("params", params)
		if (pendingJob != null) put("pendingJob", pendingJob)
	}

	companion object {
		fun fromJson(obj: JSONObject): CellRecord? {
			val id = obj.optInt("id", -1)
			if (id <= 0) return null
			return CellRecord(
				id = id,
				mode = obj.optString("mode", "chat"),
				subMode = obj.optString("subMode", ""),
				model = obj.optString("model", ""),
				prompt = obj.optString("prompt", ""),
				status = obj.optString("status", "ok"),
				durationMs = obj.optLong("durationMs", 0L),
				timestampMs = obj.optLong("timestampMs", 0L),
				view = obj.optJSONObject("view") ?: JSONObject(),
				error = obj.optJSONObject("error"),
				warnings = obj.optJSONArray("warnings") ?: JSONArray(),
				parentCellId = if (obj.has("parentCellId") && !obj.isNull("parentCellId")) obj.optInt("parentCellId") else null,
				params = obj.optJSONObject("params") ?: JSONObject(),
				pendingJob = obj.optJSONObject("pendingJob")
			)
		}
	}
}

class ActiveJob(
	val id: String,
	val cellId: Int,
	val mode: String,
	val label: String,
	val cancelFlag: AtomicBoolean = AtomicBoolean(false),
	val startedAtMs: Long = System.currentTimeMillis()
) {
	fun toJson(): JSONObject = JSONObject()
		.put("id", id)
		.put("cellId", cellId)
		.put("mode", mode)
		.put("label", label)
		.put("elapsedMs", (System.currentTimeMillis() - startedAtMs).coerceAtLeast(0L))
}

class SandoloSession(
	private val config: SandoloConfig
) {
	val sessionId: String = UUID.randomUUID().toString().substring(0, 8)
	private val sessionFile = File(config.configDir, "session.json")
	private val historyFile = File(config.configDir, "history.txt")

	private val nextCellId = AtomicInteger(1)
	private val cellLock = Any()
	private val cells = mutableListOf<CellRecord>()

	private val historyLock = Any()
	private val history = mutableListOf<String>()

	val mediaRegistry = ConcurrentHashMap<String, File>()
	private val fileToMediaId = ConcurrentHashMap<String, String>()

	private val activeJobs = ConcurrentHashMap<Int, ActiveJob>()

	@Volatile
	var onJobsChanged: ((Int) -> Unit)? = null

	init {
		loadSession()
		loadHistory()
	}

	private fun loadSession() {
		if (!sessionFile.isFile) return
		runCatching {
			val root = JSONObject(sessionFile.readText(Charsets.UTF_8))
			val arr = root.optJSONArray("cells") ?: return@runCatching
			var maxId = 0
			synchronized(cellLock) {
				cells.clear()
				for (i in 0 until arr.length()) {
					val obj = arr.optJSONObject(i) ?: continue
					val rec = CellRecord.fromJson(obj) ?: continue
					maxId = maxOf(maxId, rec.id)
					// Re-register any local media files referenced in persisted views
					reregisterMediaInView(rec.view)
					cells += rec
				}
				cells.sortBy { it.id }
			}
			val storedNext = root.optInt("nextCellId", maxId + 1)
			nextCellId.set(maxOf(storedNext, maxId + 1))
		}
	}

	private fun reregisterMediaInView(view: JSONObject) {
		val singlePath = view.optString("filePath", "")
		if (singlePath.isNotBlank()) {
			val f = File(singlePath)
			if (f.isFile) {
				val id = registerMedia(f)
				view.put("mediaId", id)
				view.put("mediaUrl", "/api/media?id=$id")
			}
		}
		view.optJSONArray("images")?.let { imgs ->
			for (i in 0 until imgs.length()) {
				val img = imgs.optJSONObject(i) ?: continue
				val p = img.optString("filePath", "")
				if (p.isNotBlank()) {
					val f = File(p)
					if (f.isFile) {
						val id = registerMedia(f)
						img.put("mediaId", id)
						img.put("mediaUrl", "/api/media?id=$id")
					}
				}
			}
		}
		view.optJSONArray("attachments")?.let { atts ->
			for (i in 0 until atts.length()) {
				val a = atts.optJSONObject(i) ?: continue
				val p = a.optString("filePath", "")
				if (p.isNotBlank()) {
					val f = File(p)
					if (f.isFile) {
						val id = registerMedia(f)
						a.put("mediaId", id)
						a.put("mediaUrl", "/api/media?id=$id")
					}
				}
			}
		}
	}

	private fun saveSession() {
		runCatching {
			val arr = JSONArray()
			synchronized(cellLock) {
				// Keep last 400 cells so session.json stays fast
				val slice = if (cells.size > 400) cells.takeLast(400) else cells
				for (c in slice) arr.put(c.toJson())
			}
			val root = JSONObject()
				.put("nextCellId", nextCellId.get())
				.put("cells", arr)
			SandoloConfig.atomicWriteText(sessionFile, root.toString())
		}
	}

	private fun loadHistory() {
		if (!historyFile.isFile) return
		runCatching {
			val lines = historyFile.readLines(Charsets.UTF_8).filter { it.isNotBlank() }
			synchronized(historyLock) {
				history.clear()
				history.addAll(lines.takeLast(MAX_HISTORY))
			}
		}
	}

	fun recordHistory(prompt: String) {
		val clean = prompt.trim().replace("\r\n", "\n")
		if (clean.isEmpty() || clean.length > 4000) return
		val singleLine = clean.replace("\n", " ⏎ ")
		synchronized(historyLock) {
			if (history.lastOrNull() == singleLine) return
			history += singleLine
			while (history.size > MAX_HISTORY) history.removeAt(0)
			runCatching {
				SandoloConfig.atomicWriteText(historyFile, history.joinToString("\n") + "\n")
			}
		}
	}

	fun listHistory(): List<String> = synchronized(historyLock) {
		history.map { it.replace(" ⏎ ", "\n") }
	}

	fun allocateCellId(): Int = nextCellId.getAndIncrement()

	fun upsertCell(record: CellRecord, persist: Boolean = true) {
		synchronized(cellLock) {
			cells.removeAll { it.id == record.id }
			cells += record
			cells.sortBy { it.id }
		}
		if (persist) saveSession()
	}

	fun listCells(): List<CellRecord> = synchronized(cellLock) { cells.toList() }

	fun getCell(id: Int): CellRecord? = synchronized(cellLock) { cells.firstOrNull { it.id == id } }

	fun removeCell(id: Int): Boolean {
		val removed = synchronized(cellLock) { cells.removeAll { it.id == id } }
		if (removed) saveSession()
		return removed
	}

	fun clearCells() {
		synchronized(cellLock) { cells.clear() }
		saveSession()
	}

	fun registerJob(job: ActiveJob) {
		activeJobs[job.cellId] = job
		onJobsChanged?.invoke(activeJobs.size)
	}

	fun unregisterJob(cellId: Int) {
		if (activeJobs.remove(cellId) != null) {
			onJobsChanged?.invoke(activeJobs.size)
		}
	}

	fun cancelJob(cellId: Int): Boolean {
		val job = activeJobs[cellId] ?: return false
		job.cancelFlag.set(true)
		return true
	}

	fun listActiveJobs(): List<ActiveJob> = activeJobs.values.sortedBy { it.startedAtMs }

	fun registerMedia(file: File): String {
		val canonical = file.absoluteFile.normalize()
		val key = canonical.path.lowercase()
		return fileToMediaId.computeIfAbsent(key) {
			val id = UUID.randomUUID().toString().replace("-", "").take(20)
			mediaRegistry[id] = canonical
			id
		}
	}

	fun mediaFile(id: String): File? = mediaRegistry[id]?.takeIf { it.isFile }

	fun allocateOutputFile(prefix: String, ext: String, subdir: String? = null): File {
		val base = if (subdir.isNullOrBlank()) config.outputsDir() else File(config.outputsDir(), subdir)
		base.mkdirs()
		val stamp = LocalDateTime.now().format(STAMP_FMT)
		val short = UUID.randomUUID().toString().substring(0, 6)
		val cleanExt = ext.trimStart('.').lowercase().ifEmpty { "bin" }
		val safePrefix = prefix.replace(Regex("""[^a-zA-Z0-9_-]"""), "_").ifEmpty { "out" }
		return File(base, "${safePrefix}_${stamp}_${short}.$cleanExt")
	}

	fun saveOutputBytes(prefix: String, ext: String, bytes: ByteArray, subdir: String? = null): File {
		val file = allocateOutputFile(prefix, ext, subdir)
		file.writeBytes(bytes)
		return file
	}

	fun buildChatHistory(parentCellId: Int?): List<Pair<String, String>> {
		if (parentCellId == null) return emptyList()
		val chain = mutableListOf<CellRecord>()
		val seen = mutableSetOf<Int>()
		var cursor: Int? = parentCellId
		while (cursor != null && cursor !in seen && chain.size < 40) {
			seen += cursor
			val rec = getCell(cursor) ?: break
			if (rec.mode == "chat" && rec.status == "ok") {
				chain.add(0, rec)
			}
			cursor = rec.parentCellId
		}
		val pairs = mutableListOf<Pair<String, String>>()
		for (c in chain) {
			val userText = c.prompt
			val assistantText = c.view.optString("content", "")
			if (userText.isNotBlank()) pairs += "user" to userText
			if (assistantText.isNotBlank()) pairs += "assistant" to assistantText
		}
		return pairs
	}

	fun findMediaFileForCell(cellId: Int, index: Int = 0): Pair<File, String>? {
		val rec = getCell(cellId) ?: return null
		val view = rec.view
		val imgs = view.optJSONArray("images")
		if (imgs != null && imgs.length() > 0) {
			val chosen = imgs.optJSONObject(index.coerceIn(0, imgs.length() - 1))
			val fp = chosen?.optString("filePath", "").orEmpty()
			if (fp.isNotBlank() && File(fp).isFile) return File(fp) to "image"
		}
		val fp = view.optString("filePath", "")
		if (fp.isNotBlank() && File(fp).isFile) {
			val kind = when (view.optString("kind")) {
				"image" -> "image"
				"video" -> "video"
				"audio" -> "audio"
				else -> "file"
			}
			return File(fp) to kind
		}
		return null
	}

	fun isAllowedLocalFile(file: File): Boolean {
		val norm = file.absoluteFile.normalize().toPath()
		val outRoot = config.outputsDir().absoluteFile.normalize().toPath()
		if (norm.startsWith(outRoot)) return true
		return mediaRegistry.values.any { it.absoluteFile.normalize().toPath() == norm }
	}

	fun cleanup() {
		for (job in activeJobs.values) {
			job.cancelFlag.set(true)
		}
		activeJobs.clear()
	}

	companion object {
		private const val MAX_HISTORY = 500
		private val STAMP_FMT = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss")
	}
}
