package com.rtvance.lockdownlauncher

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

/**
 * Weekly rules-reading popup (design: docs/superpowers/specs/2026-10-24-weekly-rules-reading-design.md).
 *
 * Shows one rule at a time (phone rules, then house rules); the child taps the mic, reads it aloud,
 * and the best dictation alternative must score >= [WordMatcher.PASS_THRESHOLD] against the rule
 * to advance. Finishing every rule calls [RulesReadingStore.markPassed]. A parent can always
 * bypass via the parent PIN ([RulesReadingStore.markParentUnlocked]) — also the only path when
 * speech recognition or the mic permission is unavailable, so a broken mic never traps the child.
 * "Call a parent" (with an emergency entry) and "Not now" are always available: the lock covers
 * SMS and the dialer only, never access to a parent. "Not now" and Back snooze this popup via
 * [RulesReadingSnooze] without lifting the lock.
 */
class RulesReadingActivity : AppCompatActivity() {

    private lateinit var rules: List<String>
    private var index = 0
    private var recognizer: SpeechRecognizer? = null
    private val worker = java.util.concurrent.Executors.newSingleThreadExecutor()
    @Volatile private var embedder: SentenceEmbedder? = null

    private lateinit var progressText: TextView
    private lateinit var ruleText: TextView
    private lateinit var statusText: TextView
    private lateinit var micButton: Button

    private val micPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) startListening() else statusText.setText(R.string.rules_reading_mic_denied)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        rules = RulesReadingStore.load(this)?.allRules.orEmpty()
        if (rules.isEmpty() || !RulesReadingStore.isLockActive(this)) {
            finish()
            return
        }
        buildUi()
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = snoozeAndFinish()
        })
        showRule()
        // Load the meaning model in the background so the first attempt isn't slow; if it can't
        // load, embedder stays null and only the word match applies.
        worker.execute {
            val loaded = SentenceEmbedder.create(applicationContext)
            loaded?.warm(rules)
            embedder = loaded
        }
    }

    private fun buildUi() {
        val pad = (24 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(pad, pad, pad, pad)
            setBackgroundColor(Color.parseColor("#1C1C1E"))
        }
        progressText = TextView(this).apply { setTextColor(Color.LTGRAY); textSize = 14f }
        ruleText = TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 26f; gravity = Gravity.CENTER
            setPadding(0, pad, 0, pad)
        }
        statusText = TextView(this).apply { setTextColor(Color.LTGRAY); textSize = 16f; gravity = Gravity.CENTER }
        micButton = Button(this).apply {
            setText(R.string.rules_reading_tap_to_read)
            setOnClickListener { onMicTapped() }
        }
        val parentButton = Button(this).apply {
            setText(R.string.rules_reading_parent_unlock)
            setOnClickListener { parentUnlock() }
        }
        val callParentButton = Button(this).apply {
            setText(R.string.rules_reading_call_parent)
            setOnClickListener {
                showParentCallDialog(this@RulesReadingActivity, RulesReadingStore.load(context)?.parentNumbers.orEmpty())
            }
        }
        val notNowButton = Button(this).apply {
            setText(R.string.rules_reading_not_now)
            setOnClickListener { snoozeAndFinish() }
        }
        // The rule + status live in their own scrollable area that takes all spare height, and the
        // buttons are pinned below it, so a long rule or a multi-line "Heard" message can never
        // push the rule off the screen or the buttons out of reach.
        val textArea = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            listOf(progressText, ruleText, statusText).forEach { addView(it) }
        }
        val scroll = android.widget.ScrollView(this).apply { addView(textArea) }
        root.gravity = Gravity.NO_GRAVITY
        root.addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        listOf(micButton, callParentButton, notNowButton, parentButton).forEach { root.addView(it) }
        setContentView(root)
    }

    private fun showRule() {
        progressText.text = getString(R.string.rules_reading_progress, index + 1, rules.size)
        ruleText.text = rules[index]
        statusText.setText(R.string.rules_reading_instruction)
    }

    private fun onMicTapped() {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            statusText.setText(R.string.rules_reading_no_recognizer)
            return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        startListening()
    }

    private fun startListening() {
        try {
            recognizer?.destroy()
            recognizer = SpeechRecognizer.createSpeechRecognizer(this).also { sr ->
                sr.setRecognitionListener(object : RecognitionListener {
                    override fun onResults(results: Bundle?) {
                        val heard = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                        handleHeard(heard)
                    }
                    override fun onError(error: Int) {
                        micButton.isEnabled = true
                        statusText.setText(R.string.rules_reading_try_again)
                    }
                    override fun onReadyForSpeech(params: Bundle?) { statusText.setText(R.string.rules_reading_listening) }
                    override fun onBeginningOfSpeech() {}
                    override fun onRmsChanged(rmsdB: Float) {}
                    override fun onBufferReceived(buffer: ByteArray?) {}
                    override fun onEndOfSpeech() {}
                    override fun onPartialResults(partialResults: Bundle?) {}
                    override fun onEvent(eventType: Int, params: Bundle?) {}
                })
                micButton.isEnabled = false
                sr.startListening(
                    Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                        .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                        .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
                )
            }
        } catch (e: Throwable) {
            micButton.isEnabled = true
            statusText.setText(R.string.rules_reading_no_recognizer)
        }
    }

    private fun handleHeard(heard: List<String>) {
        micButton.isEnabled = false
        statusText.setText(R.string.rules_reading_checking)
        val target = rules[index]
        // Off the main thread: the meaning check runs the sentence model. Same single worker that
        // loaded the model, so a judge request always queues behind the load.
        worker.execute {
            val model = embedder
            val verdicts = heard.map { judgeReading(model, target, it, rules) to it }
            val best = verdicts.firstOrNull { it.first.passed }
                ?: verdicts.maxByOrNull { it.first.gist ?: it.first.wordAccuracy }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                micButton.isEnabled = true
                onVerdict(best?.first, best?.second.orEmpty())
            }
        }
    }

    private fun onVerdict(verdict: ReadingVerdict?, heardText: String) {
        if (verdict != null && verdict.passed) {
            index++
            if (index >= rules.size) {
                RulesReadingStore.markPassed(this)
                finish()
            } else {
                showRule()
            }
            return
        }
        // Shown on purpose: the parent can see exactly what the phone heard and how it scored
        // (needed to tune the meaning threshold on real rules).
        val words = ((verdict?.wordAccuracy ?: 0.0) * 100).toInt()
        val meaning = verdict?.gist?.let { "${(it * 100).toInt()}%" } ?: "n/a"
        statusText.text = getString(R.string.rules_reading_try_again) + "\n\n" +
            getString(R.string.rules_reading_heard, heardText, words, meaning) +
            (verdict?.let { "\n(${it.reason})" } ?: "")
    }

    private fun parentUnlock() {
        showPinGate(
            activity = this,
            titleSetRes = R.string.app_assignment_pin_dialog_title_set,
            messageSetRes = R.string.app_assignment_pin_dialog_message_set,
            titleVerifyRes = R.string.app_assignment_pin_dialog_title_verify,
            messageVerifyRes = R.string.app_assignment_pin_dialog_message_verify,
            onVerified = {
                RulesReadingStore.markParentUnlocked(this)
                finish()
            },
            onCancelledOrFailed = { /* stay on the reading screen */ },
            // Never let the child create the first PIN here — it would hand her the unlock.
            allowBootstrap = false
        )
    }

    /** "Not now": other apps stay usable; the SMS/dialer lock is unaffected. */
    private fun snoozeAndFinish() {
        RulesReadingSnooze.snooze()
        finish()
    }

    override fun onPause() {
        // An interruption (call, shade) can leave the recognizer without a result/error callback,
        // which would keep the mic button disabled; cancel and re-enable it.
        try { recognizer?.cancel() } catch (e: Throwable) { }
        if (::micButton.isInitialized) micButton.isEnabled = true
        super.onPause()
    }

    override fun onDestroy() {
        recognizer?.destroy()
        recognizer = null
        worker.execute { embedder?.close(); embedder = null }
        worker.shutdown()
        super.onDestroy()
    }
}
