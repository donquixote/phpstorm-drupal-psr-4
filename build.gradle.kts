import org.jetbrains.intellij.platform.gradle.TestFrameworkType

plugins {
    id("java")
    id("org.jetbrains.kotlin.jvm") version "2.3.21"
    id("org.jetbrains.intellij.platform") version "2.20.1"
}

group = "io.github.donquixote"
version = "0.1.0"

kotlin {
    jvmToolchain(21)
    compilerOptions {
        // Don't generate forwarding methods for the platform's interface default methods; they made the
        // Plugin Verifier report deprecated methods such as ToolWindowFactory.isApplicable as overridden.
        jvmDefault.set(org.jetbrains.kotlin.gradle.dsl.JvmDefaultMode.NO_COMPATIBILITY)
    }
}

repositories {
    mavenCentral()
    intellijPlatform {
        defaultRepositories()
    }
}

dependencies {
    intellijPlatform {
        phpstorm("2026.1.4")
        bundledPlugins("com.jetbrains.php", "Git4Idea")
        testFramework(TestFrameworkType.Platform)
    }
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.opentest4j:opentest4j:1.3.0")
}

intellijPlatform {
    pluginConfiguration {
        ideaVersion {
            sinceBuild = "253"
            untilBuild = provider { null }
        }
    }
}

intellijPlatform {
    pluginVerification {
        ides {
            create(org.jetbrains.intellij.platform.gradle.IntelliJPlatformType.PhpStorm, "2025.3")
            create(org.jetbrains.intellij.platform.gradle.IntelliJPlatformType.PhpStorm, "2026.1.4")
            create(org.jetbrains.intellij.platform.gradle.IntelliJPlatformType.PhpStorm, "2026.3")
        }
    }
}
