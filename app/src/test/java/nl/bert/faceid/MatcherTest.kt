package nl.bert.faceid

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.sqrt

class MatcherTest {
    private val query = floatArrayOf(1f, 0f)
    private fun reference(score: Float) = floatArrayOf(score, sqrt(1f - score * score))
    private fun person(name: String, vararg scores: Float) = Person(name, scores.map(::reference))

    @Test
    fun singleOutlierCannotIdentifyAnUnknownOrBeatTwoSupportingReferences() {
        val outlier = person("A", 0.99f, 0.30f, 0.20f)
        assertFalse(Matcher.match(query, listOf(outlier), 0.55f).recognised)
        val supported = person("B", 0.72f, 0.10f, 0.78f)
        val match = Matcher.match(query, listOf(outlier, supported), 0.55f)
        assertEquals("B", match.name)
        assertEquals("A", match.runnerUpName)
        assertEquals(0.72f, match.score, 0.001f)
    }

    @Test
    fun closeCompetitorsRemainUnknownRegardlessOfOrder() {
        val a = person("A", 0.91f, 0.80f)
        val b = person("B", 0.81f, 0.78f)
        for (people in listOf(listOf(a, b), listOf(b, a))) {
            val match = Matcher.match(query, people, 0.55f)
            assertNull(match.name)
            assertEquals("B", match.runnerUpName)
            assertEquals(0.78f, match.runnerUpScore, 0.001f)
        }
    }

    @Test
    fun legacySingleReferenceStillHonoursThresholdAndUsesCosine() {
        val people = listOf(Person("A", listOf(floatArrayOf(3f, 4f))))
        assertTrue(Matcher.match(query, people, 0.55f).recognised)
        assertFalse(Matcher.match(query, people, 0.65f).recognised)
    }

    @Test
    fun enrolmentRejectsSwitchingSubjectsAndInvalidVectors() {
        assertTrue(Matcher.consistent(query, emptyList()))
        assertTrue(Matcher.consistent(query, person("A", 0.81f, 0.73f, 0.22f).vectors))
        assertFalse(Matcher.consistent(query, person("A", 0.81f, 0.12f).vectors))
        for (bad in listOf(floatArrayOf(), FloatArray(2), floatArrayOf(Float.NaN, 1f),
            floatArrayOf(Float.POSITIVE_INFINITY, 1f))) {
            assertFalse(Matcher.consistent(bad, emptyList()))
            assertFalse(Matcher.match(query, listOf(Person("A", listOf(query, bad))), 0.55f).recognised)
        }
    }
}
