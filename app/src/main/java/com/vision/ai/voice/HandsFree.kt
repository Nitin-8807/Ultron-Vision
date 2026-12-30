package com.vision.ai.voice

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.os.Handler
import android.os.Looper
import com.vision.ai.brain.VisionAgentEngine
import com.vision.ai.control.OfflineCommands
import com.vision.ai.core.AgentState
import com.vision.ai.core.VisionPrefs
import com.vision.ai.core.VisionStateHub
import com.vision.ai.offline.OfflinePaths
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import java.io.File

/**
 * Always listening with Vosk on the raw microphone, so there is no beep and no internet.
 * English (India) and Hindi models hear the same audio; the better transcript wins.
 */
object HandsFree {
    private val main = Handler(Looper.getMainLooper())
    private val wake = Regex("(?i)(hey |ok |okay |हे )?(vision|विज़न|विजन|विज़न)")
    @Volatile private var generation = 0
    @Volatile var running = false
        private set
    @Volatile private var awakeUntil = 0L
    @Volatile private var once: ((String) -> Unit)? = null

    @Synchronized
    fun start(c: Context) {
        if (running) return
        running = true
        val app = c.applicationContext
        val mine = ++generation
        Thread { listen(app, mine) }.start()
    }

    fun stop() {
        running = false
        generation++
    }

    fun startIfEnabled(c: Context) { if (VisionPrefs.isWakeWordEnabled(c)) start(c) }

    /** A tap on the orb: the next phrase is a command, no wake word needed. */
    fun listenOnce(onResult: (String) -> Unit) {
        once = onResult
        awakeUntil = System.currentTimeMillis() + 8000
        VisionStateHub.setAgentState(AgentState.LISTENING, "LISTENING...")
    }

    private fun model(c: Context, name: String): Model? {
        val dir = File(OfflinePaths.modelsRoot(c), "vosk/$name")
        if (!File(dir, ".done").exists()) {
            BundledVoice.copy(c, "vosk/$name", dir)
            if (!File(dir, "am").exists()) return null
            File(dir, ".done").createNewFile()
        }
        return Model(dir.path)
    }

    @SuppressLint("MissingPermission")
    private fun listen(c: Context, mine: Int) {
        var mic: AudioRecord? = null
        var echo: AcousticEchoCanceler? = null
        val models = ArrayList<Model>()
        val ears = ArrayList<Recognizer>()
        try {
            for (name in listOf("vosk-model-small-en-in-0.4", "vosk-model-small-hi-0.22")) {
                model(c, name)?.let { m ->
                    models.add(m)
                    ears.add(Recognizer(m, 16000f).apply { setWords(true) })
                }
            }
            check(ears.isNotEmpty()) { "speech model missing" }
            mic = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, 16000, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, 32000)
            if (AcousticEchoCanceler.isAvailable()) echo = AcousticEchoCanceler.create(mic.audioSessionId)?.apply { enabled = true }
            mic.startRecording()
            check(mic.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "mic busy or permission missing" }
            val buf = ShortArray(3200)
            var muted = false
            while (generation == mine) {
                val n = mic.read(buf, 0, buf.size)
                if (n <= 0) { Thread.sleep(100); continue }
                val speaking = VisionStateHub.agentState.value == AgentState.SPEAKING ||
                    System.currentTimeMillis() < VisionVoicePipeline.quietUntil
                // Drop whatever echo is left once our own speech ends.
                if (muted && !speaking) ears.forEach { it.reset() }
                muted = speaking
                val ended = ears.map { it.acceptWaveForm(buf, n) }
                if (speaking) {
                    // Partial results make "stop" act before the sentence is over.
                    val live = ears.mapIndexed { i, r ->
                        JSONObject(if (ended[i]) r.result else r.partialResult).let { it.optString("text", it.optString("partial")) }
                    }
                    if (live.any { isStop(it) && !isEcho(it) }) {
                        interrupt(c)
                        ears.forEach { it.reset() }
                        continue
                    }
                }
                if (ended.any { it }) {
                    val texts = ears.mapIndexed { i, r -> parse(if (ended[i]) r.result else r.finalResult) }
                    ears.forEach { it.reset() }
                    var usable = texts.filter { it.first.isNotBlank() }
                    if (speaking) {
                        // While talking, only a new "Vision ..." command may cut in.
                        usable = usable.filter { wake.containsMatchIn(it.first) && !isEcho(it.first) }
                        if (usable.isNotEmpty()) interrupt(c)
                    }
                    heard(c, usable)
                }
            }
        } catch (e: Throwable) {
            VisionStateHub.setAgentState(AgentState.IDLE, "Mic: ${e.message}")
        } finally {
            runCatching { mic?.stop() }
            mic?.release()
            echo?.release()
            ears.forEach { it.close() }
            models.forEach { it.close() }
            if (generation == mine) running = false
        }
    }

    private val stopOnly = Regex("(?i)((vision|विज़न|विजन|hey|ok) )?((stop|wait|quiet|cancel|enough|ruko|रुको|रुक|बस|चुप|रहने दो|जाओ|करो|दो)( |$))+")

    private fun isStop(text: String) = stopOnly.matches(text.trim())

    /** Our own voice coming back through the microphone. */
    private fun isEcho(text: String): Boolean {
        val said = VisionVoicePipeline.lastSpoken.lowercase()
        val words = text.lowercase().split(' ').filter { it.length > 1 && !wake.matches(it) }
        return words.isNotEmpty() && words.all { said.contains(it) }
    }

    private fun interrupt(c: Context) {
        VisionVoicePipeline.quietUntil = 0L
        main.post {
            VisionVoicePipeline.stopSpeaking()
            VisionAgentEngine.cancel(c)
            VisionStateHub.setAgentState(AgentState.IDLE, "Ruk gaya")
        }
    }

    private fun parse(json: String): Pair<String, Double> {
        val o = JSONObject(json)
        val words = o.optJSONArray("result")
        val conf = if (words == null || words.length() == 0) 0.0
            else (0 until words.length()).sumOf { words.getJSONObject(it).optDouble("conf") } / words.length()
        return o.optString("text") to conf
    }

    private fun heard(c: Context, results: List<Pair<String, Double>>) {
        if (results.isEmpty()) return
        val now = System.currentTimeMillis()
        if (results.none { wake.containsMatchIn(it.first) } && now > awakeUntil) return
        val commands = results.map { wake.replace(it.first, "").trim() to it.second }.filter { it.first.isNotEmpty() }
        if (commands.isEmpty()) {
            awakeUntil = now + 8000
            VisionVoicePipeline.speak(c, "Ji")
            return
        }
        // A phrase that is a known phone command beats raw confidence.
        val best = (commands.firstOrNull { OfflineCommands.parse(it.first) != null }
            ?: commands.maxByOrNull { it.second }!!).first
        awakeUntil = 0L
        val target = once
        once = null
        main.post {
            VisionStateHub.setAgentState(AgentState.IDLE, "VISION READY")
            if (target != null) target(best) else VisionAgentEngine.submitGoal(c, best)
        }
    }
}
