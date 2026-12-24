package sandolo.gui

import com.sun.jna.Callback
import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import java.io.File

/**
 * JNA mapping for the native `webview` C API exported by `webview.dll`.
 */
interface WebViewLib : Library {
	companion object {
		init {
			val libPath = File("lib").absolutePath
			System.setProperty("jna.library.path", libPath)
		}

		val INSTANCE: WebViewLib by lazy {
			Native.load("webview", WebViewLib::class.java)
		}
	}

	fun webview_create(debug: Int, window: Pointer?): Pointer?
	fun webview_destroy(w: Pointer?)
	fun webview_run(w: Pointer?)
	fun webview_terminate(w: Pointer?)
	fun webview_dispatch(w: Pointer?, fn: DispatchFn?, arg: Pointer?)
	fun webview_get_window(w: Pointer?): Pointer?
	fun webview_get_native_handle(w: Pointer?, kind: Int): Pointer?
	fun webview_set_title(w: Pointer?, title: String)
	fun webview_set_size(w: Pointer?, width: Int, height: Int, hints: Int)
	fun webview_navigate(w: Pointer?, url: String)
	fun webview_set_html(w: Pointer?, html: String)
	fun webview_init(w: Pointer?, js: String)
	fun webview_eval(w: Pointer?, js: String)
	fun webview_bind(w: Pointer?, name: String, fn: BindFn?, arg: Pointer?)
	fun webview_unbind(w: Pointer?, name: String)
	fun webview_return(w: Pointer?, seq: String, status: Int, result: String?)

	interface DispatchFn : Callback {
		fun invoke(w: Pointer?, arg: Pointer?)
	}

	interface BindFn : Callback {
		fun invoke(seq: String?, req: String?, arg: Pointer?)
	}
}
