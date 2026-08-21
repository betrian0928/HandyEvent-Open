package com.example.handyevent

import android.media.MediaPlayer
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.VideoView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.fragment.app.Fragment
import java.io.File

class PlaybackFragment : Fragment() {

    companion object {
        fun newInstance(path: String) = PlaybackFragment().apply {
            arguments = Bundle().apply { putString("path", path) }
        }
    }

    private lateinit var renderer: EventRenderer
    private lateinit var engine: PlaybackEngine
    private lateinit var seekBar: SeekBar
    private lateinit var btnPlayPause: ImageButton
    private lateinit var tvTime: TextView
    private var videoView: VideoView? = null
    private var mediaPlayer: MediaPlayer? = null
    private var rgbOffsetMs = 0L
    private var playbackSpeed = 1.0f

    private val handler = Handler(Looper.getMainLooper())
    private var durationMs = 0L

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, state: Bundle?): View =
        inflater.inflate(R.layout.fragment_playback, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        // Ensure controls bar is always visible above gesture navigation bar
        ViewCompat.setOnApplyWindowInsetsListener(view) { _, insets ->
            val navBottom = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
            view.findViewById<LinearLayout>(R.id.playbackControlsBar)
                .updatePadding(bottom = navBottom + (12 * resources.displayMetrics.density).toInt())
            insets
        }

        val path = arguments?.getString("path") ?: return
        val file = File(path)
        val activity = requireActivity() as MainActivity

        // Renderer
        renderer = EventRenderer(view.findViewById<SurfaceView>(R.id.surfaceViewPlayback))

        // Metadata
        val meta = activity.recordingManager.readMeta(file)
        durationMs     = meta?.get("duration_ms")?.toLongOrNull() ?: 0L
        rgbOffsetMs    = meta?.get("rgb_offset_ms")?.toLongOrNull() ?: 0L
        // 不做 pre-recording skip：录制时存的 nowTs 是相机内部 24-bit μs，
        // 每 ~16.7s 会回绕；文件里的事件 ts 又是从文件首重新开始的小值。skip 循环会比错、
        // 把每一批都丢光 → 黑屏 + 进度条不动。事件流写入时已经从录制开始那一刻才写，
        // 不需要再 player 端 skip。
        val eventTsAtStart = 0
        val rgbFileName = meta?.get("rgb_file")
        val mp4File = if (rgbFileName != null) File(file.parentFile, rgbFileName) else null

        // RGB video
        if (mp4File?.exists() == true) {
            videoView = view.findViewById<VideoView>(R.id.videoViewRgb).also { vv ->
                vv.visibility = View.VISIBLE
                vv.setVideoPath(mp4File.absolutePath)
                vv.setOnPreparedListener { mp ->
                    mediaPlayer = mp
                    mp.isLooping = false
                    applyVideoSpeed(mp)
                }
            }
        }

        // Event engine
        engine = PlaybackEngine(
            file           = file,
            renderer       = renderer,
            eventTsAtStart = eventTsAtStart,
            onProgress     = { progress ->
                handler.post {
                    seekBar.progress = (progress * 1000).toInt()
                    val elapsed = progress * durationMs / 1000f
                    tvTime.text = "%.1fs / %.1fs".format(elapsed, durationMs / 1000f)
                }
            },
            onFinished = {
                handler.post {
                    btnPlayPause.setImageResource(R.drawable.ic_play_arrow)
                    btnPlayPause.contentDescription = "重新播放"
                    mediaPlayer?.pause()
                }
            }
        )

        seekBar      = view.findViewById(R.id.seekPlayback)
        btnPlayPause = view.findViewById(R.id.btnPlayPause)
        tvTime       = view.findViewById(R.id.tvPlaybackTime)
        val sessionName = meta?.get("start_time")
            ?.replaceFirst(" ", " · ")
            ?: if (file.name == "events.raw") file.parentFile?.name ?: file.nameWithoutExtension
            else file.nameWithoutExtension
        view.findViewById<TextView>(R.id.tvPlaybackTitle).text =
            sessionName + if (mp4File?.exists() == true) "  ·  EVENT + RGB" else "  ·  EVENT"

        btnPlayPause.setOnClickListener {
            if (engine.isPlaying) pauseAll() else playAll()
        }

        // Speed chips with selected-state visual
        val speedBtns = listOf(
            view.findViewById<Button>(R.id.btnSpeed05),
            view.findViewById(R.id.btnSpeed1),
            view.findViewById(R.id.btnSpeed2),
            view.findViewById(R.id.btnSpeed4)
        )
        fun setSpeed(s: Float, activeIdx: Int) {
            engine.speed = s
            playbackSpeed = s
            mediaPlayer?.let(::applyVideoSpeed)
            speedBtns.forEachIndexed { i, b ->
                b.isSelected = (i == activeIdx)
                b.setTextColor(if (i == activeIdx) 0xFF000814.toInt() else 0xCCFFFFFF.toInt())
            }
        }
        setSpeed(1.0f, 1)   // 默认 1×
        speedBtns[0].setOnClickListener { setSpeed(0.5f, 0) }
        speedBtns[1].setOnClickListener { setSpeed(1.0f, 1) }
        speedBtns[2].setOnClickListener { setSpeed(2.0f, 2) }
        speedBtns[3].setOnClickListener { setSpeed(4.0f, 3) }

        view.findViewById<ImageButton>(R.id.btnPlaybackBack).setOnClickListener {
            (requireActivity() as MainActivity).closePlayback()
        }

        // Auto-play
        playAll()
    }

    private fun playAll() {
        engine.play()
        btnPlayPause.setImageResource(R.drawable.ic_pause)
        btnPlayPause.contentDescription = "暂停回放"
        val vv = videoView ?: return
        if (rgbOffsetMs > 0) {
            handler.postDelayed({ vv.start() }, rgbOffsetMs)
        } else {
            vv.seekTo((-rgbOffsetMs).toInt().coerceAtLeast(0))
            vv.start()
        }
    }

    private fun pauseAll() {
        engine.pause()
        btnPlayPause.setImageResource(R.drawable.ic_play_arrow)
        btnPlayPause.contentDescription = "继续回放"
        videoView?.pause()
    }

    private fun applyVideoSpeed(player: MediaPlayer) {
        runCatching { player.playbackParams = player.playbackParams.setSpeed(playbackSpeed) }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        engine.stop()
        videoView?.stopPlayback()
        handler.removeCallbacksAndMessages(null)
    }
}
