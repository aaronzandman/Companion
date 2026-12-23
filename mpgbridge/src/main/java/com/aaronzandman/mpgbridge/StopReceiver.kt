package com.aaronzandman.mpgbridge

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** The "Stop" action on the run notification — lets you abort mid-submit from anywhere, including while
 *  you're looking at the MPG app. Leaves the current half-filled trip on screen so you can review it. */
class StopReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
        BridgeService.instance?.stopRun()
    }
}
