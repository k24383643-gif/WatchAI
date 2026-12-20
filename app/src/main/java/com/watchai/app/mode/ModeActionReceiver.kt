package com.watchai.app.mode

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.watchai.app.graph
import kotlinx.coroutines.launch

class ModeActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        context.graph.scope.launch { try { context.graph.mode.setEnabled(false) } finally { pending.finish() } }
    }
}
