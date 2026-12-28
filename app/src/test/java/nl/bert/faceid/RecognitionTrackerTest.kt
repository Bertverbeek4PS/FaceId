package nl.bert.faceid

import nl.bert.faceid.RecognitionTracker.Identity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RecognitionTrackerTest {
    private val tracker = RecognitionTracker()
    private val anna = Identity("Anna")
    private val bert = Identity("Bert")
    private fun see(time: Long, vararg faces: Identity) = tracker.observe(faces.toList(), time)

    @Test fun gapsAndDuplicateFacesDoNotCountAsConfirmations() {
        assertTrue(see(0, anna, anna).isEmpty())
        see(400)
        assertTrue(see(800, anna).isEmpty())
        assertEquals(listOf("Anna"), see(1200, anna, bert))
        assertEquals(listOf("Bert"), see(1600, bert, anna))
        assertTrue(see(2000, anna, bert).isEmpty())
    }

    @Test fun returningPersonIsAnnouncedWhenCooldownExpiresButNotContinuously() {
        see(0, anna)
        see(400, anna)
        see(800, bert)
        see(1200, bert)
        for (time in 1600L..9200L step 400) assertTrue(see(time, anna).isEmpty())
        assertEquals(listOf("Anna"), see(9600, anna))
        for (time in 10000L..20000L step 400) assertTrue(see(time, anna).isEmpty())
    }

    @Test fun changingUnknownTracksCannotConfirmEachOther() {
        for (time in 0L..1200L step 400) assertTrue(see(time, Identity(null, time.toInt())).isEmpty())
        for (time in 1600L..2400L step 400) assertTrue(see(time, Identity(null, 9)).isEmpty())
        assertEquals(listOf(null), see(2800, Identity(null, 9)))
    }
}
