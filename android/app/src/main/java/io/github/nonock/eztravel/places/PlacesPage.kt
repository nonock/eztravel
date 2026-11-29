package io.github.nonock.eztravel.places

import android.Manifest
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.outlined.Warning
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import io.github.nonock.eztravel.R
import io.github.nonock.eztravel.backend.Position
import io.github.nonock.eztravel.settings.MenuRow
import kotlinx.coroutines.launch
import java.io.IOException

/** A place is set to within this many meters at worst: a circle of [Place.RADIUS] around it still holds it. */
private const val PRECISE = 50f

/** Why a place was not set. */
private enum class Trouble(@StringRes val words: Int) {
    NOT_ALLOWED(R.string.places_not_allowed),
    NOT_FOUND(R.string.places_not_found),
    NOT_SAVED(R.string.places_not_saved),
}

/**
 * Home and work, each set where the phone is, or forgotten: going out of them
 * starts the trip. Says whether they are watched, and opens Android's settings
 * while the app may not always know where the phone is.
 */
@Composable
fun PlacesPage(modifier: Modifier = Modifier, places: Places = Places.of(LocalContext.current)) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var set by remember { mutableStateOf(places.all().keys) }
    var access by remember { mutableStateOf(Fences.access(context)) }
    // Null until Google's services answer.
    var watched by remember { mutableStateOf<Boolean?>(null) }
    var locating by remember { mutableStateOf<Place?>(null) }
    var trouble by remember { mutableStateOf<Trouble?>(null) }
    // The place to set once the user has answered Android, which may restart the app meanwhile.
    var asked by rememberSaveable { mutableStateOf<Place?>(null) }

    fun watch() {
        set = places.all().keys
        access = Fences.access(context)
        watched = null
        Fences.refresh(context, places) { watched = it }
    }

    fun save(place: Place, position: Position?) {
        trouble = try {
            places.set(place, position)
            null
        } catch (_: IOException) {
            Trouble.NOT_SAVED
        }
        watch()
    }

    fun locate(place: Place) {
        scope.launch {
            trouble = null
            locating = place
            val here = Fences.here(context)
            locating = null
            if (here?.accuracy != null && here.accuracy <= PRECISE) save(place, here.position) else trouble = Trouble.NOT_FOUND
        }
    }

    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        access = Fences.access(context)
        if (access == Access.NONE) trouble = Trouble.NOT_ALLOWED else locate(asked!!)
    }

    // Again each time the app comes back, as from Android's settings.
    LifecycleResumeEffect(Unit) {
        watch()
        onPauseOrDispose {}
    }

    Column(modifier) {
        Text(
            stringResource(R.string.places_explained),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(bottom = 8.dp),
        )
        for (place in Place.entries) {
            PlaceRow(
                stringResource(place.label),
                isSet = place in set,
                locating = locating == place,
                enabled = locating == null,
                onHere = {
                    if (access == Access.NONE) {
                        asked = place
                        // Android only gives the precise one along with the approximate one.
                        ask.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
                    } else {
                        locate(place)
                    }
                },
                onForget = { save(place, null) },
            )
        }
        trouble?.let { Text(stringResource(it.words), color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(top = 8.dp)) }
        when {
            set.isEmpty() -> Unit
            access != Access.ALWAYS -> MenuRow(Icons.Outlined.Warning, R.string.places_always, R.string.places_always_about) {
                context.startActivity(appSettings(context))
            }
            watched == true -> Text(stringResource(R.string.places_watched), modifier = Modifier.padding(top = 8.dp))
            watched == false -> Text(
                stringResource(R.string.places_unwatched),
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(top = 8.dp),
            )
        }
    }
}

private val Place.label: Int
    @StringRes get() = if (this == Place.HOME) R.string.places_home else R.string.places_work

/** This app's page in Android's settings, where its permissions are: asked again and again, Android stops showing its own dialog. */
private fun appSettings(context: Context) =
    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))

@Composable
private fun PlaceRow(name: String, isSet: Boolean, locating: Boolean, enabled: Boolean, onHere: () -> Unit, onForget: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(name, style = MaterialTheme.typography.bodyLarge)
            Text(
                stringResource(if (locating) R.string.places_locating else if (isSet) R.string.places_set else R.string.places_unset),
                color = if (isSet) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        TextButton(onClick = onHere, enabled = enabled) { Text(stringResource(R.string.places_here)) }
        if (isSet) {
            IconButton(onClick = onForget, enabled = enabled) {
                Icon(Icons.Filled.Close, contentDescription = stringResource(R.string.places_forget, name), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}
