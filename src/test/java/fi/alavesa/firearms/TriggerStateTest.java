package fi.alavesa.firearms;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** The barrier-free trigger as a state machine: press, sustain, abort, release and the momentum windows. */
class TriggerStateTest {

    @Test
    void aPressIsHeldWhileTheSwingsKeepComingAndEndsAfterAnAbort() {
        var t = new BarrierFreeTriggerController.Trigger();
        assertFalse(t.held(0, 3, 2));
        t.press(10);
        assertTrue(t.held(10, 3, 2), "the first shot fires on the press tick");
        for (int tick = 11; tick <= 30; tick++) { t.sustain(tick); assertTrue(t.held(tick, 3, 2)); }
        t.abort(31);                       // the button came up: ABORT_DESTROY_BLOCK
        assertTrue(t.held(31, 3, 2), "the abort tick itself still counts");
        assertTrue(t.held(32, 3, 2), "one tick of grace: the crosshair may be hopping to the next cell");
        assertFalse(t.held(33, 3, 2), "two ticks after the abort with no new swing = released");
        assertFalse(t.holding);
    }

    @Test
    void aGapBetweenCellsIsBridgedByTheGrace() {
        var t = new BarrierFreeTriggerController.Trigger();
        t.press(100); t.sustain(101); t.sustain(102);
        t.abort(103);                      // the crosshair left the cell...
        assertTrue(t.held(103, 3, 2));
        t.press(104);                      // ...and hit the next one (a new START_DESTROY)
        for (int tick = 104; tick < 110; tick++) { assertTrue(t.held(tick, 3, 2)); t.sustain(tick + 1); }
    }

    @Test
    void swingsThatJustStopWithoutAnAbortRunOutAfterTheMomentum() {
        var t = new BarrierFreeTriggerController.Trigger();
        t.press(0);
        for (int tick = 1; tick <= 5; tick++) t.sustain(tick);
        assertTrue(t.held(6, 3, 2));
        assertTrue(t.held(8, 3, 2), "3 ticks of momentum (a lost packet)");
        assertFalse(t.held(9, 3, 2));
        assertFalse(t.held(20, 3, 2));
    }

    @Test
    void aHardReleaseStopsAtOnceAndASwingWithoutAPressCountsAsAPress() {
        var t = new BarrierFreeTriggerController.Trigger();
        t.sustain(5);
        assertTrue(t.holding);
        assertEquals(5, t.pressTick);
        assertTrue(t.held(6, 3, 2));
        t.release();                       // hotbar change / drop / inventory
        assertFalse(t.held(6, 3, 2));
        t.press(7);
        assertTrue(t.held(7, 3, 2));
    }

    @Test
    void zeroMomentumMeansSwingsEveryTickOrNothing() {
        var t = new BarrierFreeTriggerController.Trigger();
        t.press(0);
        assertTrue(t.held(0, 0, 0));
        assertFalse(t.held(1, 0, 0));
    }
}
