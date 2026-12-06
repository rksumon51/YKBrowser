package com.yk.browser.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.view.GestureDetector
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.PopupMenu
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import com.yk.browser.R
import java.util.Locale
import kotlin.math.roundToInt

/**
 * YKBrowser's own video player (ExoPlayer). Shown over the website's <video> element:
 * big play button, seek bar, +-10s, mute, audio-only, fullscreen, mini window (PiP)
 * and a menu with speed / download / copy link.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@SuppressLint("ClickableViewAccessibility")
class YkPlayerView(context: Context) : FrameLayout(context) {

    var onFullscreenClick: (() -> Unit)? = null
    var onPipClick: (() -> Unit)? = null
    var onDownloadClick: (() -> Unit)? = null
    var onFatalError: ((String) -> Unit)? = null
    var canDownload = false

    private var isFullscreen = false
    private var inPip = false

    private val surface: PlayerView
    private val controls: View
    private val centerBtn: ImageButton
    private val playBtn: ImageButton
    private val muteBtn: ImageButton
    private val audioBtn: ImageButton
    private val fullBtn: ImageButton
    private val seek: SeekBar
    private val tvPos: TextView
    private val tvDur: TextView
    private val loading: View
    private val loadingText: TextView
    private lateinit var hud: TextView
    private val audioBadge: View

    private var player: ExoPlayer? = null
    private val handler = Handler(Looper.getMainLooper())
    private var controlsVisible = true
    private var seeking = false
    private var audioOnly = false
    private var muted = false
    private var speed = 1f
    private var currentUrl = ""
    private var volPos = -1f

    private val ticker = object : Runnable {
        override fun run() {
            updateProgress()
            handler.postDelayed(this, 500)
        }
    }
    private val hider = Runnable {
        if (player?.isPlaying == true && !seeking) setControlsVisible(false)
    }
    private val hudHider = Runnable { hud.visibility = View.GONE }

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean {
            volPos = -1f
            return true
        }

        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            setControlsVisible(!controlsVisible)
            if (controlsVisible) scheduleHide()
            return true
        }

        override fun onDoubleTap(e: MotionEvent): Boolean {
            seekBy(if (e.x < width / 2f) -10_000L else 10_000L)
            return true
        }

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            if (!isFullscreen || e1 == null || height == 0) return false
            val frac = dy / height
            if (e1.x < width / 2f) adjustBrightness(frac) else adjustVolume(frac)
            return true
        }
    })

    init {
        LayoutInflater.from(context).inflate(R.layout.view_yk_player, this, true)
        setBackgroundColor(0xFF000000.toInt())
        surface = findViewById(R.id.ykSurface)
        controls = findViewById(R.id.ykControls)
        centerBtn = findViewById(R.id.ykCenter)
        playBtn = findViewById(R.id.ykPlay)
        muteBtn = findViewById(R.id.ykMute)
        audioBtn = findViewById(R.id.ykAudio)
        fullBtn = findViewById(R.id.ykFull)
        seek = findViewById(R.id.ykSeek)
        tvPos = findViewById(R.id.ykPos)
        tvDur = findViewById(R.id.ykDur)
        loading = findViewById(R.id.ykLoading)
        loadingText = findViewById(R.id.ykLoadingText)
        hud = findViewById(R.id.ykHud)
        audioBadge = findViewById(R.id.ykAudioBadge)

        findViewById<View>(R.id.ykTouch).setOnTouchListener { _, ev ->
            gestures.onTouchEvent(ev)
            true
        }
        centerBtn.setOnClickListener { togglePlay() }
        playBtn.setOnClickListener { togglePlay() }
        findViewById<View>(R.id.ykBack10).setOnClickListener { seekBy(-10_000L) }
        findViewById<View>(R.id.ykFwd10).setOnClickListener { seekBy(10_000L) }
        muteBtn.setOnClickListener { toggleMute() }
        audioBtn.setOnClickListener { toggleAudioOnly() }
        fullBtn.setOnClickListener { onFullscreenClick?.invoke() }
        findViewById<View>(R.id.ykPip).setOnClickListener { onPipClick?.invoke() }
        findViewById<View>(R.id.ykMore).setOnClickListener { showMore(it) }

        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, p: Int, fromUser: Boolean) {
                if (!fromUser) return
                val d = player?.duration ?: C.TIME_UNSET
                if (d != C.TIME_UNSET && d > 0) tvPos.text = fmt(d * p / 1000)
            }

            override fun onStartTrackingTouch(sb: SeekBar) {
                seeking = true
                handler.removeCallbacks(hider)
            }

            override fun onStopTrackingTouch(sb: SeekBar) {
                seeking = false
                val d = player?.duration ?: C.TIME_UNSET
                if (d != C.TIME_UNSET && d > 0) player?.seekTo(d * sb.progress / 1000)
                scheduleHide()
            }
        })
    }

    // ---- public API ----

    fun start(url: String, startMs: Long, userAgent: String, referer: String,
              cookie: String?) {
        release()
        currentUrl = url
        val headers = HashMap<String, String>()
        if (referer.isNotEmpty()) headers["Referer"] = referer
        if (!cookie.isNullOrEmpty()) headers["Cookie"] = cookie
        val dsFactory = DefaultHttpDataSource.Factory()
            .setUserAgent(userAgent)
            .setAllowCrossProtocolRedirects(true)
            .setDefaultRequestProperties(headers)
        val p = ExoPlayer.Builder(context)
            .setMediaSourceFactory(DefaultMediaSourceFactory(dsFactory))
            .build()
        val path = url.substringBefore('?').lowercase(Locale.ROOT)
        val builder = MediaItem.Builder().setUri(url)
        if (path.endsWith(".m3u8")) builder.setMimeType(MimeTypes.APPLICATION_M3U8)
        else if (path.endsWith(".mpd")) builder.setMimeType(MimeTypes.APPLICATION_MPD)
        p.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                updateState()
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                keepScreenOn = isPlaying
                updateState()
                if (isPlaying) scheduleHide() else setControlsVisible(true)
            }

            override fun onPlayerError(error: PlaybackException) {
                onFatalError?.invoke(error.errorCodeName)
            }
        })
        p.setMediaItem(builder.build())
        p.prepare()
        if (startMs > 0) p.seekTo(startMs)
        p.setPlaybackSpeed(speed)
        p.playWhenReady = true
        surface.player = p
        player = p
        handler.post(ticker)
        setControlsVisible(true)
        scheduleHide()
        updateState()
    }

    fun pause() {
        player?.pause()
    }

    fun release() {
        handler.removeCallbacks(ticker)
        handler.removeCallbacks(hider)
        handler.removeCallbacks(hudHider)
        surface.player = null
        player?.release()
        player = null
        keepScreenOn = false
    }

    fun setFullscreenState(on: Boolean) {
        isFullscreen = on
        fullBtn.setImageResource(if (on) R.drawable.ic_fullscreen_exit else R.drawable.ic_fullscreen)
    }

    fun setPipMode(on: Boolean) {
        inPip = on
        if (on) setControlsVisible(false)
    }

    // ---- controls ----

    private fun setControlsVisible(visible: Boolean) {
        if (inPip && visible) return
        controlsVisible = visible
        if (visible) {
            controls.visibility = View.VISIBLE
            controls.animate().alpha(1f).setDuration(150).start()
        } else {
            controls.animate().alpha(0f).setDuration(150)
                .withEndAction { if (!controlsVisible) controls.visibility = View.GONE }.start()
        }
    }

    private fun scheduleHide() {
        handler.removeCallbacks(hider)
        handler.postDelayed(hider, 3000)
    }

    private fun togglePlay() {
        val p = player ?: return
        if (p.playbackState == Player.STATE_ENDED) {
            p.seekTo(0)
            p.play()
        } else if (p.isPlaying) {
            p.pause()
        } else {
            p.play()
        }
        scheduleHide()
    }

    private fun seekBy(deltaMs: Long) {
        val p = player ?: return
        val dur = p.duration
        var target = p.currentPosition + deltaMs
        if (dur != C.TIME_UNSET) target = target.coerceAtMost(dur)
        p.seekTo(target.coerceAtLeast(0))
        showHud(if (deltaMs > 0) "+10 সেকেন্ড" else "-10 সেকেন্ড")
    }

    private fun toggleMute() {
        muted = !muted
        player?.volume = if (muted) 0f else 1f
        muteBtn.setImageResource(if (muted) R.drawable.ic_volume_off else R.drawable.ic_volume_up)
        scheduleHide()
    }

    private fun toggleAudioOnly() {
        val p = player ?: return
        audioOnly = !audioOnly
        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, audioOnly)
            .build()
        audioBadge.visibility = if (audioOnly) View.VISIBLE else View.GONE
        audioBtn.alpha = if (audioOnly) 1f else 0.7f
        showHud(if (audioOnly) "শুধু অডিও (ডেটা কম লাগবে)" else "ভিডিও চালু")
        scheduleHide()
    }

    private fun showMore(anchor: View) {
        val pm = PopupMenu(context, anchor)
        val speeds = floatArrayOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f)
        speeds.forEachIndexed { i, s ->
            val label = if (s == s.toInt().toFloat()) s.toInt().toString() else s.toString()
            pm.menu.add(0, i, i, "স্পিড ${label}x" + if (s == speed) "  ✓" else "")
        }
        if (canDownload) pm.menu.add(1, 100, 100, "ডাউনলোড")
        pm.menu.add(1, 101, 101, "লিংক কপি করুন")
        pm.setOnMenuItemClickListener { item ->
            when {
                item.itemId < speeds.size -> {
                    speed = speeds[item.itemId]
                    player?.setPlaybackSpeed(speed)
                    showHud("স্পিড ${speed}x")
                }
                item.itemId == 100 -> onDownloadClick?.invoke()
                item.itemId == 101 -> {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("video", currentUrl))
                    Toast.makeText(context, "লিংক কপি হয়েছে", Toast.LENGTH_SHORT).show()
                }
            }
            true
        }
        pm.show()
        scheduleHide()
    }

    private fun showHud(text: String) {
        hud.text = text
        hud.visibility = View.VISIBLE
        handler.removeCallbacks(hudHider)
        handler.postDelayed(hudHider, 900)
    }

    private fun adjustBrightness(frac: Float) {
        val act = context as? Activity ?: return
        val lp = act.window.attributes
        val cur = if (lp.screenBrightness < 0) 0.5f else lp.screenBrightness
        lp.screenBrightness = (cur + frac).coerceIn(0.05f, 1f)
        act.window.attributes = lp
        showHud("উজ্জ্বলতা ${(lp.screenBrightness * 100).roundToInt()}%")
    }

    private fun adjustVolume(frac: Float) {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        if (volPos < 0) volPos = am.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat()
        volPos = (volPos + frac * max * 1.2f).coerceIn(0f, max.toFloat())
        am.setStreamVolume(AudioManager.STREAM_MUSIC, volPos.roundToInt(), 0)
        showHud("আওয়াজ ${(volPos / max * 100).roundToInt()}%")
    }

    // ---- state / progress ----

    private fun updateState() {
        val p = player ?: return
        val buffering = p.playbackState == Player.STATE_BUFFERING
        loading.visibility = if (buffering) View.VISIBLE else View.GONE
        loadingText.text = "লোড হচ্ছে… ${p.bufferedPercentage}%"
        val showPause = p.playWhenReady && p.playbackState != Player.STATE_ENDED
        val icon = if (showPause) R.drawable.ic_pause else R.drawable.ic_play
        centerBtn.setImageResource(icon)
        playBtn.setImageResource(icon)
        centerBtn.visibility = if (buffering) View.INVISIBLE else View.VISIBLE
    }

    private fun updateProgress() {
        val p = player ?: return
        if (p.playbackState == Player.STATE_BUFFERING) {
            loadingText.text = "লোড হচ্ছে… ${p.bufferedPercentage}%"
        }
        if (seeking) return
        val dur = p.duration
        if (dur == C.TIME_UNSET || dur <= 0) {
            seek.isEnabled = false
            tvPos.text = fmt(p.currentPosition)
            tvDur.text = "LIVE"
            return
        }
        seek.isEnabled = true
        seek.progress = (p.currentPosition * 1000 / dur).toInt()
        seek.secondaryProgress = (p.bufferedPosition * 1000 / dur).toInt()
        tvPos.text = fmt(p.currentPosition)
        tvDur.text = fmt(dur)
    }

    private fun fmt(ms: Long): String {
        val s = (ms / 1000).coerceAtLeast(0)
        val h = s / 3600
        val m = (s % 3600) / 60
        val sec = s % 60
        return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, sec)
        else String.format(Locale.US, "%d:%02d", m, sec)
    }
}
