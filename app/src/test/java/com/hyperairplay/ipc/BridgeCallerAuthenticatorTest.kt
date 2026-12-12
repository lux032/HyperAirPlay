package com.hyperairplay.ipc

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BridgeCallerAuthenticatorTest {

    @Test
    fun allowsSelfAndMilinkUid_rejectsOthers() {
        val selfUid = 10485
        val milinkUid = 10178
        assertTrue(BridgeCallerAuthenticator.isAuthorizedUid(selfUid, selfUid, milinkUid))
        assertTrue(BridgeCallerAuthenticator.isAuthorizedUid(milinkUid, selfUid, milinkUid))
        assertFalse(BridgeCallerAuthenticator.isAuthorizedUid(10999, selfUid, milinkUid))
        assertFalse(BridgeCallerAuthenticator.isAuthorizedUid(-1, selfUid, milinkUid))
    }

    @Test(expected = SecurityException::class)
    fun requireAuthorizedUid_throwsForUnauthorizedCaller() {
        BridgeCallerAuthenticator.requireAuthorizedUid(
            callingUid = 10999,
            selfUid = 10485,
            milinkUid = 10178
        )
    }
}
