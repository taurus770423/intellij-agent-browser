package io.github.taurus770423.agentbrowser.skill

import io.github.taurus770423.agentbrowser.settings.AgentBrowserSettings
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/**
 * Installs the bundled agent skill (skills/agent-browser/SKILL.md in the repository) as a Claude Code
 * user skill: `~/.claude/skills/agent-browser/SKILL.md`, or under `CLAUDE_CONFIG_DIR` when that is set.
 *
 * The hash of the copy the plugin last wrote is remembered, so an older copy the plugin wrote can be
 * replaced silently on request, while a copy the user edited (or installed by hand) is backed up first.
 */
object SkillInstaller {

    enum class Status {
        /** No SKILL.md at the target. */
        NOT_INSTALLED,

        /** The installed SKILL.md matches the one in this plugin version. */
        UP_TO_DATE,

        /** The installed SKILL.md is a copy the plugin wrote for an older version. */
        OUTDATED,

        /** The installed SKILL.md differs and was not written by the plugin: edited, or installed by hand. */
        DIFFERENT,
    }

    private const val RESOURCE = "/skill/agent-browser/SKILL.md"

    /** The Claude Code configuration folder: `CLAUDE_CONFIG_DIR`, else `~/.claude`. */
    fun claudeConfigDir(): Path =
        System.getenv("CLAUDE_CONFIG_DIR")?.takeIf { it.isNotBlank() }?.let { Paths.get(it) }
            ?: Paths.get(System.getProperty("user.home"), ".claude")

    fun targetFile(): Path = claudeConfigDir().resolve("skills").resolve("agent-browser").resolve("SKILL.md")

    /** The SKILL.md bundled in this plugin version, with LF line endings. */
    fun bundledText(): String {
        val stream = SkillInstaller::class.java.getResourceAsStream(RESOURCE)
            ?: error("The plugin does not contain $RESOURCE")
        return normalize(stream.use { it.readBytes().toString(Charsets.UTF_8) })
    }

    fun bundledHash(): String = hash(bundledText())

    fun status(): Status {
        val target = targetFile()
        if (!Files.isRegularFile(target)) return Status.NOT_INSTALLED
        val installed = hash(normalize(Files.readString(target)))
        return when (installed) {
            bundledHash() -> Status.UP_TO_DATE
            AgentBrowserSettings.getInstance().installedSkillHash -> Status.OUTDATED
            else -> Status.DIFFERENT
        }
    }

    /**
     * Writes the bundled SKILL.md to [targetFile]. A copy the plugin did not write is first saved as
     * `SKILL.md.bak` next to it. Returns the backup path, if one was made.
     */
    fun install(): Path? {
        val target = targetFile()
        val text = bundledText()
        var backup: Path? = null
        if (status() == Status.DIFFERENT) {
            backup = target.resolveSibling("SKILL.md.bak")
            Files.copy(target, backup, StandardCopyOption.REPLACE_EXISTING)
        }
        Files.createDirectories(target.parent)
        Files.writeString(target, text)
        AgentBrowserSettings.getInstance().installedSkillHash = hash(text)
        return backup
    }

    /** One-line description of the current state, for the settings page and notifications. */
    fun describe(status: Status): String = when (status) {
        Status.NOT_INSTALLED -> "Not installed"
        Status.UP_TO_DATE -> "Installed and up to date"
        Status.OUTDATED -> "Installed, but a newer version comes with this plugin"
        Status.DIFFERENT -> "Installed, but it differs from the version in this plugin (edited, or installed by hand)"
    }

    private fun normalize(text: String): String = text.replace("\r\n", "\n")

    private fun hash(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}
