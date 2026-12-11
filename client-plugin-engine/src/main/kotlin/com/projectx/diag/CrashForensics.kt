package com.projectx.diag

/** Leaves breadcrumbs in the bootstrap's crash ring buffer, which it dumps to `last-crash.txt` on a native crash. */
object CrashForensics {
    fun trace(tag: String) {
        trace(tag, 0L)
    }

    fun trace(tag: String, addr: Long) {
        try {
            breadcrumbNative(tag, addr)
        } catch (_: UnsatisfiedLinkError) {
        }
    }

    /** Bound by the bootstrap through RegisterNatives; unbound before then, in tests and in a reloaded class loader. */
    @JvmStatic
    private external fun breadcrumbNative(tag: String, addr: Long)
}
