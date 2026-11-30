package tv.purple.xp

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GiftGateTest {

    @Test fun onlyTheDialogGivenBackIsLetThrough() {
        val gate = LetThrough()
        val a = Any()
        val b = Any()
        assertFalse(gate.has(a))
        gate.add(a)
        assertTrue(gate.has(a))
        assertFalse(gate.has(b))
        gate.add(a)
        assertTrue(gate.has(a))
    }

    @Test fun aRedirectedPressSwallowsTheNextOneForAWhile() {
        val g = PressGate(1500, 6000)
        assertTrue(g.begin(0))
        g.end(100, true)
        assertFalse(g.begin(900))
        assertFalse(g.begin(1599))
        assertTrue(g.begin(1600))
    }

    @Test fun aPressStillBeingWorkedOnSwallowsTheNextOne() {
        val g = PressGate(1500, 6000)
        assertTrue(g.begin(0))
        assertFalse(g.begin(2000))
        g.end(2500, true)
        assertFalse(g.begin(3000))
    }

    @Test fun aPressThatFellBackDoesNotCount() {
        val g = PressGate(1500, 6000)
        assertTrue(g.begin(0))
        g.end(50, false)
        assertTrue(g.begin(60))
        g.end(70, false)
        assertTrue(g.begin(80))
    }

    @Test fun aPressThatNeverEndedStopsBlocking() {
        val g = PressGate(1500, 6000)
        assertTrue(g.begin(0))
        assertFalse(g.begin(5999))
        assertTrue(g.begin(6000))
    }
}
