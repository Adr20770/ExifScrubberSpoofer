package com.ADR20770.exifscrubberspoofer

import android.app.Application

/**
 * Wendet das gespeicherte Theme (Hell/Dunkel/System/OLED) bereits beim Prozessstart an,
 * damit auch ein Kaltstart nach vorherigem Beenden der App sofort das richtige Theme zeigt.
 */
class ExifScrubberApp : Application() {
    override fun onCreate() {
        super.onCreate()
        ThemeHelper.applyNightMode(this)
    }
}
