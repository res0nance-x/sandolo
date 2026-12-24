package sandolo.gui

import java.io.File

internal object NativeResources {
	val libDir: File by lazy { resolveDir("lib", "webview.dll") }
	val webDir: File by lazy { resolveDir("web", "index.html") }

	val webviewDataDir: File by lazy {
		File(libDir.parentFile, ".webview").also { it.mkdirs() }
	}

	private fun resolveDir(dirName: String, marker: String): File {
		val codeSource = NativeResources::class.java.protectionDomain?.codeSource?.location
		if (codeSource != null) {
			runCatching {
				val codeFile = File(codeSource.toURI())
				val candidate = File(codeFile.parentFile, dirName)
				if (File(candidate, marker).exists()) return candidate

				val buildResCandidate = File(codeFile.parentFile.parentFile, "resources/main/$dirName")
				if (File(buildResCandidate, marker).exists()) return buildResCandidate
			}
		}

		val candidates = listOf(
			File("src/main/resources/$dirName"),
			File("build/resources/main/$dirName"),
			File(dirName)
		)
		for (candidate in candidates) {
			val abs = candidate.absoluteFile
			if (File(abs, marker).exists()) return abs
		}

		error(
			"Could not locate '$dirName/$marker' beside the JAR, in src/main/resources/$dirName, build/resources/main/$dirName, or working directory (${File(".").absolutePath})."
		)
	}
}
