package com.slickstream.baselineprofile

import android.content.pm.PackageManager
import androidx.benchmark.macro.MacrobenchmarkScope
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Until

const val PACKAGE = "com.slickstream"

private val isTv: Boolean
    get() = InstrumentationRegistry.getInstrumentation().context.packageManager
        .hasSystemFeature(PackageManager.FEATURE_LEANBACK)

fun MacrobenchmarkScope.launchHome() {
    pressHome()
    startActivityAndWait()
    device.wait(Until.hasObject(By.textContains("Trending")), 20_000)
}

/** Scroll Home, open a title, come back, visit the other tabs: the paths that must never stutter. */
fun MacrobenchmarkScope.browse() {
    if (isTv) {
        device.pressDPadRight()
        repeat(4) { repeat(6) { device.pressDPadRight() }; device.pressDPadDown(); Thread.sleep(150) }
        device.pressDPadCenter(); Thread.sleep(3_000)
        repeat(4) { device.pressDPadDown(); Thread.sleep(150) }
        device.pressBack(); Thread.sleep(1_500)
        repeat(5) { device.pressDPadUp() }
        return
    }
    val w = device.displayWidth; val h = device.displayHeight
    repeat(3) { device.swipe(w / 2, h * 3 / 4, w / 2, h / 4, 12); device.waitForIdle() }
    repeat(3) { device.swipe(w * 4 / 5, h / 2, w / 5, h / 2, 10); device.waitForIdle() }
    device.click(w / 3, h / 2); Thread.sleep(3_000)
    device.swipe(w / 2, h * 3 / 4, w / 2, h / 4, 12); device.waitForIdle()
    if (!device.hasObject(By.text("Movies"))) { device.pressBack(); Thread.sleep(1_000) }
    for (tab in listOf("Movies", "TV", "Favourites", "Home")) {
        device.findObject(By.text(tab))?.click(); Thread.sleep(1_500)
        if (tab != "Favourites") device.swipe(w / 2, h * 3 / 4, w / 2, h / 4, 12)
    }
}
