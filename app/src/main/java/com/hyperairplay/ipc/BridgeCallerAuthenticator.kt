package com.hyperairplay.ipc

object BridgeCallerAuthenticator {
    fun isAuthorizedUid(callingUid: Int, selfUid: Int, milinkUid: Int): Boolean {
        if (callingUid < 0) return false
        if (callingUid == selfUid) return true
        if (milinkUid >= 0 && callingUid == milinkUid) return true
        return false
    }

    fun requireAuthorizedUid(callingUid: Int, selfUid: Int, milinkUid: Int) {
        if (!isAuthorizedUid(callingUid, selfUid, milinkUid)) {
            throw SecurityException("Unauthorized IPC caller uid=$callingUid (allowed: self=$selfUid, milink=$milinkUid)")
        }
    }
}
