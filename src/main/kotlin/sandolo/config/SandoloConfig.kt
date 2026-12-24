package sandolo.config

import r3.org.json.JSONObject
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

enum class ApiKeySource(val label: String) {
	ENV("env"),
	SANDOLO("sandolo"),
	VENICE_CLI("venice-cli"),
	NONE("none")
}

data class ResolvedApiKey(val key: String?, val source: ApiKeySource)

class SandoloConfig(
	val configDir: File = defaultConfigDir(),
	val veniceCliConfigFile: File = File(System.getProperty("user.home"), ".venice/config.json"),
	val defaultOutputsDir: File = File("D:\\data\\venice\\outputs"),
	val modelsTxtFallback: File = File("D:\\data\\venice\\models.txt"),
	private val envProvider: (String) -> String? = { System.getenv(it) }
) {
	private val configFile = File(configDir, "config.json")
	private val lock = Any()

	@Volatile
	private var data: JSONObject = loadJson()

	private fun loadJson(): JSONObject {
		if (!configFile.isFile) return JSONObject()
		return runCatching { JSONObject(configFile.readText(Charsets.UTF_8)) }.getOrDefault(JSONObject())
	}

	fun resolveApiKey(): ResolvedApiKey {
		val fromEnv = envProvider("VENICE_API_KEY")?.trim().orEmpty()
		if (fromEnv.isNotEmpty()) return ResolvedApiKey(fromEnv, ApiKeySource.ENV)

		val fromSandolo = synchronized(lock) { data.optString("api_key", "").trim() }
		if (fromSandolo.isNotEmpty()) return ResolvedApiKey(fromSandolo, ApiKeySource.SANDOLO)

		val fromVeniceCli = readVeniceCliApiKey()
		if (!fromVeniceCli.isNullOrEmpty()) return ResolvedApiKey(fromVeniceCli, ApiKeySource.VENICE_CLI)

		return ResolvedApiKey(null, ApiKeySource.NONE)
	}

	private fun readVeniceCliApiKey(): String? {
		if (!veniceCliConfigFile.isFile) return null
		return runCatching {
			val obj = JSONObject(veniceCliConfigFile.readText(Charsets.UTF_8))
			obj.optString("api_key", "").trim().takeIf { it.isNotEmpty() }
		}.getOrNull()
	}

	fun apiKeyStatusJson(): JSONObject {
		val resolved = resolveApiKey()
		return JSONObject()
			.put("configured", !resolved.key.isNullOrBlank())
			.put("source", resolved.source.label)
			.put("hasEnvKey", !envProvider("VENICE_API_KEY")?.trim().isNullOrEmpty())
			.put("hasSandoloKey", synchronized(lock) { data.optString("api_key", "").isNotBlank() })
			.put("hasVeniceCliKey", !readVeniceCliApiKey().isNullOrEmpty())
	}

	fun outputsDir(): File {
		val configured = synchronized(lock) { data.optString("outputs_dir", "").trim() }
		val dir = if (configured.isNotEmpty()) File(configured) else defaultOutputsDir
		runCatching { dir.mkdirs() }
		return dir
	}

	fun setApiKey(newKey: String?) {
		synchronized(lock) {
			if (newKey.isNullOrBlank()) {
				data.remove("api_key")
			} else {
				data.put("api_key", newKey.trim())
			}
			saveLocked()
		}
	}

	fun setOutputsDir(path: String?) {
		synchronized(lock) {
			if (path.isNullOrBlank()) {
				data.remove("outputs_dir")
			} else {
				val file = File(path.trim()).absoluteFile.normalize()
				file.mkdirs()
				data.put("outputs_dir", file.path)
			}
			saveLocked()
		}
	}

	private fun saveLocked() {
		configDir.mkdirs()
		atomicWriteText(configFile, data.toString(2) + "\n")
	}

	companion object {
		const val API_BASE_URL = "https://api.venice.ai/api/v1"

		fun defaultConfigDir(): File = File(System.getProperty("user.home"), ".sandolo")

		fun atomicWriteText(target: File, content: String) {
			target.parentFile?.mkdirs()
			val tmp = File(target.parentFile, "${target.name}.${Thread.currentThread().threadId()}.tmp")
			tmp.writeText(content, Charsets.UTF_8)
			try {
				Files.move(
					tmp.toPath(),
					target.toPath(),
					StandardCopyOption.REPLACE_EXISTING,
					StandardCopyOption.ATOMIC_MOVE
				)
			} catch (_: AtomicMoveNotSupportedException) {
				Files.move(
					tmp.toPath(),
					target.toPath(),
					StandardCopyOption.REPLACE_EXISTING
				)
			}
		}
	}
}
