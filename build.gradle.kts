plugins {
    id("org.jetbrains.kotlin.jvm") version "2.5.0"
    id("org.jetbrains.intellij.platform") version "2.20.1"
}

group = "io.github.taurus770423"
version = "0.4.16"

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

    // Signing and JetBrains Marketplace upload for `./gradlew publishPlugin`, read from environment
    // variables (GitHub Actions secrets on CI). Without them signPlugin and publishPlugin cannot run,
    // but buildPlugin and runIde work as before.
    // CERTIFICATE_CHAIN and PRIVATE_KEY are PEM text; PUBLISH_TOKEN comes from plugins.jetbrains.com → My Tokens.
    signing {
        certificateChain = providers.environmentVariable("CERTIFICATE_CHAIN")
        privateKey = providers.environmentVariable("PRIVATE_KEY")
        password = providers.environmentVariable("PRIVATE_KEY_PASSWORD")
    }
    publishing {
        token = providers.environmentVariable("PUBLISH_TOKEN")
        // PUBLISH_CHANNEL (e.g. eap) publishes to a pre-release channel; unset means the default channel.
        channels = providers.environmentVariable("PUBLISH_CHANNEL").map { listOf(it) }.orElse(listOf("default"))
    }
}
