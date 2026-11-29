package io.github.nonock.eztravel.places

import android.content.Context
import io.github.nonock.eztravel.backend.Position
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Where home and work are, as set in the app, kept in [file]. They stay on the
 * phone: never sent to the backend nor logged, and [of] keeps them where
 * Android's backups and transfers to another phone leave them out.
 */
class Places(internal val file: File) {
    /** The places set: none from a file that cannot be read. */
    fun all(): Map<Place, Position> = try {
        val kept = JSONObject(file.readText())
        Place.entries.filter { kept.has(it.name) }.associateWith { place ->
            kept.getJSONObject(place.name).run { Position(getDouble("lat"), getDouble("lon")) }
        }
    } catch (_: IOException) {
        emptyMap()
    } catch (_: JSONException) {
        emptyMap()
    }

    /** Sets [place], or forgets it with no [position]; an [IOException] says it was not saved. */
    fun set(place: Place, position: Position?) {
        val places = if (position == null) all() - place else all() + (place to position)
        val kept = JSONObject()
        for ((each, at) in places) kept.put(each.name, JSONObject().put("lat", at.lat).put("lon", at.lon))
        // Written whole, then renamed: never half a file.
        val draft = File("${file.path}.tmp")
        draft.writeText(kept.toString())
        Files.move(draft.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
    }

    companion object {
        fun of(context: Context) = Places(File(context.noBackupFilesDir, "places.json"))
    }
}
