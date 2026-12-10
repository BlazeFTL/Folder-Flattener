package com.example

import android.app.Application
import android.content.Context
import android.os.Build
import android.os.Environment
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

enum class ThemeStyle(val displayName: String) {
    FOREST_MINT("Forest Mint"),
    ROYAL_AMETHYST("Royal Amethyst"),
    NORDIC_OCEAN("Nordic Ocean"),
    SUNSET_AMBER("Sunset Amber"),
    CRIMSON_CHERRY("Crimson Cherry"),
    DEEP_SAPPHIRE("Deep Sapphire"),
    RED_PEACH("Red Peach")
}

data class ProcessingProgress(
    val current: Int,
    val total: Int,
    val currentFolder: String,
    val percentage: Float = if (total > 0) current.toFloat() / total.toFloat() else 0f
)

class FolderViewModel(application: Application) : AndroidViewModel(application) {

    private val sharedPrefs = application.getSharedPreferences("FolderUntanglerPrefs", Context.MODE_PRIVATE)

    private val _currentTheme = MutableStateFlow(
        try {
            ThemeStyle.valueOf(sharedPrefs.getString("app_theme_style", ThemeStyle.FOREST_MINT.name) ?: ThemeStyle.FOREST_MINT.name)
        } catch (e: Exception) {
            ThemeStyle.FOREST_MINT
        }
    )
    val currentTheme: StateFlow<ThemeStyle> = _currentTheme.asStateFlow()

    fun setThemeStyle(style: ThemeStyle) {
        _currentTheme.value = style
        sharedPrefs.edit().putString("app_theme_style", style.name).apply()
    }

    private val _targetPath = MutableStateFlow(
        sharedPrefs.getString("target_path", "/storage/emulated/0/Download") ?: "/storage/emulated/0/Download"
    )
    val targetPath: StateFlow<String> = _targetPath.asStateFlow()

    private val _safePreviewSetting = MutableStateFlow(
        sharedPrefs.getBoolean("safe_preview_setting", true)
    )
    val safePreviewSetting: StateFlow<Boolean> = _safePreviewSetting.asStateFlow()

    private val _isDryRun = MutableStateFlow(
        _safePreviewSetting.value && sharedPrefs.getBoolean("is_dry_run", true)
    )
    val isDryRun: StateFlow<Boolean> = _isDryRun.asStateFlow()

    private val _runIsPreview = MutableStateFlow(true)
    val runIsPreview: StateFlow<Boolean> = _runIsPreview.asStateFlow()

    private val _previewCompleted = MutableStateFlow(false)
    val previewCompleted: StateFlow<Boolean> = _previewCompleted.asStateFlow()

    private val _showSystemPicker = MutableStateFlow(
        sharedPrefs.getBoolean("show_system_picker", true)
    )
    val showSystemPicker: StateFlow<Boolean> = _showSystemPicker.asStateFlow()

    private val _hasPermission = MutableStateFlow(false)
    val hasPermission: StateFlow<Boolean> = _hasPermission.asStateFlow()

    private val _isRunning = MutableStateFlow(false)
    val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

    private val _progress = MutableStateFlow<ProcessingProgress?>(null)
    val progress: StateFlow<ProcessingProgress?> = _progress.asStateFlow()

    private val _logs = MutableStateFlow<List<String>>(emptyList())
    val logs: StateFlow<List<String>> = _logs.asStateFlow()

    private val _actions = MutableStateFlow<List<UntangleAction>>(emptyList())
    val actions: StateFlow<List<UntangleAction>> = _actions.asStateFlow()

    private val _summary = MutableStateFlow<UntangleSummary?>(null)
    val summary: StateFlow<UntangleSummary?> = _summary.asStateFlow()

    private val _history = MutableStateFlow<List<String>>(
        sharedPrefs.getStringSet("folder_history", emptySet())?.toList()?.sorted() ?: emptyList()
    )
    val history: StateFlow<List<String>> = _history.asStateFlow()

    init {
        updatePermissionStatus()
    }

    fun updatePermissionStatus() {
        _hasPermission.value = checkHasPermission()
    }

    private fun checkHasPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            val read = androidx.core.content.ContextCompat.checkSelfPermission(
                getApplication(),
                android.Manifest.permission.READ_EXTERNAL_STORAGE
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
            val write = androidx.core.content.ContextCompat.checkSelfPermission(
                getApplication(),
                android.Manifest.permission.WRITE_EXTERNAL_STORAGE
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
            read && write
        }
    }

    fun setTargetPath(path: String) {
        val pathChanged = _targetPath.value != path
        _targetPath.value = path
        sharedPrefs.edit().putString("target_path", path).apply()
        addToHistory(path)
        if (pathChanged) {
            _previewCompleted.value = false
        }
    }

    fun toggleDryRun(value: Boolean) {
        _isDryRun.value = value
        sharedPrefs.edit().putBoolean("is_dry_run", value).apply()
    }

    fun toggleSafePreviewSetting(enabled: Boolean) {
        _safePreviewSetting.value = enabled
        sharedPrefs.edit().putBoolean("safe_preview_setting", enabled).apply()
        if (!enabled) {
            _isDryRun.value = false
            _previewCompleted.value = false
        } else {
            _isDryRun.value = true
        }
        sharedPrefs.edit().putBoolean("is_dry_run", _isDryRun.value).apply()
    }

    fun toggleSystemPicker(value: Boolean) {
        _showSystemPicker.value = value
        sharedPrefs.edit().putBoolean("show_system_picker", value).apply()
    }

    private fun addToHistory(path: String) {
        if (path.isBlank()) return
        val updatedSet = _history.value.toMutableSet()
        if (updatedSet.add(path)) {
            _history.value = updatedSet.toList().sorted()
            sharedPrefs.edit().putStringSet("folder_history", updatedSet).apply()
        }
    }

    fun removeHistoryItem(path: String) {
        val updatedSet = _history.value.toMutableSet()
        if (updatedSet.remove(path)) {
            _history.value = updatedSet.toList().sorted()
            sharedPrefs.edit().putStringSet("folder_history", updatedSet).apply()
        }
    }

    fun runUntangler(overrideDryRun: Boolean? = null) {
        if (_isRunning.value) return
        _isRunning.value = true
        _progress.value = null

        val dryRun = overrideDryRun ?: _isDryRun.value
        if (overrideDryRun != null) {
            _isDryRun.value = overrideDryRun
        }

        viewModelScope.launch {
            val path = _targetPath.value

            _runIsPreview.value = dryRun
            _logs.value = listOf("Initializing untangling process on: $path...")
            _actions.value = emptyList()
            _summary.value = null

            val pending = ArrayList<String>()
            var lastFlush = 0L
            fun flushLogs(force: Boolean) {
                val batch = synchronized(pending) {
                    val now = System.nanoTime()
                    if (pending.isEmpty() || (!force && now - lastFlush < 150_000_000L)) return
                    lastFlush = now
                    val copy = ArrayList(pending)
                    pending.clear()
                    copy
                }
                _logs.value = _logs.value + batch
            }

            try {
                val result = withContext(Dispatchers.IO) {
                    UntanglerEngine.process(
                        targetPath = path,
                        isDryRun = dryRun,
                        onProgress = { current, total, folderName ->
                            _progress.value = ProcessingProgress(current, total, folderName)
                        },
                        onLog = { newLog ->
                            synchronized(pending) { pending.add(newLog) }
                            flushLogs(false)
                        }
                    )
                }
                _logs.value = result.logs
                _actions.value = result.actions
                _summary.value = result
                _previewCompleted.value = dryRun
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                flushLogs(true)
                _logs.value = _logs.value + "❌ ERROR: ${e.localizedMessage ?: e.javaClass.simpleName}"
                _previewCompleted.value = false
            } finally {
                _progress.value = null
                _isRunning.value = false
            }
        }
    }

    fun rescanPreview() {
        runUntangler(overrideDryRun = true)
    }

    fun clearLogs() {
        _logs.value = emptyList()
        _actions.value = emptyList()
        _summary.value = null
        _progress.value = null
        _previewCompleted.value = false
    }
}
