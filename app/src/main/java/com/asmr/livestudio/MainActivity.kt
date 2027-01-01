
package com.asmr.livestudio

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.ActivityInfo
import android.graphics.Canvas
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Paint
import android.graphics.drawable.GradientDrawable
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.*
import android.app.AlertDialog
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.Camera
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.SurfaceOrientedMeteringPointFactory
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.Scope
import com.pedro.common.ConnectChecker
import com.pedro.encoder.input.sources.audio.MicrophoneSource
import com.pedro.encoder.utils.gl.AspectRatioMode
import com.pedro.library.rtmp.RtmpStream
import org.json.JSONObject
import org.json.JSONArray
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.time.Instant
import java.io.IOException
import java.io.ByteArrayOutputStream
import java.util.UUID

class MainActivity : AppCompatActivity() {

    private lateinit var previewView: TextureView
    private lateinit var previewContainer: FrameLayout
    private lateinit var controls: LinearLayout
    private lateinit var controlsScroll: ScrollView
    private lateinit var topBar: LinearLayout
    private lateinit var menuButton: Button
    private lateinit var visualContainer: LinearLayout

    private lateinit var statusText: TextView
    private lateinit var youtubeStatus: TextView
    private lateinit var youtubeButton: Button
    private lateinit var focusCircle: FocusCircle
    private lateinit var liveButton: Button
    private lateinit var waveformView: AudioWaveformView
    private lateinit var spectrumView: AudioSpectrumView
    private lateinit var monitorButton: Button
    private lateinit var viewerToggleButton: Button
    private lateinit var chatToggleButton: Button
    private lateinit var muteButton: Button

    private lateinit var previewViewerCount: TextView
    private lateinit var liveChatOverlay: TextView

    private var previewViewerPolling = false
    private var previewViewerRequestRunning = false

    private val previewViewerRunnable = Runnable {
        refreshPreviewViewerCount()
    }

    private var camera: Camera? = null
    private var cameraSource: FocusCameraXSource? = null
    private var rtmpStream: RtmpStream? = null

    private var microphoneSource: MicrophoneSource? = null
    private var audioDspEffect: AudioDspEffect? = null

    private var streamingPrepared = false
    private var controlsVisible = true

    private var youtubeAccessToken: String? = null
    private var liveBroadcastId: String? = null
    private var liveStreamId: String? = null
    private var rtmpAddress: String? = null
    private var streamKey: String? = null

    private var isLiveStreaming = false
    private var isConnecting = false
    private var audioMuted = false
    private var userRequestedLive = false
    private var reconnectAttempts = 0
    private val maxReconnectAttempts = 3
    private val reconnectRunnable = Runnable {
        if (userRequestedLive && !isLiveStreaming && !isConnecting) {
            startLiveStreaming(isReconnect = true)
        }
    }

    private var selectedThumbnailUri: Uri? = null
    private var thumbnailLabel: TextView? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private var liveChatId: String? = null
    private var chatNextPageToken: String? = null
    private var chatPollingIntervalMs = 5000L
    private var liveMonitorRunning = false
    private var monitorDialog: AlertDialog? = null
    private var chatMessagesView: TextView? = null
    private var viewerCountView: TextView? = null
    private val chatLines = ArrayDeque<String>()
    private var lastViewerRefreshAt = 0L
    private val monitorPreferences by lazy {
        getSharedPreferences("asmr_live_monitor_preferences", Context.MODE_PRIVATE)
    }
    private var monitorQuotaBlocked = false
    private var viewerRequestRunning = false
    private var chatRequestRunning = false
    private var chatIdRequestRunning = false

    private fun isViewerCountEnabled(): Boolean =
        monitorPreferences.getBoolean("viewer_count_enabled", false)

    private fun isLiveChatEnabled(): Boolean =
        monitorPreferences.getBoolean("live_chat_enabled", false)

    private fun saveMonitorPreference(key: String, enabled: Boolean) {
        monitorPreferences.edit().putBoolean(key, enabled).apply()
    }

    private val youtubeScope =
        "https://www.googleapis.com/auth/youtube"

    private val thumbnailPicker =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
            if (uri != null) {
                selectedThumbnailUri = uri
                thumbnailLabel?.text = "Thumbnail selected: ${uri.lastPathSegment ?: "Gallery image"}"
                showMessage("Thumbnail selected. It will be uploaded when the Live Event is created.")
            } else {
                showMessage("Thumbnail selection cancelled")
            }
        }

    private val authorizationLauncher =
        registerForActivityResult(
            ActivityResultContracts.StartIntentSenderForResult()
        ) { result ->

            val data = result.data

            if (data != null) {
                try {
                    val authResult =
                        Identity.getAuthorizationClient(this)
                            .getAuthorizationResultFromIntent(data)

                    handleAuthorizationResult(authResult)

                } catch (e: ApiException) {

                    youtubeStatus.text =
                        "Google API Error: ${e.statusCode}"

                    youtubeButton.text = "YOUTUBE"
                    youtubeButton.isEnabled = true

                    showMessage(
                        "Google Error: ${e.statusCode} ${e.statusMessage}"
                    )

                } catch (e: Exception) {

                    youtubeStatus.text = "Authorization failed"
                    youtubeButton.text = "YOUTUBE"
                    youtubeButton.isEnabled = true

                    showMessage("${e.message}")
                }

            } else {

                youtubeStatus.text = "Authorization cancelled"
                youtubeButton.text = "YOUTUBE"
                youtubeButton.isEnabled = true

                showMessage("Google returned no authorization data")
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        requestedOrientation =
            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT

        window.addFlags(
            WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        )

        // Keep Android navigation buttons visible. Only the status bar is hidden.
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN


        createInterface()

        if (hasPermissions()) {
            setupStreaming()
        } else {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(
                    Manifest.permission.CAMERA,
                    Manifest.permission.RECORD_AUDIO
                ),
                100
            )
        }
    }

    private fun hasPermissions(): Boolean {
        return ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED &&
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
    }

    // MAIN CAMERA INTERFACE

    private fun createInterface() {
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }

        previewContainer = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        previewView = TextureView(this)
        previewContainer.addView(previewView, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ))

        previewViewerCount = TextView(this).apply {
            text = "LIVE  |  Viewers: --"
            setTextColor(Color.WHITE)
            textSize = 14f
            setTypeface(null, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(5), dp(8), dp(5))
            setShadowLayer(dp(3).toFloat(), 0f, 0f, Color.BLACK)
            background = null
            visibility = View.GONE
        }
        previewContainer.addView(previewViewerCount, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.END
        ).apply { topMargin = dp(12); rightMargin = dp(10) })

        liveChatOverlay = TextView(this).apply {
            text = ""
            setTextColor(Color.WHITE)
            textSize = 12f
            maxLines = 5
            setShadowLayer(dp(3).toFloat(), 0f, 0f, Color.BLACK)
            setPadding(dp(8), dp(4), dp(8), dp(4))
            background = null
            visibility = View.GONE
        }
        previewContainer.addView(liveChatOverlay, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(124), Gravity.TOP or Gravity.START
        ).apply { topMargin = dp(42); leftMargin = dp(8); rightMargin = dp(8) })

        visualContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(3), dp(8), dp(3))
            setBackgroundColor(Color.TRANSPARENT)
        }
        waveformView = AudioWaveformView(this)
        spectrumView = AudioSpectrumView(this)
        visualContainer.addView(waveformView, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(30)
        ))
        visualContainer.addView(spectrumView, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(52)
        ))

        focusCircle = FocusCircle(this)
        previewContainer.addView(focusCircle, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
        ))
        previewView.setOnTouchListener { _, event ->
            if (event.action == MotionEvent.ACTION_UP) focusAt(event.x, event.y)
            true
        }
        root.addView(previewContainer, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
        ))

        // MENU PANEL: all camera, audio and YouTube controls stay inside this panel.
        controlsScroll = ScrollView(this).apply {
            isFillViewport = false
            setBackground(GradientDrawable().apply {
                setColor(0xF2182028.toInt())
                cornerRadius = dp(18).toFloat()
                setStroke(dp(1), 0xFF00C8D7.toInt())
            })
            clipToPadding = false
            setPadding(dp(4), dp(4), dp(4), dp(4))
            isVerticalScrollBarEnabled = true
        }
        controls = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(12))
        }

        val panelHeading = TextView(this).apply {
            text = "ASMR LIVE STUDIO  •  CONTROL PANEL"
            setTextColor(0xFF53E7F0.toInt())
            textSize = 16f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setPadding(0, dp(4), 0, dp(10))
        }
        controls.addView(panelHeading)

        // Audio visualizer is a transparent live-only overlay over the camera preview.
        visualContainer.visibility = View.GONE
        previewContainer.addView(visualContainer, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(86), Gravity.BOTTOM
        ).apply { leftMargin = dp(10); rightMargin = dp(10); bottomMargin = dp(76) })

        val focusRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val lockButton = Button(this).apply {
            text = "FOCUS + AE LOCK"
            setOnClickListener { focusAt(previewView.width / 2f, previewView.height / 2f) }
        }
        val autoButton = Button(this).apply {
            text = "AUTO FOCUS"
            setOnClickListener {
                camera?.cameraControl?.cancelFocusAndMetering()
                camera?.cameraControl?.setExposureCompensationIndex(0)
                focusCircle.resetFocusIndicator()
                statusText.text = "AUTO FOCUS + AUTO EXPOSURE"
                showMessage("Automatic camera mode enabled")
            }
        }
        focusRow.addView(lockButton, LinearLayout.LayoutParams(0, dp(44), 1f))
        focusRow.addView(autoButton, LinearLayout.LayoutParams(0, dp(44), 1f))
        controls.addView(focusRow)

        val audioTitle = TextView(this).apply {
            text = "MICROPHONE & ASMR AUDIO"
            setTextColor(Color.WHITE); textSize = 16f
            setPadding(0, dp(10), 0, dp(4))
        }
        controls.addView(audioTitle)
        val audioButton = Button(this).apply {
            text = "MIC / AUDIO SETTINGS"
            setOnClickListener { showAudioSettings() }
        }
        controls.addView(audioButton, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(44)
        ))
        val micSelectButton = Button(this).apply {
            text = "SELECT MICROPHONE"
            setOnClickListener { showMicrophoneSelector() }
        }
        controls.addView(micSelectButton, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(44)
        ))


        val youtubeTitle = TextView(this).apply {
            text = "YOUTUBE LIVE"
            setTextColor(Color.WHITE); textSize = 16f
            setPadding(0, dp(10), 0, dp(4))
        }
        controls.addView(youtubeTitle)
        youtubeStatus = TextView(this).apply {
            text = "YouTube: Not Connected"
            setTextColor(Color.WHITE); textSize = 13f
        }
        controls.addView(youtubeStatus)
        youtubeButton = Button(this).apply {
            text = "CONNECT YOUTUBE"
            setOnClickListener {
                if (youtubeAccessToken.isNullOrEmpty()) connectYouTube()
                else showCreateLiveDialog()
            }
        }
        controls.addView(youtubeButton, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(44)
        ))
        monitorButton = Button(this).apply {
            text = "LIVE CHAT / VIEWERS"
            isEnabled = false
            setOnClickListener { showLiveMonitor() }
        }
        controls.addView(monitorButton, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(44)
        ))
        viewerToggleButton = Button(this).apply {
            setOnClickListener {
                val enabled = !isViewerCountEnabled()
                saveMonitorPreference("viewer_count_enabled", enabled)
                updateMonitorToggleLabels()
                if (liveMonitorRunning) syncLiveMonitorFeatures()
            }
        }
        controls.addView(viewerToggleButton, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(44)
        ))
        chatToggleButton = Button(this).apply {
            setOnClickListener {
                val enabled = !isLiveChatEnabled()
                saveMonitorPreference("live_chat_enabled", enabled)
                updateMonitorToggleLabels()
                if (liveMonitorRunning) syncLiveMonitorFeatures()
            }
        }
        controls.addView(chatToggleButton, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(44)
        ))
        updateMonitorToggleLabels()

        val hideControlsButton = Button(this).apply {
            text = "HIDE CONTROLS"
            setOnClickListener { setControlsVisible(false) }
        }
        controls.addView(hideControlsButton, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(44)
        ).apply { topMargin = dp(8) })

        controlsScroll.addView(controls, ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        val screenHeight = resources.displayMetrics.heightPixels
        val panelHeight = minOf(dp(440), (screenHeight * 0.62f).toInt())
        root.addView(controlsScroll, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, panelHeight,
            Gravity.BOTTOM
        ).apply {
            leftMargin = dp(8); rightMargin = dp(8)
            bottomMargin = dp(64)
        })

        // Fixed bottom action buttons, outside the menu panel.
        menuButton = Button(this).apply {
            text = "MENU"
            textSize = 13f
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                setColor(0xFF007C87.toInt())
                cornerRadius = dp(12).toFloat()
                setStroke(dp(1), 0xFFB7FAFF.toInt())
            }
            elevation = dp(8).toFloat()
            setOnClickListener { setControlsVisible(!controlsVisible) }
        }
        root.addView(menuButton, FrameLayout.LayoutParams(
            dp(88), dp(46), Gravity.BOTTOM or Gravity.START
        ).apply { leftMargin = dp(10); bottomMargin = dp(10) })

        liveButton = Button(this).apply {
            text = "LIVE"
            textSize = 13f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(Color.WHITE)
            isAllCaps = false
            isEnabled = false
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.RED)
                setStroke(dp(2), Color.WHITE)
            }
            elevation = dp(10).toFloat()
            setOnClickListener {
                if (isLiveStreaming) stopLiveStreaming()
                else if (!isConnecting) startLiveStreaming()
            }
        }
        setLiveButtonColor(Color.RED)
        root.addView(liveButton, FrameLayout.LayoutParams(
            dp(66), dp(66), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        ).apply { bottomMargin = dp(10) })

        muteButton = Button(this).apply {
            text = "🎙"
            textSize = 25f
            setTextColor(Color.WHITE)
            isAllCaps = false
            contentDescription = "Mute microphone"
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xFF087F8C.toInt())
                setStroke(dp(2), Color.WHITE)
            }
            elevation = dp(10).toFloat()
            setOnClickListener {
                audioMuted = !audioMuted
                audioDspEffect?.muted = audioMuted
                text = if (audioMuted) "🔇" else "🎙"
                contentDescription = if (audioMuted) "Unmute microphone" else "Mute microphone"
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(if (audioMuted) 0xFFB3261E.toInt() else 0xFF087F8C.toInt())
                    setStroke(dp(2), Color.WHITE)
                }
                showMessage(if (audioMuted) "Microphone muted" else "Microphone unmuted")
            }
        }
        root.addView(muteButton, FrameLayout.LayoutParams(
            dp(58), dp(58), Gravity.BOTTOM or Gravity.END
        ).apply { rightMargin = dp(12); bottomMargin = dp(14) })

        statusText = TextView(this).apply {
            text = "CAMERA STARTING..."
            setTextColor(Color.WHITE)
            textSize = 12f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setPadding(dp(10), dp(7), dp(10), dp(7))
            background = GradientDrawable().apply {
                setColor(0xAA000000.toInt())
                cornerRadius = dp(8).toFloat()
            }
        }
        root.addView(statusText, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.START
        ).apply { leftMargin = dp(10); topMargin = dp(8) })

        setContentView(root)
        setControlsVisible(false)
    }

    // PREVIEW VIEWER COUNT - actual polling is controlled by the independent monitor switch.

    private fun startPreviewViewerCount() {
        if (::previewViewerCount.isInitialized) {
            previewViewerCount.text = "LIVE  |  Viewers: --"
            previewViewerCount.visibility = if (isViewerCountEnabled()) View.VISIBLE else View.GONE
        }
    }

    private fun refreshPreviewViewerCount() {
        // Kept as a no-op compatibility hook. Viewer polling is handled once, every 60 seconds.
    }

    private fun schedulePreviewViewerRefresh() {
        // No separate preview polling: avoids duplicate API requests.
    }

    private fun stopPreviewViewerCount() {
        previewViewerPolling = false
        mainHandler.removeCallbacks(previewViewerRunnable)
        if (::previewViewerCount.isInitialized) previewViewerCount.visibility = View.GONE
        if (::visualContainer.isInitialized) visualContainer.visibility = View.GONE
        if (::liveChatOverlay.isInitialized) liveChatOverlay.visibility = View.GONE
    }

    // HIDE / SHOW CONTROLS

    private fun setControlsVisible(visible: Boolean) {
        controlsVisible = visible
        controlsScroll.visibility = if (visible) View.VISIBLE else View.GONE
        menuButton.text = if (visible) "CLOSE MENU" else "MENU"
        menuButton.visibility = View.VISIBLE
        liveButton.visibility = View.VISIBLE
        muteButton.visibility = View.VISIBLE
        if (!visible) focusCircle.resetFocusIndicator()
        menuButton.bringToFront()
        liveButton.bringToFront()
        muteButton.bringToFront()
    }

    // STREAM SETUP

    private fun setupStreaming() {

        if (streamingPrepared) return

        try {
            statusText.text = "PREPARING PORTRAIT CAMERA..."

            val source = FocusCameraXSource(this)
            cameraSource = source

            val checker = object : ConnectChecker {

                override fun onConnectionStarted(url: String) {
                    runOnUiThread {
                        isConnecting = true
                        liveButton.text = "..."
                        liveButton.isEnabled = false
                        statusText.text = "CONNECTING TO YOUTUBE..."
                    }
                }

                override fun onConnectionSuccess() {
                    runOnUiThread {
                        isConnecting = false
                        isLiveStreaming = true
                        liveButton.text = "STOP"
                        liveButton.isEnabled = true
                        setLiveButtonColor(Color.rgb(0, 150, 70))
                        statusText.text =
                            "RTMP CONNECTED - CHECK YOUTUBE"

                        monitorButton.isEnabled = true
                        visualContainer.visibility = View.VISIBLE
                        chatMessagesView = liveChatOverlay
                        viewerCountView = previewViewerCount
                        startLiveMonitor()

                        showMessage(
                            "RTMP connected. Check YouTube Studio."
                        )
                    }
                }

                override fun onConnectionFailed(reason: String) {
                    runOnUiThread {
                        isConnecting = false
                        isLiveStreaming = false
                        liveButton.text = "LIVE"

                        liveButton.isEnabled =
                            !rtmpAddress.isNullOrEmpty() &&
                            !streamKey.isNullOrEmpty()

                        setLiveButtonColor(Color.RED)
                        statusText.text = "STREAM CONNECTION FAILED"

                        stopPreviewViewerCount()
                        stopLiveMonitor()

                        if (userRequestedLive && reconnectAttempts < maxReconnectAttempts) {
                            reconnectAttempts++
                            statusText.text = "RECONNECTING ${reconnectAttempts}/$maxReconnectAttempts..."
                            mainHandler.removeCallbacks(reconnectRunnable)
                            mainHandler.postDelayed(reconnectRunnable, 3000L)
                        } else {
                            userRequestedLive = false
                            showMessage("Streaming error: $reason")
                        }
                    }
                }

                override fun onNewBitrate(bitrate: Long) {
                    runOnUiThread {
                        statusText.text =
                            "RTMP - ${bitrate / 1000} kbps"
                    }
                }

                override fun onDisconnect() {
                    runOnUiThread {
                        isConnecting = false
                        isLiveStreaming = false
                        liveButton.text = "LIVE"

                        liveButton.isEnabled =
                            !rtmpAddress.isNullOrEmpty() &&
                            !streamKey.isNullOrEmpty()

                        setLiveButtonColor(Color.RED)
                        statusText.text = "STREAM DISCONNECTED"

                        stopPreviewViewerCount()
                        stopLiveMonitor()

                        if (userRequestedLive && reconnectAttempts < maxReconnectAttempts) {
                            reconnectAttempts++
                            statusText.text = "RECONNECTING ${reconnectAttempts}/$maxReconnectAttempts..."
                            mainHandler.removeCallbacks(reconnectRunnable)
                            mainHandler.postDelayed(reconnectRunnable, 3000L)
                        } else if (userRequestedLive) {
                            userRequestedLive = false
                            showMessage("Automatic reconnection stopped. Please start LIVE again.")
                        }
                    }
                }

                override fun onAuthError() {
                    runOnUiThread {
                        isConnecting = false
                        isLiveStreaming = false
                        liveButton.text = "LIVE"

                        liveButton.isEnabled =
                            !rtmpAddress.isNullOrEmpty() &&
                            !streamKey.isNullOrEmpty()

                        setLiveButtonColor(Color.RED)
                        statusText.text = "STREAM AUTH ERROR"

                        stopPreviewViewerCount()
                        stopLiveMonitor()
                        userRequestedLive = false
                        mainHandler.removeCallbacks(reconnectRunnable)

                        showMessage(
                            "YouTube stream authentication error"
                        )
                    }
                }

                override fun onAuthSuccess() {
                    runOnUiThread {
                        statusText.text = "STREAM AUTHENTICATED"
                    }
                }
            }

            val mic = MicrophoneSource()
            microphoneSource = mic

            val dsp = AudioDspEffect(
                this,
                onLevelChanged = { level ->
                    runOnUiThread {
                        if (::waveformView.isInitialized) {
                            waveformView.setLevel(level)
                        }
                    }
                },
                onSpectrumChanged = { values ->
                    runOnUiThread {
                        if (::spectrumView.isInitialized) {
                            spectrumView.setSpectrum(values)
                        }
                    }
                }
            )

            audioDspEffect = dsp
            dsp.muted = audioMuted
            muteButton.text = if (audioMuted) "🔇" else "🎙"
            mic.setAudioEffect(dsp)

            val stream = RtmpStream(
                this,
                checker,
                source,
                mic
            )

            rtmpStream = stream

            val videoReady = stream.prepareVideo(
                1280,
                720,
                2500000,
                30,
                rotation = 90
            )

            val audioReady = stream.prepareAudio(
                44100,
                true,
                128000
            )

            if (!videoReady || !audioReady) {
                statusText.text = "STREAM PREPARATION FAILED"
                showMessage(
                    "Camera or microphone preparation failed"
                )
                return
            }

            stream.getGlInterface().setAspectRatioMode(
                AspectRatioMode.Fill
            )

            stream.startPreview(previewView, true)

            streamingPrepared = true
            statusText.text = "PORTRAIT CAMERA READY"

        } catch (e: Exception) {
            statusText.text = "CAMERA SETUP ERROR"
            showMessage("Setup error: ${e.message}")
        }
    }

    private fun setLiveButtonColor(color: Int) {
        liveButton.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(color)
        }
    }

    // AUDIO SETTINGS

    private fun showAudioSettings() {

        val dsp = audioDspEffect

        if (dsp == null) {
            showMessage("Audio system is not ready")
            return
        }

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(8), dp(18), dp(8))
        }

        fun addSwitch(
            title: String,
            initial: Boolean,
            changed: (Boolean) -> Unit
        ) {
            val item = Switch(this).apply {
                text = title
                isChecked = initial
                textSize = 15f
                setTextColor(Color.BLACK)
                setPadding(0, dp(7), 0, dp(7))

                setOnCheckedChangeListener { _, value ->
                    changed(value)
                }
            }
            layout.addView(item)
        }

        fun addSlider(
            title: String,
            initial: Int,
            maximum: Int,
            changed: (Int) -> Unit
        ) {
            val label = TextView(this).apply {
                text = "$title: $initial"
                setTextColor(Color.BLACK)
                textSize = 14f
            }

            val slider = SeekBar(this).apply {
                max = maximum
                progress = initial.coerceIn(0, maximum)

                setOnSeekBarChangeListener(
                    object : SeekBar.OnSeekBarChangeListener {

                        override fun onProgressChanged(
                            bar: SeekBar?,
                            progress: Int,
                            fromUser: Boolean
                        ) {
                            label.text = "$title: $progress"
                            if (fromUser) changed(progress)
                        }

                        override fun onStartTrackingTouch(
                            bar: SeekBar?
                        ) {}

                        override fun onStopTrackingTouch(
                            bar: SeekBar?
                        ) {}
                    }
                )
            }

            layout.addView(label)
            layout.addView(slider)
        }

        addSwitch(
            "Low-level Noise Reduction",
            dsp.noiseSuppression
        ) {
            dsp.noiseSuppression = it
        }

        addSwitch(
            "Noise Gate",
            dsp.noiseGate
        ) {
            dsp.noiseGate = it
        }

        addSwitch(
            "10-Band Equalizer",
            dsp.equalizer
        ) {
            dsp.equalizer = it
        }

        addSlider(
            "Noise Gate Threshold",
            dsp.gateThreshold,
            5000
        ) {
            dsp.gateThreshold = it.coerceAtLeast(100)
        }

        val eqTitle = TextView(this).apply {
            text = "10-BAND FREQUENCY EQUALIZER"
            setTextColor(Color.BLACK)
            textSize = 16f
            setPadding(0, dp(14), 0, dp(6))
        }

        layout.addView(eqTitle)

        val frequencies = AudioDspEffect.BAND_FREQUENCIES

        for (index in frequencies.indices) {

            val frequencyLabel = when (frequencies[index]) {
                1000 -> "1 kHz"
                2000 -> "2 kHz"
                4000 -> "4 kHz"
                8000 -> "8 kHz"
                16000 -> "16 kHz"
                else -> "${frequencies[index]} Hz"
            }

            addSlider(
                frequencyLabel,
                dsp.getBandGain(index),
                100
            ) { value ->
                dsp.setBandGain(index, value)
            }
        }

        val note = TextView(this).apply {
            text = "50 = Neutral | Below 50 = Reduce | Above 50 = Boost"
            setTextColor(Color.DKGRAY)
            textSize = 12f
            setPadding(0, dp(12), 0, dp(5))
        }

        layout.addView(note)

        val scroll = ScrollView(this)
        scroll.addView(layout)

        AlertDialog.Builder(this)
            .setTitle("MICROPHONE & ASMR AUDIO")
            .setView(scroll)
            .setPositiveButton("CLOSE", null)
            .show()
    }

    // MICROPHONE SELECTION

    private fun showMicrophoneSelector() {

        if (isLiveStreaming || isConnecting) {
            showMessage(
                "Stop LIVE before changing microphone. Then restart LIVE."
            )
            return
        }

        val audioManager =
            getSystemService(Context.AUDIO_SERVICE) as AudioManager

        val devices = audioManager.getDevices(
            AudioManager.GET_DEVICES_INPUTS
        )

        if (devices.isEmpty()) {
            showMessage("No microphone found")
            return
        }

        val names = devices.map { device ->

            val type = when (device.type) {
                AudioDeviceInfo.TYPE_BUILTIN_MIC ->
                    "Built-in microphone"

                AudioDeviceInfo.TYPE_WIRED_HEADSET ->
                    "Wired microphone"

                AudioDeviceInfo.TYPE_USB_DEVICE ->
                    "USB microphone"

                AudioDeviceInfo.TYPE_USB_HEADSET ->
                    "USB headset"

                AudioDeviceInfo.TYPE_BLUETOOTH_SCO ->
                    "Bluetooth microphone"

                else ->
                    "Audio input"
            }

            "$type - ${device.productName} (ID ${device.id})"
        }

        AlertDialog.Builder(this)
            .setTitle("SELECT MICROPHONE")
            .setItems(names.toTypedArray()) { _, index ->

                val selected = devices[index]

                val result = microphoneSource
                    ?.setPreferredDevice(selected)

                if (result == true) {
                    showMessage(
                        "Microphone selected: ${names[index]}"
                    )
                } else {
                    showMessage(
                        "Microphone selection could not be confirmed"
                    )
                }
            }
            .setNegativeButton("CANCEL", null)
            .show()
    }

    // START LIVE

    private fun startLiveStreaming(isReconnect: Boolean = false) {

        val address = rtmpAddress
        val key = streamKey

        if (address.isNullOrBlank() || key.isNullOrBlank()) {
            showMessage("First create a YouTube Live Event")
            return
        }

        if (!streamingPrepared || rtmpStream == null) {
            showMessage("Camera is not ready. Please wait.")
            return
        }

        if (!hasPermissions()) {
            showMessage(
                "Camera and microphone permissions required"
            )
            return
        }

        if (!isReconnect) {
            userRequestedLive = true
            reconnectAttempts = 0
        }

        try {
            val endpoint =
                address.trimEnd('/') + "/" + key

            isConnecting = true
            liveButton.text = "..."
            liveButton.isEnabled = false
            statusText.text = "STARTING LIVE..."

            rtmpStream?.startStream(endpoint)

        } catch (e: Exception) {

            isConnecting = false
            userRequestedLive = false
            mainHandler.removeCallbacks(reconnectRunnable)
            liveButton.text = "LIVE"
            liveButton.isEnabled = true

            setLiveButtonColor(Color.RED)
            statusText.text = "START LIVE FAILED"

            stopPreviewViewerCount()

            showMessage("Streaming error: ${e.message}")
        }
    }

    private fun stopLiveStreaming() {

        userRequestedLive = false
        reconnectAttempts = 0
        mainHandler.removeCallbacks(reconnectRunnable)

        try {
            statusText.text = "STOPPING LIVE..."
            liveButton.isEnabled = false
            stopPreviewViewerCount()
            rtmpStream?.stopStream()
        } catch (e: Exception) {
            showMessage("Stop error: ${e.message}")
        }
    }

    // GOOGLE AUTHENTICATION

    private fun connectYouTube() {

        youtubeStatus.text = "Connecting to Google..."
        youtubeButton.text = "CONNECTING..."
        youtubeButton.isEnabled = false

        val request = AuthorizationRequest.builder()
            .setRequestedScopes(listOf(Scope(youtubeScope)))
            .build()

        Identity.getAuthorizationClient(this)
            .authorize(request)
            .addOnSuccessListener { result ->

                if (result.hasResolution()) {

                    val pendingIntent = result.pendingIntent

                    if (pendingIntent != null) {

                        val intentRequest =
                            IntentSenderRequest.Builder(
                                pendingIntent.intentSender
                            ).build()

                        authorizationLauncher.launch(intentRequest)

                    } else {

                        youtubeStatus.text =
                            "Authorization unavailable"

                        youtubeButton.text = "YOUTUBE"
                        youtubeButton.isEnabled = true

                        showMessage(
                            "Google returned no authorization intent"
                        )
                    }

                } else {
                    handleAuthorizationResult(result)
                }
            }
            .addOnFailureListener { error ->

                youtubeStatus.text = "Google connection failed"
                youtubeButton.text = "YOUTUBE"
                youtubeButton.isEnabled = true

                if (error is ApiException) {
                    showMessage(
                        "Google Error Code: ${error.statusCode}"
                    )
                } else {
                    showMessage("${error.message}")
                }
            }
    }

    private fun handleAuthorizationResult(
        result: AuthorizationResult
    ) {

        val token = result.accessToken

        if (token.isNullOrEmpty()) {

            youtubeStatus.text = "Access token not received"
            youtubeButton.text = "YOUTUBE"
            youtubeButton.isEnabled = true

            showMessage(
                "Google did not return an access token"
            )
            return
        }

        youtubeAccessToken = token

        youtubeButton.text = "CHECKING..."
        youtubeButton.isEnabled = false
        youtubeStatus.text = "Checking YouTube channel..."

        checkYouTubeChannel(token)
    }

    // CHECK YOUTUBE CHANNEL

    private fun checkYouTubeChannel(token: String) {

        Thread {

            var connection: HttpURLConnection? = null

            try {
                val url = URL(
                    "https://www.googleapis.com/youtube/v3/channels?part=snippet&mine=true"
                )

                connection =
                    url.openConnection() as HttpURLConnection

                connection.requestMethod = "GET"
                connection.setRequestProperty(
                    "Authorization",
                    "Bearer $token"
                )
                connection.connectTimeout = 15000
                connection.readTimeout = 15000

                val responseCode = connection.responseCode

                val response =
                    if (responseCode in 200..299) {
                        connection.inputStream.bufferedReader().use {
                            it.readText()
                        }
                    } else {
                        connection.errorStream?.bufferedReader()?.use {
                            it.readText()
                        } ?: "YouTube API error: $responseCode"
                    }

                if (responseCode in 200..299) {

                    val json = JSONObject(response)
                    val items = json.getJSONArray("items")

                    if (items.length() > 0) {

                        val channelName = items
                            .getJSONObject(0)
                            .getJSONObject("snippet")
                            .getString("title")

                        runOnUiThread {

                            youtubeStatus.text =
                                "Connected: $channelName"

                            youtubeButton.text =
                                "CREATE LIVE EVENT"

                            youtubeButton.isEnabled = true

                            showMessage(
                                "YouTube connected successfully!"
                            )
                        }

                    } else {

                        runOnUiThread {
                            youtubeStatus.text =
                                "No YouTube channel found"
                            youtubeButton.text = "YOUTUBE"
                            youtubeButton.isEnabled = true
                        }
                    }

                } else {

                    runOnUiThread {
                        youtubeStatus.text =
                            "YouTube API error: $responseCode"
                        youtubeButton.text = "YOUTUBE"
                        youtubeButton.isEnabled = true
                        showMessage(response)
                    }
                }

            } catch (e: Exception) {

                runOnUiThread {
                    youtubeStatus.text = "Connection error"
                    youtubeButton.text = "YOUTUBE"
                    youtubeButton.isEnabled = true
                    showMessage(e.message ?: "Unknown error")
                }

            } finally {
                connection?.disconnect()
            }

        }.start()
    }

    // CREATE LIVE EVENT DIALOG

    private fun showCreateLiveDialog() {

        if (youtubeAccessToken.isNullOrEmpty()) {
            showMessage("First connect your YouTube account")
            return
        }

        val savedSettings = StreamSettingsStore(this).load()

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(15), dp(20), dp(10))
        }

        val titleInput = EditText(this).apply {
            hint = "Live Title"
            setSingleLine(true)
            setText(savedSettings.title)
        }

        layout.addView(titleInput)

        val descriptionInput = EditText(this).apply {
            hint = "Live Description"
            setText(savedSettings.description)
        }

        layout.addView(descriptionInput)

        val privacySpinner = Spinner(this)
        val privacyOptions = listOf(
            "Public",
            "Unlisted",
            "Private"
        )

        privacySpinner.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            privacyOptions
        )

        layout.addView(privacySpinner)
        privacySpinner.setSelection(
            when (savedSettings.privacy) {
                "unlisted" -> 1
                "private" -> 2
                else -> 0
            }
        )

        val audienceLabel = TextView(this).apply {
            text = "Audience (required)"
            setTextColor(Color.BLACK)
            textSize = 14f
            setPadding(0, dp(12), 0, dp(4))
        }
        layout.addView(audienceLabel)

        val audienceSpinner = Spinner(this)
        val audienceOptions = listOf(
            "Select audience",
            "Made for Kids",
            "Not Made for Kids"
        )

        audienceSpinner.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            audienceOptions
        )

        layout.addView(audienceSpinner)
        audienceSpinner.setSelection(
            if (savedSettings.title.isBlank()) 0
            else if (savedSettings.madeForKids) 1 else 2
        )

        val thumbButton = Button(this).apply {
            text = "SELECT THUMBNAIL FROM GALLERY"
            setOnClickListener {
                thumbnailPicker.launch("image/*")
            }
        }

        layout.addView(
            thumbButton,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(44)
            )
        )

        thumbnailLabel = TextView(this).apply {
            text = if (selectedThumbnailUri == null) {
                "No thumbnail selected"
            } else {
                "A thumbnail is already selected"
            }
            setTextColor(Color.DKGRAY)
            textSize = 12f
            setPadding(0, dp(4), 0, dp(4))
        }
        layout.addView(thumbnailLabel)
        val previewThumbButton = Button(this).apply {
            text = "PREVIEW / CHANGE SELECTED THUMBNAIL"
            setOnClickListener {
                val uri = selectedThumbnailUri
                if (uri == null) {
                    showMessage("Select a thumbnail first")
                } else {
                    val image = ImageView(this@MainActivity).apply {
                        setImageURI(uri)
                        adjustViewBounds = true
                        scaleType = ImageView.ScaleType.FIT_CENTER
                    }
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("THUMBNAIL PREVIEW")
                        .setView(image)
                        .setPositiveButton("CHANGE IMAGE") { _, _ -> thumbnailPicker.launch("image/*") }
                        .setNegativeButton("CLOSE", null)
                        .show()
                }
            }
        }
        layout.addView(previewThumbButton, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(44)
        ))

        val dialog = AlertDialog.Builder(this)
            .setTitle("Create YouTube Live")
            .setView(layout)
            .setNegativeButton("CANCEL", null)
            .setPositiveButton("CREATE", null)
            .create()

        dialog.setOnShowListener {

            dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                .setOnClickListener {

                    val title =
                        titleInput.text.toString().trim()

                    val description =
                        descriptionInput.text.toString().trim()

                    if (title.isEmpty()) {
                        titleInput.error = "Enter Live Title"
                        return@setOnClickListener
                    }

                    if (title.length > 100) {
                        titleInput.error =
                            "Maximum 100 characters"
                        return@setOnClickListener
                    }

                    if (audienceSpinner.selectedItemPosition == 0) {
                        showMessage("Please select the audience setting")
                        return@setOnClickListener
                    }

                    val privacy = when (
                        privacySpinner.selectedItemPosition
                    ) {
                        0 -> "public"
                        1 -> "unlisted"
                        else -> "private"
                    }

                    val madeForKids =
                        audienceSpinner.selectedItemPosition == 1

                    StreamSettingsStore(this).save(
                        StreamSettingsStore.Settings(
                            title = title,
                            description = description,
                            privacy = privacy,
                            madeForKids = madeForKids
                        )
                    )

                    dialog.dismiss()

                    createYouTubeLiveEvent(
                        title,
                        description,
                        privacy,
                        madeForKids,
                        selectedThumbnailUri
                    )
                }
        }

        dialog.show()
    }

    // CREATE YOUTUBE BROADCAST AND STREAM

    private fun createYouTubeLiveEvent(
        title: String,
        description: String,
        privacy: String,
        madeForKids: Boolean,
        thumbnailUri: Uri?
    ) {

        val token = youtubeAccessToken

        if (token.isNullOrEmpty()) {
            showMessage("Connect YouTube first")
            return
        }

        youtubeStatus.text = "Creating YouTube Live Event..."
        youtubeButton.isEnabled = false
        youtubeButton.text = "CREATING..."

        Thread {

            try {

                val broadcastBody = JSONObject().apply {

                    put("snippet", JSONObject().apply {
                        put("title", title)
                        put("description", description)
                        put(
                            "scheduledStartTime",
                            Instant.now()
                                .plusSeconds(600)
                                .toString()
                        )
                    })

                    put("status", JSONObject().apply {
                        put("privacyStatus", privacy)
                        put("selfDeclaredMadeForKids", madeForKids)
                    })

                    put("contentDetails", JSONObject().apply {
                        put("enableAutoStart", true)
                        put("enableAutoStop", true)
                        put("enableDvr", true)
                        put("recordFromStart", true)
                    })
                }

                val broadcastResponse = apiPost(
                    "https://www.googleapis.com/youtube/v3/liveBroadcasts?part=snippet,status,contentDetails",
                    token,
                    broadcastBody
                )

                val broadcastId =
                    broadcastResponse.getString("id")

                liveBroadcastId = broadcastId

                val streamBody = JSONObject().apply {

                    put("snippet", JSONObject().apply {
                        put("title", "$title Stream")
                    })

                    put("cdn", JSONObject().apply {
                        put("frameRate", "30fps")
                        put("ingestionType", "rtmp")
                        put("resolution", "720p")
                    })

                    put("contentDetails", JSONObject().apply {
                        put("isReusable", true)
                    })
                }

                val streamResponse = apiPost(
                    "https://www.googleapis.com/youtube/v3/liveStreams?part=snippet,cdn,contentDetails",
                    token,
                    streamBody
                )

                val streamId =
                    streamResponse.getString("id")

                liveStreamId = streamId

                val ingestionInfo = streamResponse
                    .getJSONObject("cdn")
                    .getJSONObject("ingestionInfo")

                val address =
                    ingestionInfo.getString("ingestionAddress")

                val key =
                    ingestionInfo.getString("streamName")

                val bindUrl =
                    "https://www.googleapis.com/youtube/v3/liveBroadcasts/bind" +
                    "?id=${encode(broadcastId)}" +
                    "&streamId=${encode(streamId)}" +
                    "&part=id,snippet,contentDetails"

                apiPost(bindUrl, token, null)

                rtmpAddress = address
                streamKey = key

                var thumbnailMessage = ""

                if (thumbnailUri != null) {
                    try {
                        uploadYouTubeThumbnail(
                            broadcastId,
                            thumbnailUri,
                            token
                        )
                        thumbnailMessage =
                            "\nThumbnail uploaded successfully."
                    } catch (thumbError: Exception) {
                        thumbnailMessage =
                            "\nThumbnail upload failed: ${thumbError.message}"
                    }
                }

                runOnUiThread {

                    youtubeStatus.text =
                        "Live Event Created Successfully"

                    youtubeButton.text =
                        "CREATE LIVE EVENT"

                    youtubeButton.isEnabled = true

                    liveButton.isEnabled = streamingPrepared
                    liveButton.text = "LIVE"

                    monitorButton.isEnabled = true
                    setLiveButtonColor(Color.RED)

                    showMessage(
                        "Live Event created. Press LIVE to send video and audio.$thumbnailMessage"
                    )
                }

            } catch (e: Exception) {

                runOnUiThread {

                    youtubeStatus.text =
                        "Live Event Creation Failed"

                    youtubeButton.text =
                        "CREATE LIVE EVENT"

                    youtubeButton.isEnabled = true

                    showMessage(
                        "YouTube Error: ${e.message}"
                    )
                }
            }

        }.start()
    }

    // Decode and compress selected JPG/PNG into a YouTube-safe JPEG under 2 MB.
    private fun createYouTubeThumbnailBytes(uri: Uri): ByteArray {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            ?: throw IOException("Cannot read selected thumbnail")
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw IOException("Invalid image")

        var sample = 1
        while (bounds.outWidth / sample > 1920 || bounds.outHeight / sample > 1080) sample *= 2
        val options = BitmapFactory.Options().apply { inSampleSize = sample; inPreferredConfig = android.graphics.Bitmap.Config.RGB_565 }
        val bitmap = contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
            ?: throw IOException("Cannot decode selected thumbnail")
        try {
            var quality = 92
            var bytes: ByteArray
            do {
                val output = ByteArrayOutputStream()
                if (!bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, quality, output)) {
                    throw IOException("Thumbnail compression failed")
                }
                bytes = output.toByteArray()
                quality -= 7
            } while (bytes.size > 1_950_000 && quality >= 45)
            if (bytes.size > 2 * 1024 * 1024) throw IOException("Could not compress thumbnail below 2 MB")
            return bytes
        } finally {
            bitmap.recycle()
        }
    }

    // UPLOAD THUMBNAIL TO YOUTUBE

    private fun uploadYouTubeThumbnail(
        videoId: String,
        uri: Uri,
        token: String
    ) {

        val mimeType = "image/jpeg"
        val imageBytes = createYouTubeThumbnailBytes(uri)

        val boundary = "----ASMRLiveStudio${UUID.randomUUID()}"

        val url = URL(
            "https://www.googleapis.com/upload/youtube/v3/thumbnails/set?videoId=${encode(videoId)}"
        )

        val connection = url.openConnection() as HttpURLConnection

        try {

            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.connectTimeout = 30000
            connection.readTimeout = 30000

            connection.setRequestProperty(
                "Authorization",
                "Bearer $token"
            )

            connection.setRequestProperty(
                "Content-Type",
                "multipart/related; boundary=$boundary"
            )

            connection.outputStream.use { output ->

                output.write("--$boundary\r\n".toByteArray(Charsets.UTF_8))

                output.write(
                    "Content-Type: application/json; charset=UTF-8\r\n\r\n"
                        .toByteArray(Charsets.UTF_8)
                )

                output.write("{}\r\n".toByteArray(Charsets.UTF_8))

                output.write("--$boundary\r\n".toByteArray(Charsets.UTF_8))

                output.write(
                    "Content-Type: $mimeType\r\n".toByteArray(Charsets.UTF_8)
                )

                output.write(
                    "Content-Transfer-Encoding: binary\r\n\r\n"
                        .toByteArray(Charsets.UTF_8)
                )

                output.write(imageBytes)

                output.write(
                    "\r\n--$boundary--\r\n".toByteArray(Charsets.UTF_8)
                )

                output.flush()
            }

            val responseCode = connection.responseCode

            val responseText =
                if (responseCode in 200..299) {
                    connection.inputStream.bufferedReader().use {
                        it.readText()
                    }
                } else {
                    connection.errorStream?.bufferedReader()?.use {
                        it.readText()
                    } ?: "HTTP Error $responseCode"
                }

            if (responseCode !in 200..299) {
                throw IOException(
                    "Thumbnail API $responseCode: $responseText"
                )
            }

        } finally {
            connection.disconnect()
        }
    }

    // LIVE CHAT AND VIEWER MONITOR
    // Each feature has its own persisted switch and its own polling loop.

    private fun updateMonitorToggleLabels() {
        if (::viewerToggleButton.isInitialized) {
            viewerToggleButton.text = if (isViewerCountEnabled())
                "VIEWER COUNT: ON (60 SEC)" else "VIEWER COUNT: OFF"
        }
        if (::chatToggleButton.isInitialized) {
            chatToggleButton.text = if (isLiveChatEnabled())
                "LIVE CHAT: ON" else "LIVE CHAT: OFF"
        }
    }

    private fun showLiveMonitor() {
        if (!isLiveStreaming) {
            showMessage("Start LIVE to use Viewer Count and Live Chat")
            return
        }
        syncLiveMonitorFeatures()
        showMessage("Viewer Count and Live Chat can be controlled separately in the menu")
    }

    private fun startLiveMonitor() {
        if (liveMonitorRunning) return
        liveMonitorRunning = true
        monitorQuotaBlocked = false
        chatNextPageToken = null
        liveChatId = null
        chatPollingIntervalMs = 5000L
        chatLines.clear()
        lastViewerRefreshAt = 0L
        viewerRequestRunning = false
        chatRequestRunning = false
        chatIdRequestRunning = false
        syncLiveMonitorFeatures()
    }

    private fun syncLiveMonitorFeatures() {
        if (!liveMonitorRunning) return
        mainHandler.removeCallbacks(chatPollRunnable)
        mainHandler.removeCallbacks(viewerPollRunnable)
        mainHandler.removeCallbacks(chatIdLookupRunnable)

        if (isViewerCountEnabled()) {
            previewViewerCount.visibility = View.VISIBLE
            previewViewerCount.text = "LIVE  |  Viewers: Checking..."
            if (!monitorQuotaBlocked) fetchViewerCount()
        } else {
            previewViewerCount.visibility = View.GONE
        }

        if (isLiveChatEnabled()) {
            liveChatOverlay.visibility = View.VISIBLE
            chatMessagesView = liveChatOverlay
            liveChatOverlay.text = "Connecting to Live Chat..."
            if (!monitorQuotaBlocked) {
                if (liveChatId.isNullOrEmpty()) fetchLiveChatIdOnly()
                else scheduleChatPoll(0L)
            }
        } else {
            liveChatOverlay.visibility = View.GONE
            liveChatOverlay.text = ""
            liveChatId = null
            chatNextPageToken = null
        }
        updateMonitorToggleLabels()
    }

    private fun fetchLiveChatIdOnly() {
        if (!liveMonitorRunning || !isLiveChatEnabled() || monitorQuotaBlocked || chatIdRequestRunning) return
        val token = youtubeAccessToken ?: return
        val broadcastId = liveBroadcastId ?: return
        chatIdRequestRunning = true
        Thread {
            try {
                val url = "https://www.googleapis.com/youtube/v3/liveBroadcasts" +
                    "?part=snippet&id=${encode(broadcastId)}"
                val json = apiGet(url, token)
                val items = json.optJSONArray("items") ?: JSONArray()
                val chatId = if (items.length() > 0) {
                    items.getJSONObject(0).optJSONObject("snippet")?.optString("liveChatId")
                        ?.takeIf { !it.isNullOrBlank() && it != "null" }
                } else null
                runOnUiThread {
                    chatIdRequestRunning = false
                    if (!liveMonitorRunning || !isLiveChatEnabled() || monitorQuotaBlocked) return@runOnUiThread
                    if (chatId != null) {
                        liveChatId = chatId
                        liveChatOverlay.text = "Live Chat connected. Waiting for messages..."
                        scheduleChatPoll(0L)
                    } else {
                        liveChatOverlay.text = "Live Chat is not available yet. Checking again..."
                        mainHandler.postDelayed(chatIdLookupRunnable, 30000L)
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    chatIdRequestRunning = false
                    if (liveMonitorRunning && isLiveChatEnabled()) {
                        if (isQuotaExceeded(e)) blockMonitorForQuota(e)
                        else {
                            liveChatOverlay.text = "Chat connection error. Retrying in 60 seconds..."
                            mainHandler.postDelayed(chatIdLookupRunnable, 60000L)
                        }
                    }
                }
            }
        }.start()
    }

    private val chatIdLookupRunnable = Runnable { fetchLiveChatIdOnly() }

    private fun fetchViewerCount() {
        if (!liveMonitorRunning || !isViewerCountEnabled() || monitorQuotaBlocked || viewerRequestRunning) return
        val token = youtubeAccessToken ?: return
        val broadcastId = liveBroadcastId ?: return
        viewerRequestRunning = true
        Thread {
            try {
                val url = "https://www.googleapis.com/youtube/v3/liveBroadcasts" +
                    "?part=statistics&id=${encode(broadcastId)}"
                val json = apiGet(url, token)
                val items = json.optJSONArray("items") ?: JSONArray()
                val viewers = if (items.length() > 0) {
                    items.getJSONObject(0).optJSONObject("statistics")?.optString("concurrentViewers")
                        ?.takeIf { !it.isNullOrBlank() && it != "null" }
                } else null
                runOnUiThread {
                    viewerRequestRunning = false
                    if (!liveMonitorRunning || !isViewerCountEnabled() || monitorQuotaBlocked) return@runOnUiThread
                    previewViewerCount.text = viewers?.let { "LIVE  |  Viewers: $it" }
                        ?: "LIVE  |  Viewers: Not available yet"
                    lastViewerRefreshAt = System.currentTimeMillis()
                    scheduleViewerRefresh()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    viewerRequestRunning = false
                    if (liveMonitorRunning && isViewerCountEnabled()) {
                        if (isQuotaExceeded(e)) blockMonitorForQuota(e)
                        else {
                            previewViewerCount.text = "LIVE  |  Viewers: Refresh failed"
                            scheduleViewerRefresh()
                        }
                    }
                }
            }
        }.start()
    }

    private fun scheduleViewerRefresh() {
        if (!liveMonitorRunning || !isViewerCountEnabled() || monitorQuotaBlocked) return
        mainHandler.removeCallbacks(viewerPollRunnable)
        mainHandler.postDelayed(viewerPollRunnable, 60000L)
    }

    private val viewerPollRunnable = Runnable { fetchViewerCount() }

    private fun scheduleChatPoll(delayMs: Long) {
        if (!liveMonitorRunning || !isLiveChatEnabled() || monitorQuotaBlocked) return
        mainHandler.removeCallbacks(chatPollRunnable)
        mainHandler.postDelayed(chatPollRunnable, delayMs.coerceAtLeast(0L))
    }

    private val chatPollRunnable = Runnable {
        if (!liveMonitorRunning || !isLiveChatEnabled() || monitorQuotaBlocked) return@Runnable
        val chatId = liveChatId
        val token = youtubeAccessToken
        if (chatId == null || token == null) {
            fetchLiveChatIdOnly()
            return@Runnable
        }
        if (chatRequestRunning) return@Runnable
        chatRequestRunning = true
        Thread {
            try {
                val urlBuilder = StringBuilder(
                    "https://www.googleapis.com/youtube/v3/liveChat/messages" +
                        "?part=snippet,authorDetails&liveChatId=${encode(chatId)}&maxResults=200"
                )
                chatNextPageToken?.takeIf { it.isNotEmpty() }?.let {
                    urlBuilder.append("&pageToken=${encode(it)}")
                }
                val json = apiGet(urlBuilder.toString(), token)
                val items = json.optJSONArray("items") ?: JSONArray()
                val newLines = mutableListOf<String>()
                for (i in 0 until items.length()) {
                    val item = items.optJSONObject(i) ?: continue
                    val author = item.optJSONObject("authorDetails")?.optString("displayName", "Viewer") ?: "Viewer"
                    val message = item.optJSONObject("snippet")?.optString("displayMessage", "") ?: ""
                    if (message.isNotBlank()) newLines.add("$author: $message")
                }
                val nextToken = json.optString("nextPageToken").takeIf { it.isNotBlank() && it != "null" }
                // YouTube's pollingIntervalMillis is a minimum; never poll sooner than it.
                val interval = json.optLong("pollingIntervalMillis", 5000L).coerceAtLeast(5000L)
                runOnUiThread {
                    chatRequestRunning = false
                    if (!liveMonitorRunning || !isLiveChatEnabled() || monitorQuotaBlocked) return@runOnUiThread
                    chatNextPageToken = nextToken
                    newLines.forEach { chatLines.addLast(it) }
                    while (chatLines.size > 100) chatLines.removeFirst()
                    liveChatOverlay.text = if (chatLines.isNotEmpty()) chatLines.joinToString("\n\n")
                        else "No chat messages yet."
                    chatPollingIntervalMs = interval
                    scheduleChatPoll(chatPollingIntervalMs)
                }
            } catch (e: Exception) {
                runOnUiThread {
                    chatRequestRunning = false
                    if (liveMonitorRunning && isLiveChatEnabled()) {
                        if (isQuotaExceeded(e)) blockMonitorForQuota(e)
                        else {
                            liveChatOverlay.text = "Chat refresh failed. Retrying..."
                            scheduleChatPoll(chatPollingIntervalMs.coerceAtLeast(60000L))
                        }
                    }
                }
            }
        }.start()
    }

    private fun isQuotaExceeded(error: Exception): Boolean {
        val message = (error.message ?: "").lowercase()
        return message.contains("quotaexceeded") || message.contains("dailylimitexceeded")
    }

    private fun blockMonitorForQuota(error: Exception) {
        monitorQuotaBlocked = true
        mainHandler.removeCallbacks(chatPollRunnable)
        mainHandler.removeCallbacks(viewerPollRunnable)
        mainHandler.removeCallbacks(chatIdLookupRunnable)
        liveChatOverlay.text = "YouTube API quota exceeded. Chat and Viewer Count paused; stream continues."
        previewViewerCount.text = "Viewer Count paused: API quota exceeded"
        showMessage("YouTube API quota exceeded. Your live stream will continue.")
    }

    private fun stopLiveMonitor() {
        liveMonitorRunning = false
        monitorQuotaBlocked = false
        mainHandler.removeCallbacks(chatPollRunnable)
        mainHandler.removeCallbacks(viewerPollRunnable)
        mainHandler.removeCallbacks(chatIdLookupRunnable)
        chatNextPageToken = null
        liveChatId = null
        viewerRequestRunning = false
        chatRequestRunning = false
        chatIdRequestRunning = false
        chatMessagesView = null
        viewerCountView = null
        if (::liveChatOverlay.isInitialized) {
            liveChatOverlay.visibility = View.GONE
            liveChatOverlay.text = ""
        }
        if (::previewViewerCount.isInitialized) previewViewerCount.visibility = View.GONE
    }

    // YOUTUBE API GET

    private fun apiGet(
        urlString: String,
        token: String
    ): JSONObject {

        val connection =
            URL(urlString).openConnection() as HttpURLConnection

        try {

            connection.requestMethod = "GET"

            connection.setRequestProperty(
                "Authorization",
                "Bearer $token"
            )

            connection.connectTimeout = 20000
            connection.readTimeout = 20000

            val responseCode = connection.responseCode

            val responseText =
                if (responseCode in 200..299) {
                    connection.inputStream.bufferedReader().use {
                        it.readText()
                    }
                } else {
                    connection.errorStream?.bufferedReader()?.use {
                        it.readText()
                    } ?: "HTTP Error: $responseCode"
                }

            if (responseCode !in 200..299) {
                throw IOException(
                    "YouTube API Error $responseCode: $responseText"
                )
            }

            return JSONObject(responseText)

        } finally {
            connection.disconnect()
        }
    }

    // YOUTUBE API POST

    private fun apiPost(
        urlString: String,
        token: String,
        body: JSONObject?
    ): JSONObject {

        val connection =
            URL(urlString).openConnection() as HttpURLConnection

        try {

            connection.requestMethod = "POST"

            connection.setRequestProperty(
                "Authorization",
                "Bearer $token"
            )

            connection.connectTimeout = 20000
            connection.readTimeout = 20000

            if (body != null) {

                connection.doOutput = true

                connection.setRequestProperty(
                    "Content-Type",
                    "application/json"
                )

                connection.outputStream.use {
                    it.write(
                        body.toString()
                            .toByteArray(Charsets.UTF_8)
                    )
                }
            }

            val responseCode = connection.responseCode

            val responseText =
                if (responseCode in 200..299) {
                    connection.inputStream.bufferedReader().use {
                        it.readText()
                    }
                } else {
                    connection.errorStream?.bufferedReader()?.use {
                        it.readText()
                    } ?: "HTTP Error: $responseCode"
                }

            if (responseCode !in 200..299) {
                throw IOException(
                    "YouTube API Error $responseCode: $responseText"
                )
            }

            return if (responseText.isBlank()) {
                JSONObject()
            } else {
                JSONObject(responseText)
            }

        } finally {
            connection.disconnect()
        }
    }

    private fun encode(value: String): String {
        return URLEncoder.encode(value, "UTF-8")
    }

    // TOUCH FOCUS AND AE LOCK

    private fun focusAt(x: Float, y: Float) {

        val activeCamera = cameraSource?.camera

        if (activeCamera == null) {
            statusText.text = "CAMERA NOT READY"
            return
        }

        if (previewView.width <= 0 ||
            previewView.height <= 0
        ) {
            return
        }

        camera = activeCamera

        val factory = SurfaceOrientedMeteringPointFactory(
            previewView.width.toFloat(),
            previewView.height.toFloat()
        )

        val point = factory.createPoint(x, y)

        focusCircle.visibility = View.VISIBLE
        focusCircle.showFocusing(x, y)

        statusText.text = "FOCUSING..."

        val action = FocusMeteringAction.Builder(
            point,
            FocusMeteringAction.FLAG_AF or
                FocusMeteringAction.FLAG_AE
        )
            .disableAutoCancel()
            .build()

        val future = activeCamera.cameraControl
            .startFocusAndMetering(action)

        future.addListener({

            try {

                val result = future.get()

                if (result.isFocusSuccessful) {
                    focusCircle.showLocked(x, y)
                    statusText.text = "FOCUS LOCKED + AE"
                } else {
                    focusCircle.showFailed(x, y)
                    statusText.text = "FOCUS NOT CONFIRMED"
                }

            } catch (_: Exception) {
                focusCircle.showFailed(x, y)
                statusText.text = "FOCUS ERROR"
            }

        }, ContextCompat.getMainExecutor(this))
    }

    // GENERAL

    private fun dp(value: Int): Int {
        return (
            value * resources.displayMetrics.density
        ).toInt()
    }

    private fun showMessage(message: String) {
        Toast.makeText(
            this,
            message,
            Toast.LENGTH_LONG
        ).show()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {

        super.onRequestPermissionsResult(
            requestCode,
            permissions,
            grantResults
        )

        if (requestCode == 100 && hasPermissions()) {
            setupStreaming()
        } else {
            showMessage(
                "Camera and Microphone permissions required"
            )
        }
    }

    override fun onDestroy() {

        userRequestedLive = false
        mainHandler.removeCallbacks(reconnectRunnable)
        stopPreviewViewerCount()
        stopLiveMonitor()

        try {
            rtmpStream?.stopStream()
            rtmpStream?.release()
        } catch (_: Exception) {
        }

        rtmpStream = null
        microphoneSource = null
        audioDspEffect = null
        cameraSource = null
        camera = null

        super.onDestroy()
    }

    // FOCUS INDICATOR

    class FocusCircle(context: Context) : View(context) {

        private var focusX = 0f
        private var focusY = 0f
        private var focusState = "HIDDEN"

        private val paint = Paint().apply {
            style = Paint.Style.STROKE
            strokeWidth = 3f
            isAntiAlias = true
        }

        private val textPaint = Paint().apply {
            color = Color.YELLOW
            textSize = 28f
            textAlign = Paint.Align.CENTER
            isAntiAlias = true
            typeface =
                android.graphics.Typeface.DEFAULT_BOLD
        }

        fun showFocusing(x: Float, y: Float) {
            focusX = x
            focusY = y
            focusState = "FOCUSING"
            invalidate()
        }

        fun showLocked(x: Float, y: Float) {
            focusX = x
            focusY = y
            focusState = "LOCKED"
            invalidate()
        }

        fun showFailed(x: Float, y: Float) {
            focusX = x
            focusY = y
            focusState = "FAILED"
            invalidate()
        }

        fun resetFocusIndicator() {
            focusState = "HIDDEN"
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {

            super.onDraw(canvas)

            if (focusState == "HIDDEN") return

            paint.color =
                if (focusState == "FAILED") {
                    Color.RED
                } else {
                    Color.YELLOW
                }

            canvas.drawCircle(
                focusX,
                focusY,
                45f,
                paint
            )

            canvas.drawLine(
                focusX - 12f,
                focusY,
                focusX + 12f,
                focusY,
                paint
            )

            canvas.drawLine(
                focusX,
                focusY - 12f,
                focusX,
                focusY + 12f,
                paint
            )

            val label = when (focusState) {
                "FOCUSING" -> "FOCUSING"
                "LOCKED" -> "LOCK"
                "FAILED" -> "FAILED"
                else -> ""
            }

            textPaint.color =
                if (focusState == "FAILED") {
                    Color.RED
                } else {
                    Color.YELLOW
                }

            canvas.drawText(
                label,
                focusX,
                focusY + 75f,
                textPaint
            )
        }
    }
}

// MICROPHONE LEVEL WAVEFORM

class AudioWaveformView(context: Context) : View(context) {

    @Volatile
    private var currentLevel = 0f

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.GREEN
        strokeWidth = 4f
        strokeCap = Paint.Cap.ROUND
    }

    fun setLevel(level: Float) {
        currentLevel = level.coerceIn(0f, 1f)
        postInvalidate()
    }

    override fun onDraw(canvas: Canvas) {

        super.onDraw(canvas)

        val centerY = height / 2f
        val amplitude = currentLevel * height * 0.42f

        val bars = 45
        val spacing = width.toFloat() / bars

        for (i in 0 until bars) {

            val position =
                (i - bars / 2f) / (bars / 2f)

            val factor =
                1f - kotlin.math.abs(position) * 0.55f

            val barHeight = amplitude * factor

            val x =
                i * spacing + spacing / 2f

            canvas.drawLine(
                x,
                centerY - barHeight,
                x,
                centerY + barHeight,
                paint
            )
        }
    }
}

// 10-BAND AUDIO SPECTRUM

class AudioSpectrumView(context: Context) : View(context) {

    @Volatile
    private var levels = FloatArray(10)

    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(0, 220, 150)
        style = Paint.Style.FILL
    }

    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 9f * resources.displayMetrics.density
        textAlign = Paint.Align.CENTER
    }

    private val labels = arrayOf(
        "31",
        "62",
        "125",
        "250",
        "500",
        "1K",
        "2K",
        "4K",
        "8K",
        "16K"
    )

    fun setSpectrum(values: FloatArray) {
        if (values.size < 10) return
        levels = values.copyOf()
        postInvalidate()
    }

    override fun onDraw(canvas: Canvas) {

        super.onDraw(canvas)

        if (width <= 0 || height <= 0) return

        val count = 10
        val cellWidth = width.toFloat() / count
        val labelHeight = dp(13).toFloat()
        val availableHeight = height - labelHeight - dp(3)

        val barWidth = cellWidth * 0.55f

        for (i in 0 until count) {

            val level = levels[i].coerceIn(0f, 1f)

            val barHeight =
                level * availableHeight * 0.90f

            val centerX =
                cellWidth * i + cellWidth / 2f

            val left = centerX - barWidth / 2f
            val right = centerX + barWidth / 2f

            val bottom = availableHeight
            val top = bottom - barHeight

            canvas.drawRoundRect(
                left,
                top,
                right,
                bottom,
                dp(3).toFloat(),
                dp(3).toFloat(),
                barPaint
            )

            canvas.drawText(
                labels[i],
                centerX,
                height - dp(2).toFloat(),
                textPaint
            )
        }
    }

    private fun dp(value: Int): Int {
        return (
            value * resources.displayMetrics.density
        ).toInt()
    }
}
