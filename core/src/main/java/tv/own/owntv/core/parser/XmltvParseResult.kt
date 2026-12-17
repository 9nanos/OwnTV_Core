package tv.own.owntv.core.parser

/**
 * What [XmltvParser.parse] made of a file: how many channels and programmes it handed on, and —
 * when the file was not complete XMLTV (cut short, unreadable, an HTML error page, empty) — why.
 */
data class XmltvParseResult(
    val channels: Int,
    val programmes: Int,
    /** Null for a complete file; otherwise a short English reason, for logs and error text. */
    val problem: String?,
) {
    val complete: Boolean get() = problem == null
}
