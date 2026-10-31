package com.example.kollcall

import android.Manifest
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import androidx.core.net.toUri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import android.view.View
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.core.content.ContextCompat
import androidx.core.content.pm.PackageInfoCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import com.example.kollcall.databinding.ActivityMainBinding
import com.example.kollcall.missedcalls.CallTimeFormatter
import com.example.kollcall.missedcalls.MissedCallGroup
import com.example.kollcall.missedcalls.MissedCallsPrefs
import com.example.kollcall.missedcalls.MissedCallsRepository
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var tts: TextToSpeech
    private var ttsReady = false

    private var speechRecognizer: SpeechRecognizer? = null
    private var contacts: List<Contact> = emptyList()
    private var pendingContact: Contact? = null
    private var recognitionActive = false
    private var lastPartialText: String? = null
    private var textAtLastGiveUpCheck: String? = null
    private var emptyAttemptsInARow = 0
    private var manualStopRequested = false
    private var startupAnnounced = false
    private var isBusy = false

    // Separate recognizer/state for the confirm screen's voice כן/לא
    // listening, kept distinct from the name-listening fields above since
    // the two flows have different give-up semantics (see startConfirmListening).
    private var confirmRecognizer: SpeechRecognizer? = null
    private var confirmRecognitionActive = false
    private var confirmAttemptWatchdogRunnable: Runnable? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private var attemptWatchdogRunnable: Runnable? = null
    private var pulseAnimator: ValueAnimator? = null
    private val audioManager by lazy { getSystemService(AUDIO_SERVICE) as AudioManager }
    private var mutedAudioStreams: List<Int> = emptyList()
    private val ttsCallbacks = HashMap<String, () -> Unit>()

    // Missed calls (see com.example.kollcall.missedcalls) - isolated state,
    // refreshed every onResume. missedCardIndex only matters while
    // missedCardSection is on screen.
    private var missedCallGroups: List<MissedCallGroup> = emptyList()
    private var missedCardIndex = 0

    private val requiredPermissions = arrayOf(
        Manifest.permission.RECORD_AUDIO,
        Manifest.permission.READ_CONTACTS,
        Manifest.permission.CALL_PHONE
    )

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        Log.d(TAG, "Permission request result: $results")
        if (results.values.all { it }) {
            loadContacts()
        } else {
            Log.w(TAG, "Not all permissions granted: ${results.filterValues { !it }.keys}")
            speak(getString(R.string.tts_permissions_needed), "PERMISSIONS")
        }
    }

    // READ_CALL_LOG is requested separately from requiredPermissions above
    // and deliberately never speaks an error on denial - per the brief, a
    // denied missed-calls permission must leave the app behaving exactly as
    // it did before this feature existed.
    private val missedCallsPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        Log.d(TAG, "READ_CALL_LOG permission result: $granted")
        refreshMissedCalls()
    }

    // Enabled only while missedCardSection is visible - returns to idle
    // without marking the current card handled.
    private val missedCardBackCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            showIdle(announce = false, reason = "missedCardBack")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Log.d(TAG, "onCreate()")
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        logStartupDiagnostics()
        initTts()
        if (hasAllPermissions()) {
            loadContacts()
        } else {
            Log.d(TAG, "Missing permissions at launch, requesting: ${missingPermissions()}")
            permissionLauncher.launch(requiredPermissions)
        }

        if (!MissedCallsRepository.hasPermission(this)) {
            missedCallsPermissionLauncher.launch(Manifest.permission.READ_CALL_LOG)
        }
        onBackPressedDispatcher.addCallback(this, missedCardBackCallback)

        // Targeting SDK 35+ forces edge-to-edge layout, so the debug bar
        // would otherwise render underneath the status bar icons. Push it
        // down by the status bar inset so it's actually readable.
        val debugBarBasePadding = binding.txtDebugHeard.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
            val statusBarTop = insets.getInsets(WindowInsetsCompat.Type.statusBars()).top
            binding.txtDebugHeard.setPadding(
                binding.txtDebugHeard.paddingLeft,
                statusBarTop + debugBarBasePadding,
                binding.txtDebugHeard.paddingRight,
                debugBarBasePadding
            )
            insets
        }

        binding.idleSection.setOnClickListener { onPressSpeak() }
        binding.btnPressSpeak.setOnClickListener { onPressSpeak() }
        binding.listeningSection.setOnClickListener { onManualStopListening() }
        binding.btnYes.setOnClickListener { onConfirmYes() }
        binding.btnNo.setOnClickListener { onConfirmNo() }
        binding.idleMissedCallsArea.setOnClickListener { onMissedCallsButtonTapped() }
        binding.btnMissedCardYes.setOnClickListener { onMissedCardYes() }
        binding.btnMissedCardNo.setOnClickListener { onMissedCardNo() }
    }

    override fun onResume() {
        super.onResume()
        refreshMissedCalls()
    }

    // ---------------------------------------------------------------------
    // Startup diagnostics — logged once per launch so a working phone and a
    // failing phone's logcat output can be diffed. Pull with:
    //   adb logcat -s KollCall
    // ---------------------------------------------------------------------

    private fun logStartupDiagnostics() {
        Log.i(TAG, "===== KollCall startup diagnostics =====")
        Log.i(TAG, "Android: SDK ${Build.VERSION.SDK_INT}, release ${Build.VERSION.RELEASE}")
        Log.i(TAG, "Device: manufacturer=${Build.MANUFACTURER}, brand=${Build.BRAND}, model=${Build.MODEL}")
        Log.i(TAG, "Google Play Services: ${getPlayServicesInfo()}")

        val recognitionAvailable = SpeechRecognizer.isRecognitionAvailable(this)
        Log.i(TAG, "SpeechRecognizer.isRecognitionAvailable() = $recognitionAvailable")
        if (!recognitionAvailable) {
            Log.e(TAG, "Speech recognition is NOT available on this device")
            showDiagnosticText(getString(R.string.diag_recognizer_unavailable))
        }
        Log.i(TAG, "=========================================")
    }

    private fun getPlayServicesInfo(): String {
        val packageName = "com.google.android.gms"
        return try {
            val packageInfo = if (Build.VERSION.SDK_INT >= 33) {
                packageManager.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                packageManager.getPackageInfo(packageName, 0)
            }
            "installed, versionName=${packageInfo.versionName}, versionCode=${PackageInfoCompat.getLongVersionCode(packageInfo)}"
        } catch (e: PackageManager.NameNotFoundException) {
            "NOT installed"
        }
    }

    /** Visible-on-screen counterpart to a Log.e call, for diagnosing a failure a sighted tester is looking at directly. */
    private fun showDiagnosticText(message: String) {
        Log.e(TAG, "Diagnostic shown to user: $message")
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    // ---------------------------------------------------------------------
    // Permissions / contacts
    // ---------------------------------------------------------------------

    private fun hasAllPermissions(): Boolean =
        requiredPermissions.all {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }

    private fun missingPermissions(): List<String> =
        requiredPermissions.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }

    private fun loadContacts() {
        val granted = ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CONTACTS) ==
            PackageManager.PERMISSION_GRANTED
        if (!granted) {
            Log.w(TAG, "READ_CONTACTS not granted - cannot load contacts")
            contacts = emptyList()
            return
        }
        contacts = ContactsRepository.loadContacts(this)
        Log.i(TAG, "Loaded ${contacts.size} contacts")
    }

    // ---------------------------------------------------------------------
    // TTS helper
    // ---------------------------------------------------------------------

    private val ttsUtteranceListener = object : UtteranceProgressListener() {
        override fun onStart(utteranceId: String?) {}
        override fun onError(utteranceId: String?) {}
        override fun onDone(utteranceId: String?) {
            if (utteranceId == null) return
            mainHandler.post {
                ttsCallbacks.remove(utteranceId)?.invoke()
            }
        }
    }

    /**
     * @param enginePackage null = use the device's default TTS engine.
     * Non-null = request a specific engine (used to fall back to Google's
     * TTS by package name when the default engine can't do Hebrew).
     */
    private fun initTts(enginePackage: String? = null) {
        val listener = TextToSpeech.OnInitListener { status ->
            if (status == TextToSpeech.SUCCESS) {
                onTtsEngineReady()
            } else {
                Log.e(TAG, "TextToSpeech failed to initialize (engine=${enginePackage ?: "default"}, status=$status)")
                showDiagnosticText(getString(R.string.diag_tts_init_failed, status))
                if (enginePackage == null && tryFallbackToGoogleTts()) {
                    return@OnInitListener
                }
                finishStartupInit()
            }
        }
        tts = if (enginePackage != null) {
            TextToSpeech(this, listener, enginePackage)
        } else {
            TextToSpeech(this, listener)
        }
    }

    private fun onTtsEngineReady() {
        ttsReady = true
        tts.setOnUtteranceProgressListener(ttsUtteranceListener)
        val engineName = tts.defaultEngine ?: "unknown"
        Log.i(TAG, "TextToSpeech ready, engine=$engineName")

        val availability = tts.isLanguageAvailable(Locale.forLanguageTag("he-IL"))
        Log.i(TAG, "Hebrew availability on $engineName: $availability")
        if (availability == TextToSpeech.LANG_MISSING_DATA || availability == TextToSpeech.LANG_NOT_SUPPORTED) {
            Log.e(TAG, "TTS engine $engineName does not support Hebrew (availability=$availability)")
            showDiagnosticText(getString(R.string.diag_tts_no_hebrew, engineName))
            ttsReady = false
            if (tryFallbackToGoogleTts()) return
            showDiagnosticText(getString(R.string.diag_tts_no_hebrew_anywhere))
            finishStartupInit()
            return
        }

        val result = tts.setLanguage(Locale.forLanguageTag("he-IL"))
        if (result == TextToSpeech.LANG_MISSING_DATA || result == TextToSpeech.LANG_NOT_SUPPORTED) {
            Log.e(TAG, "setLanguage(he-IL) failed on $engineName, result=$result")
            showDiagnosticText(getString(R.string.diag_tts_setlang_failed, result))
        } else {
            Log.i(TAG, "Hebrew TTS language set OK on $engineName, result=$result")
        }
        finishStartupInit()
    }

    /**
     * Some manufacturer TTS engines (common on Samsung/Xiaomi/Huawei
     * devices) don't support Hebrew at all. If Google's TTS is installed,
     * explicitly request it by package name instead of the OS default.
     * Returns true if a fallback attempt was started (async).
     */
    private fun tryFallbackToGoogleTts(): Boolean {
        val googlePackage = "com.google.android.tts"
        if (tts.defaultEngine == googlePackage) {
            Log.w(TAG, "Already using Google TTS engine - no further fallback available")
            return false
        }
        val engines = try {
            tts.engines
        } catch (e: Exception) {
            Log.e(TAG, "Failed to query installed TTS engines", e)
            emptyList()
        }
        Log.i(TAG, "Installed TTS engines: ${engines.joinToString { it.name }}")
        val installed = engines.any { it.name == googlePackage }
        if (!installed) {
            Log.w(TAG, "Google TTS engine ($googlePackage) is not installed - cannot fall back")
            return false
        }

        Log.i(TAG, "Falling back to Google TTS engine ($googlePackage)")
        showDiagnosticText(getString(R.string.diag_tts_fallback_google))
        ttsReady = false
        tts.shutdown()
        initTts(enginePackage = googlePackage)
        return true
    }

    /**
     * Runs exactly once per launch, however TTS init resolved (success,
     * failure, or fallback). TTS init is async and can take a noticeable
     * moment - if he taps the button before it resolves, he correctly
     * enters Listening, and this callback firing afterward must NOT yank
     * him back to idle out from under that. This was a real, confirmed bug:
     * first launch only (since this only ever runs once, gated by
     * startupAnnounced), timing-dependent on how fast TTS happened to
     * init relative to the tap - exactly matching "click the button ->
     * sent back to idle -> works fine every time after."
     */
    private fun finishStartupInit() {
        Log.d(TAG, "finishStartupInit() called, startupAnnounced=$startupAnnounced, isBusy=$isBusy")
        if (startupAnnounced) return
        startupAnnounced = true
        if (isBusy) {
            Log.w(TAG, "finishStartupInit(): user already interacting (isBusy=true) - " +
                "skipping showIdle() so we don't disrupt the in-progress flow")
            return
        }
        showIdle(announce = true, reason = "finishStartupInit")
    }

    private fun speak(text: String, utteranceId: String, onDone: (() -> Unit)? = null) {
        if (onDone != null) {
            ttsCallbacks[utteranceId] = onDone
        }
        if (!ttsReady) {
            Log.w(TAG, "speak() called while TTS not ready (utteranceId=$utteranceId) - text will not be heard")
            // Can't speak yet; still run the follow-up so the flow doesn't stall.
            onDone?.let { mainHandler.post { ttsCallbacks.remove(utteranceId)?.invoke() } }
            return
        }
        tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
    }

    // ---------------------------------------------------------------------
    // State: Idle
    // ---------------------------------------------------------------------

    private fun showIdle(announce: Boolean, reason: String = "unspecified") {
        Log.d(TAG, "showIdle(announce=$announce, reason=$reason) - was isBusy=$isBusy")
        isBusy = false
        stopPulse()
        stopListeningRecognizer()
        stopConfirmListening()
        pendingContact = null

        binding.idleSection.visibility = View.VISIBLE
        binding.listeningSection.visibility = View.GONE
        binding.matchSection.visibility = View.GONE
        binding.noMatchSection.visibility = View.GONE
        binding.messageSection.visibility = View.GONE
        binding.missedCardSection.visibility = View.GONE
        binding.txtDebugHeard.visibility = View.GONE
        missedCardBackCallback.isEnabled = false
        applyIdleMissedCallsVisual()

        if (announce) {
            val prompt = if (missedCallGroups.isNotEmpty()) {
                R.string.tts_idle_prompt_with_missed
            } else {
                R.string.tts_idle_prompt
            }
            speak(getString(prompt), "IDLE_PROMPT")
        }
    }

    private fun onPressSpeak() {
        // Guards against a queued-tap race: loadContacts() below runs a
        // synchronous ContentResolver query, which is slow exactly once -
        // the very first time the Contacts Provider cold-starts on a fresh
        // launch. If several taps land on the button during that one-time
        // block, Android queues each completed tap and fires all of them
        // once the main thread frees up, even though the first one already
        // moved the screen off idle. Without this guard, each extra queued
        // tap re-enters showListening() while one is already starting,
        // which is what caused the "flash to red, then straight back to
        // idle" glitch - and only on first launch, since later contacts
        // queries are fast enough that taps can't queue up.
        Log.d(TAG, "onPressSpeak() tapped, isBusy=$isBusy, ttsReady=$ttsReady")
        if (isBusy) {
            Log.w(TAG, "onPressSpeak(): ignored, already busy (re-entrant/queued tap)")
            return
        }
        val missing = missingPermissions()
        if (missing.isNotEmpty()) {
            Log.w(TAG, "Missing permissions at time of use: $missing")
            speak(getString(R.string.tts_permissions_needed), "PERMISSIONS")
            permissionLauncher.launch(requiredPermissions)
            return
        }
        isBusy = true
        // Re-check/reload every time (not just at launch) in case contacts
        // changed or the permission was only granted moments ago.
        loadContacts()
        showListening()
    }

    // ---------------------------------------------------------------------
    // State: Listening
    // ---------------------------------------------------------------------

    private fun showListening() {
        Log.d(TAG, "showListening(), ttsReady=$ttsReady")
        binding.idleSection.visibility = View.GONE
        binding.listeningSection.visibility = View.VISIBLE
        binding.matchSection.visibility = View.GONE
        binding.noMatchSection.visibility = View.GONE
        binding.messageSection.visibility = View.GONE
        binding.missedCardSection.visibility = View.GONE
        binding.txtDebugHeard.visibility = View.VISIBLE

        lastPartialText = null
        textAtLastGiveUpCheck = null
        emptyAttemptsInARow = 0
        manualStopRequested = false
        startPulse()
        // Don't start the recognizer until the "מקשיב..." prompt has
        // finished playing - otherwise the phone's own speaker output
        // leaks into the mic and gets transcribed as part of what he said.
        speak(getString(R.string.tts_listening), "LISTENING") {
            startSpeechRecognition()
        }
    }

    private fun startPulse() {
        stopPulse()
        val animator = ObjectAnimator.ofFloat(binding.pulseView, "scaleX", 1f, 1.25f).apply {
            duration = 500
            repeatMode = ValueAnimator.REVERSE
            repeatCount = ValueAnimator.INFINITE
        }
        val animatorY = ObjectAnimator.ofFloat(binding.pulseView, "scaleY", 1f, 1.25f).apply {
            duration = 500
            repeatMode = ValueAnimator.REVERSE
            repeatCount = ValueAnimator.INFINITE
        }
        animator.start()
        animatorY.start()
        pulseAnimator = animator
    }

    private fun stopPulse() {
        pulseAnimator?.cancel()
        pulseAnimator = null
        binding.pulseView.scaleX = 1f
        binding.pulseView.scaleY = 1f
    }

    /**
     * The mic never gives up on its own. If the recognizer errors out or
     * comes back with nothing, and he hasn't asked to stop, we simply start
     * a fresh recognizer and keep listening - indefinitely - until either
     * real speech is recognized or he taps the screen to stop manually.
     */
    private fun startSpeechRecognition() {
        Log.d(TAG, "startSpeechRecognition() attempt starting")
        val recognitionAvailable = SpeechRecognizer.isRecognitionAvailable(this)
        Log.i(TAG, "SpeechRecognizer.isRecognitionAvailable() = $recognitionAvailable")
        if (!recognitionAvailable) {
            Log.e(TAG, "Cannot start listening - no speech recognition service on this device")
            binding.txtDebugHeard.text = getString(R.string.diag_recognizer_unavailable)
            speak(getString(R.string.tts_no_speech_recognizer), "NO_RECOGNIZER") {
                showIdle(announce = true, reason = "recognizerUnavailable")
            }
            return
        }

        binding.txtDebugHeard.text = "…"
        stopListeningRecognizer()
        val recognizer = SpeechRecognizer.createSpeechRecognizer(this)
        speechRecognizer = recognizer
        recognitionActive = true

        recognizer.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}

            override fun onError(error: Int) {
                if (!recognitionActive) return
                recognitionActive = false
                cancelAttemptWatchdog()
                // Always logged, regardless of whether we're about to retry -
                // this is the main signal for diagnosing a device where
                // recognition never seems to start (e.g. every attempt
                // immediately fails with ERROR_INSUFFICIENT_PERMISSIONS or
                // ERROR_RECOGNIZER_BUSY would show up here on every retry).
                Log.e(TAG, "SpeechRecognizer error: ${errorName(error)} (code $error)")
                binding.txtDebugHeard.text = "שגיאה: " + errorName(error) + " ($error)"

                if (manualStopRequested) {
                    manualStopRequested = false
                    finishWithBestAvailableText(emptyList(), null)
                    return
                }

                if (registerEmptyAttemptAndCheckGiveUp()) {
                    finishWithBestAvailableText(emptyList(), null)
                    return
                }

                // Not asked to stop, and still within the patience budget - keep listening.
                mainHandler.post { startSpeechRecognition() }
            }

            override fun onResults(results: Bundle?) {
                if (!recognitionActive) return
                recognitionActive = false
                cancelAttemptWatchdog()
                val candidates = results
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    .orEmpty()
                Log.d(TAG, "onResults: candidates=$candidates, manualStopRequested=$manualStopRequested")
                binding.txtDebugHeard.text = "שמעתי: " + candidates.joinToString(" / ").ifEmpty { "(כלום)" }

                val stoppedManually = manualStopRequested
                manualStopRequested = false

                if (candidates.isEmpty() && !stoppedManually) {
                    if (registerEmptyAttemptAndCheckGiveUp()) {
                        finishWithBestAvailableText(emptyList(), null)
                        return
                    }
                    // Heard nothing usable and he didn't ask to stop, and still
                    // within the patience budget - keep listening.
                    mainHandler.post { startSpeechRecognition() }
                    return
                }

                val confidences = results?.getFloatArray(SpeechRecognizer.CONFIDENCE_SCORES)
                finishWithBestAvailableText(candidates, confidences)
            }

            override fun onPartialResults(partialResults: Bundle?) {
                val candidates = partialResults
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    .orEmpty()
                if (candidates.isNotEmpty()) {
                    // Just record it here - whether this counts as "new
                    // progress" (vs. stale leftover content from an earlier
                    // attempt) is decided by registerEmptyAttemptAndCheckGiveUp()
                    // via a before/after comparison, not here.
                    lastPartialText = candidates.first()
                    binding.txtDebugHeard.text = "שומע: " + candidates.first()
                }
            }

            override fun onEvent(eventType: Int, params: Bundle?) {}
        })

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "he-IL")
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            // Generous pause tolerance: an elderly speaker saying a
            // multi-word name may pause between words without being done.
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 3000L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 3000L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 1000L)
        }

        // The system recognizer plays an audible start/stop "beep" meant
        // as a one-off cue for a normal voice search. We keep the mic
        // "open" across many silent restarts, each of which has its own
        // start AND end tone - muting for a fixed short window around
        // just the start of one attempt (the previous approach) missed
        // the end tone entirely, since the internal silence timeout that
        // triggers it fires several seconds later, well outside that
        // window. So instead: mute once when the whole listening turn
        // begins, covering every retry's start/end tones, and only
        // unmute once when the turn actually concludes (see
        // finishWithBestAvailableText).
        muteRecognizerBeep()
        recognizer.startListening(intent)
        scheduleAttemptWatchdog()
    }

    /**
     * Continuous rhythmic background noise (e.g. tapping) can keep the
     * recognizer's own voice-activity detection convinced that speech is
     * still ongoing indefinitely, since EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS
     * needs a continuous stretch of real silence to ever fire - if the
     * gaps between taps are shorter than that, onError/onResults may never
     * be called at all for this attempt, and our own give-up counter (which
     * only runs inside those callbacks) never gets a chance to act. This
     * watchdog is the backstop: after a bounded time with no callback at
     * all, force the current attempt to wrap up so the give-up logic (or a
     * real result) can run.
     */
    private fun scheduleAttemptWatchdog() {
        cancelAttemptWatchdog()
        val watchdog = Runnable {
            if (recognitionActive) {
                Log.w(TAG, "Attempt watchdog fired after ${ATTEMPT_WATCHDOG_MS}ms with no " +
                    "onError/onResults callback at all - likely continuous background noise " +
                    "keeping the recognizer's own silence detection from ever concluding. " +
                    "Forcing this attempt to finalize.")
                speechRecognizer?.stopListening()
            }
        }
        attemptWatchdogRunnable = watchdog
        mainHandler.postDelayed(watchdog, ATTEMPT_WATCHDOG_MS)
    }

    private fun cancelAttemptWatchdog() {
        attemptWatchdogRunnable?.let { mainHandler.removeCallbacks(it) }
        attemptWatchdogRunnable = null
    }

    private fun muteRecognizerBeep() {
        if (mutedAudioStreams.isNotEmpty()) return // already muted for this turn
        val candidateStreams = intArrayOf(
            AudioManager.STREAM_MUSIC,
            AudioManager.STREAM_SYSTEM,
            AudioManager.STREAM_NOTIFICATION
        )
        mutedAudioStreams = candidateStreams.filter { stream ->
            try {
                audioManager.adjustStreamVolume(stream, AudioManager.ADJUST_MUTE, 0)
                true
            } catch (e: SecurityException) {
                false
            }
        }
    }

    private fun unmuteRecognizerBeep() {
        if (mutedAudioStreams.isEmpty()) return
        val streams = mutedAudioStreams
        mutedAudioStreams = emptyList()
        // Unmute immediately (not delayed) - once we're actually finishing
        // for real (a result came back, or he stopped it manually), the
        // recognizer's own "done" tone is a useful audible cue and should
        // be allowed through, not swallowed.
        for (stream in streams) {
            try {
                audioManager.adjustStreamVolume(stream, AudioManager.ADJUST_UNMUTE, 0)
            } catch (e: SecurityException) {
                // Ignore - nothing to do if we can't restore it.
            }
        }
    }

    /**
     * Lets him tap the red listening screen to say "I'm done talking" once
     * he's said the name - the only way this state ever ends besides
     * actually recognizing something. stopListening() (not cancel()) tells
     * the recognizer to finalize whatever it captured so far, so onResults
     * still fires normally.
     */
    private fun onManualStopListening() {
        Log.d(TAG, "onManualStopListening() tapped, recognitionActive=$recognitionActive")
        if (!recognitionActive) return
        manualStopRequested = true
        binding.txtDebugHeard.text = "⏹ נעצר ידנית, מעבד…"
        speechRecognizer?.stopListening()
    }

    private fun stopListeningRecognizer() {
        recognitionActive = false
        cancelAttemptWatchdog()
        speechRecognizer?.let {
            it.setRecognitionListener(null)
            it.cancel()
            it.destroy()
        }
        speechRecognizer = null
    }

    private fun errorName(error: Int): String = when (error) {
        SpeechRecognizer.ERROR_NO_MATCH -> "NO_MATCH"
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "SPEECH_TIMEOUT"
        SpeechRecognizer.ERROR_NETWORK -> "NETWORK"
        SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "NETWORK_TIMEOUT"
        SpeechRecognizer.ERROR_AUDIO -> "AUDIO"
        SpeechRecognizer.ERROR_CLIENT -> "CLIENT"
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "INSUFFICIENT_PERMISSIONS"
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "RECOGNIZER_BUSY"
        SpeechRecognizer.ERROR_SERVER -> "SERVER"
        else -> "code $error"
    }

    private companion object {
        const val TAG = "KollCall"

        // Below this confidence, the recognizer itself considers the
        // transcription unreliable - treat it as noise, not a real attempt.
        const val MIN_CONFIDENCE = 0.35f

        // How many consecutive listening attempts are allowed to come back
        // with absolutely nothing (not even a partial transcript) before we
        // give up. Continuous background noise never reads as "silence" to
        // the recognizer, so without this it would restart forever and
        // never stop on its own. Any real content - even a rough partial -
        // resets this back to zero, so this only ever cuts off a run that's
        // producing nothing at all, never a genuine in-progress attempt.
        const val MAX_EMPTY_ATTEMPTS = 3

        // Backstop for a single attempt that never gets an onError/onResults
        // callback at all (continuous background noise can do this - see
        // scheduleAttemptWatchdog()).
        const val ATTEMPT_WATCHDOG_MS = 8000L
    }

    /**
     * Call when a listening attempt is about to be retried. Returns true if
     * we've now had MAX_EMPTY_ATTEMPTS in a row with no NEW content added,
     * meaning the caller should give up instead of retrying again.
     *
     * Deliberately compares against what lastPartialText was at the *last*
     * check, not just whether it's non-blank right now - lastPartialText
     * persists for the whole turn once anything is captured, so checking
     * "is there any content" would stay patient forever after hearing just
     * one real word even if background noise then loops with nothing new
     * ever being added on top of it. This was a real bug: it heard "אמא"
     * once, then tapping noise on a desk kept it going indefinitely
     * afterward since lastPartialText was never blank again.
     */
    private fun registerEmptyAttemptAndCheckGiveUp(): Boolean {
        val current = lastPartialText
        val gotNewContent = !current.isNullOrBlank() && current != textAtLastGiveUpCheck
        textAtLastGiveUpCheck = current

        if (gotNewContent) {
            emptyAttemptsInARow = 0
            return false
        }

        emptyAttemptsInARow++
        Log.d(TAG, "No new content this attempt (still '$current'), emptyAttemptsInARow=$emptyAttemptsInARow/$MAX_EMPTY_ATTEMPTS")
        if (emptyAttemptsInARow >= MAX_EMPTY_ATTEMPTS) {
            Log.w(TAG, "Giving up after $emptyAttemptsInARow attempts with no new content - likely just background noise")
            return true
        }
        return false
    }

    /**
     * Single exit point for every way a listening session can end: a clean
     * final result, an error, or one of our own timeouts. Rather than ever
     * silently giving up, this always tries to search contacts with the
     * best text available - the final transcript if it's usable, otherwise
     * the last partial transcript captured before we stopped - and only
     * falls back to the generic "didn't hear you" message if there's
     * genuinely nothing to search with.
     */
    private fun finishWithBestAvailableText(primaryCandidates: List<String>, confidences: FloatArray?) {
        unmuteRecognizerBeep()
        stopListeningRecognizer()

        // Confidence scores are only sometimes populated by the recognizer;
        // when present, drop candidates it flags as unreliable (background
        // noise, garbled audio) instead of treating them as a real attempt.
        val usablePrimary = if (confidences != null && confidences.size == primaryCandidates.size) {
            primaryCandidates.filterIndexed { index, _ -> confidences[index] >= MIN_CONFIDENCE }
        } else {
            primaryCandidates
        }

        val candidatesToTry = usablePrimary.ifEmpty {
            listOfNotNull(lastPartialText?.takeIf { it.isNotBlank() })
        }

        if (candidatesToTry.isEmpty()) {
            showMessage(getString(R.string.tts_timeout))
            return
        }

        for (candidate in candidatesToTry) {
            val cleaned = FuzzyMatcher.stripCallPrefix(candidate)
            val match = FuzzyMatcher.findBestMatch(cleaned, contacts)
            if (match != null) {
                binding.txtDebugHeard.text = "שמעתי: $cleaned → נמצא: ${match.name}"
                showMatch(match)
                return
            }
        }

        val cleanedFirst = FuzzyMatcher.stripCallPrefix(candidatesToTry.first())
        binding.txtDebugHeard.text = "שמעתי: $cleanedFirst → לא נמצא"
        showNoMatch(cleanedFirst)
    }

    // ---------------------------------------------------------------------
    // State: Match found / Calling
    // ---------------------------------------------------------------------

    private fun showMatch(contact: Contact) {
        stopPulse()
        pendingContact = contact

        binding.idleSection.visibility = View.GONE
        binding.listeningSection.visibility = View.GONE
        binding.matchSection.visibility = View.VISIBLE
        binding.noMatchSection.visibility = View.GONE
        binding.messageSection.visibility = View.GONE
        binding.missedCardSection.visibility = View.GONE
        binding.txtDebugHeard.visibility = View.GONE

        binding.txtMatchLabel.visibility = View.VISIBLE
        binding.choicesRow.visibility = View.VISIBLE
        binding.txtMatchName.text = contact.name
        binding.matchSection.contentDescription =
            getString(R.string.desc_match_screen) + ": " + contact.name

        // Don't start listening until the "מצאתי את..." prompt finishes -
        // same reasoning as the name-listening screen: starting the mic
        // while our own TTS is still playing lets it pick up our own voice.
        speak(getString(R.string.tts_match_found, contact.name), "MATCH_FOUND") {
            startConfirmListening()
        }
    }

    private fun onConfirmYes() {
        val contact = pendingContact ?: return
        stopConfirmListening()
        binding.choicesRow.visibility = View.GONE
        binding.txtMatchLabel.visibility = View.GONE
        binding.txtMatchName.text = getString(R.string.calling_text)

        speak(getString(R.string.tts_calling), "CALLING") {
            placeCall(contact)
        }
    }

    private fun onConfirmNo() {
        stopConfirmListening()
        showMessage(getString(R.string.tts_cancelled), displayOverride = getString(R.string.cancelled_text))
    }

    /**
     * Voice alternative to tapping ✓/✗ on the confirm screen: listens for
     * the words "כן" or "לא" and triggers the exact same action as tapping
     * the matching button. Deliberately never "gives up" on background
     * noise the way the name-listening screen does - there's no safe
     * fallback action to auto-trigger here (unlike falling back to a
     * partial name search), so an unclear/empty result just tries again.
     * The buttons remain tappable the whole time as the manual escape.
     */
    private fun startConfirmListening() {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            Log.w(TAG, "startConfirmListening(): recognizer unavailable - voice confirm disabled, buttons still work")
            return
        }
        Log.d(TAG, "startConfirmListening() attempt starting")
        stopConfirmListening()
        val recognizer = SpeechRecognizer.createSpeechRecognizer(this)
        confirmRecognizer = recognizer
        confirmRecognitionActive = true

        recognizer.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}

            override fun onError(error: Int) {
                if (!confirmRecognitionActive) return
                confirmRecognitionActive = false
                cancelConfirmAttemptWatchdog()
                Log.d(TAG, "confirm listening error: ${errorName(error)} (code $error) - retrying")
                mainHandler.post { startConfirmListening() }
            }

            override fun onResults(results: Bundle?) {
                if (!confirmRecognitionActive) return
                confirmRecognitionActive = false
                cancelConfirmAttemptWatchdog()
                val candidates = results
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    .orEmpty()
                Log.d(TAG, "confirm listening results: $candidates")
                when (detectYesNo(candidates)) {
                    YesNo.YES -> {
                        Log.i(TAG, "Voice confirm: כן detected -> same as tapping ✓")
                        onConfirmYes()
                    }
                    YesNo.NO -> {
                        Log.i(TAG, "Voice confirm: לא detected -> same as tapping ✗")
                        onConfirmNo()
                    }
                    YesNo.UNCLEAR -> mainHandler.post { startConfirmListening() }
                }
            }

            override fun onPartialResults(partialResults: Bundle?) {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "he-IL")
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
        }

        muteRecognizerBeep()
        recognizer.startListening(intent)
        scheduleConfirmAttemptWatchdog()
    }

    private fun stopConfirmListening() {
        confirmRecognitionActive = false
        cancelConfirmAttemptWatchdog()
        confirmRecognizer?.let {
            it.setRecognitionListener(null)
            it.cancel()
            it.destroy()
        }
        confirmRecognizer = null
        unmuteRecognizerBeep()
    }

    // Same reasoning as the name-listening watchdog: continuous background
    // noise can keep the recognizer's own silence detection from ever
    // concluding an attempt at all, so onError/onResults might never fire
    // without this backstop.
    private fun scheduleConfirmAttemptWatchdog() {
        cancelConfirmAttemptWatchdog()
        val watchdog = Runnable {
            if (confirmRecognitionActive) {
                Log.w(TAG, "Confirm-listening attempt watchdog fired after ${ATTEMPT_WATCHDOG_MS}ms - forcing finalize")
                confirmRecognizer?.stopListening()
            }
        }
        confirmAttemptWatchdogRunnable = watchdog
        mainHandler.postDelayed(watchdog, ATTEMPT_WATCHDOG_MS)
    }

    private fun cancelConfirmAttemptWatchdog() {
        confirmAttemptWatchdogRunnable?.let { mainHandler.removeCallbacks(it) }
        confirmAttemptWatchdogRunnable = null
    }

    private enum class YesNo { YES, NO, UNCLEAR }

    private fun detectYesNo(candidates: List<String>): YesNo {
        val yesNorm = FuzzyMatcher.normalize("כן")
        val noNorm = FuzzyMatcher.normalize("לא")
        for (candidate in candidates) {
            for (word in candidate.trim().split(Regex("\\s+"))) {
                val norm = FuzzyMatcher.normalize(word)
                if (norm == yesNorm) return YesNo.YES
                if (norm == noNorm) return YesNo.NO
            }
        }
        return YesNo.UNCLEAR
    }

    /**
     * Only a successful ACTION_CALL closes the app (finishAndRemoveTask) -
     * he then lands on the phone's home screen once the call ends instead
     * of back on KollCall. A permission problem or a thrown SecurityException
     * is a real failure, not something to silently paper over with
     * ACTION_DIAL: it's reported the same way other failures are (spoken +
     * shown via showMessage), and the app stays open.
     */
    private fun placeCall(contact: Contact) {
        // Checked fresh here (not cached) in case CALL_PHONE was revoked
        // after launch, e.g. via system settings.
        val hasCallPermission = ContextCompat.checkSelfPermission(
            this, Manifest.permission.CALL_PHONE
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasCallPermission) {
            Log.w(TAG, "CALL_PHONE not granted at call time - cannot place call")
            showMessage(getString(R.string.tts_call_failed), displayOverride = getString(R.string.call_failed_text))
            return
        }

        val phoneUri = ("tel:" + contact.phoneNumber).toUri()
        // FLAG_ACTIVITY_NEW_TASK forces the system call UI into its own task.
        // Without it, on devices where the dialer activity isn't declared
        // singleTask, it lands on top of OUR task's back stack instead - so
        // finishAndRemoveTask() below would tear down that just-launched call
        // activity along with ours, killing the call before it connects.
        val intent = Intent(Intent.ACTION_CALL, phoneUri).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            startActivity(intent)
        } catch (e: SecurityException) {
            Log.e(TAG, "ACTION_CALL threw SecurityException", e)
            showMessage(getString(R.string.tts_call_failed), displayOverride = getString(R.string.call_failed_text))
            return
        }
        finishAndRemoveTask()
    }

    // ---------------------------------------------------------------------
    // State: No match
    // ---------------------------------------------------------------------

    private fun showNoMatch(heardText: String) {
        stopPulse()

        binding.idleSection.visibility = View.GONE
        binding.listeningSection.visibility = View.GONE
        binding.matchSection.visibility = View.GONE
        binding.noMatchSection.visibility = View.VISIBLE
        binding.messageSection.visibility = View.GONE
        binding.missedCardSection.visibility = View.GONE
        binding.txtDebugHeard.visibility = View.GONE

        binding.txtHeard.text = heardText
        binding.noMatchSection.contentDescription =
            getString(R.string.desc_no_match_screen) + ": " + heardText

        speak(getString(R.string.tts_no_match, heardText), "NO_MATCH") {
            showIdle(announce = true, reason = "noMatchResolved")
        }
    }

    // ---------------------------------------------------------------------
    // State: Message (timeout / cancelled) — black screen, big text
    // ---------------------------------------------------------------------

    private fun showMessage(ttsText: String, displayOverride: String? = null) {
        stopPulse()
        stopListeningRecognizer()

        binding.idleSection.visibility = View.GONE
        binding.listeningSection.visibility = View.GONE
        binding.matchSection.visibility = View.GONE
        binding.noMatchSection.visibility = View.GONE
        binding.messageSection.visibility = View.VISIBLE
        binding.missedCardSection.visibility = View.GONE
        binding.txtDebugHeard.visibility = View.GONE

        binding.txtMessage.text = displayOverride ?: ttsText

        speak(ttsText, "MESSAGE") {
            showIdle(announce = true, reason = "messageResolved(${displayOverride ?: ttsText})")
        }
    }

    // ---------------------------------------------------------------------
    // State: Missed calls
    // ---------------------------------------------------------------------

    /**
     * Re-queries the missed-call groups (cheap: a 7-day-bounded CallLog
     * query) and, if the idle screen is the one currently on screen,
     * refreshes its yellow/blue split to match. Called on every onResume
     * per the brief, and once the READ_CALL_LOG permission result comes in.
     */
    private fun refreshMissedCalls() {
        missedCallGroups = MissedCallsRepository.loadMissedCallGroups(this)
        missedCardIndex = 0
        if (binding.idleSection.isVisible) {
            applyIdleMissedCallsVisual()
        }
    }

    /**
     * Zero cards: idle looks and sounds exactly as it did before this
     * feature existed (yellow button centered on black, 75%/50%). One or
     * more: split yellow/blue halves - the button is widened to fill its
     * entire half edge-to-edge (and idleTopArea's backdrop is switched to
     * the same yellow) so no black shows behind it next to the blue half.
     */
    private fun applyIdleMissedCallsVisual() {
        val hasMissed = missedCallGroups.isNotEmpty()
        binding.idleMissedCallsArea.visibility = if (hasMissed) View.VISIBLE else View.GONE
        binding.btnPressSpeak.text = getString(
            if (hasMissed) R.string.idle_button_text_with_mic else R.string.idle_button_text
        )
        if (hasMissed) {
            binding.txtMissedCallsCount.text = missedCallGroups.size.toString()
        }

        binding.idleTopArea.setBackgroundColor(
            ContextCompat.getColor(this, if (hasMissed) R.color.button_idle_bg else R.color.bg_idle)
        )
        val params = binding.btnPressSpeak.layoutParams as ConstraintLayout.LayoutParams
        val percent = if (hasMissed) 1f else 0.75f
        val heightPercent = if (hasMissed) 1f else 0.5f
        if (params.matchConstraintPercentWidth != percent || params.matchConstraintPercentHeight != heightPercent) {
            params.matchConstraintPercentWidth = percent
            params.matchConstraintPercentHeight = heightPercent
            binding.btnPressSpeak.layoutParams = params
        }
    }

    private fun onMissedCallsButtonTapped() {
        if (missedCallGroups.isEmpty()) return
        missedCardIndex = 0
        showMissedCard()
    }

    private fun showMissedCard() {
        val group = missedCallGroups.getOrNull(missedCardIndex)
        if (group == null) {
            missedCallGroups = emptyList()
            showMessage(
                getString(R.string.tts_no_more_missed_calls),
                displayOverride = getString(R.string.no_more_missed_calls_text)
            )
            return
        }

        stopPulse()
        binding.idleSection.visibility = View.GONE
        binding.listeningSection.visibility = View.GONE
        binding.matchSection.visibility = View.GONE
        binding.noMatchSection.visibility = View.GONE
        binding.messageSection.visibility = View.GONE
        binding.missedCardSection.visibility = View.VISIBLE
        binding.txtDebugHeard.visibility = View.GONE
        missedCardBackCallback.isEnabled = true

        val isUnknown = group.contactName == null
        val displayName = group.contactName ?: getString(R.string.unknown_number_label)
        val now = System.currentTimeMillis()
        val timeText = CallTimeFormatter.formatRelativeTime(now, group.mostRecentMillis)

        // Visual card: "when" (absolute day + clock time) right under the
        // name, then "how long ago" under that - two distinct lines, unlike
        // the single spoken sentence below which picks just one phrasing.
        val whenText = CallTimeFormatter.formatAbsoluteDayTime(now, group.mostRecentMillis)
        val agoText = CallTimeFormatter.formatElapsedDuration(now, group.mostRecentMillis)
        binding.txtMissedCardName.text = displayName
        binding.txtMissedCardSub.text = buildString {
            append(whenText)
            append('\n')
            append(agoText)
            if (group.count > 1) {
                append('\n')
                append(getString(R.string.missed_calls_count_suffix, group.count))
            }
        }
        binding.missedCardSection.contentDescription =
            getString(R.string.desc_missed_call_card) + ": " + displayName

        val sentence = if (group.count == 1) {
            getString(R.string.tts_missed_call_single, displayName, timeText)
        } else {
            getString(R.string.tts_missed_call_multi, group.count, displayName, timeText)
        }
        val utterance = if (isUnknown) {
            sentence + " " + getString(R.string.tts_unknown_number_prefix) + " " +
                CallTimeFormatter.formatDigitsSpeech(group.phoneNumber)
        } else {
            sentence
        }
        speak(utterance, "MISSED_CARD")
    }

    private fun onMissedCardYes() {
        val group = missedCallGroups.getOrNull(missedCardIndex) ?: return
        MissedCallsPrefs.markHandled(this, group.calls, MissedCallsRepository.LOOKBACK_MILLIS)

        binding.txtMissedCardSub.text = ""
        binding.txtMissedCardName.text = getString(R.string.calling_text)

        val contact = Contact(
            name = group.contactName ?: getString(R.string.unknown_number_label),
            phoneNumber = group.phoneNumber
        )
        speak(getString(R.string.tts_calling), "CALLING") {
            placeCall(contact)
        }
    }

    private fun onMissedCardNo() {
        val group = missedCallGroups.getOrNull(missedCardIndex) ?: return
        MissedCallsPrefs.markHandled(this, group.calls, MissedCallsRepository.LOOKBACK_MILLIS)
        missedCardIndex++
        showMissedCard()
    }

    // ---------------------------------------------------------------------
    // Lifecycle
    // ---------------------------------------------------------------------

    override fun onPause() {
        super.onPause()
        unmuteRecognizerBeep()
        // If backgrounded mid-flow (e.g. while listening), reset to a clean
        // idle state instead of leaving a stale non-idle screen with a now-
        // dead recognizer for when he comes back - which would otherwise
        // also leave isBusy stuck true, blocking the button permanently.
        showIdle(announce = false, reason = "onPause")
    }

    override fun onDestroy() {
        stopListeningRecognizer()
        stopConfirmListening()
        tts.stop()
        tts.shutdown()
        super.onDestroy()
    }
}
