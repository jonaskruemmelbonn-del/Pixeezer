package com.lostf1sh.pixelplayeross.data.preferences

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

object LauncherIcon {
    const val DEFAULT = "default"
    const val DEEZER = "deezer"
    const val OUTLINE = "outline"
}

@Singleton
class ThemePreferencesRepository @Inject constructor(
    private val dataStore: DataStore<Preferences>,
    @ApplicationContext private val context: Context
) {
    private object Keys {
        val PLAYER_THEME_PREFERENCE = stringPreferencesKey("player_theme_preference_v2")
        val ALBUM_ART_PALETTE_STYLE = stringPreferencesKey("album_art_palette_style_v1")
        val ALBUM_ART_COLOR_ACCURACY = intPreferencesKey("album_art_color_accuracy_v1")
        val APP_THEME_MODE = stringPreferencesKey("app_theme_mode")
        val LAUNCHER_ICON = stringPreferencesKey("launcher_icon_v1")
    }

    val launcherIconFlow: Flow<String> = dataStore.data.map { preferences ->
        preferences[Keys.LAUNCHER_ICON] ?: LauncherIcon.DEFAULT
    }

    suspend fun setLauncherIcon(icon: String) {
        dataStore.edit { preferences ->
            preferences[Keys.LAUNCHER_ICON] = icon
        }
        applyLauncherIcon(icon)
    }

    val appThemeModeFlow: Flow<String> = dataStore.data.map { preferences ->
        preferences[Keys.APP_THEME_MODE] ?: AppThemeMode.FOLLOW_SYSTEM
    }

    val playerThemePreferenceFlow: Flow<String> = dataStore.data.map { preferences ->
        preferences[Keys.PLAYER_THEME_PREFERENCE] ?: ThemePreference.ALBUM_ART
    }

    val albumArtPaletteStyleFlow: Flow<AlbumArtPaletteStyle> = dataStore.data.map { preferences ->
        AlbumArtPaletteStyle.fromStorageKey(preferences[Keys.ALBUM_ART_PALETTE_STYLE])
    }

    val albumArtColorAccuracyFlow: Flow<Int> = dataStore.data.map { preferences ->
        AlbumArtColorAccuracy.clamp(preferences[Keys.ALBUM_ART_COLOR_ACCURACY] ?: AlbumArtColorAccuracy.DEFAULT)
    }

    suspend fun setPlayerThemePreference(themeMode: String) =
        dataStore.edit { preferences ->
            preferences[Keys.PLAYER_THEME_PREFERENCE] = themeMode
        }

    suspend fun setAppThemeMode(themeMode: String) {
        dataStore.edit { preferences ->
            preferences[Keys.APP_THEME_MODE] = themeMode
        }
    }

    suspend fun initializeAppThemeMode(themeMode: String) {
        dataStore.edit { preferences ->
            if (preferences[Keys.APP_THEME_MODE] == null) {
                preferences[Keys.APP_THEME_MODE] = themeMode
            }
        }
    }

    private fun applyLauncherIcon(icon: String) {
        val packageManager = context.packageManager
        val aliases = mapOf(
            LauncherIcon.DEFAULT to "com.lostf1sh.pixelplayeross.LauncherDefault",
            LauncherIcon.DEEZER to "com.lostf1sh.pixelplayeross.LauncherDeezer",
            LauncherIcon.OUTLINE to "com.lostf1sh.pixelplayeross.LauncherOutline"
        )
        val selected = if (icon in aliases) icon else LauncherIcon.DEFAULT
        // Zuerst das neue Symbol aktivieren, dann die anderen deaktivieren.
        aliases.entries.sortedByDescending { it.key == selected }.forEach { (key, name) ->
            packageManager.setComponentEnabledSetting(
                ComponentName(context.packageName, name),
                if (key == selected) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                PackageManager.DONT_KILL_APP
            )
        }
    }

    suspend fun setAlbumArtPaletteStyle(style: AlbumArtPaletteStyle) =
        dataStore.edit { preferences ->
            preferences[Keys.ALBUM_ART_PALETTE_STYLE] = style.storageKey
        }

    suspend fun setAlbumArtColorAccuracy(level: Int) =
        dataStore.edit { preferences ->
            preferences[Keys.ALBUM_ART_COLOR_ACCURACY] = AlbumArtColorAccuracy.clamp(level)
        }

    suspend fun setAlbumArtPaletteSettings(
        style: AlbumArtPaletteStyle,
        accuracyLevel: Int
    ) = dataStore.edit { preferences ->
        preferences[Keys.ALBUM_ART_PALETTE_STYLE] = style.storageKey
        preferences[Keys.ALBUM_ART_COLOR_ACCURACY] = AlbumArtColorAccuracy.clamp(accuracyLevel)
    }
}
