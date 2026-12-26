package dev.ihorshevchuk.piper.utils

/**
 * Maps offsets in decoded plain text back to UTF-16 ranges in the
 * original source text it was decoded from.
 *
 * Decoded text and source text diverge wherever the source encodes a
 * character indirectly: an XML entity (`&amp;` is one decoded unit but
 * five source units), a numeric character reference, a CRLF pair
 * normalized to LF, or markup sitting between two text runs. A map is a
 * short list of runs; an ordinary paragraph is a single identity run and
 * each escape adds at most one more.
 *
 * Speech markers use this so their ranges always address the text the
 * caller actually supplied, even when that text is SSML.
 */
class TextSourceMap internal constructor(
    private val runs: List<Run>,
    /** Length of the decoded text this map covers, in UTF-16 units. */
    val decodedLength: Int
) {
    internal data class Run(
        val decodedStart: Int,
        val decodedLength: Int,
        val sourceStart: Int,
        val sourceLength: Int
    ) {
        val isIdentity: Boolean get() = decodedLength == sourceLength
    }

    /** Source range covering the whole decoded text, or null when empty. */
    fun wholeRange(): MarkerRange? =
        if (decodedLength == 0) null else sourceRange(0, decodedLength)

    /**
     * Source range for the decoded span `[offset, offset + length)`.
     * A span touching part of an escape expands to the whole escape:
     * highlighting half of `&amp;` is meaningless, so the range covers
     * the full entity in the source. Returns null when the span is empty
     * or outside the decoded text.
     */
    fun sourceRange(offset: Int, length: Int): MarkerRange? {
        if (offset < 0 || length <= 0 || offset + length > decodedLength) return null
        val first = runAt(offset)
        val last = runAt(offset + length - 1)
        val start = if (first.isIdentity) {
            first.sourceStart + (offset - first.decodedStart)
        } else {
            first.sourceStart
        }
        val end = if (last.isIdentity) {
            last.sourceStart + (offset + length - last.decodedStart)
        } else {
            last.sourceStart + last.sourceLength
        }
        return MarkerRange(start, end - start)
    }

    /**
     * A map for the decoded sub-span `[offset, offset + length)`, with
     * decoded offsets rebased to zero and source offsets unchanged.
     * Returns null when the span is empty or outside the decoded text.
     */
    fun subMap(offset: Int, length: Int): TextSourceMap? {
        if (offset < 0 || length <= 0 || offset + length > decodedLength) return null
        val end = offset + length
        val clipped = mutableListOf<Run>()
        for (run in runs) {
            val runEnd = run.decodedStart + run.decodedLength
            if (runEnd <= offset || run.decodedStart >= end) continue
            if (run.isIdentity) {
                val from = maxOf(offset, run.decodedStart)
                val to = minOf(end, runEnd)
                clipped += Run(
                    decodedStart = from - offset,
                    decodedLength = to - from,
                    sourceStart = run.sourceStart + (from - run.decodedStart),
                    sourceLength = to - from
                )
            } else {
                // An escape is atomic: keep it whole even if the span
                // clips it, matching sourceRange's expansion.
                clipped += Run(
                    decodedStart = run.decodedStart - offset,
                    decodedLength = run.decodedLength,
                    sourceStart = run.sourceStart,
                    sourceLength = run.sourceLength
                )
            }
        }
        return if (clipped.isEmpty()) null else TextSourceMap(clipped, length)
    }

    private fun runAt(offset: Int): Run {
        var low = 0
        var high = runs.size - 1
        while (low < high) {
            val middle = (low + high) / 2
            if (offset < runs[middle].decodedStart + runs[middle].decodedLength) {
                high = middle
            } else {
                low = middle + 1
            }
        }
        return runs[low]
    }

    companion object {
        /** Map for text that appears verbatim in the source at [sourceStart]. */
        fun identity(sourceStart: Int, length: Int): TextSourceMap =
            TextSourceMap(listOf(Run(0, length, sourceStart, length)), length)
    }
}
