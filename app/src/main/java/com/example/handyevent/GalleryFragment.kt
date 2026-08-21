package com.example.handyevent

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView
import android.view.HapticFeedbackConstants
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.card.MaterialCardView
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Locale

class GalleryFragment : Fragment() {

    private lateinit var recyclerView: RecyclerView
    private lateinit var tvEmpty: View
    private lateinit var actionBar: MaterialToolbar
    private lateinit var normalBar: MaterialToolbar
    private lateinit var tvSelectedCount: TextView
    private lateinit var tvSummary: TextView

    // Bind selection to stable file paths, never list positions. A refresh can reorder rows.
    private val selected = mutableSetOf<String>()
    private var selectionMode = false
    private var files = emptyList<File>()
    private lateinit var adapter: RecordingAdapter
    private lateinit var btnSelectAll: ImageButton
    private lateinit var btnDeleteSelected: ImageButton
    private lateinit var btnExportSelected: ImageButton

    private val mainActivity get() = requireActivity() as MainActivity

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, state: Bundle?): View =
        inflater.inflate(R.layout.fragment_gallery, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        recyclerView    = view.findViewById(R.id.rvRecordings)
        tvEmpty         = view.findViewById(R.id.tvGalleryEmpty)
        actionBar       = view.findViewById(R.id.actionBar)
        normalBar       = view.findViewById(R.id.normalBar)
        tvSelectedCount = view.findViewById(R.id.tvSelectedCount)
        tvSummary       = view.findViewById(R.id.tvGallerySummary)

        normalBar.setNavigationOnClickListener { mainActivity.closeOverlay() }
        actionBar.setNavigationOnClickListener { exitSelectionMode() }

        adapter = RecordingAdapter()
        recyclerView.layoutManager = LinearLayoutManager(requireContext())
        recyclerView.adapter = adapter
        // No divider — items are cards with their own spacing

        btnSelectAll = view.findViewById(R.id.btnSelectAll)
        btnDeleteSelected = view.findViewById(R.id.btnDeleteSelected)
        btnExportSelected = view.findViewById(R.id.btnExportSelected)
        btnSelectAll.setOnClickListener {
            if (selected.size == files.size) selected.clear()
            else files.forEach { selected.add(it.absolutePath) }
            updateActionBar()
            adapter.notifyDataSetChanged()
        }
        btnDeleteSelected.setOnClickListener {
            confirmDeleteSelected()
        }
        btnExportSelected.setOnClickListener {
            exportSelected()
        }
        view.findViewById<View>(R.id.btnEmptyBackToPreview).setOnClickListener {
            mainActivity.closeOverlay()
        }

        mainActivity.onRecordingFinalized = { refresh() }
    }

    override fun onResume() { super.onResume(); refresh() }

    override fun onDestroyView() {
        super.onDestroyView()
        mainActivity.onRecordingFinalized = null
    }

    // ── Refresh ────────────────────────────────────────────────────────────
    private fun refresh() {
        files = mainActivity.recordingManager.listRecordings()
        selected.retainAll(files.mapTo(mutableSetOf()) { it.absolutePath })
        val empty = files.isEmpty()
        val totalBytes = files.sumOf { dir ->
            dir.listFiles()?.sumOf { child -> if (child.isFile) child.length() else 0L } ?: 0L
        }
        val freeBytes = mainActivity.recordingManager.recordingsDir.usableSpace
        tvSummary.text = "${files.size} 组 · 已用 ${formatBytes(totalBytes)} · 可用 ${formatBytes(freeBytes)}"
        tvEmpty.visibility      = if (empty) View.VISIBLE else View.GONE
        recyclerView.visibility = if (empty) View.GONE else View.VISIBLE
        adapter.notifyDataSetChanged()
        if (selectionMode && (empty || selected.isEmpty())) exitSelectionMode()
        else if (selectionMode) updateActionBar()
    }

    // ── RecyclerView Adapter ───────────────────────────────────────────────
    private inner class RecordingAdapter : RecyclerView.Adapter<RecordingAdapter.VH>() {

        inner class VH(itemView: View) : RecyclerView.ViewHolder(itemView) {
            val tvTitle: TextView = itemView.findViewById(R.id.tvItemTitle)
            val tvMeta: TextView  = itemView.findViewById(R.id.tvItemMeta)
            val tvBadgeKind: TextView = itemView.findViewById(R.id.tvBadgeKind)
            val tvBadgeRgb: TextView  = itemView.findViewById(R.id.tvBadgeRgb)
            val tvBadgeImu: TextView  = itemView.findViewById(R.id.tvBadgeImu)
            val tvBadgeIntegrity: TextView = itemView.findViewById(R.id.tvBadgeIntegrity)
            val ivCheck: ImageView = itemView.findViewById(R.id.ivSelected)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_recording, parent, false)
            return VH(v)
        }

        override fun getItemCount() = files.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val f       = files[position]
            val mgr     = mainActivity.recordingManager
            val slowmo  = mgr.isSlowmoSession(f)
            val meta    = mgr.readMeta(f)
            val dur     = meta?.get("duration_ms")?.toLongOrNull()?.let { ms ->
                "%d:%02d".format(ms / 60_000, (ms / 1000) % 60)
            } ?: "--:--"
            val hasImu = (meta?.get("imu_records")?.toLongOrNull() ?: 0L) > 0L
            val hasRgb = mgr.hasRgb(f)
            val rawIntegrity = meta?.get("raw_integrity")
            val sessionBytes = f.listFiles()?.sumOf { if (it.isFile) it.length() else 0L } ?: 0L

            holder.tvTitle.text = displaySessionName(f, meta)
            holder.tvMeta.text =
                if (slowmo) {
                    val inter = meta?.get("intermediates_per_pair") ?: "?"
                    "${formatBytes(sessionBytes)}  ·  $dur  ·  插帧 ${inter}x"
                } else "${formatBytes(sessionBytes)}  ·  $dur"
            holder.tvMeta.setTextColor(requireContext().getColor(R.color.text_secondary))

            holder.tvBadgeKind.text = if (slowmo) "SLOWMO" else "EVENT"
            holder.tvBadgeKind.setTextColor(requireContext().getColor(
                if (slowmo) R.color.brand_amber else R.color.brand_cyan
            ))
            holder.tvBadgeRgb.visibility = if (hasRgb) View.VISIBLE else View.GONE
            holder.tvBadgeImu.visibility = if (hasImu) View.VISIBLE else View.GONE
            holder.tvBadgeIntegrity.visibility = if (slowmo) View.GONE else View.VISIBLE
            // "corrupt" = the phone lost blocks; "source_gaps" = the phone wrote everything
            // it received but the camera went silent mid-timeline. Different fixes, so the
            // wording keeps them apart instead of collapsing both into "不完整".
            holder.tvBadgeIntegrity.text = when (rawIntegrity) {
                "ok" -> "RAW 完整"
                "empty" -> "RAW 为空"
                "corrupt" -> "RAW 不完整"
                "source_gaps" -> "RAW 源端丢事件"
                else -> "RAW 未校验"
            }
            holder.tvBadgeIntegrity.setTextColor(requireContext().getColor(when (rawIntegrity) {
                "ok" -> R.color.status_live
                "empty" -> R.color.status_ready
                "corrupt", "source_gaps" -> R.color.status_error
                else -> R.color.text_tertiary
            }))
            holder.itemView.contentDescription =
                "${holder.tvTitle.text}，${if (slowmo) "慢动作结果" else "事件采集"}，${holder.tvMeta.text}" +
                    if (slowmo) "" else "，${holder.tvBadgeIntegrity.text}"

            val isSelected = selectionMode && selected.contains(f.absolutePath)
            holder.ivCheck.visibility = if (isSelected) View.VISIBLE else View.GONE
            holder.itemView.isSelected = isSelected
            val card = holder.itemView as? MaterialCardView
            val density = resources.displayMetrics.density
            card?.strokeColor = if (isSelected)
                requireContext().getColor(R.color.brand_cyan)
            else
                requireContext().getColor(R.color.outline_subtle)
            card?.strokeWidth = ((if (isSelected) 2f else 1f) * density).toInt()

            holder.itemView.setOnClickListener {
                if (selectionMode) {
                    toggleSelect(f, position)
                } else {
                    if (rawIntegrity == "corrupt" || rawIntegrity == "empty" ||
                        rawIntegrity == "source_gaps") {
                        confirmOpenDamagedRecording(
                            f, rawIntegrity, meta?.get("evt3_max_timeline_gap_ms")
                        )
                    } else mainActivity.showPlayback(f)
                }
            }
            holder.itemView.setOnLongClickListener {
                if (!selectionMode) enterSelectionMode()
                holder.itemView.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                toggleSelect(f, position)
                true
            }
        }
    }

    private fun formatBytes(bytes: Long): String = when {
        bytes >= 1_073_741_824L -> "%.2f GB".format(bytes / 1_073_741_824.0)
        bytes >= 1_048_576L     -> "%.1f MB".format(bytes / 1_048_576.0)
        else                    -> "%.0f KB".format(bytes / 1024.0)
    }

    private fun displaySessionName(file: File, meta: Map<String, String>?): String {
        meta?.get("start_time")?.takeIf { it.length >= 16 }?.let {
            return it.replaceFirst(" ", " · ")
        }
        return runCatching {
            val parsed = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).parse(file.name)
            SimpleDateFormat("yyyy-MM-dd · HH:mm:ss", Locale.getDefault()).format(parsed!!)
        }.getOrDefault(file.name.replace('_', ' '))
    }

    // ── Selection mode ─────────────────────────────────────────────────────
    private fun enterSelectionMode() {
        selectionMode = true
        actionBar.visibility = View.VISIBLE
        normalBar.visibility = View.GONE
        updateActionBar()
    }

    private fun exitSelectionMode() {
        selectionMode = false
        selected.clear()
        actionBar.visibility = View.GONE
        normalBar.visibility = View.VISIBLE
        adapter.notifyDataSetChanged()
    }

    private fun toggleSelect(file: File, pos: Int) {
        val path = file.absolutePath
        if (selected.contains(path)) selected.remove(path) else selected.add(path)
        if (selected.isEmpty()) {
            exitSelectionMode()
            return
        }
        updateActionBar()
        adapter.notifyItemChanged(pos)
    }

    private fun updateActionBar() {
        tvSelectedCount.text = "${selected.size} 已选"
        val hasSelection = selected.isNotEmpty()
        btnDeleteSelected.isEnabled = hasSelection
        btnExportSelected.isEnabled = hasSelection
        btnDeleteSelected.alpha = if (hasSelection) 1f else 0.38f
        btnExportSelected.alpha = if (hasSelection) 1f else 0.38f
        btnSelectAll.contentDescription = if (selected.size == files.size && files.isNotEmpty())
            "取消全选采集记录" else "全选采集记录"
    }

    // ── Actions ────────────────────────────────────────────────────────────
    private fun confirmDeleteSelected() {
        val n = selected.size
        if (n == 0) return
        val targets = selected.map { File(it) }.filter { it.exists() }
        val totalBytes = targets.sumOf { dir ->
            dir.listFiles()?.sumOf { if (it.isFile) it.length() else 0L } ?: dir.length()
        }
        AlertDialog.Builder(requireContext())
            .setTitle("删除 $n 个录制？")
            .setMessage("将永久删除 ${formatBytes(totalBytes)} 的 RAW、RGB、IMU 与元数据。此操作无法撤销。")
            .setPositiveButton("删除") { _, _ ->
                viewLifecycleOwner.lifecycleScope.launch {
                    setFileActionsBusy(true)
                    withContext(Dispatchers.IO) {
                        targets.forEach { mainActivity.recordingManager.deleteRecording(it) }
                    }
                    Snackbar.make(requireView(), "已删除 $n 组采集", Snackbar.LENGTH_SHORT).show()
                    setFileActionsBusy(false)
                    exitSelectionMode()
                    refresh()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun exportSelected() {
        if (selected.isEmpty()) return
        val toExport = selected.map { File(it) }.filter { it.exists() }.sortedBy { it.name }
        if (toExport.isEmpty()) {
            Snackbar.make(requireView(), "所选采集已不存在，请刷新后重试", Snackbar.LENGTH_LONG).show()
            refresh()
            return
        }
        val zipName = if (toExport.size == 1)
            "${toExport[0].name}.zip"
        else
            "handyevent_${toExport.size}files.zip"
        viewLifecycleOwner.lifecycleScope.launch {
            setFileActionsBusy(true)
            val progress = Snackbar.make(requireView(), "正在准备 ${toExport.size} 组采集…", Snackbar.LENGTH_INDEFINITE)
            progress.show()
            val zip = File(requireContext().cacheDir, zipName)
            val ok = withContext(Dispatchers.IO) { ExportHelper.buildZipFile(toExport, zip) }
            progress.dismiss()
            setFileActionsBusy(false)
            if (!ok || !zip.exists()) {
                Snackbar.make(requireView(), "导出失败，请检查剩余存储空间", Snackbar.LENGTH_LONG).show()
            } else if (!ExportHelper.shareZip(requireContext(), zip)) {
                Snackbar.make(requireView(), "未找到可接收 ZIP 的应用", Snackbar.LENGTH_LONG).show()
            }
        }
    }

    private fun setFileActionsBusy(busy: Boolean) {
        btnSelectAll.isEnabled = !busy
        btnDeleteSelected.isEnabled = !busy && selected.isNotEmpty()
        btnExportSelected.isEnabled = !busy && selected.isNotEmpty()
        btnSelectAll.alpha = if (busy) 0.38f else 1f
        btnDeleteSelected.alpha = if (busy || selected.isEmpty()) 0.38f else 1f
        btnExportSelected.alpha = if (busy || selected.isEmpty()) 0.38f else 1f
    }

    private fun confirmOpenDamagedRecording(
        file: File,
        integrity: String,
        maxGapMs: String? = null
    ) {
        val message = when (integrity) {
            "empty" -> "这段采集没有 RAW 数据，回放可能出现停顿或空帧。原始文件仍会保留。"
            // Source-side loss reads as a playback bug but is not one — say so, or the
            // next person spends another afternoon debugging the renderer.
            "source_gaps" -> {
                val gap = maxGapMs?.toFloatOrNull()
                val gapText = if (gap != null && gap > 0f) "，最长 ${"%.0f".format(gap)} ms" else ""
                "相机在录制期间有整段时间没有输出事件$gapText。这些事件从未进入文件，" +
                    "回放时的黑屏来自数据本身，不是播放器故障，也无法通过回放参数恢复。原始文件仍会保留。"
            }
            else -> "这段采集被标记为 RAW 不完整（手机侧丢块或写入错误），回放可能出现停顿或空帧。原始文件仍会保留。"
        }
        AlertDialog.Builder(requireContext())
            .setTitle("数据完整性警告")
            .setMessage(message)
            .setPositiveButton("仍然回放") { _, _ -> mainActivity.showPlayback(file) }
            .setNegativeButton("取消", null)
            .show()
    }
}
