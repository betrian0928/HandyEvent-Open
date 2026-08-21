package com.example.handyevent

import android.util.Log
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/**
 * 中央错误流。
 *
 * 所有组件出错时调用 [report]，UI 层订阅 [errors] 显示给用户（Snackbar / Toast）。
 *
 * 好处：
 *  - 不再 try-catch 各处吞错或 Log.e 不可见
 *  - 用户终于能看到所有错误，不只是开发者通过 logcat 看
 *  - 测试时可以收集 errors 验证特定操作是否触发预期错误
 *
 * 用法（生产者）:
 *   try { riskyThing() } catch (e: Throwable) {
 *       ErrorReporter.report("USB", "Open failed", e)
 *   }
 *
 * 用法（UI 订阅，PreviewFragment 启动时一次）:
 *   viewLifecycleOwner.lifecycleScope.launch {
 *       ErrorReporter.errors.flowWithLifecycle(lifecycle).collect { err ->
 *           Snackbar.make(view, "${err.tag}: ${err.message}", Snackbar.LENGTH_LONG).show()
 *       }
 *   }
 */
object ErrorReporter {

    data class AppError(
        val tag: String,
        val message: String,
        val cause: Throwable? = null,
        val severity: Severity = Severity.ERROR,
        val timestamp: Long = System.currentTimeMillis()
    ) {
        enum class Severity { INFO, WARN, ERROR, FATAL }

        val userMessage: String get() = "[$tag] $message"
    }

    // replay=0：新订阅者不接旧错误（避免启动时重放历史）
    // extraBufferCapacity=32：高频错误时不阻塞生产者
    private val _errors = MutableSharedFlow<AppError>(replay = 0, extraBufferCapacity = 32)
    val errors: SharedFlow<AppError> = _errors.asSharedFlow()

    fun report(tag: String, message: String, cause: Throwable? = null,
               severity: AppError.Severity = AppError.Severity.ERROR) {
        when (severity) {
            AppError.Severity.INFO  -> Log.i(tag, message, cause)
            AppError.Severity.WARN  -> Log.w(tag, message, cause)
            AppError.Severity.ERROR -> Log.e(tag, message, cause)
            AppError.Severity.FATAL -> Log.wtf(tag, message, cause)
        }
        _errors.tryEmit(AppError(tag, message, cause, severity))
    }

    fun warn(tag: String, message: String, cause: Throwable? = null) =
        report(tag, message, cause, AppError.Severity.WARN)

    fun info(tag: String, message: String) =
        report(tag, message, null, AppError.Severity.INFO)
}
