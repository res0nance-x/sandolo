package sandolo

import r3.http.WebServer
import r3.org.json.JSONObject
import sandolo.api.VeniceClient
import sandolo.config.ApiKeySource
import sandolo.config.PreferenceStore
import sandolo.config.SandoloConfig
import sandolo.models.ModelCatalog
import sandolo.server.SandoloApiHandler
import sandolo.session.SandoloSession
import java.io.File
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class SandoloCoreTest {

	@Test
	fun parsesAll465ModelsFromSnapshot() {
		val txt = File("D:\\data\\venice\\models.txt")
		if (!txt.isFile) return
		val models = ModelCatalog.parseModelsTxt(txt)
		assertEquals(465, models.size)
		assertEquals(146, models.count { it.category == "text" })
		assertEquals(55, models.count { it.category == "image" })
		assertEquals(40, models.count { it.category == "inpaint" })
		assertEquals(1, models.count { it.category == "upscale" })
		assertEquals(198, models.count { it.category == "video" })
		assertEquals(11, models.count { it.category == "tts" })
		assertEquals(5, models.count { it.category == "asr" })
		assertEquals(9, models.count { it.category == "embedding" })
		assertEquals(128, models.count { it.isPrivate })
		// Video submode classification covers everything
		val videoSubs = models.filter { it.category == "video" }.groupBy { it.subMode }.mapValues { it.value.size }
		assertEquals(62, videoSubs["t2v"])
		assertEquals(68, videoSubs["i2v"])
		assertEquals(40, videoSubs["r2v"])
		assertEquals(13, videoSubs["v2v"])
		assertEquals(4, videoSubs["extend"])
		assertEquals(11, videoSubs["upscale"])
	}

	@Test
	fun apiKeyPrecedenceAndNoSecretLeak() {
		val tmp = Files.createTempDirectory("sandolo-cfg-test").toFile()
		try {
			val fakeCli = File(tmp, "venice-cli.json").apply {
				writeText("""{"api_key":"cli-secret"}""")
			}
			val cfgNoEnv = SandoloConfig(
				configDir = File(tmp, "sandolo"),
				veniceCliConfigFile = fakeCli,
				envProvider = { null }
			)
			val r1 = cfgNoEnv.resolveApiKey()
			assertEquals(ApiKeySource.VENICE_CLI, r1.source)
			assertEquals("cli-secret", r1.key)
			assertFalse(cfgNoEnv.apiKeyStatusJson().toString().contains("cli-secret"))

			cfgNoEnv.setApiKey("sandolo-secret")
			val r2 = cfgNoEnv.resolveApiKey()
			assertEquals(ApiKeySource.SANDOLO, r2.source)
			assertEquals("sandolo-secret", r2.key)

			val cfgWithEnv = SandoloConfig(
				configDir = File(tmp, "sandolo"),
				veniceCliConfigFile = fakeCli,
				envProvider = { if (it == "VENICE_API_KEY") "env-secret" else null }
			)
			val r3 = cfgWithEnv.resolveApiKey()
			assertEquals(ApiKeySource.ENV, r3.source)
			assertEquals("env-secret", r3.key)
			assertFalse(cfgWithEnv.apiKeyStatusJson().toString().contains("env-secret"))
		} finally {
			tmp.deleteRecursively()
		}
	}

	@Test
	fun preferencesPersistModelsFavoritesRecentsAndVoices() {
		val tmp = Files.createTempDirectory("sandolo-pref-test").toFile()
		try {
			val store = PreferenceStore(tmp)
			store.setModelFor("chat", "deepseek-v4-1-flash-1017-uncensored")
			store.setModelFor("chat", "claude-sonnet-5")
			store.setModelFor("video_i2v", "wan-2.6-image-to-video")
			assertTrue(store.toggleFavorite("claude-sonnet-5"))
			store.recordClonedVoice("tts-chatterbox-hd", "vv_123", "My Voice")
			store.patch(
				JSONObject()
					.put("maxUsdCap", 2.5)
					.put("activeMode", "image")
					.put("defaults", JSONObject().put("image", JSONObject().put("aspectRatio", "16:9")))
			)

			val reloaded = PreferenceStore(tmp)
			assertEquals("claude-sonnet-5", reloaded.modelFor("chat"))
			assertEquals("wan-2.6-image-to-video", reloaded.modelFor("video_i2v"))
			assertEquals(2.5, reloaded.maxUsdCap())
			val snap = reloaded.snapshot()
			assertEquals("image", snap.getString("activeMode"))
			assertEquals("16:9", snap.getJSONObject("defaults").getJSONObject("image").getString("aspectRatio"))
			assertEquals("vv_123", snap.getJSONObject("ttsVoices").getString("tts-chatterbox-hd"))
			assertEquals("claude-sonnet-5", snap.getJSONObject("recents").getJSONArray("chat").getString(0))
			assertEquals("deepseek-v4-1-flash-1017-uncensored", snap.getJSONObject("recents").getJSONArray("chat").getString(1))
			assertFalse(reloaded.toggleFavorite("claude-sonnet-5"))
		} finally {
			tmp.deleteRecursively()
		}
	}

	@Test
	fun mediaHeaderAndMimeDetection() {
		val pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 0)
		val jpgBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())
		val webpBytes = "RIFF0000WEBP".toByteArray(Charsets.US_ASCII)
		val mp4Bytes = byteArrayOf(0, 0, 0, 0x18, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte())

		assertEquals("png", VeniceClient.detectImageExtension(pngBytes))
		assertEquals("jpg", VeniceClient.detectImageExtension(jpgBytes))
		assertEquals("webp", VeniceClient.detectImageExtension(webpBytes))
		assertTrue(VeniceClient.isMp4Header(mp4Bytes))
		assertFalse(VeniceClient.isMp4Header(pngBytes))
		assertEquals("mp3", VeniceClient.extensionForAudioContentType("audio/mpeg; charset=utf-8"))
		assertEquals("wav", VeniceClient.extensionForAudioContentType("audio/x-wav"))
		assertNotNull(VeniceClient.mimeForFile(File("clip.mp4")))
	}

	@Test
	fun apiServerHandlesInitPrefsAndSlashCommands() {
		val tmp = Files.createTempDirectory("sandolo-srv-test").toFile()
		val server = WebServer("localhost", 0, tmp)
		try {
			val cfg = SandoloConfig(
				configDir = File(tmp, "cfg"),
				veniceCliConfigFile = File(tmp, "missing.json"),
				defaultOutputsDir = File(tmp, "outputs"),
				envProvider = { null }
			)
			val prefs = PreferenceStore(cfg.configDir)
			val catalog = ModelCatalog(cfg.configDir, File("D:\\data\\venice\\models.txt"))
			val client = VeniceClient(cfg)
			val session = SandoloSession(cfg)
			val events = mutableListOf<JSONObject>()
			val handler = SandoloApiHandler(cfg, prefs, catalog, client, session) { ev ->
				synchronized(events) { events += ev }
			}
			server.handlers.add(handler)
			server.start(0, true)
			val port = server.myServerSocket.localPort
			val http = HttpClient.newBuilder()
				.version(HttpClient.Version.HTTP_1_1)
				.connectTimeout(Duration.ofSeconds(5))
				.build()

			// /api/init
			val initResp = http.send(
				HttpRequest.newBuilder(URI.create("http://localhost:$port/api/init"))
					.timeout(Duration.ofSeconds(5))
					.GET().build(),
				HttpResponse.BodyHandlers.ofString()
			)
			assertEquals(200, initResp.statusCode())
			val initJson = JSONObject(initResp.body())
			assertTrue(initJson.getBoolean("ok"))
			assertFalse(initJson.getJSONObject("apiKey").getBoolean("configured"))

			// /api/prefs
			val prefResp = http.send(
				HttpRequest.newBuilder(URI.create("http://localhost:$port/api/prefs"))
					.timeout(Duration.ofSeconds(5))
					.header("Content-Type", "application/json")
					.POST(HttpRequest.BodyPublishers.ofString("""{"activeMode":"video","models":{"video_t2v":"wan-2.6-text-to-video"}}"""))
					.build(),
				HttpResponse.BodyHandlers.ofString()
			)
			assertEquals(200, prefResp.statusCode())
			assertEquals("wan-2.6-text-to-video", prefs.modelFor("video_t2v"))

			// /api/run /help
			val helpResp = http.send(
				HttpRequest.newBuilder(URI.create("http://localhost:$port/api/run"))
					.timeout(Duration.ofSeconds(5))
					.header("Content-Type", "application/json")
					.POST(HttpRequest.BodyPublishers.ofString("""{"mode":"chat","prompt":"/help"}"""))
					.build(),
				HttpResponse.BodyHandlers.ofString()
			)
			val helpJson = JSONObject(helpResp.body())
			assertTrue(helpJson.getBoolean("ok"))
			val cellId = helpJson.getInt("cellId")
			assertEquals("help", session.getCell(cellId)?.view?.optString("kind"))

			// /api/run /models video
			val modelsResp = http.send(
				HttpRequest.newBuilder(URI.create("http://localhost:$port/api/run"))
					.timeout(Duration.ofSeconds(5))
					.header("Content-Type", "application/json")
					.POST(HttpRequest.BodyPublishers.ofString("""{"mode":"chat","prompt":"/models video"}"""))
					.build(),
				HttpResponse.BodyHandlers.ofString()
			)
			val mCellId = JSONObject(modelsResp.body()).getInt("cellId")
			val deadline = System.currentTimeMillis() + 5000
			while (session.getCell(mCellId)?.status == "running" && System.currentTimeMillis() < deadline) {
				Thread.sleep(25)
			}
			val mCell = session.getCell(mCellId)
			assertEquals("ok", mCell?.status)
			assertEquals("models", mCell?.view?.optString("kind"))
		} finally {
			runCatching { server.stop() }
			tmp.deleteRecursively()
		}
	}
}
