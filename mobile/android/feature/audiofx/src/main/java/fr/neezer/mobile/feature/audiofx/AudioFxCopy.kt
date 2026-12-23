package fr.neezer.mobile.feature.audiofx

/**
 * Every sentence the effects card says, in French, taken from
 * `webapp/src/components/AudioEffects.svelte` — the same words the SPA uses,
 * because a person who used the web app must find the same controls under the
 * same names.
 *
 * The card's own headings are the top bar's title on the phone: the shell already
 * names the route, so a screen that repeats its name shows it twice
 * (`docs/agents/mobile.md`, MB16's rule).
 */
internal object FxCopy {
    const val OUTPUT_TITLE = "Sortie audio"

    val OUTPUT_MODES = listOf("Automatique" to "auto", "Directe" to "direct", "Traitée" to "graph")

    const val PAN_TITLE = "Mono et balance"
    const val MONO = "Mono"
    const val LEFT = "Gauche"
    const val RIGHT = "Droite"
    const val CENTRE = "Centre"

    const val AUDIO_TITLE = "Audio"
    const val VOLUME = "Volume"
    const val VOLUME_OUTPUT = "Volume de sortie"
    const val MUTE = "Muet"
    const val CUSTOM_SETTING = "Réglage personnalisé"
    const val MODIFIED = "Modifié"

    const val NORMALIZATION = "Normalisation du volume"
    const val NORMALIZATION_LEVEL = "Niveau de la normalisation"

    /** The slider's five notches (`loudness.js#NORM_NOTCHES`), quiet to loud. */
    val NORM_NOTCHES = listOf(
        "Basse" to "low",
        "Assez basse" to "low-medium",
        "Normale" to "medium",
        "Assez élevée" to "medium-high",
        "Élevée" to "high",
    )

    const val BASS = "Amélioration des basses"

    const val EQ_TITLE = "Égaliseur"
    const val EQ_SWITCH = "Égaliseur 10 bandes"
    const val EQ_OFF = "Inactif"
    const val BUILTINS = "Intégrés"
    const val MINE = "Mes préréglages"
    const val FAVOURITES = "Favoris"
    const val PRESETS = "Préréglages"
    const val SEARCH = "Rechercher"
    const val SEARCH_LABEL = "Rechercher un préréglage"
    const val SORT_RECENT = "Récents"
    const val SORT_NAME = "Nom"
    const val NOT_FOUND = "Aucun préréglage à ce nom."
    const val REVERT = "Revenir"
    const val KEEP = "Garder"
    const val CLOSE = "Fermer"
    const val RENAME = "Renommer"
    const val COPY = "Dupliquer"

    /** What the preset in force holds, under its name. */
    const val NOT_SAVED = "Non enregistré"
    const val HOLDS_CURVE = "Égaliseur"
    const val HOLDS_ALL = "Égaliseur, basses, gain, normalisation"

    fun favourite(name: String) = "Favori : $name"
    fun actions(name: String) = "Actions : $name"
    fun accountFull(limit: Int) =
        "Ton compte garde $limit préréglages au plus : le reste demeure sur cet appareil."
    const val SAVE = "Enregistrer"
    const val SAVE_AS = "Enregistrer sous"
    const val UPDATE = "Mettre à jour"
    const val DELETE = "Supprimer"
    const val CANCEL = "Annuler"
    const val PRESET_NAME = "Nom du préréglage"
    const val PRESET_PLACEHOLDER = "Nom du préréglage"

    const val METER_TITLE = "Niveau par bande"
    const val METER_PEAK = "Pic"
    const val METER_HEADROOM = "Marge"
    const val METER_LIMITER = "Limiteur"
    const val LIMITER_ON = "Limiteur actif"
    const val LIMITER_OFF = "Limiteur au repos"
    const val METER_PENDING = "Mesure en cours…"
    const val METER_IDLE = "Mesure pendant la lecture."
    const val METER_DIRECT = "Mesure indisponible : le son ne traverse pas l'égaliseur."
    const val METER_NATIVE = "Mesure indisponible avec le lecteur de l'application."

    /** The meter line's longest sentence: the line is always as tall as it. */
    val METER_LONGEST: String =
        listOf(METER_PENDING, METER_IDLE, METER_DIRECT, METER_NATIVE).maxBy { it.length }

    /**
     * The sentence under « Niveau par bande » when there are no readings to show,
     * or null when there are. The core always says `available`; what says « no
     * sound yet » is `measured = false` (the SPA's `pending`), and `reason`
     * `direct` says the sound does not cross the equalizer at all.
     */
    fun meterNote(
        hasFrame: Boolean,
        available: Boolean,
        measured: Boolean,
        reason: String,
        eqEnabled: Boolean,
    ): String? = when {
        !hasFrame -> if (!eqEnabled) METER_IDLE else METER_PENDING
        !available -> when {
            reason == "direct" -> METER_DIRECT
            !eqEnabled -> METER_IDLE
            else -> METER_PENDING
        }
        !measured -> METER_PENDING
        else -> null
    }

    const val TRANSITIONS_TITLE = "Transitions"
    const val CROSSFADE = "Fondu enchaîné"
    const val CROSSFADE_DURATION = "Durée"
    const val SKIP_FADE = "Adoucir les changements manuels"
    const val SKIP_DURATION = "Durée"
    const val TRIM = "Tronquer les silences"
    const val RESUME_PLAYLISTS = "Reprendre les playlists en cours"

    const val TRIM_THRESHOLD = "Seuil de silence"

    /** `AudioEffects.svelte`'s slider: −70…−25 dB, one step a dB. */
    const val TRIM_DB_MIN = -70f
    const val TRIM_DB_MAX = -25f

    /** « −45 dB », with the typographic minus. */
    fun trimThreshold(db: Int) = if (db < 0) "\u2212${-db} dB" else "$db dB"

    fun retry() = "Réessayer maintenant"
    fun retryAt(clock: String) = "Nouvel essai vers $clock, ou dès que la sortie se reconnecte."
    const val RETRY_NEXT_TRACK = "Nouvel essai au prochain titre."

    const val GAIN = "Gain"
    const val GAIN_AUTO = "Gain automatique"

    /** What the forecast says beside « Gain »; nothing when the limiter stays at rest. */
    fun risk(level: String): String? = when (level) {
        "possible" -> "Risque de saturation"
        "sure" -> "Saturation probable"
        else -> null
    }

    fun saved(name: String) = "Préréglage « $name » enregistré"
    fun updated(name: String) = "Préréglage « $name » mis à jour"
    fun deleted(name: String) = "Préréglage « $name » supprimé"
}
