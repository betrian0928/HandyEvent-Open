package com.example.handyevent

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.*
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

/**
 * 设置持久化仓库（单例）。
 *
 * 把原本散落在 MainActivity / EventRenderer 里的 @Volatile var 设置项
 * 全部接入 DataStore，重启后自动恢复。
 *
 * 设计原则：
 *  - 同步读：暴露 `value` 属性（用 runBlocking 在 init 时填充缓存）
 *  - 异步写：`set*` 都是 suspend 或 fire-and-forget
 *  - 响应式：每个设置也有对应的 Flow，UI 可以 collect
 *
 * 用法（在 MainActivity / Fragment）:
 *
 *   val settings = SettingsRepository.get(context)
 *
 *   // 同步读（启动时）
 *   val rot = settings.eventRotation
 *
 *   // 改写（在协程或 view scope 里）
 *   lifecycleScope.launch { settings.setEventRotation(180) }
 *
 *   // 响应变化
 *   lifecycleScope.launch {
 *       settings.eventRotationFlow.collect { rot -> renderer?.manualRotation = rot }
 *   }
 */
private val Context.dataStore: DataStore<Preferences> by preferencesDataStore("handyevent_settings")

class SettingsRepository private constructor(context: Context) {

    private val ds = context.applicationContext.dataStore
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // ── 设置键 ──────────────────────────────────────────────────────────
    private object Keys {
        val BIAS_PRESET       = stringPreferencesKey("bias_preset")        // "low" | "medium" | "high"
        val EVENT_ROTATION    = intPreferencesKey("event_rotation")        // 0 / 90 / 180 / 270
        val ACCUMULATION_MS   = intPreferencesKey("accumulation_ms")       // 1-100
        val TAU_MS            = floatPreferencesKey("tau_ms")              // 10-200
        val REC_DURATION_MS   = longPreferencesKey("rec_duration_ms")      // 0=unlimited or specific ms
        val DETECTION_ENABLED = booleanPreferencesKey("detection_enabled")
        val DISPLAY_MODE      = stringPreferencesKey("display_mode")       // "ACCUMULATION" | "TIME_SURFACE"
    }

    // ── 默认值 ──────────────────────────────────────────────────────────
    object Defaults {
        const val BIAS_PRESET = "medium"
        const val EVENT_ROTATION = 90
        const val ACCUMULATION_MS = 10
        const val TAU_MS = 50f
        const val REC_DURATION_MS = 10_000L
        const val DETECTION_ENABLED = false
        const val DISPLAY_MODE = "ACCUMULATION"
    }

    // ── 缓存（启动时一次性同步加载，后续读不阻塞）────────────────────────
    @Volatile var biasPreset: String = Defaults.BIAS_PRESET
        private set
    @Volatile var eventRotation: Int = Defaults.EVENT_ROTATION
        private set
    @Volatile var accumulationMs: Int = Defaults.ACCUMULATION_MS
        private set
    @Volatile var tauMs: Float = Defaults.TAU_MS
        private set
    @Volatile var recDurationMs: Long = Defaults.REC_DURATION_MS
        private set
    @Volatile var detectionEnabled: Boolean = Defaults.DETECTION_ENABLED
        private set
    @Volatile var displayMode: String = Defaults.DISPLAY_MODE
        private set

    // ── Flow（响应式订阅）──────────────────────────────────────────────
    val biasPresetFlow: Flow<String> = ds.data.map { it[Keys.BIAS_PRESET] ?: Defaults.BIAS_PRESET }
    val eventRotationFlow: Flow<Int> = ds.data.map { it[Keys.EVENT_ROTATION] ?: Defaults.EVENT_ROTATION }
    val accumulationMsFlow: Flow<Int> = ds.data.map { it[Keys.ACCUMULATION_MS] ?: Defaults.ACCUMULATION_MS }
    val tauMsFlow: Flow<Float> = ds.data.map { it[Keys.TAU_MS] ?: Defaults.TAU_MS }
    val recDurationMsFlow: Flow<Long> = ds.data.map { it[Keys.REC_DURATION_MS] ?: Defaults.REC_DURATION_MS }
    val detectionEnabledFlow: Flow<Boolean> = ds.data.map { it[Keys.DETECTION_ENABLED] ?: Defaults.DETECTION_ENABLED }
    val displayModeFlow: Flow<String> = ds.data.map { it[Keys.DISPLAY_MODE] ?: Defaults.DISPLAY_MODE }

    init {
        // 启动时同步填充缓存，后续 @Volatile 读不再访问 DataStore
        runBlocking {
            val prefs = ds.data.first()
            biasPreset       = prefs[Keys.BIAS_PRESET]       ?: Defaults.BIAS_PRESET
            eventRotation    = prefs[Keys.EVENT_ROTATION]    ?: Defaults.EVENT_ROTATION
            accumulationMs   = prefs[Keys.ACCUMULATION_MS]   ?: Defaults.ACCUMULATION_MS
            tauMs            = prefs[Keys.TAU_MS]            ?: Defaults.TAU_MS
            recDurationMs    = prefs[Keys.REC_DURATION_MS]   ?: Defaults.REC_DURATION_MS
            detectionEnabled = prefs[Keys.DETECTION_ENABLED] ?: Defaults.DETECTION_ENABLED
            displayMode      = prefs[Keys.DISPLAY_MODE]      ?: Defaults.DISPLAY_MODE
        }
        // 后续变化时更新缓存（任意线程都能同步读 @Volatile）
        scope.launch {
            biasPresetFlow.collect       { biasPreset = it }
        }
        scope.launch {
            eventRotationFlow.collect    { eventRotation = it }
        }
        scope.launch {
            accumulationMsFlow.collect   { accumulationMs = it }
        }
        scope.launch {
            tauMsFlow.collect            { tauMs = it }
        }
        scope.launch {
            recDurationMsFlow.collect    { recDurationMs = it }
        }
        scope.launch {
            detectionEnabledFlow.collect { detectionEnabled = it }
        }
        scope.launch {
            displayModeFlow.collect      { displayMode = it }
        }
    }

    // ── 写入接口（fire-and-forget）─────────────────────────────────────
    fun setBiasPreset(v: String)      = scope.launch { ds.edit { it[Keys.BIAS_PRESET] = v } }
    fun setEventRotation(v: Int)      = scope.launch { ds.edit { it[Keys.EVENT_ROTATION] = v } }
    fun setAccumulationMs(v: Int)     = scope.launch { ds.edit { it[Keys.ACCUMULATION_MS] = v } }
    fun setTauMs(v: Float)            = scope.launch { ds.edit { it[Keys.TAU_MS] = v } }
    fun setRecDurationMs(v: Long)     = scope.launch { ds.edit { it[Keys.REC_DURATION_MS] = v } }
    fun setDetectionEnabled(v: Boolean) = scope.launch { ds.edit { it[Keys.DETECTION_ENABLED] = v } }
    fun setDisplayMode(v: String)     = scope.launch { ds.edit { it[Keys.DISPLAY_MODE] = v } }

    companion object {
        @Volatile private var instance: SettingsRepository? = null
        fun get(context: Context): SettingsRepository {
            return instance ?: synchronized(this) {
                instance ?: SettingsRepository(context).also { instance = it }
            }
        }
    }
}
