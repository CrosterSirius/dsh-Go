// SPDX-FileCopyrightText: 2026 CikeSeven
// SPDX-License-Identifier: MIT
//
// S2: file-backed YOYO log. The Honor ROM hides app logcat behind an HKS block, so the
// S1/S2 spike needs a plain file under the app's external files dir.

package io.github.ccch1mneyyy.dsh_app.phone.a11y

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal object YoyoLog {
    private const val TAG = "DshYoyo"
    private val lock = Any()

    @Volatile private var file: File? = null

    fun init(context: Context) {
        synchronized(lock) {
            file = runCatching {
                File(context.getExternalFilesDir(null) ?: context.filesDir, "dsh-yoyo.log")
            }.getOrNull()
        }
        write("S1", "log file ${file?.absolutePath ?: "none"}")
    }

    /** A small JSON/text side file next to the log (results the HTTP answer may lose). */
    fun writeData(name: String, text: String) {
        synchronized(lock) {
            val f = file ?: return
            runCatching { File(f.parentFile, name).writeText(text) }
        }
    }

    fun write(section: String, message: String) {
        val line = "${SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US).format(Date())} [$section] $message"
        Log.i(TAG, line)
        synchronized(lock) {
            val f = file ?: return
            runCatching { f.appendText(line + "\n") }
        }
    }
}
