package dev.novacamera.camera

/** Immutable text for this menu visit only. Never retain an image or a subject location. */
internal data class DirectorReading(val at: Long, val text: String)

internal fun gridStatus(bound: Boolean?, expected: Boolean, frames: Int, ageMs: Long): String = when {
    bound == null -> "session indisponible"
    !expected -> "grille non demandée"
    !bound -> "grille absente dès la liaison (repli)"
    frames == 0 -> "grille liée, aucun résultat"
    ageMs > 950 -> "grille liée, dernier résultat il y a $ageMs ms"
    else -> "grille active ($frames résultats, $ageMs ms)"
}
