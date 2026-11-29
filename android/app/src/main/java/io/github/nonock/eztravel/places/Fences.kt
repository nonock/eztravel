package io.github.nonock.eztravel.places

import android.Manifest
import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Location
import android.os.Build
import androidx.core.app.PendingIntentCompat
import androidx.core.content.edit
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.Geofence
import com.google.android.gms.location.GeofencingClient
import com.google.android.gms.location.GeofencingEvent
import com.google.android.gms.location.GeofencingRequest
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.CancellationTokenSource
import io.github.nonock.eztravel.backend.Position
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Instant
import kotlin.coroutines.resume

/** What Android lets the app know of where precisely the phone is: nothing, or while it shows, or always. */
enum class Access {
    NONE,
    WHILE_SHOWN,
    ALWAYS,
    ;

    companion object {
        /** From what is allowed: Android asks for [always] apart from version 10 on. */
        fun of(precise: Boolean, always: Boolean, sdk: Int): Access = when {
            !precise -> NONE
            always || sdk < Build.VERSION_CODES.Q -> ALWAYS
            else -> WHILE_SHOWN
        }
    }
}

/** Where the phone is, right to within [accuracy] meters when known. */
data class Fix(val position: Position, val accuracy: Float?)

/**
 * A circle around home and around work, of which the phone's Google services
 * tell [PlacesReceiver] the exits, even with the app closed.
 *
 * They forget the circles when the phone restarts or the app is updated, and
 * lose them when location is turned off. They are set anew then, by [refresh]
 * or, once lost, by [again] at the next launch; not at every launch, as a
 * circle set on the way out would miss the exit.
 */
object Fences {
    private const val PREFERENCES = "fences"
    private const val LOST = "lost"

    /** A precise position takes a while indoors: past that, better to try again. */
    private const val PRECISE_MS = 20_000L

    /** What the user allows; tests put a fake in its place. */
    @Volatile
    var access: (Context) -> Access = { context ->
        val allowed = { permission: String -> context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED }
        @SuppressLint("InlinedApi") // Never allowed before Android 10, which does not ask for it.
        val always = allowed(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        Access.of(allowed(Manifest.permission.ACCESS_FINE_LOCATION), always, Build.VERSION.SDK_INT)
    }

    /** Watches these places and no other, then says whether it could; tests put a fake in its place. */
    @Volatile
    var watch: (Context, Map<Place, Position>, (Boolean) -> Unit) -> Unit = { context, places, done ->
        set(context, LocationServices.getGeofencingClient(context), places, done)
    }

    /** Where the phone is now, precisely, or null; tests put a fake in its place. */
    @Volatile
    var here: suspend (Context) -> Fix? = { context -> precise(LocationServices.getFusedLocationProviderClient(context)) }

    /** Watches the [places] set, or none without leave to always know where the phone is; [done] says whether it could. */
    fun refresh(context: Context, places: Places = Places.of(context), done: (Boolean) -> Unit = {}) {
        watch(context, if (access(context) == Access.ALWAYS) places.all() else emptyMap()) { could ->
            setLost(context, !could)
            done(could)
        }
    }

    /** [refresh], if the circles were lost or could not be set. */
    fun again(context: Context, places: Places = Places.of(context)) {
        if (isLost(context)) refresh(context, places)
    }

    internal fun isLost(context: Context): Boolean = preferences(context).getBoolean(LOST, false)

    internal fun setLost(context: Context, lost: Boolean) = preferences(context).edit { putBoolean(LOST, lost) }

    private fun preferences(context: Context) = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)

    /** What Google's services send back, filled in, when the phone goes out of a circle. */
    internal fun exits(context: Context): Intent = Intent(context, PlacesReceiver::class.java).setAction(PlacesReceiver.ACTION_EXIT)

    @SuppressLint("MissingPermission") // [refresh] gives places only with leave.
    internal fun set(context: Context, client: GeofencingClient, places: Map<Place, Position>, done: (Boolean) -> Unit) {
        val others = Place.entries.filter { it !in places }.map { it.name }
        if (others.isNotEmpty()) client.removeGeofences(others)
        if (places.isEmpty()) return done(true)
        val request = GeofencingRequest.Builder()
            // Nothing is told of where the phone is already.
            .setInitialTrigger(0)
            .addGeofences(
                places.map { (place, at) ->
                    Geofence.Builder()
                        .setRequestId(place.name)
                        .setCircularRegion(at.lat, at.lon, Place.RADIUS)
                        .setExpirationDuration(Geofence.NEVER_EXPIRE)
                        .setTransitionTypes(Geofence.GEOFENCE_TRANSITION_EXIT)
                        .build()
                },
            )
            .build()
        // Google's services fill it in, so it cannot be immutable: it names its receiver, which no other app can be.
        val told = PendingIntentCompat.getBroadcast(context, 0, exits(context), PendingIntent.FLAG_UPDATE_CURRENT, true)!!
        client.addGeofences(request, told).addOnCompleteListener { done(it.isSuccessful) }
    }

    /** The first place of the app's that [event] says the phone went out of; null without a position to say when. */
    internal fun exit(event: GeofencingEvent): Exit? {
        val seen = event.triggeringLocation ?: return null
        if (event.geofenceTransition != Geofence.GEOFENCE_TRANSITION_EXIT) return null
        val left = event.triggeringGeofences.orEmpty().map { it.requestId }
        val place = Place.entries.firstOrNull { it.name in left } ?: return null
        return Exit(place, Instant.ofEpochMilli(seen.time), seen.sureness())
    }

    @SuppressLint("MissingPermission") // Asked for before: see [PlacesPage].
    internal suspend fun precise(client: FusedLocationProviderClient, timeoutMs: Long = PRECISE_MS): Fix? = withTimeoutOrNull(timeoutMs) {
        suspendCancellableCoroutine { found ->
            val cancel = CancellationTokenSource()
            found.invokeOnCancellation { cancel.cancel() }
            client.getCurrentLocation(Priority.PRIORITY_HIGH_ACCURACY, cancel.token).addOnCompleteListener { task ->
                val here = if (task.isSuccessful) task.result else null
                found.resume(here?.let { Fix(Position(it.latitude, it.longitude), it.sureness()) })
            }
        }
    }

    private fun Location.sureness(): Float? = if (hasAccuracy()) accuracy else null
}
