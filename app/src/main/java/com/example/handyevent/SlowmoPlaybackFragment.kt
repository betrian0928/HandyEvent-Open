package com.example.handyevent

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.MediaController
import android.widget.TextView
import android.widget.VideoView
import androidx.fragment.app.Fragment
import com.google.android.material.appbar.MaterialToolbar
import java.io.File

/**
 * B0 子弹时间 session 的回放 fragment。
 * 跟普通 PlaybackFragment 不同（那个解 EVT3 事件流），这个就是单纯播放 result.mp4。
 */
class SlowmoPlaybackFragment : Fragment() {

    companion object {
        fun newInstance(sessionDirPath: String) = SlowmoPlaybackFragment().apply {
            arguments = Bundle().apply { putString("dir", sessionDirPath) }
        }
    }

    private lateinit var videoView: VideoView

    override fun onCreateView(inflater: LayoutInflater, c: ViewGroup?, s: Bundle?): View =
        inflater.inflate(R.layout.fragment_slowmo_playback, c, false)

    override fun onViewCreated(view: View, s: Bundle?) {
        val mainActivity = requireActivity() as MainActivity
        view.findViewById<MaterialToolbar>(R.id.toolbarSlowmo)
            .setNavigationOnClickListener { mainActivity.closeOverlay() }

        videoView = view.findViewById(R.id.videoSlowmo)
        val tvMeta = view.findViewById<TextView>(R.id.tvMeta)

        val dirPath = arguments?.getString("dir") ?: return
        val dir = File(dirPath)
        val mp4 = File(dir, "result.mp4")
        if (!mp4.exists()) {
            tvMeta.text = "result.mp4 不存在"
            return
        }

        // 从 meta.json 读简单元信息（容错：找不到也无所谓）
        val info = try {
            val m = mainActivity.recordingManager.readMeta(dir) ?: emptyMap()
            val frames = m["rgb_frames"] ?: "?"
            val inter = m["intermediates_per_pair"] ?: "?"
            val durMs = m["duration_ms"]?.toLongOrNull() ?: 0L
            "原始 $frames 帧 × 插帧 ${inter}x · 总时长 ${durMs / 1000.0}s"
        } catch (_: Throwable) { "" }
        tvMeta.text = info

        val mc = MediaController(requireContext())
        mc.setAnchorView(videoView)
        videoView.setMediaController(mc)
        videoView.setVideoURI(android.net.Uri.fromFile(mp4))
        videoView.setOnPreparedListener { mp ->
            mp.isLooping = true
            fitVideoToContainer(mp.videoWidth, mp.videoHeight)
            videoView.start()
        }
    }

    /** VideoView 默认不会按容器拉伸 — 等 prepare 后手动按 aspect 重设 layout */
    private fun fitVideoToContainer(vw: Int, vh: Int) {
        if (vw <= 0 || vh <= 0) return
        val container = videoView.parent as? android.widget.FrameLayout ?: return
        container.post {
            val cw = container.width
            val ch = container.height
            if (cw <= 0 || ch <= 0) return@post
            val videoAspect = vw.toFloat() / vh
            val containerAspect = cw.toFloat() / ch
            val lp = videoView.layoutParams as android.widget.FrameLayout.LayoutParams
            if (videoAspect > containerAspect) {
                // 视频比容器宽 → 宽顶满，上下留黑
                lp.width = cw
                lp.height = (cw / videoAspect).toInt()
            } else {
                // 视频比容器高 → 高顶满，左右留黑
                lp.height = ch
                lp.width = (ch * videoAspect).toInt()
            }
            lp.gravity = android.view.Gravity.CENTER
            videoView.layoutParams = lp
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        runCatching { videoView.stopPlayback() }
    }
}
