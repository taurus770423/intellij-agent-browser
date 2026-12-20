package io.github.taurus770423.agentbrowser.skill

import com.intellij.notification.Notification
import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.ProjectActivity
import io.github.taurus770423.agentbrowser.settings.AgentBrowserConfigurable
import io.github.taurus770423.agentbrowser.settings.AgentBrowserSettings
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Offers to install or update the Claude Code skill when a project opens, at most once per IDE session.
 *
 * It asks only when Claude Code appears to be in use (its configuration folder exists), and never writes
 * without the user's click. "Don't ask again" holds until a plugin version brings a different SKILL.md.
 */
class SkillPromptActivity : ProjectActivity {

    override suspend fun execute(project: Project) {
        if (!askedThisSession.compareAndSet(false, true)) return
        try {
            if (!Files.isDirectory(SkillInstaller.claudeConfigDir())) return
            val settings = AgentBrowserSettings.getInstance()
            val bundledHash = SkillInstaller.bundledHash()
            if (settings.skillPromptDismissedHash == bundledHash) return
            val status = SkillInstaller.status()
            if (status == SkillInstaller.Status.UP_TO_DATE) return
            notify(project, status, bundledHash)
        }
        catch (e: Exception) {
            thisLogger().warn("Could not check the Agent Browser skill", e)
        }
    }

    private fun notify(project: Project, status: SkillInstaller.Status, bundledHash: String) {
        val content = when (status) {
            SkillInstaller.Status.NOT_INSTALLED ->
                "Install the Agent Browser skill for Claude Code? It tells Claude when and how to check " +
                    "front-end changes in the Agent Browser."
            SkillInstaller.Status.OUTDATED ->
                "A newer Agent Browser skill for Claude Code comes with this plugin version. Update it?"
            else ->
                "Your Agent Browser skill for Claude Code differs from the one in this plugin version. " +
                    "Replace it? Your copy is kept as SKILL.md.bak."
        }
        val action = if (status == SkillInstaller.Status.NOT_INSTALLED) "Install" else "Update"
        group().createNotification("Agent Browser skill", content, NotificationType.INFORMATION)
            .addAction(NotificationAction.createSimpleExpiring(action) { install(project) })
            .addAction(NotificationAction.createSimple("Settings…") {
                ShowSettingsUtil.getInstance().showSettingsDialog(project, AgentBrowserConfigurable::class.java)
            })
            .addAction(NotificationAction.createSimpleExpiring("Don't ask again") {
                AgentBrowserSettings.getInstance().skillPromptDismissedHash = bundledHash
            })
            .notify(project)
    }

    private fun install(project: Project) {
        val notification: Notification = try {
            val backup = SkillInstaller.install()
            val text = buildString {
                append("Installed to ").append(SkillInstaller.targetFile())
                if (backup != null) append(". The previous copy is saved as ").append(backup)
                append(". Start a new Claude Code session to load it.")
            }
            group().createNotification("Agent Browser skill installed", text, NotificationType.INFORMATION)
        }
        catch (e: Exception) {
            thisLogger().warn("Could not install the Agent Browser skill", e)
            group().createNotification(
                "Agent Browser skill not installed",
                "Could not write ${SkillInstaller.targetFile()}: ${e.message}",
                NotificationType.ERROR,
            )
        }
        notification.notify(project)
    }

    private fun group() = NotificationGroupManager.getInstance().getNotificationGroup(NOTIFICATION_GROUP)

    companion object {
        const val NOTIFICATION_GROUP = "Agent Browser"
        private val askedThisSession = AtomicBoolean(false)
    }
}
