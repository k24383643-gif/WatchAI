package com.watchai.app.util

import android.content.Context
import android.util.Log
import java.io.File

/** Only fixed diagnostic codes, job IDs and attempt numbers; never response text or URIs. */
class LocalLog(context: Context) {
    private val file = File(context.noBackupFilesDir, "diagnostics.log")
    @Synchronized fun event(code: String, jobId: Long = 0, attempt: Int = 0) {
        if (file.length() > 256 * 1024) file.writeText("")
        val line = "${System.currentTimeMillis()} $code job=$jobId attempt=$attempt"
        runCatching { file.appendText(line + "\n") }
        Log.i("WatchAI", line)
    }
    @Synchronized fun clear() { file.delete() }
}
