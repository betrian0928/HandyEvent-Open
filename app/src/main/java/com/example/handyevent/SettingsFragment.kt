package com.example.handyevent

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageButton
import android.widget.RadioGroup
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.slider.Slider
import androidx.fragment.app.Fragment

class SettingsFragment : Fragment() {

    private val mainActivity get() = requireActivity() as MainActivity

    /** bias 枚举 → 该行的滑条与数值标签，供预设切换后回显。 */
    private val biasRows = LinkedHashMap<SensorConfigController.Bias, Pair<Slider, TextView>>()

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, state: Bundle?): View =
        inflater.inflate(R.layout.fragment_settings, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        // Toolbar back navigation
        view.findViewById<MaterialToolbar>(R.id.toolbarSettings)?.setNavigationOnClickListener {
            mainActivity.closeOverlay()
        }

        val btnLow    = view.findViewById<MaterialButton>(R.id.btnBiasLow)
        val btnMedium = view.findViewById<MaterialButton>(R.id.btnBiasMedium)
        val btnHigh   = view.findViewById<MaterialButton>(R.id.btnBiasHigh)
        val biasGroup = view.findViewById<MaterialButtonToggleGroup>(R.id.biasToggleGroup)
        val tvUsbInfo = view.findViewById<TextView>(R.id.tvUsbInfo)
        val btnCopyCompatibility =
            view.findViewById<MaterialButton>(R.id.btnCopyCompatibilityReport)
        val rg        = view.findViewById<RadioGroup>(R.id.rgDefaultDuration)

        // Reflect current bias selection via toggle group
        val currentId = when (mainActivity.currentBiasPreset) {
            "low"  -> R.id.btnBiasLow
            "high" -> R.id.btnBiasHigh
            else   -> R.id.btnBiasMedium
        }
        biasGroup.check(currentId)

        biasGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val preset = when (checkedId) {
                R.id.btnBiasLow  -> "low"
                R.id.btnBiasHigh -> "high"
                else             -> "medium"
            }
            mainActivity.applyBiasPreset(preset) { refreshBiasSliders() }
        }

        // ── bias 逐参数微调（PRD R7a）──────────────────────────────────
        // 三档预设只动 diff_on/diff_off 这一对。而 bias 对比度阈值是目前仅剩的
        // 三个降事件率手段之一（另两个是 ERC 目标率与 ROI），锁在预设后面等于
        // 少了一个可用旋钮 —— 这里把六个参数都放开。
        buildBiasSliders(view)

        // ── 采集配置存取（PRD R7b）────────────────────────────────────
        wireCaptureConfig(view)

        // ── 片上硬件 ROI（PRD R1）────────────────────────────────────────
        // 预设按等比居中缩放：1/4 面积 = 640×360 @(320,180)，正好是 K1 的测量条件
        // （对照全幅时的 USB 吞吐，目标下降 ≥70%）。
        fun centeredRoi(areaFraction: Double): android.graphics.Rect {
            val s = Math.sqrt(areaFraction)
            val w = (SensorConfigController.CAM_W * s).toInt()
            val h = (SensorConfigController.CAM_H * s).toInt()
            val l = (SensorConfigController.CAM_W - w) / 2
            val t = (SensorConfigController.CAM_H - h) / 2
            return android.graphics.Rect(l, t, l + w, t + h)
        }

        fun roiHint(r: android.graphics.Rect?): String =
            if (r == null)
                "全幅 ${SensorConfigController.CAM_W}×${SensorConfigController.CAM_H} —— 框外事件在传感器片上就不产生，与软件裁剪不同"
            else
                "${r.width()}×${r.height()} @(${r.left},${r.top}) ≈ " +
                "${r.width() * r.height() * 100 / (SensorConfigController.CAM_W * SensorConfigController.CAM_H)}% 全幅"

        val roiGroup = view.findViewById<MaterialButtonToggleGroup>(R.id.roiToggleGroup)
        val tvRoi    = view.findViewById<TextView>(R.id.tvRoiStatus)

        roiGroup.check(when (mainActivity.currentRoi) {
            null              -> R.id.btnRoiFull
            centeredRoi(0.5)  -> R.id.btnRoiHalf
            centeredRoi(0.25) -> R.id.btnRoiQuarter
            else              -> R.id.btnRoiFull
        })
        tvRoi.text = roiHint(mainActivity.currentRoi)

        roiGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val rect = when (checkedId) {
                R.id.btnRoiHalf    -> centeredRoi(0.5)
                R.id.btnRoiQuarter -> centeredRoi(0.25)
                else               -> null
            }
            mainActivity.applyRoi(rect)
            tvRoi.text = roiHint(rect)
        }

        // ── 事件率控制 ERC ────────────────────────────────────────────────
        val ercGroup    = view.findViewById<MaterialButtonToggleGroup>(R.id.ercTargetToggleGroup)
        val ercDropping = view.findViewById<MaterialSwitch>(R.id.switchErcDropping)
        val tvErc       = view.findViewById<TextView>(R.id.tvErcStatus)
        val btnDumpRegs = view.findViewById<MaterialButton>(R.id.btnDumpRegisters)

        val unlimited = SensorConfigController.ERC_TARGET_UNLIMITED_MEV

        fun ercHint(mev: Int, dropping: Boolean): String = when {
            mev >= unlimited ->
                "无上限：目标已拉满寄存器字段（约 20971 MEv/s），ERC 实际不再介入。\n" +
                "现在硬件会跑到它自己的真实天花板 —— 若仍出现「RAW 源端丢事件」，" +
                "那才是货真价实的 FIFO / 读出极限，记下当时预览里的 MEv/s 就是硬件上限。"
            mev > SensorConfigController.ERC_DEFAULT_TARGET_MEV ->
                "目标 $mev MEv/s，超标时" +
                (if (dropping) "按时间抽样丢弃（画面变稀，但不再整段黑）"
                 else "整段停流约 84 ms（回放会黑屏）") +
                "\n高于出厂 50。每档录一条看「RAW 源端丢事件」是否消失。"
            else ->
                "目标 $mev MEv/s（出厂值），超标时" +
                (if (dropping) "按时间抽样丢弃" else "整段停流约 84 ms（回放会黑屏）") +
                "\n实测全画幅快速运动的活跃期约 61 MEv/s，会超过这个目标。"
        }

        fun ercIdFor(mev: Int) = when {
            mev >= unlimited -> R.id.btnErcMax
            mev == 70        -> R.id.btnErc70
            mev == 90        -> R.id.btnErc90
            mev == 110       -> R.id.btnErc110
            else             -> R.id.btnErc50
        }

        ercGroup.check(ercIdFor(mainActivity.currentErcTargetMev))
        ercDropping.isChecked = mainActivity.currentErcDropping
        tvErc.text = ercHint(mainActivity.currentErcTargetMev, mainActivity.currentErcDropping)

        ercGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val mev = when (checkedId) {
                R.id.btnErc70  -> 70
                R.id.btnErc90  -> 90
                R.id.btnErc110 -> 110
                R.id.btnErcMax -> unlimited
                else           -> SensorConfigController.ERC_DEFAULT_TARGET_MEV
            }
            mainActivity.applyErcTarget(mev)
            tvErc.text = ercHint(mev, ercDropping.isChecked)
        }

        ercDropping.setOnCheckedChangeListener { _, checked ->
            mainActivity.applyErcDropping(checked)
            tvErc.text = ercHint(mainActivity.currentErcTargetMev, checked)
        }

        btnDumpRegs.setOnClickListener { mainActivity.dumpEspRegisters() }

        val bypassDecode = view.findViewById<MaterialSwitch>(R.id.switchBypassDecode)
        bypassDecode.isChecked = mainActivity.bypassPreviewDecodeWhileRecording
        bypassDecode.setOnCheckedChangeListener { _, checked ->
            mainActivity.bypassPreviewDecodeWhileRecording = checked
        }

        // Default duration
        val checkedId = when (mainActivity.defaultRecordingDurationMs) {
            1_000L  -> R.id.rb1s
            5_000L  -> R.id.rb5s
            30_000L -> R.id.rb30s
            0L      -> R.id.rbInf
            else    -> R.id.rb10s
        }
        rg.check(checkedId)
        rg.setOnCheckedChangeListener { _, id ->
            mainActivity.defaultRecordingDurationMs = when (id) {
                R.id.rb1s  ->  1_000L
                R.id.rb5s  ->  5_000L
                R.id.rb10s -> 10_000L
                R.id.rb30s -> 30_000L
                R.id.rbInf -> 0L
                else       -> 10_000L
            }
        }

        // Connection
        val btnScan    = view.findViewById<Button>(R.id.btnSettingsScan)
        val btnConn    = view.findViewById<Button>(R.id.btnSettingsConnect)
        val tvConnStat = view.findViewById<TextView>(R.id.tvSettingsConnStatus)

        // 关键：onConnStatus / onConnectEnabled 是 MainActivity 上的共享回调插槽，
        // PreviewFragment 也在用它更新主页连接状态。Settings 临时接管，
        // 销毁时必须**还原**前任的回调，不能直接 = null（否则主页永远不更新连接状态了）
        savedOnConnStatus     = mainActivity.onConnStatus
        savedOnConnectEnabled = mainActivity.onConnectEnabled
        mainActivity.onConnStatus     = { msg ->
            tvConnStat.text = msg
            tvUsbInfo.text = mainActivity.lastUsbProbeInfo.ifEmpty { "未连接" }
            btnCopyCompatibility.isEnabled = mainActivity.lastUsbProbeInfo.isNotEmpty()
        }
        mainActivity.onConnectEnabled = { en -> btnConn.isEnabled = en }
        tvConnStat.text     = mainActivity.lastConnStatus
        btnConn.isEnabled   = mainActivity.connectEnabled
        btnConn.text        = if (mainActivity.isConnected) "断开" else "连接"

        btnScan.setOnClickListener { mainActivity.scanDevices() }
        btnConn.setOnClickListener {
            if (mainActivity.isConnected) { mainActivity.disconnectReader(); btnConn.text = "连接" }
            else mainActivity.connectReader()
        }

        view.findViewById<MaterialButton>(R.id.btnOpenCalibration).setOnClickListener {
            mainActivity.showCalibration()
        }
        view.findViewById<MaterialButton>(R.id.btnOpenEventIntrinsic).setOnClickListener {
            mainActivity.showEventIntrinsic()
        }
        view.findViewById<MaterialButton>(R.id.btnOpenRgbIntrinsic).setOnClickListener {
            mainActivity.showRgbIntrinsic()
        }
        view.findViewById<MaterialButton>(R.id.btnOpenStereoCalibration).setOnClickListener {
            mainActivity.showEventRgbStereo()
        }
        view.findViewById<MaterialButton>(R.id.btnOpenAlignedPreview).setOnClickListener {
            mainActivity.showAlignedPreview()
        }
        view.findViewById<MaterialButton>(R.id.btnOpenVfiPreview).setOnClickListener {
            mainActivity.showVfiPreview()
        }
        view.findViewById<MaterialButton>(R.id.btnOpenVfiBulletTime).setOnClickListener {
            mainActivity.showVfiBulletTime()
        }

        // Hot pixel detection
        val btnDetect  = view.findViewById<Button>(R.id.btnDetectHotPixels)
        val tvStatus   = view.findViewById<TextView>(R.id.tvHotPixelStatus)
        val swFilter   = view.findViewById<MaterialSwitch>(R.id.switchHotPixelFilter)
        val btnClear   = view.findViewById<Button>(R.id.btnClearHotPixels)
        val handler    = Handler(Looper.getMainLooper())
        val detector   = HotPixelDetector(requireContext())

        // Restore saved mask state
        if (detector.hasSavedMask()) {
            val saved = detector.loadMask()
            if (saved != null) {
                mainActivity.renderer?.hotPixelMask = saved
                val count = saved.count { it }
                tvStatus.text = "已加载：$count 个热像素"
                swFilter.isEnabled = true
                swFilter.isChecked = true
                btnClear.visibility = View.VISIBLE
            }
        }

        btnDetect.setOnClickListener {
            if (!mainActivity.isConnected) {
                tvStatus.text = "请先连接相机"
                return@setOnClickListener
            }
            btnDetect.isEnabled = false
            tvStatus.text = "检测中..."
            var remaining = 5
            mainActivity.renderer?.hotPixelDetector = detector
            detector.start()

            val tick = object : Runnable {
                override fun run() {
                    remaining--
                    if (remaining > 0) {
                        tvStatus.text = "检测中... $remaining s"
                        handler.postDelayed(this, 1000)
                    } else {
                        mainActivity.renderer?.hotPixelDetector = null
                        val (mask, count) = detector.finish()
                        detector.saveMask(mask)
                        mainActivity.renderer?.hotPixelMask = mask
                        tvStatus.text = "检测到 $count 个热像素"
                        swFilter.isEnabled = true
                        swFilter.isChecked = true
                        btnClear.visibility = View.VISIBLE
                        btnDetect.isEnabled = true
                    }
                }
            }
            handler.postDelayed(tick, 1000)
        }

        swFilter.setOnCheckedChangeListener { _, checked ->
            mainActivity.renderer?.hotPixelMask = if (checked) detector.loadMask() else null
        }

        btnClear.setOnClickListener {
            detector.clearSavedMask()
            mainActivity.renderer?.hotPixelMask = null
            swFilter.isChecked = false
            swFilter.isEnabled = false
            btnClear.visibility = View.GONE
            tvStatus.text = "—"
        }

        // Display mode
        val rgMode        = view.findViewById<RadioGroup>(R.id.rgDisplayMode)
        val layoutAccum   = view.findViewById<android.view.ViewGroup>(R.id.layoutAccumulation)
        val tvAccum       = view.findViewById<TextView>(R.id.tvAccum)
        val seekAccum     = view.findViewById<SeekBar>(R.id.seekAccum)
        fun refreshModeUI(mode: EventRenderer.DisplayMode) {
            layoutAccum.visibility = if (mode == EventRenderer.DisplayMode.ACCUMULATION)
                View.VISIBLE else View.GONE
        }

        // Restore current mode
        val currentMode = mainActivity.renderer?.displayMode ?: EventRenderer.DisplayMode.ACCUMULATION
        if (currentMode == EventRenderer.DisplayMode.TIME_SURFACE)
            rgMode.check(R.id.rbTimeSurface)
        refreshModeUI(currentMode)

        rgMode.setOnCheckedChangeListener { _, id ->
            val mode = if (id == R.id.rbAccumulation)
                EventRenderer.DisplayMode.ACCUMULATION
            else
                EventRenderer.DisplayMode.TIME_SURFACE
            mainActivity.renderer?.displayMode = mode
            mainActivity.settings.setDisplayMode(mode.name)   // 持久化
            refreshModeUI(mode)
        }

        // Accumulation window slider: range 1-100ms, default 10ms
        val currentAccum = mainActivity.renderer?.accumulationMs ?: mainActivity.settings.accumulationMs
        seekAccum.progress = (currentAccum - 1).coerceIn(0, 99)
        tvAccum.text = "窗口=${currentAccum}ms"
        seekAccum.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, progress: Int, fromUser: Boolean) {
                val ms = progress + 1   // 1-100ms
                tvAccum.text = "窗口=${ms}ms"
                mainActivity.renderer?.accumulationMs = ms
                if (fromUser) mainActivity.settings.setAccumulationMs(ms)  // 持久化
            }
            override fun onStartTrackingTouch(sb: SeekBar) {}
            override fun onStopTrackingTouch(sb: SeekBar) {}
        })

        // τ slider
        val tvTau  = view.findViewById<TextView>(R.id.tvTau)
        val seekTau = view.findViewById<SeekBar>(R.id.seekTau)
        val currentTau = mainActivity.currentTauMs
        seekTau.progress = (currentTau - 10).toInt().coerceIn(0, 190)
        tvTau.text = "τ = ${currentTau.toInt()}ms"
        seekTau.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, progress: Int, fromUser: Boolean) {
                val ms = (progress + 10).toFloat()
                tvTau.text = "τ = ${ms.toInt()}ms"
                mainActivity.currentTauMs = ms   // setter 内部已经写盘
                mainActivity.renderer?.setTau(ms)
            }
            override fun onStartTrackingTouch(sb: SeekBar) {}
            override fun onStopTrackingTouch(sb: SeekBar) {}
        })

        // WiFi file server
        val btnWifi   = view.findViewById<Button>(R.id.btnWifiServer)
        val tvWifi    = view.findViewById<TextView>(R.id.tvWifiUrl)
        val btnCopy   = view.findViewById<ImageButton>(R.id.btnCopyWifiUrl)
        val server    = mainActivity.wifiServer

        fun refreshWifiUi() {
            if (server.isRunning) {
                tvWifi.text   = server.localUrl
                btnWifi.text  = "停止 WiFi 传输"
                btnCopy.isEnabled = true
                btnCopy.alpha = 1f
            } else {
                tvWifi.text  = "— 未启动"
                btnWifi.text = "开启 WiFi 传输"
                btnCopy.isEnabled = false
                btnCopy.alpha = 0.4f
            }
        }
        refreshWifiUi()

        btnWifi.setOnClickListener {
            if (server.isRunning) server.stop()
            else if (!server.start()) tvWifi.text = "启动失败（端口被占用？）"
            refreshWifiUi()
        }

        btnCopy.setOnClickListener {
            val cm = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("wifi_url", tvWifi.text))
            Toast.makeText(requireContext(), "已复制", Toast.LENGTH_SHORT).show()
        }

        // Time sync
        val btnTap    = view.findViewById<Button>(R.id.btnTapSync)
        val btnFlash  = view.findViewById<Button>(R.id.btnFlashSync)
        val tvSync    = view.findViewById<TextView>(R.id.tvSyncStatus)
        val sync      = mainActivity.syncManager

        // Restore last result
        sync.lastResult?.let { r ->
            tvSync.text = "已同步 · ${r.method}  偏移 ${r.clockOffsetUs} µs  精度 ~${r.precisionMs}ms"
            tvSync.setTextColor(requireContext().getColor(R.color.status_live))
        }

        sync.onStateChanged = { state ->
            val busy = state != SyncManager.State.IDLE
            btnTap.isEnabled   = !busy
            btnFlash.isEnabled = !busy
            tvSync.text = when (state) {
                SyncManager.State.TAP_LISTENING  -> "等待敲击 · 请用力敲击桌面"
                SyncManager.State.FLASH_PENDING  -> "正在闪光同步…"
                SyncManager.State.IDLE           -> tvSync.text
            }
            if (busy) tvSync.setTextColor(requireContext().getColor(R.color.status_ready))
        }
        sync.onResult = { r ->
            tvSync.text = "已同步 · ${r.method}  偏移 ${r.clockOffsetUs} µs  精度 ~${r.precisionMs}ms"
            tvSync.setTextColor(requireContext().getColor(R.color.status_live))
            btnTap.isEnabled   = true
            btnFlash.isEnabled = true
        }
        sync.onError = { msg ->
            tvSync.text = "同步失败 · $msg"
            tvSync.setTextColor(requireContext().getColor(R.color.status_error))
            btnTap.isEnabled   = true
            btnFlash.isEnabled = true
        }

        btnTap.setOnClickListener   { sync.startTapSync() }
        btnFlash.setOnClickListener {
            if (!mainActivity.isConnected) {
                tvSync.text = "无法同步 · 请先连接相机，闪光同步需要事件流"
                tvSync.setTextColor(requireContext().getColor(R.color.status_error))
            } else {
                sync.startFlashSync()
            }
        }

        // USB info
        tvUsbInfo.text = mainActivity.lastUsbProbeInfo.ifEmpty { "未连接" }
        btnCopyCompatibility.isEnabled = mainActivity.lastUsbProbeInfo.isNotEmpty()
        btnCopyCompatibility.setOnClickListener {
            val report = mainActivity.lastUsbProbeInfo
            if (report.isEmpty()) {
                Toast.makeText(requireContext(), "请先连接或扫描 USB 设备", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val clipboard = requireContext()
                .getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText(
                "HandyEvent device compatibility report", report
            ))
            Toast.makeText(requireContext(), "兼容报告已复制（不含序列号）", Toast.LENGTH_SHORT).show()
        }
    }

    private var savedOnConnStatus: ((String) -> Unit)? = null
    private var savedOnConnectEnabled: ((Boolean) -> Unit)? = null

    override fun onDestroyView() {
        super.onDestroyView()
        // 还原前任回调（通常是 PreviewFragment 在 onViewCreated 里注册的）
        // 不能 = null —— 否则主页连接状态永远停在上次值
        mainActivity.onConnStatus     = savedOnConnStatus
        mainActivity.onConnectEnabled = savedOnConnectEnabled
        // 关键：在 Settings 打开期间，状态机可能已经稳定在 STREAMING，再也不会 emit
        // 还原后的 Preview lambda 不会自动被触发一次 → Preview 的 textview 仍是过时值
        // 这里手动 invoke 一次，给 Preview 补刷的机会
        savedOnConnStatus?.invoke(mainActivity.lastConnStatus)
        savedOnConnectEnabled?.invoke(mainActivity.connectEnabled)
    }

    // ── bias 逐参数微调 ───────────────────────────────────────────────

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    /**
     * 依 [SensorConfigController.Bias] 枚举生成六行滑条。
     *
     * 刻意不写死在 XML 里：每个参数的允许区间是「出厂值 + OpenEB 偏移」算出来的，
     * 各不相同。写进布局就成了第二个真相来源，改枚举时必然漂移，而漂移的表现是
     * 滑条悄悄把值钳掉、用户看不出为什么拖不动。
     */
    private fun buildBiasSliders(root: View) {
        val container = root.findViewById<LinearLayout>(R.id.biasAdvancedContainer)
        val hint      = root.findViewById<TextView>(R.id.tvBiasAdvancedHint)
        val btnReset  = root.findViewById<MaterialButton>(R.id.btnBiasReset)
        val switch    = root.findViewById<MaterialSwitch>(R.id.switchBiasAdvanced)

        val snapshot = mainActivity.biasSnapshot()

        for (bias in SensorConfigController.Bias.values()) {
            val row = LinearLayout(requireContext()).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
            }

            // 方向语义直接标在名字上：增大 REFR 是*缩短*不应期从而提高事件率，
            // 反直觉到不标就一定有人调反。
            val arrow = if (bias.raisesRateWhenIncreased) "↑" else "↓"
            row.addView(TextView(requireContext()).apply {
                text = "${bias.name}$arrow"
                textSize = 11f
                typeface = android.graphics.Typeface.MONOSPACE
                setTextColor(requireContext().getColor(R.color.text_secondary))
                layoutParams = LinearLayout.LayoutParams(dp(78), ViewGroup.LayoutParams.WRAP_CONTENT)
            })

            val slider = Slider(requireContext()).apply {
                valueFrom = bias.minDac.toFloat()
                valueTo   = bias.maxDac.toFloat()
                stepSize  = 1f
                value = (snapshot[bias] ?: bias.factoryDefault)
                    .coerceIn(bias.minDac, bias.maxDac).toFloat()
                layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val tvValue = TextView(requireContext()).apply {
                textSize = 11f
                typeface = android.graphics.Typeface.MONOSPACE
                gravity = android.view.Gravity.END
                layoutParams = LinearLayout.LayoutParams(dp(38), ViewGroup.LayoutParams.WRAP_CONTENT)
            }

            // 拖动时只更新数字，抬手才下发 —— 每次写入都是一次 USB 往返，
            // 按住不放会把命令通道打满。
            slider.addOnChangeListener { _, v, _ -> paintBiasValue(bias, v.toInt(), tvValue) }
            slider.addOnSliderTouchListener(object : Slider.OnSliderTouchListener {
                override fun onStartTrackingTouch(s: Slider) = Unit
                override fun onStopTrackingTouch(s: Slider) {
                    mainActivity.applyBias(bias, s.value.toInt()) { refreshBiasSliders() }
                }
            })

            row.addView(slider)
            row.addView(tvValue)
            container.addView(row)

            biasRows[bias] = slider to tvValue
            paintBiasValue(bias, slider.value.toInt(), tvValue)
        }

        // 默认收起：六个滑条对常用路径是噪音，预设按钮才是主路
        fun setExpanded(on: Boolean) {
            val vis = if (on) View.VISIBLE else View.GONE
            container.visibility = vis
            hint.visibility = vis
            btnReset.visibility = vis
            if (on) refreshBiasSliders()
        }
        switch.setOnCheckedChangeListener { _, on -> setExpanded(on) }
        setExpanded(switch.isChecked)

        btnReset.setOnClickListener {
            mainActivity.resetBiasToFactory { refreshBiasSliders() }
        }
    }

    /** 数值偏离出厂值时染色 —— 「我到底改过什么」不该靠记忆。 */
    private fun paintBiasValue(bias: SensorConfigController.Bias, dac: Int, tv: TextView) {
        tv.text = dac.toString()
        tv.setTextColor(requireContext().getColor(
            if (dac == bias.factoryDefault) R.color.text_primary else R.color.status_ready))
    }

    /** 从控制器快照回显 —— 预设切换、单参数下发、恢复出厂后都要调。 */
    private fun refreshBiasSliders() {
        if (biasRows.isEmpty()) return
        val snapshot = mainActivity.biasSnapshot()
        for ((bias, pair) in biasRows) {
            val (slider, tv) = pair
            val dac = (snapshot[bias] ?: bias.factoryDefault)
                .coerceIn(bias.minDac, bias.maxDac)
            if (slider.value.toInt() != dac) slider.value = dac.toFloat()
            paintBiasValue(bias, dac, tv)
        }
    }

    // ── 采集配置存取（PRD R7b）────────────────────────────────────────

    /**
     * 导出/导入走剪贴板而不是文件选择器。
     *
     * 理由是使用场景：配置要在设备之间、和实验记录之间流转，而剪贴板是唯一
     * 到处都通的通道 —— 贴进笔记、贴进聊天、从 meta.json 里复制一段贴回来，
     * 都不需要额外权限或 SAF 交互。
     */
    private fun wireCaptureConfig(root: View) {
        val tvSummary = root.findViewById<TextView>(R.id.tvCaptureConfigSummary)
        val btnExport = root.findViewById<MaterialButton>(R.id.btnConfigExport)
        val btnImport = root.findViewById<MaterialButton>(R.id.btnConfigImport)

        fun refresh() { tvSummary.text = mainActivity.currentCaptureConfig().summary() }
        refresh()

        btnExport.setOnClickListener {
            val json = mainActivity.currentCaptureConfig().toJson()
            val cm = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("HandyEvent capture config", json))
            Toast.makeText(requireContext(), "配置已复制到剪贴板", Toast.LENGTH_SHORT).show()
        }

        btnImport.setOnClickListener {
            val cm = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val text = cm.primaryClip?.takeIf { it.itemCount > 0 }
                ?.getItemAt(0)?.coerceToText(requireContext())?.toString()
            if (text.isNullOrBlank()) {
                Toast.makeText(requireContext(), "剪贴板是空的", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val cfg = CaptureConfig.parse(text)
            if (cfg.isEmpty) {
                // 区分"粘错了"和"配置就是全默认"——后者不该报错，前者必须报
                Toast.makeText(requireContext(),
                    "剪贴板里没有可识别的配置字段", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            mainActivity.applyCaptureConfig(cfg) {
                refresh()
                refreshBiasSliders()
                Toast.makeText(requireContext(), "已应用：${cfg.summary()}", Toast.LENGTH_LONG).show()
            }
        }
    }
}
