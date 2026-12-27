package dev.ihorshevchuk.piper.utils

/**
 * Pairs XmlPullParser element events with the character-data spans of the
 * original SSML source, so decoded fragment text can be mapped back to
 * source ranges (see [TextSourceMap]).
 *
 * The pull parser stays responsible for validation, entity decoding and
 * the spoken text itself; this cursor only tracks where in the raw
 * source each run of character data came from. It pre-scans the markup
 * (tags, comments, processing instructions, CDATA sections, doctype)
 * with a quote-aware scanner, then walks that list in step with the
 * parser's start/end-tag events. Any disagreement between the scanner
 * and the parser invalidates the cursor: fragments then carry no source
 * map and simply produce no markers, rather than wrong ones.
 */
internal class SsmlSourceCursor(private val source: String) {

    /** Result of advancing to a tag: the text map before it and its span. */
    class Advance(val textMap: TextSourceMap?, val tagRange: MarkerRange?)

    private sealed interface Markup {
        val start: Int
        val end: Int // exclusive
    }

    private data class Tag(
        override val start: Int,
        override val end: Int,
        val name: String,
        val closing: Boolean,
        val selfClosing: Boolean
    ) : Markup

    /** Comment, processing instruction or doctype: skipped entirely. */
    private data class Ignored(override val start: Int, override val end: Int) : Markup

    /** CDATA section; [contentStart]/[contentEnd] bound the literal text. */
    private data class CData(
        override val start: Int,
        override val end: Int,
        val contentStart: Int,
        val contentEnd: Int
    ) : Markup

    /** A span of character data in the source. */
    private data class TextSpan(val start: Int, val end: Int, val literal: Boolean)

    private val markup: List<Markup>? = scan(source)
    private var markupIndex = 0
    private var previousEnd = 0
    private var pendingEnd: Tag? = null
    private var invalid = markup == null

    /**
     * Advances to the element event the parser just reported, given the
     * character data accumulated since the previous event. Returns the
     * source map for that text (null when the text is empty or cannot be
     * mapped) and the tag's own source span.
     */
    fun beforeTag(name: String, closing: Boolean, text: String): Advance {
        if (invalid) return Advance(null, null)
        pendingEnd?.let { pending ->
            pendingEnd = null
            if (!closing || name != pending.name) {
                invalid = true
                return Advance(null, null)
            }
            return Advance(null, MarkerRange(pending.start, pending.end - pending.start))
        }
        val spans = mutableListOf<TextSpan>()
        val list = markup!!
        while (markupIndex < list.size) {
            val item = list[markupIndex]
            markupIndex++
            if (previousEnd < item.start) {
                spans += TextSpan(previousEnd, item.start, literal = false)
            }
            previousEnd = item.end
            when (item) {
                is Ignored -> continue
                is CData -> {
                    if (item.contentStart < item.contentEnd) {
                        spans += TextSpan(item.contentStart, item.contentEnd, literal = true)
                    }
                    continue
                }
                is Tag -> {
                    if (item.name != name || item.closing != closing) {
                        invalid = true
                        return Advance(null, null)
                    }
                    if (!item.closing && item.selfClosing) pendingEnd = item
                    return Advance(
                        buildMap(spans, text),
                        MarkerRange(item.start, item.end - item.start)
                    )
                }
            }
        }
        // The parser reported a tag the scanner never saw.
        invalid = true
        return Advance(null, null)
    }

    /** Advances to end of input for trailing character data. */
    fun finish(text: String): TextSourceMap? {
        if (invalid) return null
        val spans = mutableListOf<TextSpan>()
        val list = markup!!
        while (markupIndex < list.size) {
            val item = list[markupIndex]
            markupIndex++
            if (previousEnd < item.start) {
                spans += TextSpan(previousEnd, item.start, literal = false)
            }
            previousEnd = item.end
            when (item) {
                is Ignored -> continue
                is CData -> if (item.contentStart < item.contentEnd) {
                    spans += TextSpan(item.contentStart, item.contentEnd, literal = true)
                }
                is Tag -> {
                    invalid = true
                    return null
                }
            }
        }
        if (previousEnd < source.length) {
            spans += TextSpan(previousEnd, source.length, literal = false)
        }
        previousEnd = source.length
        return buildMap(spans, text)
    }

    /**
     * Builds a map for [text] from source [spans], verifying that decoding
     * the spans (entities, line-end normalization) reproduces [text]
     * exactly. Whitespace-only pieces the parser dropped (blank text runs
     * between tags) are skipped. Returns null on any mismatch.
     */
    private fun buildMap(spans: List<TextSpan>, text: String): TextSourceMap? {
        if (text.isEmpty()) return null
        val runs = mutableListOf<TextSourceMap.Run>()
        var decodedPos = 0

        fun append(decoded: String, sourceStart: Int, sourceLength: Int): Boolean {
            if (decoded.isEmpty()) return true
            if (!text.startsWith(decoded, decodedPos)) {
                // A blank run the parser discarded is not part of the text.
                return decoded.isBlank()
            }
            val last = runs.lastOrNull()
            if (last != null && decoded.length == sourceLength && last.isIdentity &&
                last.decodedStart + last.decodedLength == decodedPos &&
                last.sourceStart + last.sourceLength == sourceStart
            ) {
                runs[runs.size - 1] = last.copy(
                    decodedLength = last.decodedLength + decoded.length,
                    sourceLength = last.sourceLength + sourceLength
                )
            } else {
                runs += TextSourceMap.Run(decodedPos, decoded.length, sourceStart, sourceLength)
            }
            decodedPos += decoded.length
            return true
        }

        for (span in spans) {
            if (span.literal) {
                if (!append(source.substring(span.start, span.end), span.start, span.end - span.start)) {
                    return null
                }
                continue
            }
            var pos = span.start
            for (match in ESCAPE.findAll(source, span.start)) {
                if (match.range.first >= span.end) break
                if (match.range.last >= span.end) return null
                if (!append(source.substring(pos, match.range.first), pos, match.range.first - pos)) {
                    return null
                }
                val name = match.groups[1]?.value
                val decoded = if (name == null) "\n" else decodeEntity(name) ?: return null
                val sourceLength = match.range.last + 1 - match.range.first
                if (!append(decoded, match.range.first, sourceLength)) {
                    // Some pull parsers truncate astral numeric references
                    // to a single BMP unit instead of a surrogate pair;
                    // accept whichever form the parser produced.
                    val truncated = truncatedEntity(name) ?: return null
                    if (!append(truncated, match.range.first, sourceLength)) return null
                }
                pos = match.range.last + 1
            }
            if (!append(source.substring(pos, span.end), pos, span.end - pos)) return null
        }
        if (decodedPos != text.length || runs.isEmpty()) return null
        return TextSourceMap(runs, text.length)
    }

    private fun truncatedEntity(name: String?): String? {
        if (name == null || !name.startsWith("#")) return null
        val hex = name.startsWith("#x") || name.startsWith("#X")
        val codePoint = name.drop(if (hex) 2 else 1).toIntOrNull(if (hex) 16 else 10)
            ?: return null
        return if (codePoint > 0xFFFF) codePoint.toChar().toString() else null
    }

    private fun decodeEntity(name: String): String? {
        ENTITIES[name]?.let { return it }
        if (!name.startsWith("#")) return null
        val hex = name.startsWith("#x") || name.startsWith("#X")
        val codePoint = name.drop(if (hex) 2 else 1).toIntOrNull(if (hex) 16 else 10)
            ?: return null
        if (!Character.isValidCodePoint(codePoint)) return null
        return String(Character.toChars(codePoint))
    }

    companion object {
        private val ESCAPE = Regex("""&([^;<&\s]+);|\r\n?""")
        private val ENTITIES = mapOf(
            "amp" to "&", "apos" to "'", "lt" to "<", "gt" to ">", "quot" to "\""
        )

        /** Scans markup spans; null when the source is not scannable. */
        private fun scan(source: String): List<Markup>? {
            val out = mutableListOf<Markup>()
            var i = 0
            while (i < source.length) {
                val lt = source.indexOf('<', i)
                if (lt < 0) break
                when {
                    source.startsWith("<!--", lt) -> {
                        val end = source.indexOf("-->", lt + 4)
                        if (end < 0) return null
                        out += Ignored(lt, end + 3)
                        i = end + 3
                    }
                    source.startsWith("<![CDATA[", lt) -> {
                        val end = source.indexOf("]]>", lt + 9)
                        if (end < 0) return null
                        out += CData(lt, end + 3, lt + 9, end)
                        i = end + 3
                    }
                    source.startsWith("<?", lt) -> {
                        val end = source.indexOf("?>", lt + 2)
                        if (end < 0) return null
                        out += Ignored(lt, end + 2)
                        i = end + 2
                    }
                    source.startsWith("<!", lt) -> {
                        val end = scanDeclaration(source, lt) ?: return null
                        out += Ignored(lt, end)
                        i = end
                    }
                    else -> {
                        val tag = scanTag(source, lt) ?: return null
                        out += tag
                        i = tag.end
                    }
                }
            }
            return out
        }

        /** Doctype and friends: quote- and internal-subset-aware. */
        private fun scanDeclaration(source: String, start: Int): Int? {
            var i = start + 2
            var bracketDepth = 0
            while (i < source.length) {
                when (source[i]) {
                    '"', '\'' -> {
                        val close = source.indexOf(source[i], i + 1)
                        if (close < 0) return null
                        i = close
                    }
                    '[' -> bracketDepth++
                    ']' -> bracketDepth--
                    '>' -> if (bracketDepth <= 0) return i + 1
                }
                i++
            }
            return null
        }

        private fun scanTag(source: String, start: Int): Tag? {
            var i = start + 1
            val closing = i < source.length && source[i] == '/'
            if (closing) i++
            val nameStart = i
            while (i < source.length &&
                (source[i].isLetterOrDigit() || source[i] in "_:.-")
            ) i++
            if (i == nameStart) return null
            val name = source.substring(nameStart, i)
            var quote: Char? = null
            var lastNonSpace = ' '
            while (i < source.length) {
                val c = source[i]
                when {
                    quote != null -> if (c == quote) quote = null
                    c == '"' || c == '\'' -> quote = c
                    c == '<' -> return null
                    c == '>' -> return Tag(
                        start = start,
                        end = i + 1,
                        name = name,
                        closing = closing,
                        selfClosing = !closing && lastNonSpace == '/'
                    )
                    !c.isWhitespace() -> lastNonSpace = c
                }
                i++
            }
            return null
        }
    }
}
