package ui.components

import java.time.LocalDate
import java.time.LocalDateTime
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Expected strings are the CLDR short date and short time of each locale, written out by hand
 * (US month first with a 12-hour clock, GB day first with a 24-hour clock, German dotted), never read
 * back from the formatter under test.
 */
class LocalizedDatesTest {
    private val usa = LocalizedDates(Locale.forLanguageTag("en-US"))
    private val britain = LocalizedDates(Locale.forLanguageTag("en-GB"))
    private val germany = LocalizedDates(Locale.forLanguageTag("de"))

    private val afternoon = LocalDateTime.of(2025, 10, 14, 15, 42, 7)

    @Test
    fun `en-US shows month first with a four-digit year and a 12-hour time`() {
        assertEquals("10/14/2025", usa.date(afternoon.toLocalDate()))
        assertEquals("3:42 PM", usa.time(afternoon))
        assertEquals("10/14/2025 3:42 PM", usa.dateTime(afternoon))
    }

    @Test
    fun `en-GB shows day first and a 24-hour time`() {
        assertEquals("14/10/2025", britain.date(afternoon.toLocalDate()))
        assertEquals("15:42", britain.time(afternoon))
        assertEquals("14/10/2025 15:42", britain.dateTime(afternoon))
    }

    @Test
    fun `de shows day dot month dot year and a 24-hour time`() {
        assertEquals("14.10.2025", germany.date(afternoon.toLocalDate()))
        assertEquals("15:42", germany.time(afternoon))
        assertEquals("14.10.2025 15:42", germany.dateTime(afternoon))
    }

    @Test
    fun `single-digit day and month follow the locale's padding`() {
        val march5 = LocalDate.of(2025, 3, 5)
        assertEquals("3/5/2025", usa.date(march5))
        assertEquals("05/03/2025", britain.date(march5))
        assertEquals("05.03.2025", germany.date(march5))
    }

    @Test
    fun `morning and midnight in en-US`() {
        assertEquals("9:05 AM", usa.time(LocalDateTime.of(2025, 10, 14, 9, 5)))
        assertEquals("12:00 AM", usa.time(LocalDateTime.of(2025, 10, 14, 0, 0)))
    }

    @Test
    fun `a locale whose short year is two digits is widened to four`() {
        // ko-KR short date is "yy. M. d." in CLDR: 25. 10. 14. without the widening.
        assertEquals("2025. 10. 14.", LocalizedDates(Locale.forLanguageTag("ko-KR")).date(afternoon.toLocalDate()))
    }

    @Test
    fun `a locale whose short year is already full keeps its field order`() {
        assertEquals("2025/10/14", LocalizedDates(Locale.forLanguageTag("ja-JP")).date(afternoon.toLocalDate()))
        assertEquals("2025-10-14", LocalizedDates(Locale.forLanguageTag("sv-SE")).date(afternoon.toLocalDate()))
    }

    @Test
    fun `year widening leaves quoted text and longer year fields alone`() {
        assertEquals("dd.MM.yyyy", withFourDigitYear("dd.MM.yy"))
        assertEquals("dd/MM/yyyy", withFourDigitYear("dd/MM/y"))
        assertEquals("yyyy-MM-dd", withFourDigitYear("yyyy-MM-dd"))
        assertEquals("d 'yy' MMM yyyy", withFourDigitYear("d 'yy' MMM yy"))
        assertEquals("d ''yyyy MMM yyyy", withFourDigitYear("d ''yy MMM yy"))
    }

    @Test
    fun `no-break spaces in a time are plain spaces`() {
        // JDK 20+ writes U+202F before AM/PM; a bundled UI font may not carry it, and a string compare would differ by JDK.
        assertEquals("3:42 PM", normalizeSpaces("3:42 PM"))
        assertEquals("3:42 PM", normalizeSpaces("3:42 PM"))
    }

    @Test
    fun `the user locale is the JVM startup locale, not the app's pinned default`() {
        val props = mapOf("user.language" to "de", "user.country" to "DE")
        assertEquals(Locale.GERMANY, userFormatLocale(props::get))
    }

    @Test
    fun `the regional format setting wins over the display language`() {
        val props = mapOf(
            "user.language" to "en", "user.country" to "US",
            "user.language.format" to "en", "user.country.format" to "GB",
        )
        assertEquals(Locale.UK, userFormatLocale(props::get))
    }

    @Test
    fun `a language alone is a valid user locale`() {
        assertEquals(Locale.forLanguageTag("de"), userFormatLocale(mapOf("user.language" to "de")::get))
    }

    @Test
    fun `missing or malformed locale properties fall back to the JVM format locale`() {
        val fallback = Locale.getDefault(Locale.Category.FORMAT)
        assertEquals(fallback, userFormatLocale { null })
        assertEquals(fallback, userFormatLocale(mapOf("user.language" to "not a language!")::get))
    }
}
