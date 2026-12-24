package sandolo

import r3.http.HandlerFactory
import r3.http.RequestLogRouter
import r3.http.WebServer
import r3.key.Key128
import sandolo.api.VeniceClient
import sandolo.config.PreferenceStore
import sandolo.config.SandoloConfig
import sandolo.gui.NativeResources
import sandolo.gui.WebView
import sandolo.gui.WindowPlacementStore
import sandolo.models.ModelCatalog
import sandolo.server.SandoloApiHandler
import sandolo.session.SandoloSession
import java.awt.Desktop
import java.io.File
import java.net.URI
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

fun main(args: Array<String>) {
	val portIdx = args.indexOf("--port")
	val httpPort = if (portIdx >= 0 && portIdx + 1 < args.size) args[portIdx + 1].toIntOrNull() ?: 0 else 0
	val forceBrowser = "--browser" in args
	val debug = "--debug" in args

	val config = SandoloConfig()
	val outIdx = args.indexOf("--outputs")
	if (outIdx >= 0 && outIdx + 1 < args.size) {
		config.setOutputsDir(args[outIdx + 1])
	}
	config.outputsDir() // Ensure directory exists

	val prefs = PreferenceStore(config.configDir)
	val catalog = ModelCatalog(config.configDir, config.modelsTxtFallback)
	val client = VeniceClient(config)
	val session = SandoloSession(config)

	val tmpDir = File(System.getProperty("java.io.tmpdir"), "sandolo-http-${session.sessionId}").apply { mkdirs() }
	val webserver = WebServer("localhost", httpPort, tmpDir)
	val startupKey = Key128.randomKey()
	val authHandler = HandlerFactory.createAuthHandler(
		startupKey = startupKey,
		cookieName = "sandolo_token",
		redirectTo = "/index.html"
	)

	var actualPort = 0
	val nativeWebViewActive = AtomicBoolean(false)
	val popoutWindows = Collections.newSetFromMap(ConcurrentHashMap<WebView, Boolean>())
	val windowPlacementStore = WindowPlacementStore(config.configDir)

	val apiHandler = SandoloApiHandler(
		config = config,
		prefs = prefs,
		catalog = catalog,
		client = client,
		session = session,
		openNativeWindow = { urlPath, title ->
			if (!nativeWebViewActive.get() || actualPort <= 0) {
				false
			} else {
				val targetUrl = "http://localhost:$actualPort$urlPath"
				thread(name = "SandoloPopout", isDaemon = true) {
					var popoutWv: WebView? = null
					try {
						WebView(debug).use { wv ->
							popoutWv = wv
							popoutWindows += wv
							wv.setTitle(title)
								.restoreAndTrackPlacement(windowPlacementStore, WindowPlacementStore.KEY_POPOUT, 980, 760)
								.setIcon(File(NativeResources.webDir, "favicon.ico"))
								.init(networkGuardScript())
								.navigate(targetUrl)
								.run()
						}
					} catch (t: Throwable) {
						System.err.println("Pop-out WebView error: ${t.message}")
					} finally {
						popoutWv?.let { popoutWindows.remove(it) }
					}
				}
				true
			}
		}
	) { json ->
		webserver.sendToAllWebSockets(json.toString())
	}

	webserver.handlers.add(HandlerFactory.createHostOriginHandler())
	webserver.handlers.add(authHandler)
	webserver.handlers.add(RequestLogRouter(errorsOnly = true))
	webserver.handlers.add(apiHandler)
	webserver.handlers.add(HandlerFactory.createFileHandler(NativeResources.webDir))

	webserver.start(0, true)
	actualPort = webserver.myServerSocket.localPort
	val url = "http://localhost:$actualPort/$startupKey"
	val isWindows = System.getProperty("os.name").lowercase().contains("win")

	// Warm catalog in background without blocking window open
	thread(name = "SandoloCatalogWarm", isDaemon = true) {
		apiHandler.refreshCatalogAsync()
	}

	try {
		var useBrowserFallback = forceBrowser || !isWindows
		if (!useBrowserFallback) {
			try {
				nativeWebViewActive.set(true)
				WebView(debug).use { webView ->
					webView
						.setTitle("sandolo — Venice.AI Console")
						.restoreAndTrackPlacement(windowPlacementStore, WindowPlacementStore.KEY_MAIN, 1340, 880)
						.setIcon(File(NativeResources.webDir, "favicon.ico"))
						.init(networkGuardScript())
						.navigate(url)
						.run()
				}
			} catch (t: Throwable) {
				nativeWebViewActive.set(false)
				System.err.println("Could not open WebView2 window: ${t.message}")
				useBrowserFallback = true
			}
		}

		if (useBrowserFallback) {
			println("Sandolo running at $url")
			runCatching {
				if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) {
					Desktop.getDesktop().browse(URI(url))
				}
			}
			println("Press Enter to stop Sandolo...")
			readlnOrNull()
		}
	} finally {
		nativeWebViewActive.set(false)
		for (wv in popoutWindows.toList()) {
			runCatching { wv.dispatch { terminate() } }
		}
		runCatching { webserver.stop() }
		session.cleanup()
		runCatching { tmpDir.deleteRecursively() }
	}
}

private fun networkGuardScript() = """
(function () {
    'use strict';
    function isLocal(url) {
        try {
            const u = new URL(url, location.href);
            const h = u.hostname;
            return h === 'localhost' || h === '127.0.0.1' || h === '[::1]' || h === '';
        } catch (_) {
            return true;
        }
    }
    const _fetch = window.fetch;
    window.fetch = function (input, init) {
        const url = input instanceof Request ? input.url : String(input);
        if (!isLocal(url)) {
            return Promise.reject(new TypeError('External network access is disabled in WebView'));
        }
        return _fetch.call(this, input, init);
    };
    const _xhrOpen = XMLHttpRequest.prototype.open;
    XMLHttpRequest.prototype.open = function (method, url) {
        if (!isLocal(String(url))) {
            throw new TypeError('External network access is disabled in WebView');
        }
        return _xhrOpen.apply(this, arguments);
    };
    const _WS = window.WebSocket;
    function GuardedWebSocket(url, protocols) {
        if (!isLocal(String(url))) {
            throw new TypeError('External network access is disabled in WebView');
        }
        return protocols != null ? new _WS(url, protocols) : new _WS(url);
    }
    GuardedWebSocket.prototype = _WS.prototype;
    GuardedWebSocket.CONNECTING = _WS.CONNECTING;
    GuardedWebSocket.OPEN = _WS.OPEN;
    GuardedWebSocket.CLOSING = _WS.CLOSING;
    GuardedWebSocket.CLOSED = _WS.CLOSED;
    window.WebSocket = GuardedWebSocket;
})();
""".trimIndent()
