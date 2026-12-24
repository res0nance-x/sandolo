package sandolo.models

import r3.org.json.JSONArray
import r3.org.json.JSONObject
import sandolo.config.PreferenceStore
import sandolo.config.SandoloConfig
import java.io.File

data class VeniceModel(
	val id: String,
	val name: String,
	val category: String,
	val subMode: String,
	val description: String = "",
	val privacy: String = "unknown",
	val capabilities: JSONObject = JSONObject(),
	val constraints: JSONObject = JSONObject(),
	val pricing: JSONObject = JSONObject(),
	val voices: List<String> = emptyList(),
	val defaultVoice: String? = null,
	val supportedFormats: List<String> = emptyList(),
	val supportsCustomVoiceId: Boolean = false,
	val voiceCloning: JSONObject? = null,
	val traits: List<String> = emptyList(),
	val extraSpec: JSONObject = JSONObject(),
	val deprecated: Boolean = false,
	val replacement: String? = null,
	val rawSpec: JSONObject = JSONObject()
) {
	val isPrivate: Boolean get() = privacy.equals("private", ignoreCase = true)
	val isE2EE: Boolean
		get() = capabilities.optBoolean("supportsE2EE", false) || id.contains("e2ee", ignoreCase = true)
	val isTEE: Boolean
		get() = capabilities.optBoolean("supportsTeeAttestation", false) || isE2EE

	fun modeKey(): String = when (category) {
		"text" -> "chat"
		"image" -> "image"
		"inpaint" -> "image_edit"
		"upscale" -> "image_upscale"
		"video" -> "video_$subMode"
		"tts" -> "audio_tts"
		"music" -> "audio_music"
		"asr" -> "audio_stt"
		"embedding" -> "embedding"
		else -> category
	}

	fun toJson(): JSONObject = JSONObject().apply {
		put("id", id)
		put("name", name)
		put("category", category)
		put("subMode", subMode)
		put("modeKey", modeKey())
		put("description", description)
		put("privacy", privacy)
		put("isPrivate", isPrivate)
		put("isE2EE", isE2EE)
		put("isTEE", isTEE)
		put("capabilities", capabilities)
		put("constraints", constraints)
		put("pricing", pricing)
		put("voices", JSONArray(voices))
		if (defaultVoice != null) put("defaultVoice", defaultVoice)
		put("supportedFormats", JSONArray(supportedFormats))
		put("supportsCustomVoiceId", supportsCustomVoiceId)
		if (voiceCloning != null) put("voiceCloning", voiceCloning)
		put("traits", JSONArray(traits))
		put("extraSpec", extraSpec)
		put("deprecated", deprecated)
		if (replacement != null) put("replacement", replacement)
	}
}

class ModelCatalog(
	private val configDir: File = SandoloConfig.defaultConfigDir(),
	private val modelsTxtFallback: File = File("D:\\data\\venice\\models.txt")
) {
	private val cacheFile = File(configDir, "models-cache.json")
	private val lock = Any()

	private var models: List<VeniceModel> = emptyList()
	private var byId: Map<String, VeniceModel> = emptyMap()
	private var traitsByType: MutableMap<String, Map<String, String>> = mutableMapOf()
	private var compatByType: MutableMap<String, Map<String, String>> = mutableMapOf()
	private var imageStyles: List<String> = emptyList()
	private var source: String = "empty"
	private var updatedAtMs: Long = 0L

	init {
		loadInitial()
	}

	private fun loadInitial() {
		if (cacheFile.isFile) {
			val loaded = runCatching { loadCache(cacheFile) }.getOrNull()
			if (loaded != null && loaded.isNotEmpty()) {
				synchronized(lock) {
					setModelsLocked(loaded, "cache")
				}
				return
			}
		}
		if (modelsTxtFallback.isFile) {
			val parsed = runCatching { parseModelsTxt(modelsTxtFallback) }.getOrNull()
			if (!parsed.isNullOrEmpty()) {
				synchronized(lock) {
					setModelsLocked(parsed, "models.txt")
				}
			}
		}
	}

	fun updateLive(
		rawModels: List<JSONObject>,
		traits: Map<String, Map<String, String>>,
		compat: Map<String, Map<String, String>>,
		styles: List<String>
	) {
		val parsed = rawModels.mapNotNull { fromApiJson(it) }
			.sortedWith(compareBy({ it.category }, { it.subMode }, { it.id.lowercase() }))
		synchronized(lock) {
			traitsByType.clear()
			traitsByType.putAll(traits)
			compatByType.clear()
			compatByType.putAll(compat)
			if (styles.isNotEmpty()) imageStyles = styles.distinct()
			if (parsed.isNotEmpty()) {
				setModelsLocked(parsed, "live")
				updatedAtMs = System.currentTimeMillis()
				saveCacheLocked()
			}
		}
	}

	private fun setModelsLocked(list: List<VeniceModel>, src: String) {
		models = list
		byId = list.associateBy { it.id.lowercase() }
		source = src
	}

	fun listAll(): List<VeniceModel> = synchronized(lock) { models.toList() }

	fun find(id: String?): VeniceModel? {
		if (id.isNullOrBlank()) return null
		return synchronized(lock) { byId[id.trim().lowercase()] }
	}

	fun styles(): List<String> = synchronized(lock) { imageStyles.toList() }

	fun traitsMap(type: String): Map<String, String> = synchronized(lock) {
		traitsByType[type.lowercase()] ?: emptyMap()
	}

	fun allTraits(): Map<String, Map<String, String>> = synchronized(lock) {
		traitsByType.toMap()
	}

	fun allCompat(): Map<String, Map<String, String>> = synchronized(lock) {
		compatByType.toMap()
	}

	fun sourceName(): String = synchronized(lock) { source }

	fun defaultModelFor(modeKey: String, prefs: PreferenceStore): String? {
		val saved = prefs.modelFor(modeKey)
		if (saved != null && (find(saved) != null || modeKey == "audio_music")) {
			return saved
		}
		val all = listAll()
		val (cat, sub) = splitModeKey(modeKey)
		val candidates = all.filter {
			it.category == cat && (sub == null || it.subMode == sub)
		}
		// 1. Check live traits map for "default"
		val traitType = when (cat) {
			"text" -> "text"
			"image" -> "image"
			else -> cat
		}
		val traitDefault = traitsMap(traitType)["default"]
		if (traitDefault != null && candidates.any { it.id.equals(traitDefault, ignoreCase = true) }) {
			return candidates.first { it.id.equals(traitDefault, ignoreCase = true) }.id
		}
		// 2. Curated sensible fallbacks matching venice-cli defaults
		val preferred = PREFERRED_DEFAULTS[modeKey].orEmpty()
		for (p in preferred) {
			candidates.firstOrNull { it.id.equals(p, ignoreCase = true) }?.let { return it.id }
		}
		// 3. First available model in that category/submode
		return candidates.firstOrNull()?.id ?: preferred.firstOrNull()
	}

	fun summaryJson(prefs: PreferenceStore): JSONObject = synchronized(lock) {
		val counts = JSONObject()
		for (m in models) {
			val k = m.modeKey()
			counts.put(k, counts.optInt(k, 0) + 1)
		}
		val recommended = JSONObject()
		for (modeKey in ALL_MODE_KEYS) {
			defaultModelFor(modeKey, prefs)?.let { recommended.put(modeKey, it) }
		}
		JSONObject().apply {
			put("source", source)
			put("total", models.size)
			put("updatedAtMs", updatedAtMs)
			put("counts", counts)
			put("recommended", recommended)
		}
	}

	fun toPayloadJson(prefs: PreferenceStore): JSONObject = synchronized(lock) {
		val arr = JSONArray()
		for (m in models) arr.put(m.toJson())

		val traitsObj = JSONObject()
		for ((t, map) in traitsByType) {
			traitsObj.put(t, JSONObject(map))
		}
		val compatObj = JSONObject()
		for ((t, map) in compatByType) {
			compatObj.put(t, JSONObject(map))
		}
		JSONObject().apply {
			put("source", source)
			put("total", models.size)
			put("updatedAtMs", updatedAtMs)
			put("models", arr)
			put("traits", traitsObj)
			put("compat", compatObj)
			put("styles", JSONArray(imageStyles))
			put("summary", summaryJson(prefs))
		}
	}

	private fun saveCacheLocked() {
		runCatching {
			val arr = JSONArray()
			for (m in models) {
				arr.put(
					JSONObject()
						.put("id", m.id)
						.put("category", m.category)
						.put("subMode", m.subMode)
						.put("name", m.name)
						.put("description", m.description)
						.put("privacy", m.privacy)
						.put("capabilities", m.capabilities)
						.put("constraints", m.constraints)
						.put("pricing", m.pricing)
						.put("voices", JSONArray(m.voices))
						.put("defaultVoice", m.defaultVoice ?: JSONObject.NULL)
						.put("supportedFormats", JSONArray(m.supportedFormats))
						.put("supportsCustomVoiceId", m.supportsCustomVoiceId)
						.put("voiceCloning", m.voiceCloning ?: JSONObject.NULL)
						.put("traits", JSONArray(m.traits))
						.put("extraSpec", m.extraSpec)
						.put("deprecated", m.deprecated)
						.put("replacement", m.replacement ?: JSONObject.NULL)
				)
			}
			val traitsObj = JSONObject()
			for ((t, map) in traitsByType) traitsObj.put(t, JSONObject(map))
			val compatObj = JSONObject()
			for ((t, map) in compatByType) compatObj.put(t, JSONObject(map))
			val cache = JSONObject()
				.put("updatedAtMs", updatedAtMs)
				.put("models", arr)
				.put("traits", traitsObj)
				.put("compat", compatObj)
				.put("styles", JSONArray(imageStyles))
			SandoloConfig.atomicWriteText(cacheFile, cache.toString())
		}
	}

	private fun loadCache(file: File): List<VeniceModel> {
		val root = JSONObject(file.readText(Charsets.UTF_8))
		updatedAtMs = root.optLong("updatedAtMs", 0L)
		root.optJSONArray("styles")?.let { arr ->
			imageStyles = (0 until arr.length()).mapNotNull { arr.optString(it, "").takeIf(String::isNotBlank) }
		}
		root.optJSONObject("traits")?.let { obj ->
			for (k in obj.keys()) {
				val sub = obj.optJSONObject(k) ?: continue
				traitsByType[k] = sub.keys().asSequence().associateWith { sub.optString(it) }
			}
		}
		root.optJSONObject("compat")?.let { obj ->
			for (k in obj.keys()) {
				val sub = obj.optJSONObject(k) ?: continue
				compatByType[k] = sub.keys().asSequence().associateWith { sub.optString(it) }
			}
		}
		val arr = root.optJSONArray("models") ?: return emptyList()
		val list = mutableListOf<VeniceModel>()
		for (i in 0 until arr.length()) {
			val o = arr.optJSONObject(i) ?: continue
			val id = o.optString("id", "").trim()
			if (id.isEmpty()) continue
			val cat = o.optString("category", "text")
			val sub = o.optString("subMode", inferSubMode(id, cat))
			list += VeniceModel(
				id = id,
				name = o.optString("name", id),
				category = cat,
				subMode = sub,
				description = o.optString("description", ""),
				privacy = o.optString("privacy", "unknown"),
				capabilities = o.optJSONObject("capabilities") ?: JSONObject(),
				constraints = o.optJSONObject("constraints") ?: JSONObject(),
				pricing = o.optJSONObject("pricing") ?: JSONObject(),
				voices = o.optJSONArray("voices").toStringList(),
				defaultVoice = o.optString("defaultVoice", "").takeIf { it.isNotBlank() && it != "null" },
				supportedFormats = o.optJSONArray("supportedFormats").toStringList(),
				supportsCustomVoiceId = o.optBoolean("supportsCustomVoiceId", false),
				voiceCloning = o.optJSONObject("voiceCloning"),
				traits = o.optJSONArray("traits").toStringList(),
				extraSpec = o.optJSONObject("extraSpec") ?: JSONObject(),
				deprecated = o.optBoolean("deprecated", false),
				replacement = o.optString("replacement", "").takeIf { it.isNotBlank() && it != "null" }
			)
		}
		return list
	}

	companion object {
		val ALL_MODE_KEYS = listOf(
			"chat",
			"image",
			"image_edit",
			"image_upscale",
			"video_t2v",
			"video_i2v",
			"video_r2v",
			"video_v2v",
			"video_extend",
			"video_upscale",
			"audio_tts",
			"audio_music",
			"audio_stt",
			"embedding"
		)

		private val PREFERRED_DEFAULTS = mapOf(
			"chat" to listOf("deepseek-v4-1-flash-1017-uncensored", "deepseek-v4-1-flash-1017", "zai-org-glm-5-2", "openai-gpt-54"),
			"image" to listOf("flux-2-pro", "z-image-turbo", "nano-banana-2", "flux-3-image"),
			"image_edit" to listOf("flux-2-max-edit", "qwen-edit-uncensored", "nano-banana-2-edit", "gpt-image-2-edit"),
			"image_upscale" to listOf("upscaler"),
			"video_t2v" to listOf("wan-2.6-text-to-video", "veo3.1-fast-text-to-video", "kling-v3-pro-text-to-video"),
			"video_i2v" to listOf("wan-2.6-image-to-video", "veo3.1-fast-image-to-video", "kling-v3-pro-image-to-video"),
			"video_r2v" to listOf("wan-2-7-reference-to-video", "seedance-2-0-reference-to-video-basic", "kling-o3-pro-reference-to-video"),
			"video_v2v" to listOf("wan-2-7-video-to-video", "happyhorse-1-0-video-to-video"),
			"video_extend" to listOf("flux-3-extend-video", "happywan-extend-video"),
			"video_upscale" to listOf("topaz-video-upscale", "topaz-video-starlight-fast"),
			"audio_tts" to listOf("tts-kokoro", "tts-elevenlabs-turbo-v2-5", "tts-chatterbox-hd"),
			"audio_music" to listOf("elevenlabs-music", "minimax-music-v26"),
			"audio_stt" to listOf("nvidia/parakeet-tdt-0.6b-v3", "openai/whisper-large-v3"),
			"embedding" to listOf("text-embedding-3-small", "text-embedding-bge-m3")
		)

		fun splitModeKey(modeKey: String): Pair<String, String?> = when (modeKey) {
			"chat" -> "text" to null
			"image" -> "image" to null
			"image_edit" -> "inpaint" to null
			"image_upscale" -> "upscale" to null
			"audio_tts" -> "tts" to "tts"
			"audio_music" -> "music" to "music"
			"audio_stt" -> "asr" to "stt"
			"embedding" -> "embedding" to null
			else -> if (modeKey.startsWith("video_")) "video" to modeKey.removePrefix("video_") else modeKey to null
		}

		fun inferSubMode(id: String, category: String): String {
			val lower = id.lowercase()
			return when (category) {
				"video" -> when {
					lower.startsWith("topaz-") || lower.startsWith("depth-anything") -> "upscale"
					lower.contains("extend") -> "extend"
					lower.contains("video-to-video") || lower.contains("edit-video") -> "v2v"
					lower.contains("reference-to-video") || lower.contains("motion-control") || lower.contains("recast") -> "r2v"
					lower.contains("image-to-video") ||
						lower == "runway-gen4-5" ||
						lower == "runway-gen4-turbo" ||
						lower.contains("transition") ||
						lower.contains("first-last-frame") ||
						lower.contains("multi-angle") -> "i2v"
					lower.contains("text-to-video") || lower.endsWith("-text") -> "t2v"
					else -> "t2v"
				}
				"tts" -> "tts"
				"music" -> "music"
				"asr" -> "stt"
				"inpaint" -> "edit"
				"upscale" -> "upscale"
				"image" -> "generate"
				"embedding" -> "embed"
				else -> "chat"
			}
		}

		fun fromApiJson(obj: JSONObject): VeniceModel? {
			val id = obj.optString("id", "").trim()
			if (id.isEmpty()) return null
			val rawType = obj.optString("type", "text").lowercase().ifBlank { "text" }
			val spec = obj.optJSONObject("model_spec") ?: JSONObject()
			val caps = spec.optJSONObject("capabilities") ?: JSONObject()
			val constraints = spec.optJSONObject("constraints") ?: JSONObject()
			val pricing = spec.optJSONObject("pricing") ?: JSONObject()
			val privacyRaw = spec.optString("privacy", "").lowercase()
			val privacy = when {
				privacyRaw == "private" -> "private"
				privacyRaw.isNotEmpty() -> privacyRaw
				caps.optBoolean("privacy", false) -> "private"
				else -> "anonymized"
			}
			val category = when (rawType) {
				"text", "image", "inpaint", "upscale", "video", "tts", "asr", "music", "embedding" -> rawType
				else -> "text"
			}
			val subMode = inferSubMode(id, category)
			val extra = JSONObject()
			for (k in listOf(
				"availableContextTokens", "maxCompletionTokens", "offline", "betaModel",
				"supports_lyrics", "lyrics_required", "supports_lyrics_optimizer",
				"supports_loop", "supports_force_instrumental", "supports_speed",
				"min_speed", "max_speed", "min_duration", "max_duration",
				"default_format", "default_voice", "supports_custom_voice_id",
				"model_sets", "deprecation"
			)) {
				if (spec.has(k) && !spec.isNull(k)) extra.put(k, spec.get(k))
			}
			val depObj = spec.optJSONObject("deprecation")
			val deprecated = spec.optBoolean("deprecated", false) || depObj != null
			val replacement = depObj?.optString("replacement", "")?.takeIf { it.isNotBlank() }
				?: spec.optString("replacement", "").takeIf { it.isNotBlank() }

			return VeniceModel(
				id = id,
				name = spec.optString("name", id).ifBlank { id },
				category = category,
				subMode = subMode,
				description = spec.optString("description", ""),
				privacy = privacy,
				capabilities = caps,
				constraints = constraints,
				pricing = pricing,
				voices = spec.optJSONArray("voices").toStringList(),
				defaultVoice = spec.optString("default_voice", "").takeIf { it.isNotBlank() },
				supportedFormats = spec.optJSONArray("supported_formats").toStringList(),
				supportsCustomVoiceId = spec.optBoolean("supports_custom_voice_id", false),
				voiceCloning = spec.optJSONObject("voice_cloning"),
				traits = spec.optJSONArray("traits").toStringList(),
				extraSpec = extra,
				deprecated = deprecated,
				replacement = replacement,
				rawSpec = spec
			)
		}

		fun parseModelsTxt(file: File): List<VeniceModel> {
			if (!file.isFile) return emptyList()
			val result = mutableListOf<VeniceModel>()
			var currentSection = ""
			var curId: String? = null
			var curPrivacy = "anonymized"
			val curDesc = StringBuilder()

			fun flush() {
				val id = curId ?: return
				val category = when {
					currentSection.contains("Text Models") -> "text"
					currentSection.contains("Image Models") -> "image"
					currentSection.contains("Inpaint Models") -> "inpaint"
					currentSection.contains("Upscale Models") -> "upscale"
					currentSection.contains("Video Models") -> "video"
					currentSection.contains("Audio Models") -> if (id.startsWith("tts-")) "tts" else "asr"
					currentSection.contains("Embedding Models") -> "embedding"
					currentSection.contains("Music Models") -> "music"
					else -> "text"
				}
				result += VeniceModel(
					id = id,
					name = id,
					category = category,
					subMode = inferSubMode(id, category),
					description = curDesc.toString().trim().replace(Regex("\\s+"), " "),
					privacy = curPrivacy
				)
				curId = null
				curDesc.setLength(0)
			}

			val headerRegex = Regex("""^[^\s].*Models$""")
			val entryRegex = Regex("""^\s{2}(\S+)\s+(\S+)\s*$""")

			for (line in file.readLines(Charsets.UTF_8)) {
				val trimmed = line.trim()
				if (trimmed.isEmpty() || trimmed.startsWith("──")) continue
				if (trimmed.startsWith("🔒 =") || trimmed.startsWith("📊 =")) {
					flush()
					break
				}
				if (headerRegex.matches(trimmed)) {
					flush()
					currentSection = trimmed
					continue
				}
				val m = entryRegex.matchEntire(line)
				if (m != null && currentSection.isNotEmpty()) {
					flush()
					val icon = m.groupValues[1]
					curId = m.groupValues[2]
					curPrivacy = if (icon.contains("🔒")) "private" else "anonymized"
					continue
				}
				if (curId != null && line.startsWith("     ")) {
					if (curDesc.isNotEmpty()) curDesc.append(' ')
					curDesc.append(trimmed)
				}
			}
			flush()
			return result
		}

		private fun JSONArray?.toStringList(): List<String> {
			if (this == null) return emptyList()
			val out = mutableListOf<String>()
			for (i in 0 until length()) {
				val s = optString(i, "")
				if (s.isNotBlank()) out += s
			}
			return out
		}
	}
}
