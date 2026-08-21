package com.example.handyevent

import android.graphics.Rect
import android.util.Log

/**
 * IMX636 片上事件信号处理（ESP）配置层 —— PRD R1–R5 的落点，当前实现 R1（硬件 ROI）。
 *
 * 寄存器地址与字段布局取自 OpenEB（Apache 2.0）：
 *   `hal_psee_plugins/include/devices/imx636/register_maps/imx636_registermap.h`
 *
 * 本层只做「配置 → 寄存器写入」的翻译，传输通过 [writeRegister] 注入。硬件适配器
 * 可以复用同一套传感器逻辑，并在完成初始化后调用 [reapply] 恢复用户配置。
 */
class SensorConfigController(
    private val writeRegister: (addr: Int, value: Int) -> Boolean
) {
    /**
     * 一个 bias 参数：寄存器地址、OpenEB 参考值与允许的偏移范围。
     *
     * [minOffset]/[maxOffset] 是**相对出厂值**的偏移（OpenEB 的 min/max_allowed_offset），
     * 绝对允许区间 = 出厂值 + 偏移，再与 DAC 的 0..255 取交集。
     *
     * [raisesRateWhenIncreased] 记录方向语义（Prophesee bias 手册）：增大 DIFF_ON /
     * DIFF_OFF / HPF 会**减少**事件；增大 FO / REFR 会**增加**事件（REFR 反直觉——
     * 增大它是*缩短*不应期）。搞反符号会「越降越快」，所以显式记录而不是靠注释。
     */
    enum class Bias(
        val addr: Int,
        val factoryDefault: Int,
        val minOffset: Int,
        val maxOffset: Int,
        val raisesRateWhenIncreased: Boolean
    ) {
        FO      (0x1004, 0x56, -35,  55, true),
        HPF     (0x100C, 0x00,   0, 120, false),
        DIFF_ON (0x1010, 0x66, -85, 140, false),
        DIFF    (0x1014, 0x4D, -25,  23, false),
        DIFF_OFF(0x1018, 0x39, -35, 190, false),
        REFR    (0x1020, 0x14, -20, 235, true);

        /** 绝对允许区间下界。 */
        val minDac: Int get() = (factoryDefault + minOffset).coerceAtLeast(0)

        /** 绝对允许区间上界。 */
        val maxDac: Int get() = (factoryDefault + maxOffset).coerceAtMost(255)
    }

    companion object {
        private const val TAG = "SensorConfig"

        const val CAM_W = 1280
        const val CAM_H = 720

        /** `roi_ctrl` @ 0x0004 — bit1 roi_td_en / bit5 roi_td_shadow_trigger / bit6 td_roi_roni_n_en / bit10 px_td_rstn */
        private const val REG_ROI_CTRL = 0x0004

        /**
         * `roi_ctrl` 的保守参考值，按 OpenEB 字段表解码：
         *   roi_td_en=1、roi_td_shadow_trigger=0、td_roi_roni_n_en=1（ROI 模式而非 RONI）、
         *   px_td_rstn=1，其余为 register map 里的 reserved 默认值（Reserved_17_11=0xA、bit28-31=0xF）。
         *
         * 只翻转 bit5 做 shadow latch，其它位原样保留 —— 不去猜未文档化的 reserved 位。
         */
        private const val ROI_CTRL_BASE = 0xF0005442.toInt()
        private const val ROI_SHADOW_TRIGGER_MASK = 1 shl 5

        /** `roi/td_roi_x00..x39` @ 0x2000 步进 4 —— 40 × 32 bit = 1280 列 */
        private const val REG_TD_ROI_X  = 0x2000
        private const val TD_ROI_X_REGS = 40

        /** `roi/td_roi_y00..y22` @ 0x4000 步进 4 —— 22 × 32 bit + 末位 16 bit = 720 行 */
        private const val REG_TD_ROI_Y       = 0x4000
        private const val TD_ROI_Y_REGS      = 23
        private const val TD_ROI_Y_LAST_BITS = 16

        /**
         * `td_roi_y22` 的 effective 字段只占低 16 位，高位不属于任何已文档化字段，
         * 高位保留 OpenEB 兼容参考值，低 16 位用于 720 行的有效掩码。
         */
        private const val TD_ROI_Y_LAST_HIGH = 0x00FF0000

        /** effective 字段低有效：bit=0 放行该列/行，bit=1 屏蔽。 */
        private const val ROI_PASS  = 0

        // ── ERC（Event Rate Controller，PRD R5 / 附录 B）────────────────────
        //
        // ERC 将目标事件率编码为寄存器值；公开核心默认使用不限制事件率的策略。

        /** `erc/reference_period` @ 0x6008 —— [0:9]，单位 µs。 */
        private const val REG_ERC_REFERENCE_PERIOD = 0x6008

        /** `erc/td_target_event_rate` @ 0x600C —— [0:21]，寄存器值 ×5000 = 事件/秒 */
        private const val REG_ERC_TD_TARGET_RATE = 0x600C

        /** `erc/erc_enable` @ 0x6028 —— `erc_en` bit0。 */
        private const val REG_ERC_ENABLE = 0x6028

        /**
         * 只操作 bit0，其余位使用保守参考值。
         */
        private const val ERC_ENABLE_BASE = 0x2
        private const val ERC_ENABLE_MASK = 1

        /** `erc/t_dropping_control` @ 0x6050 —— `t_dropping_en` bit0（时间抽样，无需 LUT）*/
        private const val REG_ERC_T_DROPPING = 0x6050

        /**
         * `erc/h_dropping_control` @ 0x6060 / `erc/v_dropping_control` @ 0x6070 依赖
         * 0x6080+/0x60C0+ 的 hlut/vlut 查找表，而 app 从未写过那些表（附录 B 标注
         * 「未使用」）。**LUT 未配置前不要打开**，丢弃行为未定义。因此
         * [setErcGracefulDropping] 只动 t_dropping，这两个仅提供显式复位用途。
         */
        private const val REG_ERC_H_DROPPING = 0x6060
        private const val REG_ERC_V_DROPPING = 0x6070

        /** `td_target_event_rate` 换算：寄存器值 × 5000 = 事件/秒。 */
        const val ERC_RATE_UNIT_EV_PER_SEC = 5000

        /** [0:21] 共 22 位。 */
        private const val ERC_RATE_REG_MAX = 0x3FFFFF

        /** OpenEB 兼容的参考目标率。 */
        const val ERC_DEFAULT_TARGET_MEV = 50

        /**
         * 无上限：把 `td_target_event_rate` 字段拉满（22 位 × 5000 ≈ 20971 MEv/s），
         * 远高于 IMX636 任何可能的输出速率，等效于 ERC 不再介入。
         *
         * 注意这不是「关掉 ERC」（那要动 `0x6028` bit0）。保留 ERC 使能、只把目标
         * 抬到够不着，是更保守的做法：ERC 的其余逻辑仍在，只是不触发。
         */
        // 取 21000 而非字段精确上限（20971.5 MEv/s）：略微超出让 [ercTargetRegValue]
        // 的钳位把寄存器真正写满 0x3FFFFF，避免差几个 LSB 没拉满。
        const val ERC_TARGET_UNLIMITED_MEV = 21_000

        /**
         * 连接后自动下发的默认目标率 —— **改这一个常量就改变默认行为**。
         *
         * 目前设为无上限。硬件适配器可按设备能力覆盖该策略。
         */
        const val ERC_CONNECT_POLICY_MEV = ERC_TARGET_UNLIMITED_MEV

        /**
         * 目标事件率（MEv/s）→ `td_target_event_rate` 寄存器值。
         *
         * 上限只受字段宽度限制（22 位 ≈ 20970 MEv/s），远高于任何真实场景 ——
         * 真正的天花板是传感器读出与 FIFO，只能上机阶梯实测，不能从寄存器推。
         */
        fun ercTargetRegValue(mevPerSec: Int): Int =
            ((mevPerSec.toLong() * 1_000_000L) / ERC_RATE_UNIT_EV_PER_SEC)
                .coerceIn(1L, ERC_RATE_REG_MAX.toLong()).toInt()

        /** 寄存器值 → MEv/s，用于回显与回读校验。 */
        fun ercRegValueToMev(reg: Int): Int =
            (reg.toLong() * ERC_RATE_UNIT_EV_PER_SEC / 1_000_000L).toInt()

        // ── Bias（模拟前端，位于 ESP 之前）──────────────────────────────────
        //
        // 地址与范围取自 OpenEB：
        //   地址 imx636_registermap.h ／ 范围 imx636_bias_settings.h
        //   编码 imx636_ll_biases.cpp —— `current_value_ | BIAS_CONF`，值钳到 0..255
        //
        // 所有写入都使用 OpenEB 地址、允许范围和 BIAS_CONF 编码。

        /** `imx636_ll_biases.cpp`: `static constexpr uint32_t BIAS_CONF = 0x11A10000;` */
        const val BIAS_CONF = 0x11A10000

        /**
         * 适配器诊断用寄存器清单。是否支持回读由硬件适配器决定。
         */
        val DIAGNOSTIC_REGISTERS: List<Pair<String, Int>> = listOf(
            "erc/reference_period"    to REG_ERC_REFERENCE_PERIOD,
            "erc/td_target_event_rate" to REG_ERC_TD_TARGET_RATE,
            "erc/erc_enable"          to REG_ERC_ENABLE,
            "erc/t_dropping_control"  to REG_ERC_T_DROPPING,
            "erc/h_dropping_control"  to REG_ERC_H_DROPPING,
            "erc/v_dropping_control"  to REG_ERC_V_DROPPING,
            "bias/bias_fo"            to Bias.FO.addr,
            "bias/bias_hpf"           to Bias.HPF.addr,
            "bias/bias_diff_on"       to Bias.DIFF_ON.addr,
            "bias/bias_diff"          to Bias.DIFF.addr,
            "bias/bias_diff_off"      to Bias.DIFF_OFF.addr,
            "bias/bias_refr"          to Bias.REFR.addr,
            "roi_ctrl"                to REG_ROI_CTRL
        )

        /** 把请求的 DAC 值钳进该 bias 的合法区间。 */
        fun clampBiasDac(bias: Bias, dac: Int): Int = dac.coerceIn(bias.minDac, bias.maxDac)

        /** DAC 值 → 寄存器写入值（低 8 位为 DAC，高位为 BIAS_CONF 的使能字段）。 */
        fun biasRegValue(bias: Bias, dac: Int): Int =
            BIAS_CONF or (clampBiasDac(bias, dac) and 0xFF)

        /**
         * 事件率档位 → 各 bias 的 DAC 值。
         *
         * 只动对比度阈值这一对（diff_on / diff_off），方向严格按手册：两者**同时增大**
         * 才是抬高阈值、减少事件。fo/hpf/refr 留在出厂值，因为它们改的是带宽与不应期，
         * 会连带改变时间特性，不适合塞进一个「灵敏度」档位里 —— 需要时用 [setBias] 单调。
         */
        fun contrastPreset(level: String): Map<Bias, Int> {
            val on  = Bias.DIFF_ON.factoryDefault
            val off = Bias.DIFF_OFF.factoryDefault
            return when (level) {
                // 阈值最高 → 事件最少，用于压住带宽
                "low"    -> mapOf(Bias.DIFF_ON to on + 40, Bias.DIFF_OFF to off + 40)
                "high"   -> mapOf(Bias.DIFF_ON to on - 20, Bias.DIFF_OFF to off - 20)
                else     -> mapOf(Bias.DIFF_ON to on,      Bias.DIFF_OFF to off)
            }
        }

        // ── 掩码计算（纯函数，不依赖 Android 类型，便于单测）──────────────

        /**
         * 第 [regIndex] 个列寄存器（`td_roi_x{regIndex}`）的 effective 值。
         * bit b 对应列 `regIndex*32 + b`；列落在 `[left, right)` 内则该位为 0（放行）。
         */
        fun columnMask(regIndex: Int, left: Int, right: Int): Int {
            var v = ROI_PASS
            for (b in 0 until 32) {
                val col = regIndex * 32 + b
                if (col < left || col >= right) v = v or (1 shl b)
            }
            return v
        }

        /**
         * 第 [regIndex] 个行寄存器（`td_roi_y{regIndex}`）的 effective 值（不含高位保留字节）。
         * bit b 对应行 `regIndex*32 + b`；行落在 `[top, bottom)` 内则该位为 0（放行）。
         * 末位寄存器 `td_roi_y22` 的字段宽度只有 16 bit，超出部分保持 0。
         */
        fun rowMask(regIndex: Int, top: Int, bottom: Int): Int {
            val bits = if (regIndex == TD_ROI_Y_REGS - 1) TD_ROI_Y_LAST_BITS else 32
            var v = ROI_PASS
            for (b in 0 until bits) {
                val row = regIndex * 32 + b
                if (row < top || row >= bottom) v = v or (1 shl b)
            }
            return v
        }
    }

    /**
     * 当前生效的硬件 ROI；`null` = 全幅（等同于 init 后的默认状态）。
     *
     * 采用 Android [Rect] 的标准语义：`left`/`top` 闭，`right`/`bottom` 开，
     * 即有效列为 `left until right`、有效行为 `top until bottom`。
     */
    @Volatile
    var activeRoi: Rect? = null
        private set

    /**
     * 下发硬件 ROI。[rect] 传 `null` 恢复全幅。
     *
     * 位图 ROI 的列掩码与行掩码互相独立，硬件取二者交集，因此写一对掩码即得矩形。
     * 共 65 条寄存器写入（40 列 + 23 行 + 2 次 shadow latch），耗时数毫秒级，
     * **必须在 IO 线程调用**。
     *
     * @return 全部写入成功才返回 true
     */
    @Synchronized
    fun setRoi(rect: Rect?): Boolean {
        val r = rect?.let { clampToSensor(it) }
        if (r != null && (r.width() <= 0 || r.height() <= 0)) {
            Log.w(TAG, "setRoi: 矩形无效 $rect（clamp 后 $r），忽略")
            return false
        }

        var ok = true

        // 全幅时传满量程边界，掩码自然全 0 —— 与 init 序列写的字节完全一致
        val left   = r?.left   ?: 0
        val right  = r?.right  ?: CAM_W
        val top    = r?.top    ?: 0
        val bottom = r?.bottom ?: CAM_H

        for (i in 0 until TD_ROI_X_REGS) {
            ok = writeRegister(REG_TD_ROI_X + i * 4, columnMask(i, left, right)) && ok
        }

        for (i in 0 until TD_ROI_Y_REGS) {
            var v = rowMask(i, top, bottom)
            if (i == TD_ROI_Y_REGS - 1) v = v or TD_ROI_Y_LAST_HIGH
            ok = writeRegister(REG_TD_ROI_Y + i * 4, v) && ok
        }

        // shadow latch：bit5 拉高再拉低，给一个上升沿把掩码打进生效寄存器组。
        // 拉低是为了让下一次 setRoi 还能再产生上升沿（否则第二次改 ROI 不会生效）。
        ok = writeRegister(REG_ROI_CTRL, ROI_CTRL_BASE or ROI_SHADOW_TRIGGER_MASK) && ok
        ok = writeRegister(REG_ROI_CTRL, ROI_CTRL_BASE) && ok

        activeRoi = r
        Log.i(TAG, "ROI → ${describe(r)} ok=$ok")
        return ok
    }

    // ── ERC ────────────────────────────────────────────────────────────────

    /** 当前目标事件率（MEv/s）；null = 未改动过，即 init 写死的 50。 */
    @Volatile
    var ercTargetMev: Int? = null
        private set

    /** t_dropping 是否已打开；null = 未改动过，即 init 写的 0（关闭）。 */
    @Volatile
    var ercDroppingEnabled: Boolean? = null
        private set

    /**
     * 设定 ERC 目标事件率。超过该速率时 ERC 介入 —— 介入方式取决于
     * [setErcGracefulDropping]：开着就抽样丢弃，关着就整段节流（当前 82–90ms 空洞的成因）。
     *
     * @param mevPerSec 目标速率，MEv/s。init 的出厂值是 [ERC_DEFAULT_TARGET_MEV]。
     */
    @Synchronized
    fun setErcTargetMev(mevPerSec: Int): Boolean {
        val reg = ercTargetRegValue(mevPerSec)
        val ok = writeRegister(REG_ERC_TD_TARGET_RATE, reg)
        if (ok) ercTargetMev = mevPerSec
        Log.i(TAG, "ERC 目标率 → $mevPerSec MEv/s (0x600C=0x${reg.toString(16)}) ok=$ok")
        return ok
    }

    /**
     * 打开/关闭 ERC 的优雅丢弃。
     *
     * 只操作 `t_dropping`（时间抽样）。`h_dropping`/`v_dropping` 依赖从未被写过的
     * hlut/vlut 查找表，打开它们的行为未定义 —— 这里只在关闭时把它们一并显式写 0，
     * 保证状态确定。
     *
     * 关闭 = 恢复 init 的已验证状态（三个全 0）。
     */
    @Synchronized
    fun setErcGracefulDropping(enabled: Boolean): Boolean {
        val v = if (enabled) 1 else 0
        var ok = writeRegister(REG_ERC_T_DROPPING, v)
        if (!enabled) {
            ok = writeRegister(REG_ERC_H_DROPPING, 0) && ok
            ok = writeRegister(REG_ERC_V_DROPPING, 0) && ok
        }
        if (ok) ercDroppingEnabled = enabled
        Log.i(TAG, "ERC t_dropping → ${if (enabled) "开（抽样丢弃）" else "关（整段节流）"} ok=$ok")
        return ok
    }

    /** 整体使能/关闭 ERC。只翻 bit0，其余位保留 init 写入的值。 */
    @Synchronized
    fun setErcEnabled(enabled: Boolean): Boolean {
        val v = if (enabled) ERC_ENABLE_BASE or ERC_ENABLE_MASK else ERC_ENABLE_BASE
        val ok = writeRegister(REG_ERC_ENABLE, v)
        Log.i(TAG, "ERC enable → $enabled (0x6028=0x${v.toString(16)}) ok=$ok")
        return ok
    }

    // ── Bias ───────────────────────────────────────────────────────────────

    /** 已显式设定的 bias；未出现的键沿用 init 写入的出厂值。 */
    private val biasValues = java.util.EnumMap<Bias, Int>(Bias::class.java)

    /** 当前生效的 bias 快照（含未改动的出厂值），用于回显与元数据。 */
    @Synchronized
    fun biasSnapshot(): Map<Bias, Int> =
        Bias.values().associateWith { biasValues[it] ?: it.factoryDefault }

    /**
     * 设定单个 bias 的 DAC 值，自动钳进 OpenEB 允许区间。
     *
     * 方向提醒（见 [Bias.raisesRateWhenIncreased]）：增大 DIFF_ON / DIFF_OFF / HPF 会
     * **减少**事件；增大 FO / REFR 会**增加**事件。
     */
    @Synchronized
    fun setBias(bias: Bias, dac: Int): Boolean {
        val clamped = clampBiasDac(bias, dac)
        val reg = biasRegValue(bias, clamped)
        val ok = writeRegister(bias.addr, reg)
        if (ok) biasValues[bias] = clamped
        if (clamped != dac) {
            Log.w(TAG, "${bias.name}: $dac 超出允许区间 [${bias.minDac}, ${bias.maxDac}]，钳为 $clamped")
        }
        Log.i(TAG, "${bias.name} → $clamped (0x${bias.addr.toString(16)}=0x${reg.toString(16)}) ok=$ok")
        return ok
    }

    /** 按档位下发对比度阈值（只动 DIFF_ON / DIFF_OFF，见 [contrastPreset]）。 */
    @Synchronized
    fun applyContrastPreset(level: String): Boolean {
        var ok = true
        for ((bias, dac) in contrastPreset(level)) ok = setBias(bias, dac) && ok
        Log.i(TAG, "对比度档位 → $level ok=$ok")
        return ok
    }

    /**
     * 相机重新初始化之后重新下发片上配置。
     *
     * 由 `UsbReader.onCameraInitialized` 触发，运行在调用 `initialize()` 的线程上：
     * 首次连接是 IO 线程，断流自愈时是 USB 读线程。
     *
     * **顺序按信号链**：bias（模拟前端）→ ROI → ERC（ESP 末端）。PRD T7 要求 ESP 管线
     * 顺序 ROI→AFK→Trail→ERC，这里遵守其中已实现的部分。
     *
     * 每一项都只在被显式改动过时才重发；未改动的沿用 init 的出厂状态，避免把
     * 「没配置」和「配置成出厂值」混为一谈。
     */
    fun reapply() {
        val r = activeRoi
        val biases = synchronized(this) { biasValues.toMap() }
        val dropping = ercDroppingEnabled

        Log.i(TAG, "相机重新初始化，重新下发片上配置")
        for ((bias, dac) in biases) setBias(bias, dac)
        if (r != null) setRoi(r)
        // ERC 目标率总是下发：init 写死的 50 MEv/s 是黑屏成因，不能沿用。
        // 用户显式选过就用他选的，否则用 [ERC_CONNECT_POLICY_MEV]。
        setErcTargetMev(ercTargetMev ?: ERC_CONNECT_POLICY_MEV)
        if (dropping != null) setErcGracefulDropping(dropping)
    }

    /** 面积占全幅的百分比 —— 用来对照 K1（1/4 面积应带来 ≥70% 吞吐下降）。 */
    fun areaPercent(r: Rect?): Int =
        if (r == null) 100
        else (r.width().toLong() * r.height() * 100 / (CAM_W.toLong() * CAM_H)).toInt()

    private fun clampToSensor(r: Rect) = Rect(
        r.left.coerceIn(0, CAM_W),
        r.top.coerceIn(0, CAM_H),
        r.right.coerceIn(0, CAM_W),
        r.bottom.coerceIn(0, CAM_H)
    )

    private fun describe(r: Rect?) =
        if (r == null) "全幅 ${CAM_W}×${CAM_H}"
        else "${r.width()}×${r.height()} @(${r.left},${r.top}) = ${areaPercent(r)}% 全幅"
}
