package sandolo.gui

import com.sun.jna.CallbackReference
import com.sun.jna.Native
import com.sun.jna.NativeLibrary
import com.sun.jna.Pointer
import com.sun.jna.platform.win32.Kernel32
import com.sun.jna.platform.win32.User32
import com.sun.jna.platform.win32.WinDef
import com.sun.jna.platform.win32.WinUser
import com.sun.jna.win32.StdCallLibrary
import java.io.File

class WebView(
	debug: Boolean = false,
	parentWindow: Pointer? = null,
) : AutoCloseable {
	private val library = Runtime.library
	private var handle: Pointer? = library.webview_create(if (debug) 1 else 0, parentWindow)
		?: error("webview_create failed (check webview.dll and the installed WebView2 runtime)")
	private val bindCallbacks = mutableMapOf<String, WebViewLib.BindFn>()
	private val dispatchCallbacks = mutableSetOf<WebViewLib.DispatchFn>()
	private var wndProcCallback: WndProcCallback? = null
	private var originalWndProc: Pointer? = null
	private var subclassedHwnd: WinDef.HWND? = null
	private var placementSaver: ((WinDef.HWND) -> Unit)? = null

	fun setTitle(title: String): WebView {
		library.webview_set_title(requireHandle(), title)
		return this
	}

	fun setSize(width: Int, height: Int, hint: SizeHint = SizeHint.NONE): WebView {
		library.webview_set_size(requireHandle(), width, height, hint.nativeValue)
		return this
	}

	fun restoreAndTrackPlacement(
		store: WindowPlacementStore?,
		key: String,
		defaultWidth: Int,
		defaultHeight: Int,
	): WebView {
		if (store == null) {
			return setSize(defaultWidth, defaultHeight)
		}
		val hwndPtr = library.webview_get_window(requireHandle())
		if (hwndPtr == null) {
			return setSize(defaultWidth, defaultHeight)
		}
		val hwnd = WinDef.HWND(hwndPtr)
		val saved = runCatching { store.load(key) }.getOrNull()
		if (saved != null) {
			runCatching { store.prePosition(hwnd, saved) }
		}
		setSize(defaultWidth, defaultHeight)
		if (saved != null) {
			runCatching { store.apply(hwnd, saved) }
		}
		installWndProcHook(hwnd) { h -> store.save(key, h) }
		return this
	}

	fun setIcon(iconFile: File): WebView {
		if (!iconFile.exists()) return this
		val hwndPtr = library.webview_get_window(requireHandle()) ?: return this
		val hwnd = WinDef.HWND(hwndPtr)
		val path = iconFile.absolutePath
		User32.INSTANCE.LoadImage(null, path, WinUser.IMAGE_ICON, 32, 32, WinUser.LR_LOADFROMFILE)
			?.let { icon ->
				User32.INSTANCE.SendMessage(
					hwnd, WM_SETICON,
					WinDef.WPARAM(ICON_BIG), WinDef.LPARAM(Pointer.nativeValue(icon.pointer))
				)
			}
		User32.INSTANCE.LoadImage(null, path, WinUser.IMAGE_ICON, 16, 16, WinUser.LR_LOADFROMFILE)
			?.let { icon ->
				User32.INSTANCE.SendMessage(
					hwnd, WM_SETICON,
					WinDef.WPARAM(ICON_SMALL), WinDef.LPARAM(Pointer.nativeValue(icon.pointer))
				)
			}
		return this
	}

	fun navigate(url: String): WebView {
		library.webview_navigate(requireHandle(), url)
		return this
	}

	fun init(script: String): WebView {
		library.webview_init(requireHandle(), script)
		return this
	}

	fun dispatch(block: WebView.() -> Unit): WebView {
		val nativeCallback = object : WebViewLib.DispatchFn {
			override fun invoke(w: Pointer?, arg: Pointer?) {
				try {
					this@WebView.block()
				} finally {
					synchronized(dispatchCallbacks) {
						dispatchCallbacks.remove(this)
					}
				}
			}
		}
		synchronized(dispatchCallbacks) {
			dispatchCallbacks += nativeCallback
		}
		library.webview_dispatch(requireHandle(), nativeCallback, null)
		return this
	}

	fun run() {
		library.webview_run(requireHandle())
	}

	fun terminate(): WebView {
		library.webview_terminate(requireHandle())
		return this
	}

	override fun close() {
		val currentHandle = handle ?: return
		handle = null
		removeWndProcHook(saveFirst = true)
		bindCallbacks.clear()
		synchronized(dispatchCallbacks) {
			dispatchCallbacks.clear()
		}
		library.webview_destroy(currentHandle)
	}

	private fun installWndProcHook(hwnd: WinDef.HWND, onSave: (WinDef.HWND) -> Unit) {
		if (wndProcCallback != null) return
		val origValue = User32.INSTANCE.GetWindowLongPtr(hwnd, WinUser.GWL_WNDPROC).toLong()
		if (origValue == 0L) return
		val origPtr = Pointer.createConstant(origValue)
		val cb = object : WndProcCallback {
			override fun callback(
				hwnd: WinDef.HWND,
				msg: Int,
				wParam: WinDef.WPARAM,
				lParam: WinDef.LPARAM,
			): WinDef.LRESULT {
				val prev = originalWndProc ?: origPtr
				return try {
					when (msg) {
						WinUser.WM_CLOSE, WM_EXITSIZEMOVE -> {
							runCatching { placementSaver?.invoke(hwnd) }
						}
						WinUser.WM_DESTROY -> {
							removeWndProcHook(saveFirst = false)
						}
					}
					User32.INSTANCE.CallWindowProc(prev, hwnd, msg, wParam, lParam)
				} catch (_: Throwable) {
					User32.INSTANCE.CallWindowProc(prev, hwnd, msg, wParam, lParam)
				}
			}
		}
		val newProcPtr = CallbackReference.getFunctionPointer(cb) ?: return
		originalWndProc = origPtr
		subclassedHwnd = hwnd
		placementSaver = onSave
		wndProcCallback = cb
		val installed = User32.INSTANCE.SetWindowLongPtr(hwnd, WinUser.GWL_WNDPROC, newProcPtr)
		if (installed == null || Pointer.nativeValue(installed) == 0L) {
			originalWndProc = null
			subclassedHwnd = null
			placementSaver = null
			wndProcCallback = null
		}
	}

	private fun removeWndProcHook(saveFirst: Boolean) {
		val hwnd = subclassedHwnd
		val prev = originalWndProc
		val saver = placementSaver
		if (saveFirst && hwnd != null && saver != null) {
			runCatching {
				if (User32.INSTANCE.IsWindow(hwnd)) {
					saver(hwnd)
				}
			}
		}
		if (hwnd != null && prev != null) {
			runCatching {
				if (User32.INSTANCE.IsWindow(hwnd)) {
					User32.INSTANCE.SetWindowLongPtr(hwnd, WinUser.GWL_WNDPROC, prev)
				}
			}
		}
		subclassedHwnd = null
		originalWndProc = null
		placementSaver = null
		wndProcCallback = null
	}

	private interface WndProcCallback : StdCallLibrary.StdCallCallback {
		fun callback(
			hwnd: WinDef.HWND,
			msg: Int,
			wParam: WinDef.WPARAM,
			lParam: WinDef.LPARAM,
		): WinDef.LRESULT
	}

	private fun requireHandle(): Pointer = handle ?: error("WebView has already been closed")

	enum class SizeHint(internal val nativeValue: Int) {
		NONE(0),
		MIN(1),
		MAX(2),
		FIXED(3),
	}

	companion object {
		private const val ICON_SMALL: Long = 0L
		private const val ICON_BIG: Long = 1L
		private const val WM_SETICON: Int = 0x0080
		private const val WM_EXITSIZEMOVE: Int = 0x0232
	}

	private object Runtime {
		private const val LIB_NAME = "webview"
		val libraryDirectory: File by lazy { NativeResources.libDir }
		val library: WebViewLib by lazy {
			val dataDir = NativeResources.webviewDataDir.absolutePath
			Kernel32.INSTANCE.SetEnvironmentVariable("WEBVIEW2_USER_DATA_FOLDER", dataDir)
			val libDir = libraryDirectory.absolutePath
			runCatching {
				NativeLibrary.getInstance("kernel32").getFunction("SetDllDirectoryW").invoke(arrayOf(libDir))
			}
			System.setProperty("jna.library.path", libDir)
			NativeLibrary.addSearchPath(LIB_NAME, libDir)
			NativeLibrary.addSearchPath("WebView2Loader", libDir)
			Native.load(LIB_NAME, WebViewLib::class.java)
		}
	}
}
