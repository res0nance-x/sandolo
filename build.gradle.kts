plugins {
	kotlin("jvm") version "2.4.21"
}

group = "sandolo"
version = "0.1.0"

repositories {
	mavenCentral()
}

dependencies {
	implementation("R3:R3:1.0")
	implementation("net.java.dev.jna:jna:5.19.1")
	implementation("net.java.dev.jna:jna-platform:5.19.1")
	testImplementation(kotlin("test"))
}

kotlin {
	jvmToolchain(25)
}

val compileTypescript = tasks.register<Exec>("compileTypescript") {
	workingDir = file("src/main/resources/web")
	val npx = if (System.getProperty("os.name").lowercase().contains("windows")) "npx.cmd" else "npx"
	commandLine(npx, "tsc")
}

tasks.named("processResources") {
	dependsOn(compileTypescript)
}

tasks.register<JavaExec>("run") {
	group = "application"
	description = "Runs the Sandolo Venice.AI notebook desktop app."
	classpath = sourceSets["main"].runtimeClasspath
	mainClass.set("sandolo.MainKt")
	jvmArgs("--enable-native-access=ALL-UNNAMED")
}

tasks.withType<JavaExec> {
	jvmArgs("--enable-native-access=ALL-UNNAMED")
}

val copyLib = tasks.register<Copy>("copyLib") {
	from(file("lib"))
	into(layout.buildDirectory.dir("libs/lib"))
}

val copyWeb = tasks.register<Copy>("copyWeb") {
	dependsOn("processResources")
	from(layout.buildDirectory.dir("resources/main/web"))
	into(layout.buildDirectory.dir("libs/web"))
}

tasks.named<Jar>("jar") {
	dependsOn(copyLib, copyWeb)
	archiveFileName.set("sandolo.jar")
	manifest {
		attributes["Main-Class"] = "sandolo.MainKt"
	}
	from(sourceSets.main.get().output)
	from({
		configurations.runtimeClasspath.get().files.map {
			if (it.isDirectory) it else zipTree(it)
		}
	})
	duplicatesStrategy = DuplicatesStrategy.EXCLUDE
}

val createAppImage = tasks.register<Exec>("createAppImage") {
	dependsOn("jar", copyLib, copyWeb)

	val outputDir = layout.buildDirectory.dir("tmp/app-image/Sandolo").get().asFile
	outputs.dir(outputDir)

	doFirst {
		if (outputDir.exists()) {
			outputDir.deleteRecursively()
		}
	}

	val javaHome = System.getProperty("java.home")
	val isWindows = System.getProperty("os.name").lowercase().contains("windows")
	val jpackageExec = if (isWindows) "$javaHome/bin/jpackage.exe" else "$javaHome/bin/jpackage"

	val iconFile = file("src/main/resources/web/favicon.ico")

	commandLine(
		jpackageExec,
		"--name", "Sandolo",
		"--input", layout.buildDirectory.dir("libs").get().asFile.absolutePath,
		"--main-jar", "sandolo.jar",
		"--main-class", "sandolo.MainKt",
		"--type", "app-image",
		"--icon", iconFile.absolutePath,
		"--java-options", "--enable-native-access=ALL-UNNAMED",
		"--jlink-options", "--strip-debug --no-man-pages --no-header-files",
		"--dest", layout.buildDirectory.dir("tmp/app-image").get().asFile.absolutePath
	)
}

val createLauncher = tasks.register("createLauncher") {
	dependsOn(createAppImage)
	val batFile = layout.buildDirectory.file("tmp/app-image/Sandolo/sandolo.bat").get().asFile
	outputs.file(batFile)
	doLast {
		batFile.writeText(
			"""
			@echo off
			set "APP_DIR=%~dp0"
			"%APP_DIR%runtime\bin\java.exe" --enable-native-access=ALL-UNNAMED -jar "%APP_DIR%app\sandolo.jar" %*
			""".trimIndent()
		)
	}
}

val distZip = tasks.register<Zip>("distZip") {
	dependsOn(createLauncher)
	archiveFileName.set("sandolo.zip")
	destinationDirectory.set(layout.buildDirectory.dir("dist"))
	from(layout.buildDirectory.dir("tmp/app-image/Sandolo")) {
		into("Sandolo")
	}
}

val dist = tasks.register("dist") {
	group = "distribution"
	description = "Cleans and builds fresh application distribution zip."
	dependsOn("clean", distZip)
}

tasks.matching {
	it.name in setOf(
		"compileTypescript",
		"processResources",
		"compileKotlin",
		"copyLib",
		"copyWeb",
		"jar",
		"createAppImage",
		"createLauncher",
		"distZip"
	)
}.configureEach {
	mustRunAfter("clean")
}

tasks.test {
	useJUnitPlatform()
}
