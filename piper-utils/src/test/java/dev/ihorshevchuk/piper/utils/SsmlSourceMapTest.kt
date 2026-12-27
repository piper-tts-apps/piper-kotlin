package dev.ihorshevchuk.piper.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * SSML source mapping: fragment, sentence and word ranges must address
 * the original SSML source (UTF-16 units), not the decoded plain text,
 * so a client that supplied the SSML can highlight what it sent.
 */
class SsmlSourceMapTest {

    private fun MarkerRange.substringOf(source: String): String =
        source.substring(location, location + length)

    @Test
    fun `fragment source range skips surrounding tags`() {
        val ssml = "<speak>Hello <prosody rate=\"50%\">slow</prosody> world.</speak>"
        val fragments = SsmlParser.parse(ssml).filter { it.pauseMillis == 0L }

        assertEquals(3, fragments.size)
        for (fragment in fragments) {
            assertEquals(fragment.text, fragment.sourceRange!!.substringOf(ssml))
        }
        assertEquals(ssml.indexOf("slow"), fragments[1].sourceRange!!.location)
    }

    @Test
    fun `tags inside a sentence split fragments but ranges stay in source`() {
        val ssml = "<speak>One <emphasis>two</emphasis> three.</speak>"
        val planned = SynthesisPlanner.planSsml(ssml)

        assertTrue(planned.isNotEmpty())
        for (sentence in planned) {
            assertEquals(sentence.text, sentence.range.substringOf(ssml))
        }
    }

    @Test
    fun `entity expands to the whole escape in source`() {
        val ssml = "<speak>Fish &amp; Chips.</speak>"
        val planned = SynthesisPlanner.planSsml(ssml)

        assertEquals(1, planned.size)
        assertEquals("Fish & Chips.", planned[0].text)
        assertEquals("Fish &amp; Chips.", planned[0].range.substringOf(ssml))
        // The decoded "&" word maps onto the full "&amp;" escape.
        val amp = planned[0].sourceMap!!.sourceRange(5, 1)!!
        assertEquals("&amp;", amp.substringOf(ssml))
        val chips = planned[0].sourceMap!!.sourceRange(7, 5)!!
        assertEquals("Chips", chips.substringOf(ssml))
    }

    @Test
    fun `numeric character reference maps to its escape`() {
        val ssml = "<speak>caf&#233; &#x1F600; ok.</speak>"
        val planned = SynthesisPlanner.planSsml(ssml)

        assertEquals(1, planned.size)
        assertTrue(planned[0].text.startsWith("café "))
        assertTrue(planned[0].text.endsWith(" ok."))
        val e = planned[0].sourceMap!!.sourceRange(3, 1)!!
        assertEquals("&#233;", e.substringOf(ssml))
        // The astral reference is one escape in source, however the
        // parser decoded it (surrogate pair or truncated BMP unit).
        val okAt = planned[0].text.indexOf("ok")
        val emoji = planned[0].sourceMap!!.sourceRange(5, okAt - 6)!!
        assertEquals("&#x1F600;", emoji.substringOf(ssml))
    }

    @Test
    fun `sub alias is not spoken so range covers the inner text`() {
        val ssml = "<speak><sub alias=\"World Wide Web\">WWW</sub> rules.</speak>"
        val planned = SynthesisPlanner.planSsml(ssml)

        assertTrue(planned.isNotEmpty())
        assertEquals("WWW", planned[0].text)
        assertEquals(ssml.indexOf("WWW"), planned[0].range.location)
        assertEquals("WWW", planned[0].range.substringOf(ssml))
    }

    @Test
    fun `say-as inner text carries the range`() {
        val ssml = "<speak>Call <say-as interpret-as=\"digits\">123</say-as> now.</speak>"
        val fragments = SsmlParser.parse(ssml).filter { it.pauseMillis == 0L }
        val digits = fragments.single { it.text == "123" }

        assertEquals(ssml.indexOf("123"), digits.sourceRange!!.location)
    }

    @Test
    fun `break fragment carries the tag span`() {
        val ssml = "<speak>Wait.<break time=\"500ms\"/> Go.</speak>"
        val pause = SsmlParser.parse(ssml).single { it.pauseMillis > 0 }

        assertEquals("<break time=\"500ms\"/>", pause.sourceRange!!.substringOf(ssml))
    }

    @Test
    fun `nested prosody ranges follow the innermost text`() {
        val ssml = "<prosody rate=\"200%\">Very <prosody rate=\"50%\">slow</prosody> fast</prosody>"
        val planned = SynthesisPlanner.planSsml(ssml)

        assertEquals(3, planned.size)
        for (sentence in planned) {
            assertEquals(sentence.text, sentence.range.substringOf(ssml))
        }
        assertEquals(ssml.indexOf("slow"), planned[1].range.location)
    }

    @Test
    fun `comment between runs does not break the map`() {
        val ssml = "<speak>Visible <!-- note --> text.</speak>"
        val planned = SynthesisPlanner.planSsml(ssml)

        assertEquals(1, planned.size)
        // Sentence splitting collapses the double space; the map still
        // lands on the right source spans.
        assertEquals("Visible text.", planned[0].text)
        assertEquals(ssml.indexOf("Visible"), planned[0].range.location)
        val text = planned[0].sourceMap!!.sourceRange(8, 4)!!
        assertEquals("text", text.substringOf(ssml))
    }

    @Test
    fun `cdata content maps to its literal span`() {
        val ssml = "<speak><![CDATA[a < b]]> done.</speak>"
        val planned = SynthesisPlanner.planSsml(ssml)

        assertTrue(planned.isNotEmpty())
        assertEquals("a < b done.", planned.joinToString("") { it.text })
        val first = planned[0]
        assertEquals(ssml.indexOf("a < b"), first.range.location)
    }

    @Test
    fun `quoted greater-than in attribute does not end the tag`() {
        val ssml = "<speak><prosody rate=\"50%\" data-note=\"a>b\">Slow.</prosody></speak>"
        val planned = SynthesisPlanner.planSsml(ssml)

        assertEquals(1, planned.size)
        assertEquals("Slow.", planned[0].range.substringOf(ssml))
    }

    @Test
    fun `malformed ssml falls back to identity mapping`() {
        val raw = "<prosody>unclosed"
        val planned = SynthesisPlanner.planSsml(raw)

        assertEquals(1, planned.size)
        assertEquals(raw, planned[0].text)
        assertEquals(MarkerRange(0, raw.length), planned[0].range)
        assertNotNull(planned[0].sourceMap)
    }

    @Test
    fun `plain text through ssml planner maps onto itself`() {
        val planned = SynthesisPlanner.planSsml("Hello world.")

        assertEquals(1, planned.size)
        assertEquals(MarkerRange(0, 12), planned[0].range)
    }

    @Test
    fun `word markers use source coordinates through entities`() {
        val ssml = "<speak>Fish &amp; Chips.</speak>"
        val sentence = SynthesisPlanner.planSsml(ssml).single()
        val markers = SpeechMarker.generateMarkers(
            sentence = sentence.text,
            sentenceRange = sentence.range,
            startByteOffset = 0,
            totalBytes = 4000,
            sourceMap = sentence.sourceMap
        )
        val words = markers.filter { it.type == SpeechMarkerType.WORD }
            .map { it.range.substringOf(ssml) }

        assertEquals(listOf("Fish", "&amp;", "Chips."), words)
    }

    @Test
    fun `source map rejects out of bounds spans`() {
        val map = TextSourceMap.identity(10, 5)
        assertEquals(MarkerRange(12, 2), map.sourceRange(2, 2))
        assertNull(map.sourceRange(4, 2))
        assertNull(map.sourceRange(-1, 1))
        assertNull(map.sourceRange(0, 0))
        assertNull(map.subMap(5, 1))
    }
}
