package org.krost.unidrive.cli

/** Terminal cells a string occupies: variation selectors (VS15/VS16) and ZWJ take none. */
internal fun cellWidth(text: String): Int =
    text.codePoints().filter { it != 0xFE0E && it != 0xFE0F && it != 0x200D }.count().toInt()

/** [text] cut to at most [cells] terminal cells, never splitting a glyph from its variation selector. */
internal fun truncateToCells(
    text: String,
    cells: Int,
): String {
    if (cellWidth(text) <= cells) return text
    val sb = StringBuilder()
    var used = 0
    var i = 0
    while (i < text.length) {
        val cp = text.codePointAt(i)
        val zero = cp == 0xFE0E || cp == 0xFE0F || cp == 0x200D
        if (!zero && used == cells) break
        sb.appendCodePoint(cp)
        if (!zero) used++
        i += Character.charCount(cp)
    }
    return sb.toString()
}
