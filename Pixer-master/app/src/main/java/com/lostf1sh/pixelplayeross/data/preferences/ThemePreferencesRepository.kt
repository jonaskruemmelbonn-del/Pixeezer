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
        val USE_SYSTEM_FONT = androidx.datastore.preferences.core.booleanPreferencesKey("use_system_font_v1")
    }

    val useSystemFontFlow: Flow<Boolean> = dataStore.data.map { preferences ->
        preferences[Keys.USE_SYSTEM_FONT] ?: false
    }

    suspend fun setUseSystemFont(enabled: Boolean) {
        dataStore.edit { preferences ->
            preferences[Keys.USE_SYSTEM_FONT] = enabled
        }
    }

    val launcherIconFlow: Flow<String> = dataStore.data.map { preferences ->
        preferences[Keys.LAUNCHER_ICON] ?: LauncherIcon.DEFAULT
    }

    suspend fun setLauncherIcon(icon: String) {
        dataStore.edit { preferences ->
            preferences[Keys.LAUNCHER_ICON] = icon
        }
        applyLauncherIcon(icon == LauncherIcon.DEEZER)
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

    private fun applyLauncherIcon(isDeezer: Boolean) {
        val packageManager = context.packageManager
        val deezerAlias = ComponentName(context.packageName, "com.lostf1sh.pixelplayeross.LauncherDeezer")
        val defaultAlias = ComponentName(context.packageName, "com.lostf1sh.pixelplayeross.LauncherDefault")
        val (toEnable, toDisable) = if (isDeezer) deezerAlias to defaultAlias else defaultAlias to deezerAlias
        packageManager.setComponentEnabledSetting(
            toEnable,
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
            PackageManager.DONT_KILL_APP
        )
        packageManager.setComponentEnabledSetting(
            toDisable,
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
            PackageManager.DONT_KILL_APP
        )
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
