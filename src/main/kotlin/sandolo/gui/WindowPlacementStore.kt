package sandolo.gui

import com.sun.jna.platform.win32.User32
import com.sun.jna.platform.win32.WinDef
import com.sun.jna.platform.win32.WinUser
import r3.org.json.JSONObject
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

class WindowPlacementStore(storageDir: File) {
	private val file = File(storageDir, FILE_NAME)
	private val lock = Any()
	private val cache = mutableMapOf<String, SavedPlacement>()
	private var loaded = false

	data class SavedPlacement(
		val left: Int,
		val top: Int,
		val right: Int,
		val bottom: Int,
		val maximized: Boolean,
	) {
		val width: Int get() = right - left
		val height: Int get() = bottom - top

		fun toJson(): JSONObject = JSONObject()
			.put("left", left)
			.put("top", top)
			.put("right", right)
			.put("bottom", bottom)
			.put("maximized", maximized)

		companion object {
			fun fromJson(obj: JSONObject): SavedPlacement? {
				val left = obj.optInt("left", Int.MIN_VALUE)
				val top = obj.optInt("top", Int.MIN_VALUE)
				val right = obj.optInt("right", Int.MIN_VALUE)
				val bottom = obj.optInt("bottom", Int.MIN_VALUE)
				if (left == Int.MIN_VALUE || top == Int.MIN_VALUE ||
					right == Int.MIN_VALUE || bottom == Int.MIN_VALUE
				) {
					return null
				}
				val w = right - left
				val h = bottom - top
				if (w < MIN_WIDTH || h < MIN_HEIGHT || w > MAX_DIM || h > MAX_DIM) {
					return null
				}
				return SavedPlacement(
					left = left,
					top = top,
					right = right,
					bottom = bottom,
					maximized = obj.optBoolean("maximized", false),
				)
			}
		}
	}

	fun load(key: String): SavedPlacement? {
		val saved = synchronized(lock) {
			ensureLoadedLocked()
			cache[key]
		} ?: return null
		return clampToMonitor(saved)
	}

	fun save(key: String, hwnd: WinDef.HWND) {
		if (!User32.INSTANCE.IsWindow(hwnd)) return
		val wp = WinUser.WINDOWPLACEMENT()
		wp.length = wp.size()
		if (!User32.INSTANCE.GetWindowPlacement(hwnd, wp).booleanValue()) return

		val r = wp.rcNormalPosition
		val w = r.right - r.left
		val h = r.bottom - r.top
		if (w < MIN_WIDTH || h < MIN_HEIGHT || w > MAX_DIM || h > MAX_DIM) return

		val maximized = wp.showCmd == WinUser.SW_SHOWMAXIMIZED ||
			(wp.showCmd == WinUser.SW_SHOWMINIMIZED &&
				(wp.flags and WinUser.WINDOWPLACEMENT.WPF_RESTORETOMAXIMIZED) != 0)

		val placement = SavedPlacement(
			left = r.left,
			top = r.top,
			right = r.right,
			bottom = r.bottom,
			maximized = maximized,
		)

		synchronized(lock) {
			ensureLoadedLocked()
			if (cache[key] == placement) return
			cache[key] = placement
			writeLocked()
		}
	}

	fun prePosition(hwnd: WinDef.HWND, placement: SavedPlacement) {
		User32.INSTANCE.SetWindowPos(
			hwnd,
			null,
			placement.left,
			placement.top,
			0,
			0,
			WinUser.SWP_NOSIZE or WinUser.SWP_NOZORDER or WinUser.SWP_NOACTIVATE,
		)
	}

	fun apply(hwnd: WinDef.HWND, placement: SavedPlacement) {
		val wp = WinUser.WINDOWPLACEMENT()
		wp.length = wp.size()
		wp.flags = 0
		wp.showCmd = if (placement.maximized) WinUser.SW_SHOWMAXIMIZED else WinUser.SW_SHOWNORMAL
		wp.ptMinPosition = WinDef.POINT(-1, -1)
		wp.ptMaxPosition = WinDef.POINT(-1, -1)
		wp.rcNormalPosition = WinDef.RECT().apply {
			left = placement.left
			top = placement.top
			right = placement.right
			bottom = placement.bottom
		}
		User32.INSTANCE.SetWindowPlacement(hwnd, wp)
	}

	private fun ensureLoadedLocked() {
		if (loaded) return
		loaded = true
		if (!file.exists()) return
		runCatching {
			val root = JSONObject(file.readText())
			for (k in root.keys()) {
				val obj = root.optJSONObject(k) ?: continue
				SavedPlacement.fromJson(obj)?.let { cache[k] = it }
			}
		}
	}

	private fun writeLocked() {
		runCatching {
			file.parentFile?.mkdirs()
			val root = JSONObject()
			for ((k, v) in cache) {
				root.put(k, v.toJson())
			}
			val tmp = File(file.parentFile, "$FILE_NAME.tmp")
			tmp.writeText(root.toString(2) + "\n")
			try {
				Files.move(
					tmp.toPath(),
					file.toPath(),
					StandardCopyOption.REPLACE_EXISTING,
					StandardCopyOption.ATOMIC_MOVE,
				)
			} catch (_: AtomicMoveNotSupportedException) {
				Files.move(
					tmp.toPath(),
					file.toPath(),
					StandardCopyOption.REPLACE_EXISTING,
				)
			}
		}
	}

	private fun clampToMonitor(placement: SavedPlacement): SavedPlacement {
		val rect = WinDef.RECT().apply {
			left = placement.left
			top = placement.top
			right = placement.right
			bottom = placement.bottom
		}
		val monitor = User32.INSTANCE.MonitorFromRect(rect, WinUser.MONITOR_DEFAULTTONEAREST)
			?: return placement
		val mi = WinUser.MONITORINFO()
		mi.cbSize = mi.size()
		if (!User32.INSTANCE.GetMonitorInfo(monitor, mi).booleanValue()) return placement

		val work = mi.rcWork
		val workW = work.right - work.left
		val workH = work.bottom - work.top
		if (workW <= 0 || workH <= 0) return placement

		val overlapW = minOf(placement.right, work.right) - maxOf(placement.left, work.left)
		val overlapH = minOf(placement.bottom, work.bottom) - maxOf(placement.top, work.top)
		if (overlapW >= MIN_VISIBLE_W && overlapH >= MIN_VISIBLE_H) {
			return placement
		}

		val newW = minOf(placement.width, workW).coerceAtLeast(minOf(MIN_WIDTH, workW))
		val newH = minOf(placement.height, workH).coerceAtLeast(minOf(MIN_HEIGHT, workH))
		val newLeft = placement.left.coerceIn(work.left, work.right - newW)
		val newTop = placement.top.coerceIn(work.top, work.bottom - newH)
		return placement.copy(
			left = newLeft,
			top = newTop,
			right = newLeft + newW,
			bottom = newTop + newH,
		)
	}

	companion object {
		const val FILE_NAME = "window.json"
		const val KEY_MAIN = "main"
		const val KEY_POPOUT = "popout"

		private const val MIN_WIDTH = 320
		private const val MIN_HEIGHT = 240
		private const val MAX_DIM = 16000
		private const val MIN_VISIBLE_W = 120
		private const val MIN_VISIBLE_H = 48
	}
}
