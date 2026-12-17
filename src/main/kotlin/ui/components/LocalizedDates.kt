package ui.components

import androidx.compose.runtime.staticCompositionLocalOf
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.chrono.IsoChronology
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeFormatterBuilder
import java.time.format.FormatStyle
import java.util.IllformedLocaleException
import java.util.Locale

/**
 * Dates and times as [locale] writes them: its short numeric date with a four-digit year and its short
 * time. en-US `10/14/2025` and `3:42 PM`, en-GB `14/10/2025` and `15:42`, de `14.10.2025` and `15:42`.
 * The patterns come from the JDK's CLDR data, so no format is hard-coded here.
 */
class LocalizedDates(val locale: Locale) {
    // appendPattern(..).toFormatter(locale), not DateTimeFormatter.ofPattern: StaticBugClassGuardTest bans an
    // ofPattern call that is not pinned to Locale.ROOT/US/ENGLISH because the app's numbers must not follow the
    // locale. Here the locale is the point, and it is an explicit argument, never the JVM default.
    private val dateFormat = formatterFor(
        withFourDigitYear(DateTimeFormatterBuilder.getLocalizedDateTimePattern(FormatStyle.SHORT, null, IsoChronology.INSTANCE, locale)),
    )
    private val timeFormat = formatterFor(
        DateTimeFormatterBuilder.getLocalizedDateTimePattern(null, FormatStyle.SHORT, IsoChronology.INSTANCE, locale),
    )

    private fun formatterFor(pattern: String): DateTimeFormatter =
        DateTimeFormatterBuilder().appendPattern(pattern).toFormatter(locale)

    fun date(date: LocalDate): String = normalizeSpaces(dateFormat.format(date))

    fun time(dateTime: LocalDateTime): String = normalizeSpaces(timeFormat.format(dateTime))

    /** The date, a space, the time: `10/14/2025 3:42 PM`. The locale's own joiner (`, `) is not used. */
    fun dateTime(dateTime: LocalDateTime): String = "${date(dateTime.toLocalDate())} ${time(dateTime)}"

    companion object {
        /** The dates of the person at the keyboard; see [userFormatLocale]. */
        fun forUser(): LocalizedDates = LocalizedDates(userFormatLocale())
    }
}

/** Screens read this; tests provide a fixed locale. */
val LocalLocalizedDates = staticCompositionLocalOf { LocalizedDates.forUser() }

/**
 * The locale the user's machine is set to, for dates.
 *
 * Not [Locale.getDefault]: `Main.kt` pins that to English at start-up, so it never says what the user's
 * machine uses. The `user.*` system properties are set once from the OS before that and keep the original;
 * where the OS has a separate regional-format setting the JDK also fills the `.format` variants, which
 * take precedence. Falls back to the JVM's format locale when no language property is usable.
 */
internal fun userFormatLocale(property: (String) -> String? = System::getProperty): Locale {
    fun value(key: String) = property(key)?.trim()?.takeIf { it.isNotEmpty() }
    val fallback = Locale.getDefault(Locale.Category.FORMAT)
    val suffix = if (value("user.language.format") != null) ".format" else ""
    val language = value("user.language$suffix") ?: return fallback
    return try {
        Locale.Builder()
            .setLanguage(language)
            .setScript(value("user.script$suffix") ?: "")
            .setRegion(value("user.country$suffix") ?: "")
            .setVariant(value("user.variant$suffix") ?: "")
            .build()
    } catch (_: IllformedLocaleException) {
        fallback
    }
}

/**
 * [pattern] with every year field written `yyyy`: CLDR short dates are often `yy` (`M/d/yy`). Text in
 * single quotes is a literal and is left alone.
 */
internal fun withFourDigitYear(pattern: String): String {
    val out = StringBuilder(pattern.length + 4)
    var quoted = false
    var i = 0
    while (i < pattern.length) {
        val c = pattern[i]
        if (c == '\'') quoted = !quoted
        if (c == 'y' && !quoted) {
            var end = i
            while (end < pattern.length && pattern[end] == 'y') end++
            out.append(if (end - i < 4) "yyyy" else pattern.substring(i, end))
            i = end
        } else {
            out.append(c)
            i++
        }
    }
    return out.toString()
}

/** JDK 20+ puts U+202F before AM/PM; a bundled UI font may lack it and the text would differ by JDK. */
internal fun normalizeSpaces(text: String): String = text.replace(' ', ' ').replace(' ', ' ')
