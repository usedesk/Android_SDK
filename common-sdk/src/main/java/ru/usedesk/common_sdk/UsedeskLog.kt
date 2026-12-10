
package ru.usedesk.common_sdk

import android.util.Log
import java.util.concurrent.CancellationException
import java.util.concurrent.CopyOnWriteArraySet

object UsedeskLog {
    private const val LOG_KEY = "USEDESK_DBG"

    @Volatile
    private var logsEnabled = false
    private val listeners = CopyOnWriteArraySet<(String) -> Unit>()

    fun enable() {
        logsEnabled = true
    }

    fun disable() {
        logsEnabled = false
    }

    fun addLogListener(logListener: (String) -> Unit) {
        listeners.add(logListener)
    }

    fun removeLogListener(logListener: (String) -> Unit) {
        listeners.remove(logListener)
    }

    fun onLog(logPrefix: String, log: () -> String) {
        if (logsEnabled) {
            val fullLog = "$logPrefix: ${log()}"
            Log.d(LOG_KEY, fullLog)
            listeners.forEach { listener ->
                try {
                    listener(fullLog)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e(LOG_KEY, "Log listener failed", e)
                }
            }
        }
    }
}
