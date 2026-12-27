package dev.asl.ng

/** Use the old ASL grace periods for splash screens and transient remaps. */
internal class FusionWindowLifetime {
    private var startedAt: Long? = null
    private var mappedAt: Long? = null
    private var emptyAt: Long? = null
    private var stable = false
    val seen get() = mappedAt != null
    fun waiting(now: Long) = startedAt?.let { now - it >= 500 } == true

    fun ended(mapped: Boolean, now: Long, closeRequested: Boolean): Boolean {
        if (startedAt == null) startedAt = now
        if (mapped) {
            if (!seen || emptyAt != null) mappedAt = now
            if (now - checkNotNull(mappedAt) >= 2000) stable = true
            emptyAt = null
            return false
        }
        if (!seen) return false
        val since = emptyAt ?: now.also { emptyAt = it }
        return now - since >= when {
            closeRequested -> 350L
            stable -> 1500L
            else -> 6000L
        }
    }
}
