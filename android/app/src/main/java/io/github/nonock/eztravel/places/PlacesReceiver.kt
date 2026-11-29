package io.github.nonock.eztravel.places

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.google.android.gms.location.GeofencingEvent

/**
 * The phone going out of home or work, or the circles lost, as Google's
 * services tell; after a restart or an update of the app, which forget the
 * circles, sets them anew.
 */
class PlacesReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        if (intent.action != ACTION_EXIT) {
            // Kept running until Google's services have answered.
            val pending = goAsync()
            return Fences.refresh(app) { pending.finish() }
        }
        val event = GeofencingEvent.fromIntent(intent) ?: return
        if (event.hasError()) return Fences.setLost(app, true)
        Fences.exit(event)?.let { ExitJob.schedule(app, it) }
    }

    companion object {
        const val ACTION_EXIT = "io.github.nonock.eztravel.places.EXIT"
    }
}
