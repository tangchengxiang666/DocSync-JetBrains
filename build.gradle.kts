import org.jetbrains.intellij.platform.gradle.IntelliJPlatformType

plugins {
    id("java")
    id("org.jetbrains.kotlin.jvm") version "2.1.0"
    id("org.jetbrains.intellij.platform") version "2.2.1"
}

group = "com.docsync"
version = "0.9.0"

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
            <p><b>DocSync</b> is a zero-runtime API specification drift detector and multi-platform incremental sync plugin (Apifox, Postman, YApi, ApiPost &amp; OpenAPI) for JetBrains IDEs (IntelliJ IDEA, GoLand, PyCharm, WebStorm, Rider, etc.).</p>
            <h3>Key Features</h3>
            <ul>
              <li><b>Multi-Platform Documentation Support</b>: Compare and incrementally sync with <b>Apifox</b>, <b>Postman</b> (local Collection v2.1 <code>.json</code> &amp; Postman Cloud API), <b>YApi</b> (self-hosted open API with smart merge), <b>ApiPost</b> (OpenAPI gateway), local OpenAPI 3.0 files (<code>--apply</code>), and remote Swagger/OpenAPI URLs.</li>
              <li><b>Multi-Framework Static Scanning (8 Frameworks)</b>: Spring Boot (Java &amp; Kotlin), Gin (Go), FastAPI, Flask &amp; Django (Python), NestJS &amp; Express (TypeScript/JS), and ASP.NET Core (C#) against Swagger 2.0, OpenAPI 3.0, and OpenAPI 3.1.</li>
              <li><b>Inline Drift Annotator &amp; Native Schema Diff</b>: Real-time squiggly underlines on drifted endpoints with quick-fix actions and native side-by-side OpenAPI Schema Diff viewer.</li>
              <li><b>Pre-Commit Contract Gate &amp; 1-Click <code>.http</code> Generation</b>: Block breaking API drifts before Git commit and generate ready-to-run JetBrains HTTP Client (<code>.http</code>) scratch requests across languages.</li>
              <li><b>Visual Drift Explorer &amp; Multi-Module Routing</b>: Adaptive split-pane tool window with dedicated light/dark icons, narrow-sidebar search priority and overflow folding, ellipsis path truncation, instant jump to controller or DTO/VO fields, and Spring Cloud multi-module routing across platforms.</li>
              <li><b>Safe Incremental Sync &amp; Credential Security</b>: Sync only changed endpoints with configurable overwrite/merge strategies, encrypted <code>PasswordSafe</code> token storage, and live connection testing in settings.</li>
            </ul>
            <p>Requires the open-source <code>docsync</code> CLI (can be downloaded or upgraded in one click from the plugin settings).</p>
        """.trimIndent()
        changeNotes = """
            <ul>
              <li>Polished ToolWindow UI &amp; narrow-sidebar responsiveness: unified search/filter bar height, prioritized search input with overflow folding on narrow widths, consistent ellipsis path truncation, left-aligned detail headers with theme-adaptive contrast, dedicated light/dark ToolWindow SVG icons, and improved credential edit state handling.</li>
              <li>Added full multi-platform support for <b>Postman</b> (local Collection v2.1 &amp; remote UID), <b>YApi</b>, and <b>ApiPost</b> alongside Apifox and OpenAPI, with encrypted <code>PasswordSafe</code> credentials and live connection testing.</li>
              <li>Dynamic platform-aware UI across ToolWindow, Gutter actions, QuickFixes, Save Drift Banner, and Git Pre-Commit Gate, with clear disabled states and tooltips for read-only sources.</li>
              <li>Added Git Pre-Commit Contract Gate to intercept breaking API drifts before committing.</li>
              <li>Added 1-click JetBrains HTTP Client (<code>.http</code>) scratch request generation from endpoint gutter actions across supported languages.</li>
              <li>Added inline drift squiggly underlines with quick-fix intentions and native side-by-side OpenAPI Schema Diff viewer.</li>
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
