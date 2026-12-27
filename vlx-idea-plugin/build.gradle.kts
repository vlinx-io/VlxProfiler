import groovy.json.JsonSlurper
import org.jetbrains.intellij.platform.gradle.TestFrameworkType
import org.jetbrains.intellij.platform.gradle.tasks.RunIdeTask
import java.io.File

plugins {
    id("java")
    id("org.jetbrains.intellij.platform") version "2.18.1"
}

group = "io.vlinx.profiler"
version = providers.gradleProperty("pluginVersion").get()

java {
    toolchain {
        // IntelliJ 2026.1 runs on JDK 21; higher bytecode versions cannot be loaded.
        languageVersion = JavaLanguageVersion.of(21)
    }
}

repositories {
    mavenCentral()
    intellijPlatform {
        defaultRepositories()
    }
}

/**
 * Locates a locally installed IntelliJ IDEA instance.
 *
 * Uses a local installation that satisfies the minimum build requirement for compilation;
 * falls back to downloading the configured platform version when none is available.
 * Checks explicit configuration first, then common macOS installation paths (JetBrains Toolbox
 * under ~/Applications and manual installs under /Applications).
 */
fun resolveLocalIde(): String? {
    val minimumBuild = providers.gradleProperty("sinceBuild").get().substringBefore('.').toInt()
    fun compatible(path: String): Boolean {
        val root = File(path)
        val info = listOf(
            File(root, "Contents/Resources/product-info.json"),
            File(root, "product-info.json"),
        ).firstOrNull { it.isFile } ?: return false
        val metadata = JsonSlurper().parse(info) as? Map<*, *> ?: return false
        val build = metadata["buildNumber"]?.toString()
            ?.substringAfter('-')?.substringBefore('.')?.toIntOrNull() ?: return false
        return build >= minimumBuild
    }
    val explicit = providers.gradleProperty("vlxLocalIde").orNull
        ?: System.getenv("VLX_LOCAL_IDE")
    if (!explicit.isNullOrBlank()) {
        if (!compatible(explicit)) {
            throw GradleException("Specified IntelliJ platform could not be verified or is older than minimum build $minimumBuild: $explicit")
        }
        return explicit
    }
    val home = System.getProperty("user.home")
    return listOf(
        "$home/Applications/IntelliJ IDEA.app",
        "$home/Applications/IntelliJ IDEA Ultimate.app",
        "$home/Applications/IntelliJ IDEA Community Edition.app",
        "/Applications/IntelliJ IDEA.app",
        "/Applications/IntelliJ IDEA CE.app",
    ).firstOrNull { compatible(it) }
}

/**
 * Reuse the -agentpath assembly logic from vlx-gate, shared with the Maven and Gradle build
 * plugins, rather than duplicating it here so options cannot drift out of sync.
 *
 * Reference only the vlx-gate JAR without transitive dependencies: AgentFiles and CaptureSpec
 * rely solely on standard JDK classes, avoiding bundling vlx-engine into the plugin.
 */
val gateJar: File = rootProject.file("../vlx-gate/target/vlx-gate-${version}.jar")

dependencies {
    implementation(files(gateJar))

    intellijPlatform {
        val localIde = resolveLocalIde()
        if (localIde != null) {
            local(localIde)
        } else {
            intellijIdea(providers.gradleProperty("platformVersion").get())
        }
        // Required for runConfigurationExtension (-agentpath injection) and Java PSI navigation.
        bundledPlugin("com.intellij.java")

        // Run tests inside a real IntelliJ Platform fixture with real PSI, editors, and run configurations.
        testFramework(TestFrameworkType.Platform)
    }

    testImplementation("junit:junit:4.13.2")
}

tasks.test {
    // IntelliJ Platform tests require the JUnit 4 runner rather than JUnit Platform.
    useJUnit()
    testLogging {
        events("passed", "failed", "skipped")
        showStandardStreams = true
    }
    // Real snapshot and agent dist directory paths supplied externally for integration assertions.
    systemProperty("vlx.test.snapshot", providers.gradleProperty("vlxTestSnapshot").orNull ?: "")
    systemProperty("vlx.test.distDir", providers.gradleProperty("vlxTestDistDir").orNull ?: "")
}

// Target project for runIde: ./gradlew runIde -PvlxOpenProject=/path/to/project
tasks.named<RunIdeTask>("runIde") {
    providers.gradleProperty("vlxOpenProject").orNull?.let { args(it) }
}

intellijPlatform {
    pluginConfiguration {
        id = "io.vlinx.profiler.idea"
        name = "vlx Profiler"
        version = project.version.toString()
        vendor {
            name = "vlinx"
            url = "https://github.com/vlinx-io/vlx-profiler"
        }
        ideaVersion {
            sinceBuild = providers.gradleProperty("sinceBuild")
            // Omit untilBuild so IDE upgrades do not disable the plugin unnecessarily;
            // it relies only on long-stable extension points.
            untilBuild = provider { null }
        }
    }
    // Skip headless IDE launch for searchable options indexing; the settings page has only a few fields.
    buildSearchableOptions = false

    // Official JetBrains plugin verifier: checks every referenced class and method against
    // target IDEs to catch binary compatibility issues that compile-time checks miss.
    pluginVerification {
        ides {
            resolveLocalIde()?.let { local(it) }
        }
    }
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
}

// Verify vlx-gate JAR exists before compiling to fail with an actionable message instead of
// dozens of missing-symbol errors.
tasks.named("compileJava") {
    doFirst {
        if (!gateJar.isFile) {
            throw GradleException(
                "Could not find ${gateJar.path}. This JAR is produced by the Maven build; run ./build.sh java from the repository root first."
            )
        }
    }
}
