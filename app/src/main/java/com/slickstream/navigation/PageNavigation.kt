package com.slickstream.navigation

import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavController

/**
 * True while [entry] is the page the user is on. A page that is fading out still takes taps, so
 * without this check a double tap opens a title twice, or pops the last page and leaves a blank app.
 */
internal fun NavController.isCurrent(entry: NavBackStackEntry): Boolean =
    currentBackStackEntry?.id == entry.id

/** Leave [entry]'s page. Ignores repeat taps and never pops the last page. */
internal fun NavController.goBack(entry: NavBackStackEntry) {
    if (isCurrent(entry) && previousBackStackEntry != null) popBackStack()
}
