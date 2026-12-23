import org.jetbrains.intellij.platform.gradle.IntelliJPlatformType

plugins {
    id("java")
    id("org.jetbrains.kotlin.jvm") version "2.1.0"
    id("org.jetbrains.intellij.platform") version "2.2.1"
}

group = "com.docsync"
version = "0.8.0"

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
            <p><b>DocSync</b> is a zero-runtime API specification drift detector and Apifox incremental sync plugin for JetBrains IDEs (IntelliJ IDEA, GoLand, PyCharm, WebStorm, Rider, etc.).</p>
            <h3>Key Features</h3>
            <ul>
              <li><b>Multi-Framework Static Scanning (8 Frameworks)</b>: Spring Boot (Java &amp; Kotlin), Gin (Go), FastAPI, Flask &amp; Django (Python), NestJS &amp; Express (TypeScript/JS), and ASP.NET Core (C#) against Swagger 2.0, OpenAPI 3.0, and OpenAPI 3.1.</li>
              <li><b>Inline Drift Annotator &amp; Native Schema Diff</b>: Real-time squiggly underlines on drifted endpoints with quick-fix actions and native side-by-side OpenAPI Schema Diff viewer.</li>
              <li><b>Pre-Commit Contract Gate &amp; 1-Click <code>.http</code> Generation</b>: Block breaking API drifts before Git commit and generate ready-to-run JetBrains HTTP Client (<code>.http</code>) scratch requests across languages.</li>
              <li><b>Visual Drift Explorer &amp; Multi-Module Routing</b>: Split-pane tool window with native IntelliJ icons showing Breaking / Warning / Zombie drifts, instant jump to controller or DTO/VO fields, and Spring Cloud multi-module Apifox routing.</li>
              <li><b>Safe Incremental Apifox Sync</b>: Sync only changed endpoints with configurable overwrite strategies, reusable <code>components.schemas</code>, enum values, validation constraints, and field comments.</li>
            </ul>
            <p>Requires the open-source <code>docsync</code> CLI (can be downloaded or upgraded in one click from the plugin settings).</p>
        """.trimIndent()
        changeNotes = """
            <ul>
              <li>Added Git Pre-Commit Contract Gate to intercept breaking API drifts before committing.</li>
              <li>Added 1-click JetBrains HTTP Client (<code>.http</code>) scratch request generation from endpoint gutter actions across supported languages.</li>
              <li>Added inline drift squiggly underlines with quick-fix intentions and native side-by-side OpenAPI Schema Diff viewer.</li>
              <li>Unified plugin UI with native IntelliJ <code>AllIcons</code> and added dark-theme plugin icon support.</li>
              <li>Expanded documentation and support for Rider (ASP.NET Core) and Django alongside existing frameworks.</li>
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
