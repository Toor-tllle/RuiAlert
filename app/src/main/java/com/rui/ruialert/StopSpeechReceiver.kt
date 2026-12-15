package com.rui.ruialert

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Swiping away an alert notification also stops its voice readout. */
class StopSpeechReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        Speaker.stop()
    }
}
