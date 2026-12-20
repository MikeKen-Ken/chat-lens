package com.chatlens.core.capture

enum class ForegroundGuardState {
    SAME_APP,
    SWITCHED_AWAY,
}

data class ForegroundSnapshot(
    val packageName: String?,
    val eventSeq: Long,
)

/**
 * Guards an auto-scroll capture session against foreground app switches
 * (other apps, launcher, calls, or notification shade).
 */
class ForegroundAppGuard(
    initialSnapshot: ForegroundSnapshot,
    private val selfPackage: String,
) {
    companion object {
        const val SYSTEM_UI_PACKAGE = "com.android.systemui"

        fun isIgnorablePackage(pkg: String?, selfPackage: String): Boolean {
            val trimmed = pkg?.trim()
            return trimmed.isNullOrEmpty() || trimmed == selfPackage || trimmed == "android"
        }
    }

    val targetPackage: String? = initialSnapshot.packageName
        ?.trim()
        ?.takeIf { !isIgnorablePackage(it, selfPackage) && it != SYSTEM_UI_PACKAGE }

    private val startSeq: Long = initialSnapshot.eventSeq

    fun check(current: ForegroundSnapshot): ForegroundGuardState {
        if (targetPackage != null) {
            val trimmed = current.packageName?.trim()
            return if (
                !trimmed.isNullOrEmpty() &&
                !isIgnorablePackage(trimmed, selfPackage) &&
                trimmed != targetPackage
            ) {
                ForegroundGuardState.SWITCHED_AWAY
            } else {
                ForegroundGuardState.SAME_APP
            }
        }
        return if (current.eventSeq != startSeq) {
            ForegroundGuardState.SWITCHED_AWAY
        } else {
            ForegroundGuardState.SAME_APP
        }
    }
}
