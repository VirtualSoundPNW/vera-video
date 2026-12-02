package org.veraproject.veravideo.util

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent

/**
 * Starts [intent], returning false instead of crashing when no app can handle
 * it (a device with no browser or email client, a locked-down work profile).
 */
fun Context.tryStartActivity(intent: Intent): Boolean =
    try {
        startActivity(intent)
        true
    } catch (_: ActivityNotFoundException) {
        false
    }
