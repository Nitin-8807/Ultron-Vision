package com.vision.ai.voice

import android.content.Context
import com.vision.ai.models.ModelHub
import com.vision.ai.offline.OfflinePaths
import java.io.File

/** Copies the voice shipped in the APK to storage once, and makes it the default. */
object BundledVoice {
    private const val NAME = "vits-piper-hi_IN-rohan-medium"

    fun install(c: Context) {
        val out = File(OfflinePaths.modelsRoot(c), "tts/$NAME")
        val done = File(out, ".done")
        if (done.exists()) return
        Thread {
            runCatching {
                copy(c, "voice/$NAME", out)
                check(File(out, "tokens.txt").exists())
                done.createNewFile()
                val current = ModelHub.selected(c, "tts_dir")
                if (current.isEmpty() || current.contains("priyamvada")) ModelHub.select(c, "tts_dir", out.path)
            }
        }.start()
    }

    fun copy(c: Context, asset: String, out: File) {
        val children = c.assets.list(asset).orEmpty()
        if (children.isEmpty()) {
            out.parentFile?.mkdirs()
            c.assets.open(asset).use { input -> out.outputStream().use { input.copyTo(it) } }
        } else children.forEach { copy(c, "$asset/$it", File(out, it)) }
    }
}
