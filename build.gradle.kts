import org.gradle.api.tasks.testing.Test
import org.jetbrains.intellij.platform.gradle.TestFrameworkType
import org.jetbrains.kotlin.gradle.dsl.JvmDefaultMode

plugins {
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.changelog")
    id("org.jetbrains.intellij.platform")
}

kotlin {
    compilerOptions {
        jvmDefault.set(JvmDefaultMode.NO_COMPATIBILITY)
        jvmToolchain(17)
    }
}

// Read more: https://plugins.jetbrains.com/docs/intellij/tools-intellij-platform-gradle-plugin.html
dependencies {
    testImplementation(libs.junit)
    implementation(libs.jsch)

    // IntelliJ Platform Gradle Plugin Dependencies Extension - read more: https://plugins.jetbrains.com/docs/intellij/tools-intellij-platform-gradle-plugin-dependencies-extension.html
    intellijPlatform {
        // 2023.3.3 keeps the plugin loadable in any JetBrains IDE from 2023.3 on (see <idea-version> in plugin.xml).
        intellijIdea("2023.3.3") {
            useInstaller = false
        }
        jetbrainsRuntime()
        testFramework(TestFrameworkType.Platform)
        pluginVerifier()

        // No bundledPlugin() dependencies: the explorer only needs com.intellij.modules.platform.
    }
}

intellijPlatform {
    publishing {
        token = providers.environmentVariable("JB_MARKETPLACE_TOKEN")
    }

    // Plugin Marketplace downloads (incl. recommended IDEs for the verifier) can be blocked in
    // some regions (HTTP 451). Point the verifier at a locally installed IDE instead: pass
    // -PverifierIde=/path/to/IDE.app/Contents, or rely on the default install location below.
    pluginVerification {
        val verifierIde = ((providers.gradleProperty("verifierIde").orNull
            ?: (System.getProperty("user.home") + "/Applications/IntelliJ IDEA.app/Contents")))
        if (file(verifierIde).exists()) {
            ides {
                local(file(verifierIde))
            }
        }
    }
}

// Integration tests live in a dedicated source set (src/integrationTest/kotlin). They spin up
// real containers and are therefore NOT part of the default `test` task; run them manually with
// a local container engine (Docker/Podman):
//   ./gradlew integrationTest
// The container image is used as-is when present locally, otherwise built from a Dockerfile:
//   -PsshImage=...          (default "alpine_rsync_ssh:1.0,alpine_rsync_ssh:latest")
//   -PsshDockerfile=...     (default docker/alpine_rsync_ssh/Dockerfile)
val integration = sourceSets.create("integrationTest") {
    // Reuse the unit-test classpath (it carries the IntelliJ Platform jars the service types
    // reference, e.g. Disposable) plus the compiled unit-test outputs.
    compileClasspath += sourceSets.main.get().output + sourceSets.test.get().output +
        sourceSets.test.get().compileClasspath
    runtimeClasspath += sourceSets.main.get().output + sourceSets.test.get().output +
        sourceSets.test.get().runtimeClasspath +
        configurations.named("intellijPlatformTestDependencies").get()
}

configurations {
    named("integrationTestImplementation") { extendsFrom(configurations.named("testImplementation")) }
    named("integrationTestRuntimeOnly") { extendsFrom(configurations.named("testRuntimeOnly")) }
}

dependencies {
    add("integrationTestImplementation", libs.testcontainers)
    add("integrationTestImplementation", kotlin("stdlib"))
}

val integrationTest = tasks.register<Test>("integrationTest") {
    group = "verification"
    description = "Manual integration tests backed by a Docker/Podman container."

    testClassesDirs = integration.output.classesDirs

    // The `test` task's classpath is assembled by the IntelliJ Platform plugin (IDE jars injected);
    // reuse it so the SFTP service can load platform types (e.g. Disposable) at runtime.
    classpath = files(integration.runtimeClasspath, provider {
        tasks.named("test", Test::class.java).get().classpath
    })

    systemProperty(
        "ssh.dockerfile",
        providers.gradleProperty("sshDockerfile")
            .getOrElse(rootProject.file("docker/alpine_rsync_ssh/Dockerfile").absolutePath),
    )
    systemProperty(
        "ssh.image",
        providers.gradleProperty("sshImage").getOrElse("alpine_rsync_ssh:1.0,alpine_rsync_ssh:latest"),
    )

    environment("TESTCONTAINERS_RYUK_DISABLED", "true")
}
