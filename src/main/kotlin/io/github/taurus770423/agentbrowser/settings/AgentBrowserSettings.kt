package io.github.taurus770423.agentbrowser.settings

import com.intellij.openapi.components.BaseState
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.SimplePersistentStateComponent
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.service
import com.intellij.openapi.options.BoundConfigurable
import com.intellij.openapi.ui.DialogPanel
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.ui.Messages
import com.intellij.ui.dsl.builder.Cell
import com.intellij.ui.dsl.builder.bind
import com.intellij.ui.dsl.builder.bindSelected
import com.intellij.ui.dsl.builder.panel
import io.github.taurus770423.agentbrowser.skill.SkillInstaller
import java.awt.datatransfer.StringSelection
import javax.swing.JButton
import javax.swing.JLabel

/** Application-wide Agent Browser settings. */
@Service(Service.Level.APP)
@State(name = "AgentBrowserSettings", storages = [Storage("agentBrowser.xml")])
class AgentBrowserSettings : SimplePersistentStateComponent<AgentBrowserSettings.SettingsState>(SettingsState()) {

    class SettingsState : BaseState() {
        /** Whether agents may run arbitrary JavaScript in the page with browser_evaluate. */
        var allowEvaluate by property(true)

        /** prefers-color-scheme the page sees unless the agent emulates one: light, dark or system. */
        var defaultColorScheme by string(LIGHT)

        /** SHA-256 of the SKILL.md the plugin last wrote, to tell its own older copy from one the user edited. */
        var installedSkillHash by string()

        /** SHA-256 of the bundled SKILL.md for which the user chose "Don't ask again". */
        var skillPromptDismissedHash by string()
    }

    var installedSkillHash: String?
        get() = state.installedSkillHash
        set(value) {
            state.installedSkillHash = value
        }

    var skillPromptDismissedHash: String?
        get() = state.skillPromptDismissedHash
        set(value) {
            state.skillPromptDismissedHash = value
        }

    var allowEvaluate: Boolean
        get() = state.allowEvaluate
        set(value) {
            state.allowEvaluate = value
        }

    var defaultColorScheme: String
        get() = state.defaultColorScheme?.takeIf { it in SCHEMES } ?: LIGHT
        set(value) {
            state.defaultColorScheme = value
        }

    companion object {
        const val LIGHT = "light"
        const val DARK = "dark"
        const val SYSTEM = "system"
        private val SCHEMES = setOf(LIGHT, DARK, SYSTEM)

        fun getInstance(): AgentBrowserSettings = service()
    }
}

/** Settings | Tools | Agent Browser. */
class AgentBrowserConfigurable : BoundConfigurable("Agent Browser") {
    override fun createPanel(): DialogPanel {
        val settings = AgentBrowserSettings.getInstance()
        return panel {
            buttonsGroup("Default color scheme (prefers-color-scheme) of pages:") {
                row { radioButton("Light (recommended: same results on every machine)", AgentBrowserSettings.LIGHT) }
                row { radioButton("Dark", AgentBrowserSettings.DARK) }
                row {
                    radioButton("Follow the system", AgentBrowserSettings.SYSTEM)
                        .comment("Results then depend on the IDE and OS theme of each machine.")
                }
            }.bind(settings::defaultColorScheme)
            row {
                checkBox("Allow agents to run JavaScript in the page (browser_evaluate)")
                    .bindSelected(settings::allowEvaluate)
                    .comment(
                        "When off, browser_evaluate refuses to run. The other browser tools keep working, " +
                            "including clicking and typing."
                    )
            }
            group("Claude Code Skill") {
                lateinit var status: Cell<JLabel>
                lateinit var install: Cell<JButton>
                fun refresh() {
                    val current = runCatching { SkillInstaller.status() }.getOrNull()
                    status.component.text = current?.let(SkillInstaller::describe) ?: "Unknown"
                    install.component.text =
                        if (current == SkillInstaller.Status.NOT_INSTALLED) "Install Skill" else "Update Skill"
                    install.enabled(current != SkillInstaller.Status.UP_TO_DATE)
                }
                row("Status:") { status = label("") }
                row {
                    install = button("Install Skill") {
                        try {
                            val backup = SkillInstaller.install()
                            if (backup != null) {
                                Messages.showInfoMessage("Your previous copy is saved as $backup.", "Agent Browser Skill")
                            }
                        }
                        catch (e: Exception) {
                            Messages.showErrorDialog(
                                "Could not write ${SkillInstaller.targetFile()}: ${e.message}",
                                "Agent Browser Skill",
                            )
                        }
                        refresh()
                    }
                    button("Copy SKILL.md") {
                        CopyPasteManager.getInstance().setContents(StringSelection(SkillInstaller.bundledText()))
                    }
                }.rowComment(
                    "Tells Claude Code when and how to check front-end work in the Agent Browser. Installs to " +
                        "${SkillInstaller.targetFile()}; start a new Claude Code session to load it. " +
                        "For other agents, copy SKILL.md into their skills folder or instructions file."
                )
                refresh()
            }
        }
    }
}
