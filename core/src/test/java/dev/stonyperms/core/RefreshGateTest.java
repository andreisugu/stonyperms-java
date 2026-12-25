package dev.stonyperms.core;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RefreshGateTest {

    @Test
    void coalescesDuplicateKeysAndBoundsAdmission() {
        RefreshGate gate = new RefreshGate(2);

        assertTrue(gate.tryBegin("player-a|lobby"));
        assertFalse(gate.tryBegin("player-a|lobby"));
        assertTrue(gate.tryBegin("player-b|hub"));
        assertFalse(gate.tryBegin("player-c|hub"));
        assertEquals(2, gate.inFlight());

        gate.end("player-a|lobby");
        assertTrue(gate.tryBegin("player-c|hub"));
        assertEquals(2, gate.inFlight());

        gate.end("player-b|hub");
        gate.end("player-c|hub");
        assertEquals(0, gate.inFlight());
    }

    @Test
    void duplicateInFlightRequestTriggersSingleCoalescedRetry() {
        RefreshGate gate = new RefreshGate(1);

        assertTrue(gate.tryBegin("player-a|lobby"));
        // Multiple concurrent mutations while in flight coalesce into one retry signal.
        assertFalse(gate.tryBegin("player-a|lobby"));
        assertFalse(gate.tryBegin("player-a|lobby"));
        assertTrue(gate.endAndShouldRetry("player-a|lobby"));
        assertEquals(0, gate.inFlight());

        // Follow-up refresh with no further concurrent calls does not loop.
        assertTrue(gate.tryBegin("player-a|lobby"));
        assertFalse(gate.endAndShouldRetry("player-a|lobby"));
        assertEquals(0, gate.inFlight());
    }
}
