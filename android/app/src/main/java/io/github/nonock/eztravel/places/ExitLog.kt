package io.github.nonock.eztravel.places

import android.content.Context
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Instant

/**
 * The last [exit], [handled] then: the departure of the [train] its trip is
 * for, or [why] none started. Times only: never where the phone was.
 */
data class LastExit(val exit: Exit, val handled: Instant, val train: Instant?, val why: Why?) {
    companion object {
        fun of(exit: Exit, handled: Instant, outcome: Outcome) = when (outcome) {
            is Outcome.Start -> LastExit(exit, handled, outcome.leave.train.expected, null)
            is Outcome.None -> LastExit(exit, handled, null, outcome.why)
        }
    }
}

/**
 * The last exit, kept in [file] to tell what going out did. [of] keeps it on
 * the phone, where Android's backups leave it out: it says when home or work
 * was left.
 */
class ExitLog(internal val file: File) {
    /** None yet, or none from a file that cannot be read. */
    fun last(): LastExit? = try {
        val kept = JSONObject(file.readText())
        LastExit(
            Exit(
                Place.valueOf(kept.getString(PLACE)),
                Instant.ofEpochMilli(kept.getLong(AT)),
                if (kept.has(ACCURACY)) kept.getDouble(ACCURACY).toFloat() else null,
            ),
            Instant.ofEpochMilli(kept.getLong(HANDLED)),
            if (kept.has(TRAIN)) Instant.ofEpochMilli(kept.getLong(TRAIN)) else null,
            if (kept.has(WHY)) Why.valueOf(kept.getString(WHY)) else null,
        )
    } catch (_: IOException) {
        null
    } catch (_: JSONException) {
        null
    } catch (_: IllegalArgumentException) {
        // A place or a reason this version does not know.
        null
    }

    /** Keeps [last] in place of the one before; an [IOException] says it was not saved. */
    fun keep(last: LastExit) {
        val kept = JSONObject()
            .put(PLACE, last.exit.place.name)
            .put(AT, last.exit.at.toEpochMilli())
            .put(HANDLED, last.handled.toEpochMilli())
        last.exit.accuracy?.let { kept.put(ACCURACY, it.toDouble()) }
        last.train?.let { kept.put(TRAIN, it.toEpochMilli()) }
        last.why?.let { kept.put(WHY, it.name) }
        // Written whole, then renamed: never half a file.
        val draft = File("${file.path}.tmp")
        draft.writeText(kept.toString())
        Files.move(draft.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
    }

    companion object {
        private const val PLACE = "place"
        private const val AT = "at"
        private const val ACCURACY = "accuracy"
        private const val HANDLED = "handled"
        private const val TRAIN = "train"
        private const val WHY = "why"

        fun of(context: Context) = ExitLog(File(context.noBackupFilesDir, "last-exit.json"))
    }
}
