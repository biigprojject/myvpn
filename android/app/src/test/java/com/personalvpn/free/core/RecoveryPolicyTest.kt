package com.personalvpn.free.core

import org.junit.Assert.*
import org.junit.Test

class RecoveryPolicyTest {
    @Test fun rotatesEncryptedResolversWithoutDowngrading() {
        val policy = RecoveryPolicy("google")
        assertEquals("google", policy.resolver)
        assertEquals("cf", policy.nextResolver())
        assertEquals("quad9", policy.nextResolver())
        assertNull(policy.nextResolver())
        assertEquals("quad9", policy.resolver)
        policy.newServer()
        assertEquals("google", policy.resolver)
    }

    @Test fun explicitLocalChoiceIsNeverSilentlyChanged() {
        val policy = RecoveryPolicy("local")
        assertEquals("local", policy.resolver)
        assertNull(policy.nextResolver())
    }

    @Test fun unknownResolverUsesSafeDefault() {
        val policy = RecoveryPolicy("unknown")
        assertEquals("cf", policy.resolver)
        assertEquals("google", policy.nextResolver())
        assertEquals("quad9", policy.nextResolver())
        assertNull(policy.nextResolver())
    }

    @Test fun scanDestinationsRotateWithoutRepeating() {
        assertEquals(listOf("b"), Net.orderedTargets(listOf("a", "b", "c"), 1, 1))
        assertEquals(listOf("c", "a"), Net.orderedTargets(listOf("a", "b", "c"), 2, 2))
        assertEquals(emptyList<String>(), Net.orderedTargets(emptyList<String>(), 0, 1))
    }

    @Test fun transientFailureDoesNotTriggerSwitch() {
        val policy = RecoveryPolicy("cf")
        assertFalse(policy.failed())
        policy.healthy()
        assertFalse(policy.failed())
        assertTrue(policy.failed())
        policy.clearFailures()
        assertFalse(policy.failed())
    }

    @Test fun boundedBatchesEventuallyVisitEveryCandidate() {
        val policy = RecoveryPolicy("cf")
        val tags = (0 until 23).map { "s$it" }
        val visited = (0 until 3).flatMap { policy.scanBatch(tags) }.toSet()
        assertEquals(tags.toSet(), visited)
        assertTrue(policy.consumeScanCycle())
        assertFalse(policy.consumeScanCycle())
        assertEquals(8, policy.scanBatch(tags).size)
        assertTrue(policy.scanBatch(emptyList()).isEmpty())
    }
}
