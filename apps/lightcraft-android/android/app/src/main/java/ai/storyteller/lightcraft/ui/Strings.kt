package ai.storyteller.lightcraft.ui

import android.content.Context
import android.content.res.Resources
import androidx.annotation.PluralsRes
import androidx.annotation.StringRes
import androidx.annotation.VisibleForTesting
import java.util.Locale

/**
 * The app's words, in the language the phone (or, from Android 13, the app's own setting) asks for:
 * `res/values` (English) and `res/values-fr` (French). [tr] reads them anywhere, view model and
 * enums included, so the same call serves a composable and a snackbar alike.
 *
 * The resources are the application's, set again by each activity as it starts with the
 * activity's configuration, so a change of language (which recreates the activity) is picked up at once.
 * Labels kept in enums and lists are resource ids read when shown, never words kept from before.
 */
object Strings {
    /** Where the words come from when there are no Android resources (JVM tests). */
    interface Source {
        fun string(@StringRes id: Int): String

        fun plural(@PluralsRes id: Int, count: Int): String
    }

    @Volatile private var resources: Resources? = null

    @VisibleForTesting
    @Volatile
    var testSource: Source? = null

    fun init(context: Context) {
        resources = context.resources
    }

    internal fun string(@StringRes id: Int, args: Array<out Any>): String {
        resources?.let { return if (args.isEmpty()) it.getString(id) else it.getString(id, *args) }
        val pattern = checkNotNull(testSource) { "Strings.init has not been called" }.string(id)
        return if (args.isEmpty()) pattern else String.format(Locale.ROOT, pattern, *args)
    }

    internal fun plural(@PluralsRes id: Int, count: Int, args: Array<out Any>): String {
        resources?.let { return it.getQuantityString(id, count, *args) }
        val pattern = checkNotNull(testSource) { "Strings.init has not been called" }.plural(id, count)
        return String.format(Locale.ROOT, pattern, *args)
    }
}

/** The text of string resource [id]. */
fun tr(@StringRes id: Int): String = Strings.string(id, emptyArray())

/** String resource [id] formatted with [args] (`%1$s`…). */
fun tr(@StringRes id: Int, vararg args: Any): String = Strings.string(id, args)

/** The form of plurals resource [id] for [count], formatted with [args]. */
fun trn(@PluralsRes id: Int, count: Int, vararg args: Any): String = Strings.plural(id, count, args)
