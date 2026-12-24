package com.ubertracker.drivers.engine

data class TextLine(val text: String, val left: Int, val top: Int, val bottom: Int)

/** OCR returns blocks in no fixed order. This rebuilds reading order: top to bottom, then left to right. */
object LineAssembler {
    fun assemble(lines: List<TextLine>): String {
        val rows = mutableListOf<MutableList<TextLine>>()
        for (line in lines.sortedBy { it.top + it.bottom }) {
            val row = rows.lastOrNull()
            val anchor = row?.first()
            val center = (line.top + line.bottom) / 2
            if (anchor != null && center in anchor.top..anchor.bottom) row += line else rows += mutableListOf(line)
        }
        return rows.joinToString("\n") { row -> row.sortedBy { it.left }.joinToString(" ") { it.text } }
    }
}
