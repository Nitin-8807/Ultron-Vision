package com.vision.ai.offline

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Bundle
import kotlinx.coroutines.runBlocking
import java.io.File

/** llama.cpp runs in the ":llm" process: if it dies, the app and accessibility stay alive. */
object LlmProcess {
    fun isWorker(): Boolean = runCatching {
        File("/proc/self/cmdline").readText().trim('\u0000', ' ').endsWith(":llm")
    }.getOrDefault(false)

    /** Returns null when the model process died. Uses an unstable client so its death cannot kill us. */
    fun call(c: Context, method: String, arg: String?, extras: Bundle? = null): Bundle? = runCatching {
        val client = c.contentResolver.acquireUnstableContentProviderClient("${c.packageName}.llm") ?: return null
        try { client.call(method, arg, extras) } finally { client.close() }
    }.getOrNull()

    fun deathReason(c: Context): String {
        if (Build.VERSION.SDK_INT < 30) return "model process band ho gaya"
        val info = c.getSystemService(ActivityManager::class.java)
            .getHistoricalProcessExitReasons(c.packageName, 0, 10)
            .firstOrNull { it.processName.endsWith(":llm") } ?: return "model process band ho gaya"
        return when (info.reason) {
            ApplicationExitInfo.REASON_LOW_MEMORY -> "RAM khatam. Chhota model lo."
            ApplicationExitInfo.REASON_CRASH_NATIVE -> "native crash (${info.description ?: "status ${info.status}"}). Ye model support nahi ho raha."
            else -> "reason ${info.reason}: ${info.description ?: info.status}"
        }
    }
}

class LlmProvider : ContentProvider() {
    override fun onCreate() = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle = runBlocking {
        val c = context!!.applicationContext
        Bundle().apply {
            when (method) {
                "load" -> putBoolean("ok", OfflineLlmManager.loadModel(c, File(arg!!)))
                "generate" -> putString("text", OfflineLlmManager.generateStreaming(arg!!, extras?.getString("system").orEmpty(), {}, {}))
                "unload" -> OfflineLlmManager.unload(c)
            }
            putString("status", OfflineLlmManager.status.value)
        }
    }

    override fun query(u: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?) = null
    override fun getType(u: Uri): String? = null
    override fun insert(u: Uri, v: ContentValues?): Uri? = null
    override fun delete(u: Uri, s: String?, a: Array<out String>?) = 0
    override fun update(u: Uri, v: ContentValues?, s: String?, a: Array<out String>?) = 0
}
