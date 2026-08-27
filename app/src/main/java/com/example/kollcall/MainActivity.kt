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
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.content.pm.PackageInfoCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.example.kollcall.databinding.ActivityMainBinding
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
    private var manualStopRequested = false
    private var startupAnnounced = false
    private var isBusy = false

    private val mainHandler = Handler(Looper.getMainLooper())
    private var pulseAnimator: ValueAnimator? = null
    private val audioManager by lazy { getSystemService(AUDIO_SERVICE) as AudioManager }
    private var mutedAudioStreams: List<Int> = emptyList()
    private val ttsCallbacks = HashMap<String, () -> Unit>()

    private val requiredPermissions = arrayOf(
        Manifest.permission.RECORD_AUDIO,
        Manifest.permission.READ_CONTACTS,
        Manifest.permission.CALL_PHONE
    )

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        if (results.values.all { it }) {
            loadContacts()
        } else {
            speak(getString(R.string.tts_permissions_needed), "PERMISSIONS")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        logStartupDiagnostics()
        initTts()

        if (hasAllPermissions()) {
            loadContacts()
        } else {
            permissionLauncher.launch(requiredPermissions)
        }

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

    /** Runs exactly once per launch, however TTS init resolved (success, failure, or fallback). */
    private fun finishStartupInit() {
        if (startupAnnounced) return
        startupAnnounced = true
        showIdle(announce = true)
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

    private fun showIdle(announce: Boolean) {
        isBusy = false
        stopPulse()
        stopListeningRecognizer()
        pendingContact = null

        binding.idleSection.visibility = android.view.View.VISIBLE
        binding.listeningSection.visibility = android.view.View.GONE
        binding.matchSection.visibility = android.view.View.GONE
        binding.noMatchSection.visibility = android.view.View.GONE
        binding.messageSection.visibility = android.view.View.GONE
        binding.txtDebugHeard.visibility = android.view.View.GONE

        if (announce) {
            speak(getString(R.string.tts_idle_prompt), "IDLE_PROMPT")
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
        if (isBusy) return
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
        binding.idleSection.visibility = android.view.View.GONE
        binding.listeningSection.visibility = android.view.View.VISIBLE
        binding.matchSection.visibility = android.view.View.GONE
        binding.noMatchSection.visibility = android.view.View.GONE
        binding.messageSection.visibility = android.view.View.GONE
        binding.txtDebugHeard.visibility = android.view.View.VISIBLE

        lastPartialText = null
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
        val recognitionAvailable = SpeechRecognizer.isRecognitionAvailable(this)
        Log.i(TAG, "SpeechRecognizer.isRecognitionAvailable() = $recognitionAvailable")
        if (!recognitionAvailable) {
            Log.e(TAG, "Cannot start listening - no speech recognition service on this device")
            binding.txtDebugHeard.text = getString(R.string.diag_recognizer_unavailable)
            speak(getString(R.string.tts_no_speech_recognizer), "NO_RECOGNIZER") {
                showIdle(announce = true)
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

                // Not asked to stop - keep listening, no matter what.
                mainHandler.post { startSpeechRecognition() }
            }

            override fun onResults(results: Bundle?) {
                if (!recognitionActive) return
                recognitionActive = false
                val candidates = results
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    .orEmpty()
                binding.txtDebugHeard.text = "שמעתי: " + candidates.joinToString(" / ").ifEmpty { "(כלום)" }

                val stoppedManually = manualStopRequested
                manualStopRequested = false

                if (candidates.isEmpty() && !stoppedManually) {
                    // Heard nothing usable and he didn't ask to stop - keep listening.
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
        if (!recognitionActive) return
        manualStopRequested = true
        binding.txtDebugHeard.text = "⏹ נעצר ידנית, מעבד…"
        speechRecognizer?.stopListening()
    }

    private fun stopListeningRecognizer() {
        recognitionActive = false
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

        binding.idleSection.visibility = android.view.View.GONE
        binding.listeningSection.visibility = android.view.View.GONE
        binding.matchSection.visibility = android.view.View.VISIBLE
        binding.noMatchSection.visibility = android.view.View.GONE
        binding.messageSection.visibility = android.view.View.GONE

        binding.txtMatchLabel.visibility = android.view.View.VISIBLE
        binding.choicesRow.visibility = android.view.View.VISIBLE
        binding.txtMatchName.text = contact.name
        binding.matchSection.contentDescription =
            getString(R.string.desc_match_screen) + ": " + contact.name

        speak(getString(R.string.tts_match_found, contact.name), "MATCH_FOUND")
    }

    private fun onConfirmYes() {
        val contact = pendingContact ?: return
        binding.choicesRow.visibility = android.view.View.GONE
        binding.txtMatchLabel.visibility = android.view.View.GONE
        binding.txtMatchName.text = getString(R.string.calling_text)

        speak(getString(R.string.tts_calling), "CALLING") {
            placeCall(contact)
        }
    }

    private fun onConfirmNo() {
        showMessage(getString(R.string.tts_cancelled), displayOverride = getString(R.string.cancelled_text))
    }

    private fun placeCall(contact: Contact) {
        // Checked fresh here (not cached) in case CALL_PHONE was revoked
        // after launch, e.g. via system settings.
        val hasCallPermission = ContextCompat.checkSelfPermission(
            this, Manifest.permission.CALL_PHONE
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasCallPermission) {
            Log.w(TAG, "CALL_PHONE not granted at call time - falling back to ACTION_DIAL")
        }

        val action = if (hasCallPermission) Intent.ACTION_CALL else Intent.ACTION_DIAL
        val phoneUri = ("tel:" + contact.phoneNumber).toUri()
        val intent = Intent(action, phoneUri)
        try {
            startActivity(intent)
        } catch (e: SecurityException) {
            Log.e(TAG, "ACTION_CALL threw SecurityException, falling back to ACTION_DIAL", e)
            startActivity(Intent(Intent.ACTION_DIAL, phoneUri))
        }
        showIdle(announce = false)
    }

    // ---------------------------------------------------------------------
    // State: No match
    // ---------------------------------------------------------------------

    private fun showNoMatch(heardText: String) {
        stopPulse()

        binding.idleSection.visibility = android.view.View.GONE
        binding.listeningSection.visibility = android.view.View.GONE
        binding.matchSection.visibility = android.view.View.GONE
        binding.noMatchSection.visibility = android.view.View.VISIBLE
        binding.messageSection.visibility = android.view.View.GONE

        binding.txtHeard.text = heardText
        binding.noMatchSection.contentDescription =
            getString(R.string.desc_no_match_screen) + ": " + heardText

        speak(getString(R.string.tts_no_match, heardText), "NO_MATCH") {
            showIdle(announce = true)
        }
    }

    // ---------------------------------------------------------------------
    // State: Message (timeout / cancelled) — black screen, big text
    // ---------------------------------------------------------------------

    private fun showMessage(ttsText: String, displayOverride: String? = null) {
        stopPulse()
        stopListeningRecognizer()

        binding.idleSection.visibility = android.view.View.GONE
        binding.listeningSection.visibility = android.view.View.GONE
        binding.matchSection.visibility = android.view.View.GONE
        binding.noMatchSection.visibility = android.view.View.GONE
        binding.messageSection.visibility = android.view.View.VISIBLE

        binding.txtMessage.text = displayOverride ?: ttsText

        speak(ttsText, "MESSAGE") {
            showIdle(announce = true)
        }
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
        showIdle(announce = false)
    }

    override fun onDestroy() {
        stopListeningRecognizer()
        tts.stop()
        tts.shutdown()
        super.onDestroy()
    }
}
