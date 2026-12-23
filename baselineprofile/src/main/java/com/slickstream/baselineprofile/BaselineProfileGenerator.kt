package com.slickstream.baselineprofile

import androidx.benchmark.macro.junit4.BaselineProfileRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BaselineProfileGenerator {
    @get:Rule val rule = BaselineProfileRule()

    @Test fun startupAndBrowse() = rule.collect(
        packageName = PACKAGE, maxIterations = 4, stableIterations = 2, includeInStartupProfile = true,
    ) {
        launchHome()
        browse()
    }
}
