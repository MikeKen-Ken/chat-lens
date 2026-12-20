package com.chatlens.core.capture

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ForegroundAppGuardTest {

    private val selfPkg = "com.chatlens.app"

    @Test
    fun staysActiveWhileInSameAppAndIgnoresSelfAndAndroidEvents() {
        val guard = ForegroundAppGuard(
            initialSnapshot = ForegroundSnapshot(packageName = " com.tencent.mm ", eventSeq = 10L),
            selfPackage = selfPkg,
        )

        assertEquals("com.tencent.mm", guard.targetPackage)
        assertEquals(ForegroundGuardState.SAME_APP, guard.check(ForegroundSnapshot("com.tencent.mm", 11L)))
        assertEquals(ForegroundGuardState.SAME_APP, guard.check(ForegroundSnapshot(selfPkg, 12L)))
        assertEquals(ForegroundGuardState.SAME_APP, guard.check(ForegroundSnapshot("android", 13L)))
        assertEquals(ForegroundGuardState.SAME_APP, guard.check(ForegroundSnapshot(null, 14L)))
        assertEquals(ForegroundGuardState.SAME_APP, guard.check(ForegroundSnapshot("   ", 15L)))
    }

    @Test
    fun abortsWhenSwitchedToOtherAppOrLauncherOrSystemUi() {
        val guard = ForegroundAppGuard(
            initialSnapshot = ForegroundSnapshot(packageName = "com.tencent.mm", eventSeq = 10L),
            selfPackage = selfPkg,
        )

        assertEquals(
            ForegroundGuardState.SWITCHED_AWAY,
            guard.check(ForegroundSnapshot("com.android.launcher3", 11L)),
        )
        assertEquals(
            ForegroundGuardState.SWITCHED_AWAY,
            guard.check(ForegroundSnapshot("com.example.other", 12L)),
        )
        assertEquals(
            ForegroundGuardState.SWITCHED_AWAY,
            guard.check(ForegroundSnapshot(ForegroundAppGuard.SYSTEM_UI_PACKAGE, 13L)),
        )
    }

    @Test
    fun ignoresOnlyBlankSelfAndAndroidPackages() {
        assertTrue(ForegroundAppGuard.isIgnorablePackage(null, selfPkg))
        assertTrue(ForegroundAppGuard.isIgnorablePackage("", selfPkg))
        assertTrue(ForegroundAppGuard.isIgnorablePackage("   ", selfPkg))
        assertTrue(ForegroundAppGuard.isIgnorablePackage(selfPkg, selfPkg))
        assertTrue(ForegroundAppGuard.isIgnorablePackage("android", selfPkg))
        assertFalse(ForegroundAppGuard.isIgnorablePackage(ForegroundAppGuard.SYSTEM_UI_PACKAGE, selfPkg))
        assertFalse(ForegroundAppGuard.isIgnorablePackage("com.tencent.mm", selfPkg))
    }

    @Test
    fun doesNotLockSystemUiAsTargetAppAndFallsBackToEventSeq() {
        val systemUiGuard = ForegroundAppGuard(
            initialSnapshot = ForegroundSnapshot(ForegroundAppGuard.SYSTEM_UI_PACKAGE, eventSeq = 20L),
            selfPackage = selfPkg,
        )
        assertNull(systemUiGuard.targetPackage)
        assertEquals(
            ForegroundGuardState.SAME_APP,
            systemUiGuard.check(ForegroundSnapshot(ForegroundAppGuard.SYSTEM_UI_PACKAGE, 20L)),
        )
        assertEquals(
            ForegroundGuardState.SWITCHED_AWAY,
            systemUiGuard.check(ForegroundSnapshot(ForegroundAppGuard.SYSTEM_UI_PACKAGE, 21L)),
        )

        val unknownGuard = ForegroundAppGuard(
            initialSnapshot = ForegroundSnapshot(null, eventSeq = 5L),
            selfPackage = selfPkg,
        )
        assertNull(unknownGuard.targetPackage)
        assertEquals(ForegroundGuardState.SAME_APP, unknownGuard.check(ForegroundSnapshot(null, 5L)))
        assertEquals(ForegroundGuardState.SAME_APP, unknownGuard.check(ForegroundSnapshot(selfPkg, 5L)))
        assertEquals(ForegroundGuardState.SWITCHED_AWAY, unknownGuard.check(ForegroundSnapshot("com.tencent.mm", 6L)))
    }
}
