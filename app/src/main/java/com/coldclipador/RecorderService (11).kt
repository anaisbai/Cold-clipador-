package com.coldclipador

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.ContentValues
import android.content.Intent
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.widget.Toast
import android.provider.MediaStore
import android.util.DisplayMetrics
import android.view.Surface
import android.view.WindowManager
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.content.pm.PackageManager
import java.io.File
import java.io.FileInputStream

class RecorderService : Service() {
    private var projection: MediaProjection? = null
    private var recorder: MediaRecorder? = null
    private var internalAudioCapture: InternalAudioCapture? = null
    private var internalAudioFile: File? = null
    private var display: VirtualDisplay? = null
    private var outputFile: File? = null
    private var paused = false
    private var isRecordingStarted = false
    private var clipMode = CLIP_MANUAL
    private var selectedAudioMode = AUDIO_MIC
    private var recoveryEnabled = true
    private var thermalListener: PowerManager.OnThermalStatusChangedListener? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var appControlCheckRunning = false
    @Volatile private var appControlPollingEnabled = false
    private val appControlPoll = object : Runnable {
        override fun run() {
            if (!appControlPollingEnabled) return
            if (appControlCheckRunning) {
                mainHandler.postDelayed(this, APP_CONTROL_POLL_INTERVAL_MS)
                return
            }
            appControlCheckRunning = true
            Thread {
                val active = SupabaseAppControl.isAppActive(this@RecorderService)
                mainHandler.post {
                    appControlCheckRunning = false
                    if (!appControlPollingEnabled) return@post
                    if (active == false) {
                        appControlPollingEnabled = false
                        mainHandler.removeCallbacks(this)
                        Toast.makeText(
                            this@RecorderService,
                            "Cold Clipador desativado pelo painel de controle.",
                            Toast.LENGTH_LONG
                        ).show()
                        stopRecording()
                    } else {
                        mainHandler.postDelayed(this, APP_CONTROL_POLL_INTERVAL_MS)
                    }
                }
            }.start()
        }
    }
    private var overlayRoot: View? = null
    private var overlayControls: LinearLayout? = null
    private var overlayTimer: TextView? = null
    private var recordingStartedAt = 0L
    private var pausedDuration = 0L
    private var pauseStartedAt = 0L
    private var timerRunnable: Runnable? = null
    private var videoWidth = 0
    private var videoHeight = 0
    private var videoFps = 30
    private var videoBitrate = 5_000_000
    private var outputDirectory: File? = null
    // Somente segmentos já finalizados entram na lista; rollingActiveFile é o arquivo atual.
    private val rollingSegments = mutableListOf<File>()
    private var rollingActiveFile: File? = null
    private var rollingPendingFile: File? = null
    private var rollingSequence = 0L
    private var pendingSaves = 0
    private val rollingLock = Any()
    private val rollingFileUseCounts = mutableMapOf<String, Int>()
    private data class RollingSaveRequest(val clickElapsedMs: Long, val audioFile: File?, val audioEndUs: Long)
    private val rollingSaveRequests = mutableListOf<RollingSaveRequest>()
    private val rollingSegmentLimit = 24
    private val saveExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()
    private var resetBubble: Runnable? = null
    private var manualAudioShiftUs = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP, ACTION_STOP_ALL -> stopRecording()
            ACTION_PAUSE -> pauseRecording()
            ACTION_RESUME -> resumeRecording()
            ACTION_START -> {
                appControlPollingEnabled = true
                mainHandler.removeCallbacks(appControlPoll)
                appControlPoll.run()
                startForeground(NOTIFICATION_ID, notification("Preparando gravação"))
                val code = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
                @Suppress("DEPRECATION")
                val data = intent.getParcelableExtra<Intent>(EXTRA_RESULT_DATA)
                if (data != null) startCapture(code, data, intent)
            }
        }
        return START_NOT_STICKY
    }

    private fun startCapture(resultCode: Int, data: Intent, config: Intent) {
        try {
            val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            projection = manager.getMediaProjection(resultCode, data)

            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            (getSystemService(WINDOW_SERVICE) as WindowManager).defaultDisplay.getRealMetrics(metrics)

            val requestedHeight = config.getIntExtra(EXTRA_HEIGHT, 720)
            val requestedFps = config.getIntExtra(EXTRA_FPS, 60)
            val requestedBitrate = config.getIntExtra(EXTRA_BITRATE, 6)
            val lowPower = config.getBooleanExtra(EXTRA_LOW_POWER, true)
            val audioMode = config.getStringExtra(EXTRA_AUDIO) ?: AUDIO_MIC
            selectedAudioMode = audioMode
            clipMode = config.getStringExtra(EXTRA_CLIP_MODE) ?: CLIP_MANUAL
            require(audioMode != AUDIO_INTERNAL || Build.VERSION.SDK_INT >= 29) { "Áudio interno requer Android 10 ou superior." }
            if (audioMode == AUDIO_INTERNAL) {
                check(checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                    "Permissão de áudio não concedida. Autorize o acesso ao microfone/áudio."
                }
                android.util.Log.i("ColdClip", "Iniciando captura de áudio interno; SDK=${Build.VERSION.SDK_INT}")
            }
            val showThermalWarnings = config.getBooleanExtra(EXTRA_TEMP_WARNING, true)
            recoveryEnabled = config.getBooleanExtra(EXTRA_RECOVERY, true)
            val effectiveHeight = if (lowPower) minOf(requestedHeight, 720) else requestedHeight
            // Preserva a taxa de quadros escolhida pelo usuário também no modo CLIP,
            // inclusive com economia de energia; o encoder informa o máximo suportado.
            val effectiveFps = requestedFps
            val effectiveBitrate = if (clipMode == CLIP_30_SECONDS || lowPower) {
                minOf(requestedBitrate, 5)
            } else requestedBitrate

            // Sempre grava em paisagem; 720p/1080p é o lado menor
            val longSide = maxOf(metrics.widthPixels, metrics.heightPixels)
            val shortSide = minOf(metrics.widthPixels, metrics.heightPixels)
            val (width, height, supportedFps) = pickVideoConfig(longSide, shortSide, effectiveHeight, effectiveFps)
            if (height < effectiveHeight || supportedFps < effectiveFps) {
                Toast.makeText(this, "Seu aparelho não suporta essa opção. Gravando em ${width}x$height a $supportedFps FPS.", Toast.LENGTH_LONG).show()
            }

            val outputDir = getExternalFilesDir("Recordings") ?: filesDir
            outputDirectory = outputDir
            videoWidth = width.coerceAtLeast(2)
            videoHeight = height.coerceAtLeast(2)
            videoFps = supportedFps
            videoBitrate = effectiveBitrate * 1_000_000
            outputFile = File(outputDir, "coldclip_${System.currentTimeMillis()}.mp4")
            getSharedPreferences("recording", MODE_PRIVATE).edit()
                .putString("last_output_path", if (recoveryEnabled) outputFile?.absolutePath else null)
                .putBoolean("recording_was_active", recoveryEnabled).apply()

            recorder = createPreparedRecorder(outputFile!!, clipMode == CLIP_30_SECONDS)
            if (clipMode == CLIP_30_SECONDS) configureRollingRecorder(recorder!!, outputFile!!)

            val surface: Surface = recorder!!.surface
            projectionCallback = object : MediaProjection.Callback() {
                override fun onStop() { stopRecording() }
            }
            projection?.registerCallback(projectionCallback!!, mainHandler)
            display = projection?.createVirtualDisplay(
                "ColdClipador", width, height, metrics.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surface, null, null
            )
            paused = false
            isRecordingStarted = false
            pausedDuration = 0L
            pauseStartedAt = 0L
            if (clipMode == CLIP_30_SECONDS) {
                recorder?.start()
                isRecordingStarted = true
                recordingStartedAt = SystemClock.elapsedRealtime()
                // setNextOutputFile é armado somente depois de start(): alguns
                // MediaRecorder lançam IllegalStateException se chamado antes.
                armFirstRollingOutput()
                if (audioMode == AUDIO_INTERNAL) startInternalAudioSafely(outputDir)
            }
            // Attach the floating control after capture has started. Some devices
            // need more time before WindowManager accepts an application overlay.
            showFloatingControls()
            if (clipMode == CLIP_30_SECONDS) {
                listOf(500L, 1200L, 2500L, 5000L, 8000L).forEachIndexed { index, delay ->
                    mainHandler.postDelayed({
                        if (overlayRoot == null && projection != null && isRecordingStarted &&
                            Build.VERSION.SDK_INT >= 23 && android.provider.Settings.canDrawOverlays(this)) {
                            showFloatingControls()
                            if (overlayRoot == null && index == 3) {
                                updateNotification("Bolinha CLIP não apareceu • tente parar e iniciar a captura novamente")
                            }
                        }
                    }, delay)
                }
            }
            if (showThermalWarnings) monitorThermalState()
            updateNotification(if (clipMode == CLIP_30_SECONDS) "Buffer contínuo • toque em CLIP para salvar os últimos 30 s" else "Pronto • toque em REC para começar")
        } catch (error: Exception) {
            android.util.Log.e("ColdClip", "Falha ao iniciar captura", error)
            val detail = error.message ?: error.javaClass.simpleName
            mainHandler.post {
                Toast.makeText(this, "Falha ao iniciar CLIP: $detail", Toast.LENGTH_LONG).show()
                updateNotification("Falha ao iniciar captura: $detail")
            }
            stopRecording()
        }
    }


    /** Escolhe o primeiro tamanho/FPS que o codificador H.264 declara suportar. */
    private fun pickVideoConfig(longSide: Int, shortSide: Int, wanted: Int, fps: Int): Triple<Int, Int, Int> {
        fun native(h: Int) = Pair((longSide * h / shortSide) / 2 * 2, h)
        fun standard(h: Int) = when {
            h >= 1080 -> Pair(1920, 1080)
            h >= 720 -> Pair(1280, 720)
            else -> Pair(854, 480)
        }
        val sizes = listOf(wanted, 720, 480).filter { it <= wanted }
            .flatMap { listOf(native(it), standard(it)) }
            .filter { it.first <= 1920 }
        val encoders = android.media.MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS).codecInfos
            .filter { info -> info.isEncoder && info.supportedTypes.any { it.equals("video/avc", true) } }
            .mapNotNull { it.getCapabilitiesForType("video/avc").videoCapabilities }
        for ((w, h) in sizes) {
            for (rate in listOf(fps, 30).filter { it <= fps }) {
                if (encoders.any { it.areSizeAndRateSupported(w, h, rate.toDouble()) }) return Triple(w, h, rate)
            }
        }
        return Triple(1280, 720, 30)
    }

    /**
     * O modo de 30 segundos usa uma única View circular como janela flutuante.
     * Não inclui cronômetro nem controles de pausa/parada: cada toque salva o clipe.
     */
    private fun showClipFloatingBubble() {
        if (clipMode != CLIP_30_SECONDS || !isRecordingStarted || projection == null) return
        if (Build.VERSION.SDK_INT < 23 || !android.provider.Settings.canDrawOverlays(this)) {
            updateNotification("Permissão de sobreposição indisponível para mostrar CLIP")
            return
        }

        // Remove qualquer janela antiga do modo de clipe antes de criar a nova bolinha.
        try {
            overlayRoot?.let { oldView ->
                (getSystemService(WINDOW_SERVICE) as WindowManager).removeView(oldView)
            }
        } catch (_: Exception) { }
        overlayRoot = null
        overlayControls = null
        overlayTimer = null

        try {
            val wm = getSystemService(WINDOW_SERVICE) as WindowManager
            val density = resources.displayMetrics.density
            val size = (58 * density).toInt()
            val bubble = TextView(this).apply {
                text = "CLIP"
                textSize = 13f
                typeface = android.graphics.Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.rgb(111, 76, 180))
                    setStroke((2 * density).toInt(), Color.WHITE)
                }
                elevation = 8 * density
                contentDescription = "Salvar os últimos 30 segundos"
                isClickable = true
                isFocusable = false
                setOnClickListener {
                    // Resposta imediata; o salvamento começa logo após desenhar.
                    setBubble("...", Color.rgb(111, 76, 180))
                    mainHandler.postDelayed({ saveRollingClip() }, 32L)
                }
            }

            val windowType = if (Build.VERSION.SDK_INT >= 26) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            }
            val params = WindowManager.LayoutParams(
                size,
                size,
                windowType,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.END
                x = (14 * density).toInt()
                y = (220 * density).toInt()
            }

            var downX = 0f
            var downY = 0f
            var initialX = 0
            var initialY = 0
            var dragging = false
            val touchSlop = android.view.ViewConfiguration.get(this).scaledTouchSlop
            bubble.setOnTouchListener { view, event ->
                when (event.action) {
                    android.view.MotionEvent.ACTION_DOWN -> {
                        downX = event.rawX
                        downY = event.rawY
                        initialX = params.x
                        initialY = params.y
                        dragging = false
                        true
                    }
                    android.view.MotionEvent.ACTION_MOVE -> {
                        val dx = event.rawX - downX
                        val dy = event.rawY - downY
                        if (kotlin.math.abs(dx) > touchSlop || kotlin.math.abs(dy) > touchSlop) dragging = true
                        if (dragging) {
                            params.x = (initialX - dx.toInt()).coerceAtLeast(0)
                            params.y = (initialY + dy.toInt()).coerceAtLeast(0)
                            try { wm.updateViewLayout(view, params) } catch (_: Exception) { }
                        }
                        true
                    }
                    android.view.MotionEvent.ACTION_UP -> {
                        if (!dragging) view.performClick()
                        true
                    }
                    android.view.MotionEvent.ACTION_CANCEL -> true
                    else -> true
                }
            }

            wm.addView(bubble, params)
            overlayRoot = bubble
            updateNotification("CLIP ativo • toque na bolinha para salvar os últimos 30 segundos")
        } catch (error: Exception) {
            overlayRoot = null
            val detail = error.message ?: error.javaClass.simpleName
            Toast.makeText(this, "Falha ao criar a nova bolinha CLIP: $detail", Toast.LENGTH_LONG).show()
            updateNotification("Falha ao exibir CLIP: $detail")
        }
    }

    /** Mostra o estado na bolinha; com resetAfter > 0, volta para CLIP depois. */
    private fun setBubble(label: String, color: Int, resetAfter: Long = 0L) {
        val bubble = overlayRoot as? TextView ?: return
        resetBubble?.let { mainHandler.removeCallbacks(it) }
        resetBubble = null
        bubble.text = label
        bubble.textSize = if (label == "CLIP") 13f else 26f
        (bubble.background as? GradientDrawable)?.setColor(color)
        if (resetAfter > 0L) {
            resetBubble = Runnable { setBubble("CLIP", Color.rgb(111, 76, 180)) }
                .also { mainHandler.postDelayed(it, resetAfter) }
        }
    }

    private fun showClipResult(saved: Boolean) {
        if (saved) setBubble("✓", Color.rgb(30, 160, 70), 1500L)
        else setBubble("✕", Color.rgb(200, 40, 40), 2500L)
    }

    private fun showFloatingControls() {
        if (overlayRoot != null) return
        if (clipMode == CLIP_30_SECONDS) {
            showClipFloatingBubble()
            return
        }
        if (Build.VERSION.SDK_INT < 23 || !android.provider.Settings.canDrawOverlays(this)) {
            if (clipMode == CLIP_30_SECONDS) {
                Toast.makeText(this, "Ative a permissão 'Sobrepor a outros apps' para mostrar a bolinha CLIP.", Toast.LENGTH_LONG).show()
            }
            return
        }
        try {
            val wm = getSystemService(WINDOW_SERVICE) as WindowManager
            val root = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(8, 8, 8, 8)
                setBackgroundColor(Color.argb(210, 25, 25, 25))
            }
            val bubble = TextView(this).apply {
                text = if (clipMode == CLIP_MANUAL) "REC" else "CLIP"
                textSize = 16f
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.rgb(190, 35, 45))
                }
                contentDescription = "Controles de gravação"
                setOnClickListener {
                    if (clipMode == CLIP_MANUAL && !isRecordingStarted) {
                        startManualRecording()
                    } else if (clipMode == CLIP_30_SECONDS) {
                        saveRollingClip()
                    } else {
                        overlayControls?.let { controls ->
                            controls.visibility = if (controls.visibility == View.VISIBLE) View.GONE else View.VISIBLE
                        }
                    }
                }
            }
            val timer = TextView(this).apply {
                text = "00:00"
                textSize = 14f
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                setPadding(4, 6, 4, 6)
            }
            val controls = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                visibility = View.GONE
            }
            val pause = Button(this).apply {
                text = "Pausar"
                setOnClickListener {
                    if (paused) {
                        resumeRecording()
                        text = "Pausar"
                    } else {
                        pauseRecording()
                        text = "Continuar"
                    }
                }
            }
            val stop = Button(this).apply {
                text = "Parar e salvar"
                setOnClickListener {
                    if (clipMode == CLIP_MANUAL) stopAndSaveManualTake() else stopRecording()
                }
            }
            if (clipMode == CLIP_MANUAL) {
                controls.addView(pause)
                controls.addView(stop)
            }
            val bubbleSize = (56 * resources.displayMetrics.density).toInt()
            root.addView(bubble, LinearLayout.LayoutParams(bubbleSize, bubbleSize))
            root.addView(timer)
            if (clipMode == CLIP_MANUAL) root.addView(controls)
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY else WindowManager.LayoutParams.TYPE_PHONE,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.END
                x = 16
                y = 180
            }
            var startX = 0
            var startY = 0
            var touchX = 0f
            var touchY = 0f
            bubble.setOnTouchListener { view, event ->
                when (event.action) {
                    android.view.MotionEvent.ACTION_DOWN -> {
                        startX = params.x
                        startY = params.y
                        touchX = event.rawX
                        touchY = event.rawY
                        true
                    }
                    android.view.MotionEvent.ACTION_MOVE -> {
                        params.x = (startX - (event.rawX - touchX).toInt()).coerceAtLeast(0)
                        params.y = (startY + (event.rawY - touchY).toInt()).coerceAtLeast(0)
                        try { wm.updateViewLayout(root, params) } catch (_: Exception) { }
                        true
                    }
                    android.view.MotionEvent.ACTION_UP -> {
                        if (kotlin.math.abs(event.rawX - touchX) < 8f && kotlin.math.abs(event.rawY - touchY) < 8f) view.performClick()
                        true
                    }
                    else -> true
                }
            }
            wm.addView(root, params)
            overlayRoot = root
            overlayControls = controls
            overlayTimer = timer
            if (isRecordingStarted) startOverlayTimer()
        } catch (error: Exception) {
            removeFloatingControls()
            if (clipMode == CLIP_30_SECONDS) {
                Toast.makeText(this, "Não foi possível exibir a bolinha CLIP: ${error.message ?: "erro do Android"}", Toast.LENGTH_LONG).show()
                updateNotification("Falha ao exibir a bolinha CLIP • verifique a permissão de sobreposição")
            }
        }
    }

    private fun startOverlayTimer() {
        timerRunnable?.let { mainHandler.removeCallbacks(it) }
        val task = object : Runnable {
            override fun run() {
                val now = SystemClock.elapsedRealtime()
                val activePause = if (paused && pauseStartedAt > 0L) now - pauseStartedAt else 0L
                val elapsed = ((now - recordingStartedAt - pausedDuration - activePause) / 1000L).coerceAtLeast(0L)
                val minutes = elapsed / 60L
                val seconds = elapsed % 60L
                overlayTimer?.text = String.format(java.util.Locale.getDefault(), "%02d:%02d", minutes, seconds)
                mainHandler.postDelayed(this, 500L)
            }
        }
        timerRunnable = task
        mainHandler.post(task)
    }

    private fun updateOverlayPauseButton() {
        val controls = overlayControls ?: return
        if (controls.childCount > 0 && controls.getChildAt(0) is Button) {
            (controls.getChildAt(0) as Button).text = if (paused) "Continuar" else "Pausar"
        }
    }

    private fun removeFloatingControls() {
        try {
            overlayRoot?.let { (getSystemService(WINDOW_SERVICE) as WindowManager).removeView(it) }
        } catch (_: Exception) { }
        timerRunnable?.let { mainHandler.removeCallbacks(it) }
        timerRunnable = null
        overlayRoot = null
        overlayControls = null
        overlayTimer = null
    }

    private fun monitorThermalState() {
        if (Build.VERSION.SDK_INT < 29) return
        val power = getSystemService(POWER_SERVICE) as PowerManager
        thermalListener = PowerManager.OnThermalStatusChangedListener { status ->
            if (status >= PowerManager.THERMAL_STATUS_SEVERE) {
                updateNotification("Temperatura alta: considere pausar a gravação")
            } else if (status >= PowerManager.THERMAL_STATUS_MODERATE) {
                updateNotification("Aparelho aquecendo • monitore o desempenho")
            }
        }
        power.addThermalStatusListener(mainExecutor, thermalListener!!)
    }

    private fun pauseRecording() {
        if (Build.VERSION.SDK_INT >= 24 && recorder != null && isRecordingStarted && !paused && clipMode == CLIP_MANUAL) {
            try {
                recorder?.pause()
                paused = true
                pauseStartedAt = SystemClock.elapsedRealtime()
                updateOverlayPauseButton()
                updateNotification("Gravação pausada")
                Toast.makeText(this, "Gravação pausada", Toast.LENGTH_SHORT).show()
            } catch (_: Exception) {
                Toast.makeText(this, "Não foi possível pausar a gravação neste dispositivo.", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun resumeRecording() {
        if (Build.VERSION.SDK_INT >= 24 && recorder != null && isRecordingStarted && paused && clipMode == CLIP_MANUAL) {
            try {
                recorder?.resume()
                pausedDuration += (SystemClock.elapsedRealtime() - pauseStartedAt).coerceAtLeast(0L)
                pauseStartedAt = 0L
                paused = false
                updateOverlayPauseButton()
                updateNotification("Gravação em andamento")
                Toast.makeText(this, "Gravação continuada", Toast.LENGTH_SHORT).show()
            } catch (_: Exception) {
                Toast.makeText(this, "Não foi possível continuar a gravação.", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun createPreparedRecorder(file: File, rolling: Boolean = false): MediaRecorder {
        val result = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(this) else MediaRecorder()
        result.apply {
            setVideoSource(MediaRecorder.VideoSource.SURFACE)
            if (selectedAudioMode == AUDIO_MIC) setAudioSource(MediaRecorder.AudioSource.MIC)
            setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            setVideoEncoder(MediaRecorder.VideoEncoder.H264)
            if (selectedAudioMode == AUDIO_MIC) setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            setVideoSize(videoWidth.coerceAtLeast(2), videoHeight.coerceAtLeast(2))
            setVideoFrameRate(videoFps)
            setVideoEncodingBitRate(videoBitrate)
            if (selectedAudioMode == AUDIO_MIC) setAudioEncodingBitRate(128_000)
            if (rolling) setMaxFileSize(32L * 1024L * 1024L)
            setOutputFile(file.absolutePath)
            prepare()
        }
        return result
    }

    /**
     * Finaliza apenas a tomada manual atual. Mantém a projeção e a bolinha
     * ativas, preparando um novo arquivo para a próxima gravação.
     */
    private fun stopAndSaveManualTake() {
        if (clipMode != CLIP_MANUAL || recorder == null) return
        timerRunnable?.let { mainHandler.removeCallbacks(it) }
        timerRunnable = null
        val hadRecording = isRecordingStarted
        try { internalAudioCapture?.stop() } catch (e: Exception) {
            android.util.Log.e("ColdClip", "Falha ao finalizar captura de áudio interno (Manual)", e)
        }
        internalAudioCapture = null
        try {
            if (hadRecording) recorder?.stop()
        } catch (_: Exception) { }
        try { recorder?.release() } catch (_: Exception) { }
        recorder = null
        if (hadRecording) {
            internalAudioFile?.let { audio ->
                val video = outputFile
                android.util.Log.i("ColdClip", "Manual: áudio=" + audio.length() + " bytes; vídeo=" + (video?.length() ?: 0L) + " bytes")
                try {
                    if (video != null) Mp4AudioMuxer.merge(video, audio, 0L, manualAudioShiftUs)
                } catch (e: Exception) {
                    android.util.Log.e("ColdClip", "Falha no merge de áudio (Manual)", e)
                    mainHandler.post {
                        Toast.makeText(this, "Falha ao juntar áudio: " + (e.message ?: "erro desconhecido"), Toast.LENGTH_LONG).show()
                        updateNotification("Falha ao juntar áudio interno")
                    }
                }
            }
            val saved = outputFile?.let { publishToGallery(it) } ?: false
            Toast.makeText(
                this,
                if (saved) "Gravação salva. Toque em REC para gravar novamente."
                else "Não foi possível salvar a gravação.",
                Toast.LENGTH_LONG
            ).show()
        }
        internalAudioFile = null
        manualAudioShiftUs = 0L
        paused = false
        isRecordingStarted = false
        pausedDuration = 0L
        pauseStartedAt = 0L
        try {
            val nextFile = File(outputDirectory ?: filesDir, "coldclip_${System.currentTimeMillis()}.mp4")
            val nextRecorder = createPreparedRecorder(nextFile)
            display?.setSurface(nextRecorder.surface)
            outputFile = nextFile
            recorder = nextRecorder
            overlayTimer?.text = "00:00"
            updateOverlayPauseButton()
            overlayControls?.visibility = View.GONE
            updateNotification("Pronto • toque em REC para começar")
            getSharedPreferences("recording", MODE_PRIVATE).edit()
                .putString("last_output_path", if (recoveryEnabled) nextFile.absolutePath else null)
                .putBoolean("recording_was_active", recoveryEnabled).apply()
        } catch (_: Exception) {
            Toast.makeText(this, "Não foi possível preparar a próxima gravação.", Toast.LENGTH_LONG).show()
            stopRecording()
        }
    }

    private fun startManualRecording() {
        if (clipMode != CLIP_MANUAL || isRecordingStarted || recorder == null) return
        try {
            var audioStartNs = 0L
            if (selectedAudioMode == AUDIO_INTERNAL && projection != null) {
                internalAudioFile = File(outputFile?.parentFile ?: filesDir, "coldclip_audio_${System.currentTimeMillis()}.m4a")
                val capture = InternalAudioCapture(projection!!, internalAudioFile!!)
                capture.start()
                internalAudioCapture = capture
                audioStartNs = capture.startNanos()
            }
            recorder?.start()
            val videoStartNs = System.nanoTime()
            manualAudioShiftUs = if (audioStartNs != 0L) (audioStartNs - videoStartNs) / 1000L else 0L
            isRecordingStarted = true
            paused = false
            recordingStartedAt = SystemClock.elapsedRealtime()
            pausedDuration = 0L
            pauseStartedAt = 0L
            startOverlayTimer()
            updateNotification("Gravando • toque nos controles para pausar ou salvar")
            Toast.makeText(this, "Gravação iniciada", Toast.LENGTH_SHORT).show()
        } catch (_: Exception) {
            Toast.makeText(this, "Não foi possível iniciar a gravação.", Toast.LENGTH_LONG).show()
            stopRecording()
        }
    }

    /**
     * Mantém vários arquivos curtos em rotação. O MediaRecorder troca para o
     * próximo arquivo ao atingir o limite, sem interromper a projeção da tela.
     */
    /**
     * Mantém o MediaRecorder ativo e alterna arquivos pequenos usando
     * setNextOutputFile. A lista contém apenas arquivos já finalizados.
     */
    private fun configureRollingRecorder(target: MediaRecorder, firstFile: File) {
        synchronized(rollingLock) {
            rollingSegments.clear()
            rollingSaveRequests.clear()
            rollingFileUseCounts.clear()
            rollingActiveFile = firstFile
        }
        rollingPendingFile = File(firstFile.parentFile, "rolling_${System.currentTimeMillis()}_${rollingSequence++}.mp4")
        target.setMaxFileSize(2L * 1024L * 1024L)
        target.setOnInfoListener { active, what, _ ->
            if (what == MediaRecorder.MEDIA_RECORDER_INFO_NEXT_OUTPUT_FILE_STARTED) {
                val started = rollingPendingFile
                val finished = rollingActiveFile
                synchronized(rollingLock) {
                    if (finished != null && finished.exists() && finished.length() > 0L) {
                        rollingSegments.add(finished)
                    }
                    rollingActiveFile = started
                    while (rollingSegments.size > rollingSegmentLimit) {
                        val removable = rollingSegments.firstOrNull {
                            (rollingFileUseCounts[it.absolutePath] ?: 0) == 0
                        } ?: break
                        rollingSegments.remove(removable)
                        removable.delete()
                    }
                }
                val next = File(outputDirectory ?: filesDir, "rolling_${System.currentTimeMillis()}_${rollingSequence++}.mp4")
                rollingPendingFile = next
                try {
                    active.setNextOutputFile(next)
                    dispatchPendingRollingSaves(SystemClock.elapsedRealtime())
                } catch (error: Exception) {
                    android.util.Log.e("ColdClip", "Falha ao preparar segmento seguinte", error)
                    updateNotification("Falha ao preparar próximo segmento do buffer")
                }
            }
        }
    }

    /** Arma o próximo arquivo depois que o MediaRecorder já entrou em gravação. */
    private fun armFirstRollingOutput() {
        val next = rollingPendingFile ?: return
        try {
            recorder?.setNextOutputFile(next)
        } catch (error: Exception) {
            android.util.Log.e("ColdClip", "Falha ao armar primeiro segmento do buffer", error)
            updateNotification("Falha ao preparar buffer contínuo: ${error.message ?: error.javaClass.simpleName}")
            throw error
        }
    }

    /** Entrega cada toque ao worker somente depois que o segmento do toque foi fechado. */
    private fun dispatchPendingRollingSaves(boundaryElapsedMs: Long) {
        val jobs = mutableListOf<Pair<RollingSaveRequest, List<File>>>()
        synchronized(rollingLock) {
            if (rollingSaveRequests.isEmpty()) return
            val snapshot = rollingSegments.filter { it.exists() && it.length() > 0L }.toList()
            if (snapshot.isEmpty()) return
            val requests = rollingSaveRequests.toList()
            rollingSaveRequests.clear()
            requests.forEach { request ->
                snapshot.forEach { file ->
                    rollingFileUseCounts[file.absolutePath] = (rollingFileUseCounts[file.absolutePath] ?: 0) + 1
                }
                jobs.add(request to snapshot)
            }
            pendingSaves += jobs.size
        }
        jobs.forEach { (request, segments) ->
            saveExecutor.execute {
                val full = File(outputDirectory ?: filesDir, "rolling_full_${System.currentTimeMillis()}_${rollingSequence++}.mp4")
                val clip = File(outputDirectory ?: filesDir, "coldclip_${System.currentTimeMillis()}_${rollingSequence++}.mp4")
                var saved = false
                var errorMessage: String? = null
                try {
                    check(segments.sumOf { it.length() } > 0L) { "O buffer ainda não tem segmentos gravados." }
                    Mp4SegmentMerger.merge(segments, full)
                    val afterTapUs = ((boundaryElapsedMs - request.clickElapsedMs).coerceAtLeast(0L)) * 1_000L
                    if (selectedAudioMode == AUDIO_INTERNAL) {
                        val audioTarget = request.audioFile
                            ?: throw IllegalStateException("Arquivo temporário de áudio não foi preparado.")
                        check(audioTarget.exists() && audioTarget.length() > 0L) {
                            "A captura de áudio interno não gerou dados nos últimos 30 segundos."
                        }
                        // O áudio exportado termina no toque; desloca-o para o mesmo
                        // intervalo de vídeo, que termina antes da borda de rotação.
                        Mp4AudioMuxer.merge(full, audioTarget, 30_000_000L + afterTapUs)
                    }
                    Mp4ClipTrimmer.trimLastWindow(full, clip, 30_000_000L, afterTapUs)
                    saved = publishToGallery(clip)
                    if (!saved) errorMessage = "Não foi possível salvar o clipe na galeria."
                } catch (error: Exception) {
                    errorMessage = error.message ?: "Falha ao montar o clipe."
                } finally {
                    full.delete()
                    clip.delete()
                    request.audioFile?.delete()
                    synchronized(rollingLock) {
                        segments.forEach { file ->
                            val key = file.absolutePath
                            val count = (rollingFileUseCounts[key] ?: 1) - 1
                            if (count <= 0) rollingFileUseCounts.remove(key) else rollingFileUseCounts[key] = count
                        }
                        while (rollingSegments.size > rollingSegmentLimit) {
                            val removable = rollingSegments.firstOrNull {
                                (rollingFileUseCounts[it.absolutePath] ?: 0) == 0
                            } ?: break
                            rollingSegments.remove(removable)
                            removable.delete()
                        }
                    }
                    mainHandler.post {
                        pendingSaves = (pendingSaves - 1).coerceAtLeast(0)
                        showClipResult(saved)
                        if (!saved) Toast.makeText(
                            this,
                            "Falha ao salvar clipe: ${errorMessage ?: "erro desconhecido"}",
                            Toast.LENGTH_LONG
                        ).show()
                        updateNotification("Buffer contínuo • toque em CLIP para salvar")
                    }
                }
            }
        }
    }

    /**
     * Registra o instante do toque e aguarda a próxima troca de segmento.
     * O MediaRecorder e a projeção continuam gravando durante todo o processo.
     */
    private fun saveRollingClip() {
        if (clipMode != CLIP_30_SECONDS || !isRecordingStarted || recorder == null) {
            showClipResult(false)
            return
        }
        val clickElapsedMs = SystemClock.elapsedRealtime()
        val bufferedMs = (clickElapsedMs - recordingStartedAt).coerceAtLeast(0L)
        if (bufferedMs < 30_000L) {
            showClipResult(false)
            val remainingSeconds = ((30_000L - bufferedMs + 999L) / 1000L).toInt()
            Toast.makeText(
                this,
                "Buffer sendo preparado. Aguarde mais $remainingSeconds s para salvar 30 segundos completos.",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        try {
            val audioEndUs = if (selectedAudioMode == AUDIO_INTERNAL) {
                internalAudioCapture?.nowUs()
                    ?: throw IllegalStateException("A captura de áudio interno ainda não está pronta.")
            } else 0L
            val audioForClip = if (selectedAudioMode == AUDIO_INTERNAL) {
                File(outputDirectory ?: filesDir, "coldclip_audio_clip_${System.currentTimeMillis()}_${rollingSequence++}.m4a").also {
                    internalAudioCapture?.exportRecent(it, 30_000_000L, audioEndUs)
                }
            } else null
            synchronized(rollingLock) {
                rollingSaveRequests.add(RollingSaveRequest(clickElapsedMs, audioForClip, audioEndUs))
            }
            updateNotification("CLIP solicitado • finalizando trecho sem interromper a gravação")
        } catch (error: Exception) {
            showClipResult(false)
            Toast.makeText(this, "Não foi possível preparar o clipe: ${error.message ?: "erro desconhecido"}", Toast.LENGTH_LONG).show()
        }
    }


    private fun startInternalAudioSafely(dir: File?, attempt: Int = 1) {
        if (selectedAudioMode != AUDIO_INTERNAL || projection == null || !isRecordingStarted) return
        val file = File(dir ?: filesDir, "coldclip_audio_${System.currentTimeMillis()}.m4a")
        try {
            val capture = InternalAudioCapture(
                projection!!,
                file,
                if (clipMode == CLIP_30_SECONDS) 35_000L else 0L
            )
            capture.start()
            internalAudioFile = file
            internalAudioCapture = capture
        } catch (e: Exception) {
            android.util.Log.e("ColdClip", "Falha ao reiniciar áudio interno ($attempt)", e)
            internalAudioFile = null
            internalAudioCapture = null
            if (attempt < 4) {
                mainHandler.postDelayed({ startInternalAudioSafely(dir, attempt + 1) }, 700L)
            } else {
                Toast.makeText(this, "Áudio interno falhou: ${e.message ?: e.javaClass.simpleName}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun stopRecording() {
        appControlPollingEnabled = false
        mainHandler.removeCallbacks(appControlPoll)
        timerRunnable?.let { mainHandler.removeCallbacks(it) }
        timerRunnable = null
        try { internalAudioCapture?.stop() } catch (e: Exception) {
            android.util.Log.e("ColdClip", "Falha ao finalizar captura de áudio interno (stop)", e)
        }
        internalAudioCapture = null
        if (isRecordingStarted) try { recorder?.stop() } catch (_: Exception) { }
        try { recorder?.reset(); recorder?.release() } catch (_: Exception) { }
        recorder = null
        if (isRecordingStarted && clipMode != CLIP_30_SECONDS) internalAudioFile?.let { audio ->
            val video = outputFile
            android.util.Log.i("ColdClip", "Stop: áudio=" + audio.length() + " bytes; vídeo=" + (video?.length() ?: 0L) + " bytes")
            try {
                if (video != null) Mp4AudioMuxer.merge(video, audio, 0L, manualAudioShiftUs)
            } catch (e: Exception) {
                android.util.Log.e("ColdClip", "Falha no merge de áudio (stop)", e)
                Toast.makeText(this, "Falha ao juntar áudio: " + (e.message ?: "erro desconhecido"), Toast.LENGTH_LONG).show()
            }
        }
        internalAudioFile = null
        display?.release(); display = null
        projectionCallback?.let { callback -> try { projection?.unregisterCallback(callback) } catch (_: Exception) { } }
        projectionCallback = null
        projection?.stop(); projection = null
        if (Build.VERSION.SDK_INT >= 29) {
            val power = getSystemService(POWER_SERVICE) as PowerManager
            thermalListener?.let { try { power.removeThermalStatusListener(it) } catch (_: Exception) { } }
        }
        thermalListener = null
        removeFloatingControls()
        if (isRecordingStarted && clipMode != CLIP_30_SECONDS) outputFile?.let { publishToGallery(it) }
        rollingPendingFile?.delete()
        rollingPendingFile = null
        synchronized(rollingLock) {
            rollingSaveRequests.forEach { it.audioFile?.delete() }
            rollingSaveRequests.clear()
            rollingSegments.forEach { file ->
                if ((rollingFileUseCounts[file.absolutePath] ?: 0) == 0) file.delete()
            }
            rollingSegments.clear()
            rollingActiveFile?.delete()
            rollingActiveFile = null
        }
        getSharedPreferences("recording", MODE_PRIVATE).edit()
            .putBoolean("recording_was_active", false).apply()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun publishToGallery(file: File): Boolean {
        if (!file.exists() || file.length() == 0L) return false
        try {
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, file.name)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                if (Build.VERSION.SDK_INT >= 29) put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/Cold-clipador")
            }
            val uri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: return false
            val stream = contentResolver.openOutputStream(uri) ?: throw IllegalStateException("Não foi possível abrir destino da galeria")
            stream.use { output -> FileInputStream(file).use { input -> input.copyTo(output) } }
            file.delete()
            updateNotification("Vídeo salvo na galeria")
            return true
        } catch (_: Exception) { return false }
    }

    private fun notification(message: String): Notification {
        val channelId = "coldclip_recording"
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) nm.createNotificationChannel(
            NotificationChannel(channelId, "Gravação de tela", NotificationManager.IMPORTANCE_LOW)
        )
        return if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, channelId)
            .setContentTitle("Cold-clipador").setContentText(message)
            .setSmallIcon(android.R.drawable.presence_video_online).build()
        else Notification.Builder(this)
            .setContentTitle("Cold-clipador").setContentText(message)
            .setSmallIcon(android.R.drawable.presence_video_online).build()
    }

    private fun updateNotification(message: String) {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, notification(message))
    }

    override fun onDestroy() {
        if (recorder != null) stopRecording()
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "com.coldclipador.START"
        const val ACTION_STOP = "com.coldclipador.STOP"
        const val ACTION_STOP_ALL = "com.coldclipador.STOP_ALL"
        const val ACTION_PAUSE = "com.coldclipador.PAUSE"
        const val ACTION_RESUME = "com.coldclipador.RESUME"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        const val EXTRA_HEIGHT = "height"
        const val EXTRA_FPS = "fps"
        const val EXTRA_BITRATE = "bitrate"
        const val EXTRA_LOW_POWER = "low_power"
        const val EXTRA_AUDIO = "audio"
        const val EXTRA_CLIP_MODE = "clip_mode"
        const val EXTRA_TEMP_WARNING = "temp_warning"
        const val EXTRA_RECOVERY = "recovery_enabled"
        const val CLIP_30_SECONDS = "30_seconds"
        const val CLIP_MANUAL = "manual"
        const val AUDIO_MIC = "microphone"
        const val AUDIO_NONE = "none"
        const val AUDIO_INTERNAL = "internal"
        const val NOTIFICATION_ID = 42
        private const val APP_CONTROL_POLL_INTERVAL_MS = 5_000L
    }
}