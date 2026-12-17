package com.lostf1sh.pixelplayeross.data.model

object LyricsProviderId {
    const val BETTERLYRICS = "BETTERLYRICS"
    const val DEEZER = "DEEZER"
    const val LRCLIB = "LRCLIB"
    const val NETEASE = "NETEASE"
    const val KUGOU = "KUGOU"
    const val QQMUSIC = "QQMUSIC"
    const val SIMPMUSIC = "SIMPMUSIC"
    const val LYRICSPLUS = "LYRICSPLUS"
    const val AMLL = "AMLL"
    const val LRCRED = "LRCRED"
    const val UNISON = "UNISON"
    const val PAXSENIX = "PAXSENIX"
    /** Kein Textanbieter: nimmt zeilengenauen Text und berechnet die Wortzeiten per KI auf dem Geraet. */
    const val AI_ALIGN = "AI_ALIGN"
    val ALL = listOf(BETTERLYRICS, DEEZER, LRCLIB, NETEASE, KUGOU, QQMUSIC, SIMPMUSIC, LYRICSPLUS, AMLL, LRCRED, UNISON, PAXSENIX, AI_ALIGN)
}

data class LyricsProviderSetting(val id: String, val enabled: Boolean)

object LyricsProviders {
    fun default(): List<LyricsProviderSetting> = LyricsProviderId.ALL.map { LyricsProviderSetting(it, true) }

    /** Format: "ID:1,ID:0,..." (Reihenfolge = Prioritaet). Unbekannte Ids werden ignoriert, fehlende angehaengt. */
    fun parse(raw: String?): List<LyricsProviderSetting> {
        val parsed = raw.orEmpty().split(",").mapNotNull { part ->
            val bits = part.split(":")
            val id = bits.getOrNull(0)?.trim().orEmpty()
            if (id !in LyricsProviderId.ALL) null
            else LyricsProviderSetting(id, bits.getOrNull(1)?.trim() != "0")
        }.distinctBy { it.id }
        val missing = LyricsProviderId.ALL.filter { id -> parsed.none { it.id == id } }
            .map { LyricsProviderSetting(it, true) }
        // Neue Anbieter vor "KI-Wortzeiten" einsortieren, solange die KI ganz unten steht.
        if (parsed.lastOrNull()?.id == LyricsProviderId.AI_ALIGN) {
            return parsed.dropLast(1) + missing.filter { it.id != LyricsProviderId.AI_ALIGN } + parsed.last()
        }
        return parsed + missing
    }

    fun serialize(list: List<LyricsProviderSetting>): String =
        list.joinToString(",") { "${it.id}:${if (it.enabled) 1 else 0}" }

    fun displayName(id: String?): String = when (id) {
        LyricsProviderId.BETTERLYRICS -> "BetterLyrics"
        LyricsProviderId.LRCLIB -> "LRCLIB"
        LyricsProviderId.NETEASE -> "NetEase Cloud Music"
        LyricsProviderId.KUGOU -> "KuGou"
        LyricsProviderId.QQMUSIC -> "QQ Music"
        LyricsProviderId.SIMPMUSIC -> "SimpMusic"
        LyricsProviderId.AI_ALIGN -> "KI-Wortzeiten"
        LyricsProviderId.LYRICSPLUS -> "LyricsPlus"
        LyricsProviderId.AMLL -> "AMLL"
        LyricsProviderId.LRCRED -> "LrcRed"
        LyricsProviderId.UNISON -> "Unison"
        LyricsProviderId.PAXSENIX -> "Paxsenix"
        else -> "Deezer"
    }

    fun url(id: String?): String = when (id) {
        LyricsProviderId.BETTERLYRICS -> "https://docs.betterlyrics.org"
        LyricsProviderId.LRCLIB -> "https://lrclib.net"
        LyricsProviderId.NETEASE -> "https://music.163.com"
        LyricsProviderId.KUGOU -> "https://www.kugou.com"
        LyricsProviderId.QQMUSIC -> "https://y.qq.com"
        LyricsProviderId.SIMPMUSIC -> "https://www.simpmusic.org"
        LyricsProviderId.LYRICSPLUS -> "https://lyricsplus.binimum.org"
        LyricsProviderId.AMLL -> "https://amll.dev"
        LyricsProviderId.LRCRED -> "https://lrc.red"
        LyricsProviderId.UNISON -> "https://unison.boidu.dev"
        LyricsProviderId.PAXSENIX -> "https://paxsenix.org"
        LyricsProviderId.AI_ALIGN -> "https://huggingface.co/facebook/wav2vec2-base-960h"
        else -> "https://deezer.com"
    }
}

/** Ergebnis-Status eines Anbieters in der Anbieter-Auswahl eines Songs. */
enum class ProviderResultStatus { LOADING, SYNCED, PLAIN, NONE }

data class ProviderPickerEntry(
    val id: String,
    val status: ProviderResultStatus = ProviderResultStatus.LOADING,
    val lyrics: Lyrics? = null
)

data class ProviderPickerState(
    val visible: Boolean = false,
    val entries: List<ProviderPickerEntry> = emptyList()
)
