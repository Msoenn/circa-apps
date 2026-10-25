package org.circa.exercise.data

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * The recording's heartbeat alarm ([ExerciseService], every [org.circa.exercise.model.Batching.LATENCY_MS] while
 * nobody looks at the screen). A broadcast because the alarm's own wake lock lasts exactly as long as [onReceive],
 * which is where the service takes its short timed one.
 */
class HeartbeatReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == ACTION) ExerciseService.heartbeat()
    }

    companion object {
        const val ACTION = "org.circa.exercise.HEARTBEAT"
    }
}
