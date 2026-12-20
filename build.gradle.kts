plugins {
    id("org.jetbrains.kotlin.jvm") version "2.5.0"
    id("org.jetbrains.intellij.platform") version "2.20.1"
}

group = "io.github.taurus770423"
version = "0.4.15"

repositories {
    mavenCentral()
    intellijPlatform {
        defaultRepositories()
    }
}

kotlin {
    jvmToolchain(25)
}

// Use the IDE installed on this machine when `platformLocalPath` points to one (fast, no download);
// otherwise, e.g. on CI, download IntelliJ IDEA `platformVersion`.
val localIde = providers.gradleProperty("platformLocalPath").orNull
    ?.let { file(it) }
    ?.takeIf { it.isDirectory }

dependencies {
    intellijPlatform {
        if (localIde != null) {
            local(localIde)
        }
        else {
            intellijIdea(providers.gradleProperty("platformVersion"))
        }
        bundledPlugin("com.intellij.mcpServer")
        bundledPlugin("com.intellij.modules.jcef")
    }
}

// Bundle the agent skill so the plugin can install it (Settings | Tools | Agent Browser, or the startup prompt).
// skills/agent-browser/SKILL.md stays the single copy: the README links to it too.
tasks.processResources {
    from("skills/agent-browser/SKILL.md") {
        into("skill/agent-browser")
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
