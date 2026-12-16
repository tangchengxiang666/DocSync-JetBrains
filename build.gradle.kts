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
        instrumentationTools()
    }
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
            <b>DocSync</b> — Zero-runtime API spec drift detector &amp; Apifox sync plugin for JetBrains IDEs
            (IntelliJ IDEA, GoLand, PyCharm, WebStorm, etc.).<br/>
            Supports visual drift diff board, incremental Apifox sync (with reusable <code>components.schemas</code> &amp;
            field comments), save-time drift banners for Spring Boot / Gin / FastAPI / NestJS, and Spring Boot gutter actions.
        """.trimIndent()
        vendor {
            name = "tangchengxiang666"
            url = "https://docsync.tangchengxiang.win:8443"
        }
        ideaVersion {
            sinceBuild = "241"
            untilBuild = provider { null }
        }
    }
}
