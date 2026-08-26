package com.example.kollcall

import android.Manifest
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import androidx.core.net.toUri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import androidx.appcompat.app.AppCompatActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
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

        tts = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) {
                val result = tts.setLanguage(Locale.forLanguageTag("he-IL"))
                if (result == TextToSpeech.LANG_MISSING_DATA || result == TextToSpeech.LANG_NOT_SUPPORTED) {
                    Log.w("KollCall", "Hebrew TTS voice data is not available on this device")
                }
                tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {}
                    override fun onError(utteranceId: String?) {}
                    override fun onDone(utteranceId: String?) {
                        if (utteranceId == null) return
                        mainHandler.post {
                            ttsCallbacks.remove(utteranceId)?.invoke()
                        }
                    }
                })
                ttsReady = true
                showIdle(announce = true)
            }
        }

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
    // Permissions / contacts
    // ---------------------------------------------------------------------

    private fun hasAllPermissions(): Boolean =
        requiredPermissions.all {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }

    private fun loadContacts() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CONTACTS)
            == PackageManager.PERMISSION_GRANTED
        ) {
            contacts = ContactsRepository.loadContacts(this)
        }
    }

    // ---------------------------------------------------------------------
    // TTS helper
    // ---------------------------------------------------------------------

    private fun speak(text: String, utteranceId: String, onDone: (() -> Unit)? = null) {
        if (onDone != null) {
            ttsCallbacks[utteranceId] = onDone
        }
        if (!ttsReady) {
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
        if (!hasAllPermissions()) {
            speak(getString(R.string.tts_permissions_needed), "PERMISSIONS")
            permissionLauncher.launch(requiredPermissions)
            return
        }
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
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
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

                if (manualStopRequested) {
                    manualStopRequested = false
                    binding.txtDebugHeard.text = "שגיאה: " + errorName(error)
                    finishWithBestAvailableText(emptyList(), null)
                    return
                }

                // Not asked to stop - keep listening, no matter what. This
                // is normal/expected while he hasn't said anything yet, so
                // don't flash a scary "error" for it.
                binding.txtDebugHeard.text = "…"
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
        val hasCallPermission = ContextCompat.checkSelfPermission(
            this, Manifest.permission.CALL_PHONE
        ) == PackageManager.PERMISSION_GRANTED

        val action = if (hasCallPermission) Intent.ACTION_CALL else Intent.ACTION_DIAL
        val phoneUri = ("tel:" + contact.phoneNumber).toUri()
        val intent = Intent(action, phoneUri)
        try {
            startActivity(intent)
        } catch (e: SecurityException) {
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
        stopListeningRecognizer()
        unmuteRecognizerBeep()
    }

    override fun onDestroy() {
        stopListeningRecognizer()
        tts.stop()
        tts.shutdown()
        super.onDestroy()
    }
}
