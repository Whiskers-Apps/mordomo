package org.whiskersapps.mordomo.ui.main_screen

import com.whiskersapps.lib.Sniffer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Dispatchers.IO
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import lib.Action
import lib.CopyImage
import lib.CopyText
import lib.Entry
import lib.Form
import lib.GetEntries
import lib.KeywordSplit
import lib.OpenApp
import lib.OpenUrl
import lib.Plugin
import lib.RunAction
import lib.SearchEngine
import lib.ShowEntries
import org.whiskersapps.mordomo.core.features.actions.ActionHandler
import org.whiskersapps.mordomo.core.features.apps.AppsRepository
import org.whiskersapps.mordomo.core.features.form.FormRepository
import org.whiskersapps.mordomo.core.features.plugins.PluginsRepository
import org.whiskersapps.mordomo.core.features.settings.SettingsRepository
import org.whiskersapps.mordomo.core.features.socket.SocketRepository
import org.whiskersapps.mordomo.core.features.window.WindowRepository
import org.whiskersapps.mordomo.core.utils.URL_REGEX
import org.whiskersapps.mordomo.core.utils.getEngineFaviconPath
import org.whiskersapps.mordomo.ui.main_screen.MainScreenState
import org.whiskersapps.mordomo.ui.main_screen.MainScreenIntent as Intent
import org.whiskersapps.mordomo.ui.main_screen.MainScreenState as State

class MainScreenVM(
    val appsRepository: AppsRepository,
    val windowRepository: WindowRepository,
    val socketRepository: SocketRepository,
    val settingsRepository: SettingsRepository,
    val formRepository: FormRepository,
    // Do NOT remove. It's necessary to index the plugins
    private val _pluginsRepository: PluginsRepository
) {
    private val _state = MutableStateFlow(State())
    val state = _state.asStateFlow()

    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    private val sniffer = Sniffer()


    init {
        _state.update {
            it.copy(
                entries = emptyList()
            )
        }

        combine(
            windowRepository.showWindow,
            windowRepository.focusTrigger,
            settingsRepository.settings
        ) { showWindow, _, settings ->
            if (settings == null) return@combine

            _state.update {
                it.copy(
                    focusWindow = showWindow,
                    refocusTrigger = it.refocusTrigger + 1,
                    theme = settings.theme,
                    hideFooter = settings.hideFooter,
                )
            }
        }.launchIn(CoroutineScope(IO))

        socketRepository.pluginResponse.onEach { entries ->
            _state.update { it.copy(entries = entries, context = "Plugin") }
        }.launchIn(CoroutineScope(IO))
    }

    fun onIntent(intent: Intent) {
        when (intent) {
            is Intent.SearchTextType -> onSearchTextType(intent.text)
            Intent.CloseWindow -> onEscapeClick()
            Intent.ArrowDownClick -> onArrowDownClick()
            Intent.ArrowUpClick -> onArrowUpClick()
            Intent.EnterClick -> onEnterClick()
            Intent.SettingsShortcutClick -> onSettingsShortcutClick()
        }
    }

    private fun onSearchTextType(text: String) {
        _state.update { it.copy(searchText = text) }

        scope.launch {
            if (text.isBlank()) {
                _state.update { it.copy(entries = emptyList(), context = "") }
                return@launch
            }

            if (text.trim() == "*") {
                val entries = appsRepository.apps.map { it.asEntry() }

                _state.update { it.copy(entries = entries, selectionIndex = 0, context = "Apps") }
                return@launch
            }

            val split = KeywordSplit(text)
            val settings = settingsRepository.settings.value!!

            if (split.keyword != null) {
                val pluginsKeywords = settingsRepository.pluginsKeywords

                if (pluginsKeywords.containsKey(split.keyword)) {
                    val pluginId = pluginsKeywords[split.keyword]!!
                    socketRepository.sendToPlugin(pluginId, GetEntries(split.searchText ?: ""))

                    return@launch
                }

                val searchEngine: SearchEngine? =
                    if (split.keyword == settings.searchKeyword && settings.defaultSearchEngine != null) {
                        settings.searchEngines.find { it.id == settings.defaultSearchEngine }
                    } else {
                        settings.searchEngines.find { it.keyword == split.keyword }
                    }

                if (searchEngine != null) {
                    setEngineEntry(searchEngine, split.searchText ?: "")
                    return@launch
                }
            }

            if (URL_REGEX.matches(text)) {
                scope.launch {
                    _state.update {
                        it.copy(
                            entries = listOf(
                                Entry(
                                    title = "URL",
                                    description = "Open in browser",
                                    action = OpenUrl(text),
                                )
                            )
                        )
                    }
                }
            }

            val apps = appsRepository.apps
                .filter { sniffer.matches(it.name, text) }
                .map { it.asEntry() }

            if (apps.isNotEmpty()) {
                _state.update { it.copy(entries = apps, selectionIndex = 0, context = "Apps") }
                return@launch
            }

            val defaultEngine: SearchEngine? = settings.searchEngines.find { it.id == settings.defaultSearchEngine }

            if (defaultEngine != null) {
                setEngineEntry(defaultEngine, text)
                return@launch
            }
        }
    }

    private fun onEscapeClick() {
        scope.launch {
            _state.update { MainScreenState() }

            windowRepository.hide()
        }
    }

    private fun onArrowDownClick() {
        scope.launch {
            val newIndex = state.value.selectionIndex + 1

            if (newIndex >= state.value.entries.size) {
                _state.update { it.copy(selectionIndex = 0) }
                return@launch
            }

            _state.update { it.copy(selectionIndex = newIndex) }
        }
    }

    private fun onArrowUpClick() {
        scope.launch {
            val newIndex = state.value.selectionIndex - 1

            if (newIndex < 0) {
                _state.update { it.copy(selectionIndex = state.value.entries.size - 1) }
                return@launch
            }

            _state.update { it.copy(selectionIndex = newIndex) }
        }
    }

    private fun onEnterClick() {
        scope.launch {
            val action = state.value.entries[state.value.selectionIndex].action ?: return@launch
            handleAction(action)
        }
    }

    private fun handleAction(action: Action) {
        when (action) {
            is CopyImage -> {
                scope.launch {
                    ActionHandler.copyImage(action.path)
                    _state.update { MainScreenState() }
                    windowRepository.hide()
                }
            }

            is CopyText -> {
                scope.launch {
                    ActionHandler.copyText(action.textCopy)
                    _state.update { MainScreenState() }
                    windowRepository.hide()
                }
            }

            is OpenApp -> {
                appsRepository.openApp(action.path)
                _state.update { MainScreenState() }
                windowRepository.hide()
            }

            is OpenUrl -> {
                scope.launch {
                    ActionHandler.openUrl(action.url)
                    _state.update { MainScreenState() }
                    windowRepository.hide()
                }
            }

            is Plugin -> {
                scope.launch {
                    socketRepository.sendToPlugin(
                        action.pluginId,
                        message = RunAction(action.action, customInfo = action.customInfo),
                    )

                    _state.update { MainScreenState() }
                    windowRepository.hide()
                }
            }

            is ShowEntries -> {
                scope.launch {
                    _state.update { it.copy(entries = action.entries, selectionIndex = 0) }
                }
            }

            is Form -> {
                scope.launch {
                    formRepository.setForm(action)
                    _state.update { MainScreenState() }
                    windowRepository.goToForm()
                }
            }
        }

    }

    private fun onSettingsShortcutClick() {
        scope.launch { windowRepository.goToSettings() }
    }

    // ----------------------------------------------------------------------------------------------------------- //
    private fun setEngineEntry(engine: SearchEngine, searchText: String) {
        _state.update {
            it.copy(
                context = "Web Search",
                entries = listOf(
                    Entry(
                        image = getEngineFaviconPath(engine.id),
                        title = engine.name,
                        description = "Search for $searchText",
                        action = OpenUrl(url = engine.query.replace("%s", searchText))
                    )
                )
            )
        }
    }
}