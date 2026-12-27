package dev.ihorshevchuk.piper.utils

/**
 * One sentence ready for synthesis.
 *
 * @param text the sentence text.
 * @param range the sentence's range in the utterance source text (UTF-16
 * units), for speech markers. For SSML this addresses the original SSML
 * source, markup included, so a client that supplied the SSML can
 * highlight the right span of what it sent.
 * @param rate the SSML prosody rate multiplier that produced this sentence;
 * 1.0 for plain text.
 * @param pauseMillis silence to render instead of speech, from SSML
 * `<break>`; 0 means synthesize [text]. Pause sentences carry empty text
 * and no markers - they only advance the audio timeline.
 * @param sourceMap maps offsets in [text] back to source ranges, for
 * word markers inside an SSML sentence whose source encoding differs
 * from the decoded text (entities, markup between runs). Null for plain
 * text, where [range] already locates every word contiguously.
 */
data class PlannedSentence(
    val text: String,
    val range: MarkerRange,
    val rate: Float = 1.0f,
    val pauseMillis: Long = 0L,
    val sourceMap: TextSourceMap? = null
)

/**
 * Pure sentence-planning half of the synthesis pipeline.
 *
 * Splits an utterance into sentences, locates each sentence in the source
 * text for markers (sequential search), and for
 * SSML carries each fragment's prosody rate so the engine can resolve it to
 * a lengthScale via [SpeedCurve.lengthScaleForRate].
 */
object SynthesisPlanner {

    /**
     * Plans plain-text synthesis: every sentence gets rate 1.0 and a range
     * into [text].
     */
    fun plan(text: String): List<PlannedSentence> =
        locateSentences(text, 1.0f)

    /**
     * Plans SSML synthesis: parses [ssml] into fragments and splits each
     * fragment into sentences. Sentence ranges address the original SSML
     * source via each fragment's source map; a fragment that could not
     * be mapped plans its sentences with [RANGE_NOT_FOUND] (synthesized,
     * no markers) rather than coordinates in the wrong text.
     */
    fun planSsml(ssml: String): List<PlannedSentence> {
        val out = mutableListOf<PlannedSentence>()
        for (fragment in SsmlParser.parse(ssml)) {
            if (fragment.pauseMillis > 0) {
                // SSML <break>: a silent sentence at the break's position.
                // The orchestrator renders it as silence so the marker byte
                // offsets of the sentences around it stay correct.
                out += PlannedSentence(
                    text = "",
                    range = fragment.sourceRange ?: RANGE_NOT_FOUND,
                    pauseMillis = fragment.pauseMillis
                )
            } else {
                out += locateSsmlSentences(fragment)
            }
        }
        return out
    }

    private fun locateSsmlSentences(fragment: SsmlFragment): List<PlannedSentence> {
        val out = mutableListOf<PlannedSentence>()
        var searchFrom = 0
        for (sentence in SentenceSplitter.split(fragment.text)) {
            val map = fragment.sourceMap
            val located = if (map == null) null else locateInFragment(fragment.text, sentence, searchFrom)
            if (located == null || map == null) {
                out.add(PlannedSentence(sentence, RANGE_NOT_FOUND, fragment.rate))
                continue
            }
            searchFrom = located.fragmentEnd
            val sentenceMap = alignmentMap(map, located.alignment, sentence.length)
            val range = sentenceMap?.wholeRange()
            if (range == null) {
                out.add(PlannedSentence(sentence, RANGE_NOT_FOUND, fragment.rate))
            } else {
                out.add(
                    PlannedSentence(
                        text = sentence,
                        range = range,
                        rate = fragment.rate,
                        sourceMap = sentenceMap
                    )
                )
            }
        }
        return out
    }

    /** A sentence located in fragment text: per-character alignment. */
    private class Located(val alignment: List<Pair<Int, Int>>, val fragmentEnd: Int)

    /**
     * Locates [sentence] in [fragmentText] at or after [searchFrom].
     * Sentence splitting collapses whitespace runs to single spaces, so
     * matching tolerates extra whitespace in the fragment where the
     * sentence has one space. The alignment pairs every sentence offset
     * with the fragment offset it came from.
     */
    private fun locateInFragment(
        fragmentText: String,
        sentence: String,
        searchFrom: Int
    ): Located? {
        if (sentence.isEmpty()) return null
        var start = fragmentText.indexOf(sentence[0], searchFrom)
        while (start >= 0) {
            val alignment = mutableListOf<Pair<Int, Int>>()
            var i = 0
            var j = start
            while (i < sentence.length && j < fragmentText.length) {
                when {
                    sentence[i] == ' ' && fragmentText[j].isWhitespace() -> {
                        // Collapsed run: the sentence space aligns with
                        // the first whitespace unit, the rest is skipped.
                        // Checked before plain equality, which would
                        // consume only the first unit of the run.
                        alignment += i to j
                        i++
                        while (j < fragmentText.length && fragmentText[j].isWhitespace()) j++
                    }
                    sentence[i] == fragmentText[j] -> {
                        alignment += i to j
                        i++
                        j++
                    }
                    else -> break
                }
            }
            if (i == sentence.length) return Located(alignment, j)
            start = fragmentText.indexOf(sentence[0], start + 1)
        }
        return null
    }

    /**
     * Composes a sentence-to-fragment [alignment] with the fragment's
     * source map into a sentence-to-source map. Characters whose source
     * encoding is an escape stay atomic runs; verbatim runs merge.
     */
    private fun alignmentMap(
        fragmentMap: TextSourceMap,
        alignment: List<Pair<Int, Int>>,
        sentenceLength: Int
    ): TextSourceMap? {
        val runs = mutableListOf<TextSourceMap.Run>()
        for ((sentenceOffset, fragmentOffset) in alignment) {
            val source = fragmentMap.sourceRange(fragmentOffset, 1) ?: return null
            val last = runs.lastOrNull()
            if (last != null && source.length == 1 && last.isIdentity &&
                last.decodedStart + last.decodedLength == sentenceOffset &&
                last.sourceStart + last.sourceLength == source.location
            ) {
                runs[runs.size - 1] = last.copy(
                    decodedLength = last.decodedLength + 1,
                    sourceLength = last.sourceLength + 1
                )
            } else {
                runs += TextSourceMap.Run(sentenceOffset, 1, source.location, source.length)
            }
        }
        return if (runs.isEmpty()) null else TextSourceMap(runs, sentenceLength)
    }

    /**
     * Splits plain [text] into sentences and locates each one
     * sequentially. Whitespace-collapsed sentences still locate (see
     * [locateInFragment]) and carry a source map so word markers land on
     * the original offsets; a sentence that cannot be located at all is
     * still planned, with [RANGE_NOT_FOUND] and no markers.
     */
    private fun locateSentences(
        text: String,
        rate: Float
    ): List<PlannedSentence> {
        val identity = TextSourceMap.identity(0, text.length)
        val out = mutableListOf<PlannedSentence>()
        var searchFrom = 0
        for (sentence in SentenceSplitter.split(text)) {
            val located = locateInFragment(text, sentence, searchFrom)
            val sentenceMap = located?.let { alignmentMap(identity, it.alignment, sentence.length) }
            val range = sentenceMap?.wholeRange()
            if (located == null || range == null) {
                out.add(PlannedSentence(text = sentence, range = RANGE_NOT_FOUND, rate = rate))
            } else {
                searchFrom = located.fragmentEnd
                // Contiguous sentences need no map: range locates words.
                val contiguous = range.length == sentence.length
                out.add(
                    PlannedSentence(
                        text = sentence,
                        range = range,
                        rate = rate,
                        sourceMap = if (contiguous) null else sentenceMap
                    )
                )
            }
        }
        return out
    }

    /**
     * Range for a sentence that could not be located in the source text
     * (the not-found marker); the orchestrator synthesizes it but emits
     * no markers.
     */
    val RANGE_NOT_FOUND = MarkerRange(-1, 0)
}
