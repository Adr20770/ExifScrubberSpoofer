package com.ADR20770.exifscrubberspoofer

import android.content.Context
import android.content.res.Configuration
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate

/**
 * Zentrales Anwenden des in den Einstellungen gewählten App-Themes.
 * Choice: 0 = System, 1 = Hell, 2 = Dunkel, 3 = OLED (reines Schwarz).
 */
object ThemeHelper {
    const val PREFS_NAME = "app_prefs"
    const val KEY_THEME_CHOICE = "app_theme_choice"

    const val THEME_SYSTEM = 0
    const val THEME_LIGHT = 1
    const val THEME_DARK = 2
    const val THEME_OLED = 3

    fun getThemeChoice(context: Context): Int =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getInt(KEY_THEME_CHOICE, THEME_SYSTEM)

    fun nightModeFor(choice: Int): Int = when (choice) {
        THEME_LIGHT -> AppCompatDelegate.MODE_NIGHT_NO
        THEME_DARK, THEME_OLED -> AppCompatDelegate.MODE_NIGHT_YES
        else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
    }

    /** Wird einmalig in der Application.onCreate aufgerufen, bevor Activities starten. */
    fun applyNightMode(context: Context) {
        val choice = getThemeChoice(context)
        AppCompatDelegate.setDefaultNightMode(nightModeFor(choice))
    }

    /**
     * Muss in jeder AppCompatActivity VOR super.onCreate() aufgerufen werden.
     * Setzt bei OLED das reine Schwarz-Theme; Hell/Dunkel/System steuert AppCompat.
     */
    fun applyTheme(activity: AppCompatActivity) {
        if (getThemeChoice(activity) == THEME_OLED) {
            activity.setTheme(R.style.Theme_ExifScrubberSpoofer_OLED)
        }
    }

    /** Liefert das tatsächlich gewünschte Hell/Dunkel für eine Auswahl (System = Systemeinstellung). */
    fun isNightTheme(choice: Int, context: Context): Boolean = when (choice) {
        THEME_LIGHT -> false
        THEME_DARK, THEME_OLED -> true
        else -> {
            val systemConfig = context.applicationContext.resources.configuration
            (systemConfig.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        }
    }
}
