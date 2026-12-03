package ru.scooblydoon.thunbudget

internal object NotificationPayloadRedactor {
    fun redact(raw: String): String {
        var safe = raw
        safe = safe.replace(
            Regex("""(?i)(карта|сч[её]т|сч\.?|account)\s*(?:[A-Z]{3}\s*)?[*xх•·.…\d\s-]{3,}"""),
            "$1 [скрыто]"
        )
        safe = safe.replace(
            Regex("""(?i)(\*{2,}|[xхXХ•·.…]{2,})\s*\d{2,6}"""),
            "[номер скрыт]"
        )
        safe = safe.replace(Regex("""(?<!\d)\d{12,19}(?!\d)"""), "[номер скрыт]")
        return safe.take(2_000)
    }
}
