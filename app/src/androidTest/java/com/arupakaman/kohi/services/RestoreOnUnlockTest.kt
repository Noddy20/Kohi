package com.arupakaman.kohi.services

import android.content.Intent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.arupakaman.kohi.kohiApp
import com.arupakaman.kohi.shell
import com.arupakaman.kohi.uiModules.home.ActivityHome
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Locks and unlocks the device for real. It needs a swipe lock screen, the emulator's default. */
@RunWith(AndroidJUnit4::class)
class RestoreOnUnlockTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val store = context.kohiApp.store
    private val controller = context.kohiApp.controller

    @Before
    fun turnKohiOn() {
        unlock()
        shell("appops set ${context.packageName} WRITE_SETTINGS allow")
        shell("settings put system screen_off_timeout 45000")
        runBlocking {
            store.setStopOnLock(true)
            store.setRestoreOnUnlock(false)
        }
        context.startActivity(Intent(context, ActivityHome::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        runBlocking(Dispatchers.Main) {
            delay(1_000)
            controller.turnOn()
        }
        awaitState(isOn = true, wasOnAtLock = false, timeout = ScreenTimeout.NEVER)
    }

    @After
    fun reset() {
        unlock()
        runBlocking(Dispatchers.Main) { controller.turnOff() }
        awaitState(isOn = false, wasOnAtLock = false, timeout = 45_000)
        runBlocking {
            store.setStopOnLock(false)
            store.setRestoreOnUnlock(false)
        }
    }

    @Test
    fun comesBackOnAfterEveryUnlock() {
        runBlocking { store.setRestoreOnUnlock(true) }
        repeat(3) {
            lock()
            awaitState(isOn = false, wasOnAtLock = true, timeout = 45_000)

            shell("input keyevent KEYCODE_WAKEUP")
            runBlocking { delay(1_500) }
            // Lighting up the lock screen is not an unlock.
            awaitState(isOn = false, wasOnAtLock = true, timeout = 45_000)

            unlock()
            awaitState(isOn = true, wasOnAtLock = false, timeout = ScreenTimeout.NEVER)
        }
    }

    @Test
    fun turningOffWhileLockedCancelsIt() {
        runBlocking { store.setRestoreOnUnlock(true) }
        lock()
        awaitState(isOn = false, wasOnAtLock = true, timeout = 45_000)
        runBlocking(Dispatchers.Main) { controller.turnOff() }
        awaitState(isOn = false, wasOnAtLock = false, timeout = 45_000)
        unlock()
        assertStaysOff()
    }

    @Test
    fun staysOffWithoutTheSetting() {
        lock()
        awaitState(isOn = false, wasOnAtLock = false, timeout = 45_000)
        unlock()
        assertStaysOff()
    }

    private fun lock() = shell("input keyevent KEYCODE_SLEEP")

    private fun unlock() {
        shell("input keyevent KEYCODE_WAKEUP")
        shell("wm dismiss-keyguard")
    }

    private fun assertStaysOff() {
        runBlocking { delay(2_000) }
        awaitState(isOn = false, wasOnAtLock = false, timeout = 45_000)
    }

    private fun awaitState(isOn: Boolean, wasOnAtLock: Boolean, timeout: Int) = runBlocking {
        withTimeout(10_000) {
            controller.isOn.first { it == isOn }
            store.state.first { it.isOn == isOn && it.wasOnAtLock == wasOnAtLock }
            while (ScreenTimeout.get(context) != timeout) delay(50)
        }
    }

}
