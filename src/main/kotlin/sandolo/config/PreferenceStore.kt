package sandolo.config

import r3.org.json.JSONArray
import r3.org.json.JSONObject
import java.io.File

class PreferenceStore(configDir: File = SandoloConfig.defaultConfigDir()) {
	private val file = File(configDir, "preferences.json")
	private val lock = Any()
	private var root: JSONObject = load()

	private fun load(): JSONObject {
		val loaded = if (file.isFile) {
			runCatching { JSONObject(file.readText(Charsets.UTF_8)) }.getOrDefault(JSONObject())
		} else {
			JSONObject()
		}
		ensureSchema(loaded)
		return loaded
	}

	private fun ensureSchema(obj: JSONObject) {
		if (!obj.has("models") || obj.optJSONObject("models") == null) obj.put("models", JSONObject())
		if (!obj.has("recents") || obj.optJSONObject("recents") == null) obj.put("recents", JSONObject())
		if (!obj.has("favorites") || obj.optJSONArray("favorites") == null) obj.put("favorites", JSONArray())
		if (!obj.has("defaults") || obj.optJSONObject("defaults") == null) obj.put("defaults", JSONObject())
		if (!obj.has("ttsVoices") || obj.optJSONObject("ttsVoices") == null) obj.put("ttsVoices", JSONObject())
		if (!obj.has("clonedVoices") || obj.optJSONArray("clonedVoices") == null) obj.put("clonedVoices", JSONArray())
		if (!obj.has("activeSubModes") || obj.optJSONObject("activeSubModes") == null) obj.put("activeSubModes", JSONObject())
		if (!obj.has("activeMode")) obj.put("activeMode", "chat")
		if (!obj.has("privacyOnly")) obj.put("privacyOnly", false)
		if (!obj.has("autoCleanupRemote")) obj.put("autoCleanupRemote", true)
	}

	fun snapshot(): JSONObject = synchronized(lock) { JSONObject(root.toString()) }

	fun modelFor(modeKey: String): String? = synchronized(lock) {
		root.getJSONObject("models").optString(modeKey, "").takeIf { it.isNotBlank() }
	}

	fun setModelFor(modeKey: String, modelId: String) {
		if (modeKey.isBlank() || modelId.isBlank()) return
		synchronized(lock) {
			root.getJSONObject("models").put(modeKey, modelId)
			val recentsObj = root.getJSONObject("recents")
			val current = mutableListOf(modelId)
			val prevArr = recentsObj.optJSONArray(modeKey)
			if (prevArr != null) {
				for (i in 0 until prevArr.length()) {
					val id = prevArr.optString(i, "")
					if (id.isNotBlank() && id !in current && current.size < MAX_RECENTS) {
						current += id
					}
				}
			}
			recentsObj.put(modeKey, JSONArray(current))
			saveLocked()
		}
	}

	fun toggleFavorite(modelId: String): Boolean = synchronized(lock) {
		val favs = root.getJSONArray("favorites")
		val list = mutableListOf<String>()
		var removed = false
		for (i in 0 until favs.length()) {
			val id = favs.optString(i, "")
			if (id == modelId) {
				removed = true
			} else if (id.isNotBlank()) {
				list += id
			}
		}
		if (!removed) list.add(0, modelId)
		root.put("favorites", JSONArray(list))
		saveLocked()
		!removed
	}

	fun recordClonedVoice(modelId: String, voiceId: String, label: String) {
		synchronized(lock) {
			val arr = root.getJSONArray("clonedVoices")
			val next = JSONArray()
			next.put(
				JSONObject()
					.put("model", modelId)
					.put("id", voiceId)
					.put("label", label.ifBlank { voiceId })
					.put("createdAt", System.currentTimeMillis())
			)
			for (i in 0 until arr.length()) {
				val item = arr.optJSONObject(i) ?: continue
				if (item.optString("id") == voiceId && item.optString("model") == modelId) continue
				if (next.length() < 50) next.put(item)
			}
			root.put("clonedVoices", next)
			root.getJSONObject("ttsVoices").put(modelId, voiceId)
			saveLocked()
		}
	}

	fun patch(update: JSONObject): JSONObject = synchronized(lock) {
		if (update.has("activeMode") && update.optString("activeMode").isNotBlank()) {
			root.put("activeMode", update.optString("activeMode"))
		}
		if (update.has("privacyOnly")) {
			root.put("privacyOnly", update.optBoolean("privacyOnly", false))
		}
		if (update.has("autoCleanupRemote")) {
			root.put("autoCleanupRemote", update.optBoolean("autoCleanupRemote", true))
		}
		if (update.has("maxUsdCap")) {
			if (update.isNull("maxUsdCap")) {
				root.remove("maxUsdCap")
			} else {
				val cap = update.optDouble("maxUsdCap", Double.NaN)
				if (cap.isFinite() && cap > 0.0) {
					root.put("maxUsdCap", cap)
				} else {
					root.remove("maxUsdCap")
				}
			}
		}
		update.optJSONObject("activeSubModes")?.let { sub ->
			val target = root.getJSONObject("activeSubModes")
			for (key in sub.keys()) {
				target.put(key, sub.optString(key))
			}
		}
		update.optJSONObject("models")?.let { models ->
			for (key in models.keys()) {
				val modelId = models.optString(key, "")
				if (modelId.isNotBlank()) {
					root.getJSONObject("models").put(key, modelId)
					val recentsObj = root.getJSONObject("recents")
					val current = mutableListOf(modelId)
					val prevArr = recentsObj.optJSONArray(key)
					if (prevArr != null) {
						for (i in 0 until prevArr.length()) {
							val id = prevArr.optString(i, "")
							if (id.isNotBlank() && id !in current && current.size < MAX_RECENTS) {
								current += id
							}
						}
					}
					recentsObj.put(key, JSONArray(current))
				}
			}
		}
		if (update.has("favorites")) {
			update.optJSONArray("favorites")?.let { root.put("favorites", it) }
		}
		update.optJSONObject("ttsVoices")?.let { voices ->
			val target = root.getJSONObject("ttsVoices")
			for (modelId in voices.keys()) {
				val voice = voices.optString(modelId, "")
				if (voice.isNotBlank()) target.put(modelId, voice)
			}
		}
		update.optJSONObject("defaults")?.let { defs ->
			val target = root.getJSONObject("defaults")
			for (mode in defs.keys()) {
				val modeObj = defs.optJSONObject(mode)
				if (modeObj != null) {
					val existing = target.optJSONObject(mode) ?: JSONObject()
					for (field in modeObj.keys()) {
						val value = modeObj.get(field)
						if (value == JSONObject.NULL) existing.remove(field) else existing.put(field, value)
					}
					target.put(mode, existing)
				}
			}
		}
		ensureSchema(root)
		saveLocked()
		JSONObject(root.toString())
	}

	fun maxUsdCap(): Double? = synchronized(lock) {
		if (!root.has("maxUsdCap") || root.isNull("maxUsdCap")) return@synchronized null
		val v = root.optDouble("maxUsdCap", Double.NaN)
		v.takeIf { it.isFinite() && it > 0.0 }
	}

	fun autoCleanupRemote(): Boolean = synchronized(lock) {
		root.optBoolean("autoCleanupRemote", true)
	}

	private fun saveLocked() {
		runCatching {
			SandoloConfig.atomicWriteText(file, root.toString(2) + "\n")
		}
	}

	companion object {
		private const val MAX_RECENTS = 8
	}
}
