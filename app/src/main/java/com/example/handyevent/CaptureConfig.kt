package com.example.handyevent

import java.util.Locale

/**
 * 片上采集配置的可序列化快照（PRD R7b）—— ROI + ERC + 六个 bias。
 *
 * **键名刻意与 `meta.json` 完全一致**，因此任何一条录制的元数据都能直接当配置
 * 文件导入。可复现采集的意思就是这个：看到一条数据好，能一键把当时的片上参数
 * 恢复出来再录一条，而不是靠翻记录手动对参数。
 *
 * 解析同样沿用 `RecordingManager.readMeta` 那条朴素正则的口径（扁平键、不带嵌套），
 * 两边保持一致比各自写一个"更好的"解析器更重要。
 */
data class CaptureConfig(
    /** null = 全幅。用自有类型而非 `android.graphics.Rect`，以便纯 JVM 单测。 */
    val roi: RoiSpec? = null,
    val ercTargetMev: Int? = null,
    val ercDropping: Boolean? = null,
    val biasDacs: Map<SensorConfigController.Bias, Int> = emptyMap()
) {
    data class RoiSpec(val left: Int, val top: Int, val width: Int, val height: Int) {
        fun toRect(): android.graphics.Rect =
            android.graphics.Rect(left, top, left + width, top + height)

        companion object {
            fun of(r: android.graphics.Rect): RoiSpec =
                RoiSpec(r.left, r.top, r.width(), r.height())
        }
    }

    /** 是否什么都没解析出来 —— 用于把「粘错了内容」和「配置就是全默认」区分开。 */
    val isEmpty: Boolean
        get() = roi == null && ercTargetMev == null && ercDropping == null && biasDacs.isEmpty()

    fun toJson(): String = buildString {
        appendLine("{")
        if (roi != null) {
            appendLine("  \"roi_x\": ${roi.left},")
            appendLine("  \"roi_y\": ${roi.top},")
            appendLine("  \"roi_width\": ${roi.width},")
            appendLine("  \"roi_height\": ${roi.height},")
        }
        if (ercTargetMev != null) appendLine("  \"erc_target_mev_s\": $ercTargetMev,")
        if (ercDropping != null) appendLine("  \"erc_graceful_dropping\": $ercDropping,")
        for (b in SensorConfigController.Bias.values()) {
            biasDacs[b]?.let { appendLine("  \"${biasKey(b)}\": $it,") }
        }
        // 末项无逗号：写个版本号既能收尾，也让日后格式变更有据可依
        appendLine("  \"config_version\": 1")
        append("}")
    }

    /** 人类可读的一行摘要，用于按钮回显与日志。 */
    fun summary(): String {
        val parts = ArrayList<String>()
        parts += roi?.let { "ROI ${it.width}×${it.height}@(${it.left},${it.top})" } ?: "全幅"
        ercTargetMev?.let {
            parts += if (it >= SensorConfigController.ERC_TARGET_UNLIMITED_MEV) "ERC 无上限"
                     else "ERC $it MEv/s"
        }
        ercDropping?.let { parts += if (it) "抽样丢弃开" else "抽样丢弃关" }
        val changed = biasDacs.count { (b, v) -> v != b.factoryDefault }
        parts += if (changed == 0) "bias 出厂值" else "bias 改动 $changed 项"
        return parts.joinToString(" · ")
    }

    companion object {
        fun biasKey(b: SensorConfigController.Bias): String =
            "bias_dac_" + b.name.lowercase(Locale.US)

        /**
         * 从扁平键值对还原。
         *
         * 只认得的键才取，认不出的一概忽略 —— 喂进来的很可能是一整份 meta.json，
         * 里面绝大多数字段（吞吐、完整性、时间戳）跟配置无关。
         */
        fun fromFlatMap(m: Map<String, String>): CaptureConfig {
            fun int(k: String): Int? = m[k]?.trim()?.toIntOrNull()
            fun bool(k: String): Boolean? = m[k]?.trim()?.lowercase(Locale.US)?.let {
                when (it) { "true" -> true; "false" -> false; else -> null }
            }

            // 首选扁平的 roi_* 键。回退到裸 x/y/width/height 只对旧 meta 生效，且
            // 必须看到 on_chip 这个 roi 块独有的标记才认 —— 否则裸 width/height 会
            // 撞上 meta 顶层的图像宽高，把「全幅」读成一个假 ROI。
            val legacy = m.containsKey("on_chip")
            val rx = int("roi_x") ?: if (legacy) int("x") else null
            val ry = int("roi_y") ?: if (legacy) int("y") else null
            val rw = int("roi_width") ?: if (legacy) int("width") else null
            val rh = int("roi_height") ?: if (legacy) int("height") else null
            val roi = if (rx != null && ry != null && rw != null && rh != null && rw > 0 && rh > 0)
                RoiSpec(rx, ry, rw, rh) else null

            val bias = LinkedHashMap<SensorConfigController.Bias, Int>()
            for (b in SensorConfigController.Bias.values()) {
                int(biasKey(b))?.let { bias[b] = SensorConfigController.clampBiasDac(b, it) }
            }

            return CaptureConfig(
                roi = roi,
                ercTargetMev = int("erc_target_mev_s"),
                ercDropping = bool("erc_graceful_dropping"),
                biasDacs = bias
            )
        }

        /**
         * 把 JSON 拍平成键值对 —— 全项目唯一的 meta/config 解析口径。
         *
         * ⚠ 上一版是 `\"?([^\",}]+)\"?`，尾部那个可选引号会**吃掉下一个键的开引号**：
         * `\"roi\": {\"x\": 320` 里的 `x` 键因此整个消失，ROI 的横坐标一直在被静默
         * 丢弃。改成显式的「带引号 | 不带引号」二选一，不再跨越键边界。
         *
         * 用正则而非真 JSON 解析器是刻意的：meta.json 由本项目自己生成、结构扁平，
         * 引一个解析库不划算。但正则必须只有这一份 —— 原先 RecordingManager、
         * WifiFileServer、这里各写一遍，bug 就是这么来的。
         */
        fun parseFlatMap(json: String): Map<String, String> = buildMap {
            Regex("\"(\\w+)\"\\s*:\\s*(?:\"([^\"]*)\"|([^\",}\\s]+))")
                .findAll(json).forEach { m ->
                    val quoted = m.groupValues[2]
                    val bare = m.groupValues[3]
                    put(m.groupValues[1], (if (bare.isEmpty()) quoted else bare).trim())
                }
        }

        /** 从 JSON 文本还原配置（meta.json 亦可直接喂入）。 */
        fun parse(json: String): CaptureConfig = fromFlatMap(parseFlatMap(json))
    }
}
