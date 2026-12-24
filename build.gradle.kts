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

tasks.test {
	useJUnitPlatform()
}
