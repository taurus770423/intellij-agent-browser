package io.github.taurus770423.agentbrowser.settings

import com.intellij.openapi.components.BaseState
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.SimplePersistentStateComponent
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.service
import com.intellij.openapi.options.BoundConfigurable
import com.intellij.openapi.ui.DialogPanel
import com.intellij.ui.dsl.builder.bind
import com.intellij.ui.dsl.builder.bindSelected
import com.intellij.ui.dsl.builder.panel

/** Application-wide Agent Browser settings. */
@Service(Service.Level.APP)
@State(name = "AgentBrowserSettings", storages = [Storage("agentBrowser.xml")])
class AgentBrowserSettings : SimplePersistentStateComponent<AgentBrowserSettings.SettingsState>(SettingsState()) {

    class SettingsState : BaseState() {
        /** Whether agents may run arbitrary JavaScript in the page with browser_evaluate. */
        var allowEvaluate by property(true)

        /** prefers-color-scheme the page sees unless the agent emulates one: light, dark or system. */
        var defaultColorScheme by string(LIGHT)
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
        }
    }
}
