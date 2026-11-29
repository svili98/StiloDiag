package app.stilodiag

import java.util.Locale

/** The app's language. Texts in the code are Serbian and double as keys into [english]. */
object Lang {
    @Volatile
    var code = "sr"
        private set

    /** Empty follows the phone: Serbian for our languages, English for the rest. */
    fun set(choice: String) {
        code = choice.ifEmpty { if (Locale.getDefault().language in setOf("sr", "hr", "bs", "cnr", "sh")) "sr" else "en" }
    }
}

fun tr(text: String, vararg args: Any?): String {
    val t = if (Lang.code == "en") english[text] ?: text else text
    return if (args.isEmpty()) t else t.format(Locale.ROOT, *args)
}
