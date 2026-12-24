package com.puhboo.mipayhce.xposed.common.nfc

object NciNativeBridge {
    private val loaded: Boolean = try {
        System.loadLibrary("mipayhce_nci")
        true
    } catch (_: Throwable) {
        false
    }

    /**
     * Calls NFA_SetConfig(0x33 / LA_NFCID1, len, uid).
     * Pass null or empty ByteArray to restore/use standard Android/NCI random UID.
     * Returns 0 (NFA_STATUS_OK) on success, -100 if native library failed to load,
     * or negative error code if symbol resolution or validation failed.
     */
    fun setUid(uid: ByteArray?): Int {
        if (!loaded) return -100
        return try {
            nativeSetUid(uid)
        } catch (_: Throwable) {
            -101
        }
    }

    /**
     * Calls NFA_SetConfig for Listen-A ATS parameters:
     * LA_HIST_BY (0x59), LI_A_RATS_TB1 (0x58), and LI_A_RATS_TC1 (0x5C).
     * Pass null or empty ByteArray to clear historical bytes and restore default TB1/TC1.
     * Returns 0 (NFA_STATUS_OK) on success, -100 if native library failed to load,
     * or negative error code if symbol resolution or validation failed.
     */
    fun setAts(ats: ByteArray?): Int {
        if (!loaded) return -100
        return try {
            nativeSetAts(ats)
        } catch (_: Throwable) {
            -101
        }
    }

    @JvmStatic
    private external fun nativeSetUid(uidBytes: ByteArray?): Int

    @JvmStatic
    private external fun nativeSetAts(atsBytes: ByteArray?): Int
}
