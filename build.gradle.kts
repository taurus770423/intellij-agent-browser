plugins {
    id("org.jetbrains.kotlin.jvm") version "2.5.0"
    id("org.jetbrains.intellij.platform") version "2.20.1"
}

group = "io.github.agentbrowser"
version = "0.1.0"

repositories {
    mavenCentral()
    intellijPlatform {
        defaultRepositories()
    }
}

kotlin {
    jvmToolchain(25)
}

dependencies {
    intellijPlatform {
        // Build and run against the IDE installed on this machine (see gradle.properties).
        local(providers.gradleProperty("platformLocalPath"))
        bundledPlugin("com.intellij.mcpServer")
        bundledPlugin("com.intellij.modules.jcef")
    }
}

tasks.runIde {
    // Open the demo folder as a project so the MCP tools have a project to work in.
    args(layout.projectDirectory.dir("demo").asFile.absolutePath)
    jvmArgs("-Didea.trust.all.projects=true")
}

intellijPlatform {
    buildSearchableOptions = false
    pluginConfiguration {
        ideaVersion {
            sinceBuild = "263"
            untilBuild = provider { null }
        }
    }
}
