import org.jetbrains.intellij.platform.gradle.IntelliJPlatformType

plugins {
    id("java")
    id("org.jetbrains.kotlin.jvm") version "2.1.0"
    id("org.jetbrains.intellij.platform") version "2.2.1"
}

group = "com.docsync"
version = "0.7.0"

repositories {
    mavenCentral()
    intellijPlatform {
        defaultRepositories()
    }
}

dependencies {
    intellijPlatform {
        intellijIdeaCommunity("2024.1.7")
        bundledPlugin("com.intellij.java")
    }
    testImplementation("junit:junit:4.13.2")
}

kotlin {
    jvmToolchain(17)
}

intellijPlatform {
    pluginConfiguration {
        id = "com.docsync.jetbrains"
        name = "DocSync"
        version = project.version.toString()
        description = """
            <p><b>DocSync</b> is a zero-runtime API specification drift detector and Apifox incremental sync plugin for JetBrains IDEs (IntelliJ IDEA, GoLand, PyCharm, WebStorm, etc.).</p>
            <h3>Key Features</h3>
            <ul>
              <li><b>Multi-Framework Static Scanning</b>: Spring Boot (Java &amp; Kotlin), Gin (Go), FastAPI &amp; Flask (Python), NestJS &amp; Express (TypeScript/JS) against Swagger 2.0, OpenAPI 3.0, and OpenAPI 3.1.</li>
              <li><b>Visual Drift Explorer</b>: Split-pane tool window showing Breaking / Warning / Zombie drifts with field-level diff and instant jump to controller or DTO/VO field definitions.</li>
              <li><b>Multi-Module Auto-Grouping</b>: Scan and sync Spring Cloud / multi-module projects in one click with per-module Apifox Module ID &amp; folder routing.</li>
              <li><b>Gutter Actions &amp; Save-Time Banners</b>: Quick sync, patch preview, and drift check icons right next to endpoint declarations across supported languages.</li>
              <li><b>Safe Incremental Apifox Sync</b>: Sync only changed endpoints with configurable overwrite strategies, reusable <code>components.schemas</code>, enum values, validation constraints, and field comments.</li>
            </ul>
            <p>Requires the open-source <code>docsync</code> CLI (can be downloaded or upgraded in one click from the plugin settings).</p>
        """.trimIndent()
        changeNotes = """
            <ul>
              <li>Added multi-module auto-grouping scan and cross-module batch Apifox sync routing.</li>
              <li>Added configurable git diff base branch and Apifox overwrite strategy settings.</li>
              <li>Added CLI version compatibility guard with one-click CLI upgrade prompt.</li>
              <li>Added multi-language gutter icons for GoLand (Gin), PyCharm (FastAPI), and WebStorm (NestJS) in addition to IntelliJ IDEA (Spring Boot).</li>
            </ul>
        """.trimIndent()
        vendor {
            name = "tangchengxiang666"
            email = "tangchnegxiang666@gmail.com"
            url = "https://docsync.tangchengxiang.win:8443"
        }
        ideaVersion {
            sinceBuild = "241"
            untilBuild = provider { null }
        }
    }

    pluginVerification {
        ides {
            ide(IntelliJPlatformType.IntellijIdeaCommunity, "2024.1.7")
        }
    }

    publishing {
        token = providers.environmentVariable("PUBLISH_TOKEN")
    }
}
