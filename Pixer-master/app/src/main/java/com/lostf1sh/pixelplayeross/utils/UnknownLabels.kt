package com.lostf1sh.pixelplayeross.utils

import java.util.Locale

/**
 * Lokalisierte Platzhalter fuer fehlende Metadaten und Zeitraeume, fuer Stellen ohne Context
 * (Mapper, ViewModels, Repositories). Folgt der App-Sprache ueber Locale.getDefault().
 */
object UnknownLabels {
    private val lang: String get() = Locale.getDefault().language

    val title: String get() = if (lang == "de") "Unbekannter Titel" else if (lang == "fr") "Titre inconnu" else "Unknown Title"
    val artist: String get() = if (lang == "de") "Unbekannter Künstler" else if (lang == "fr") "Artiste inconnu" else "Unknown Artist"
    val album: String get() = if (lang == "de") "Unbekanntes Album" else if (lang == "fr") "Album inconnu" else "Unknown Album"
    val genre: String get() = if (lang == "de") "Unbekanntes Genre" else if (lang == "fr") "Genre inconnu" else "Unknown Genre"

    fun week(n: Int): String = when (lang) {
        "de" -> "Woche $n"
        "fr" -> "Semaine $n"
        else -> "Week $n"
    }
}
