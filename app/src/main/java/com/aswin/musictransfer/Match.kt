package com.aswin.musictransfer

import java.text.Normalizer
import kotlin.math.abs

data class Candidate(val uri: String, val title: String, val artists: List<String>, val seconds: Int)

/** Decides whether a Spotify result is the same recording. When unsure it says no, and the song goes on the review list. */
object Match {
    private val noise = Regex("official|video|audio|lyrics?|visuali[sz]er|\\bmv\\b|\\b4k\\b|\\bhd\\b|\\bhq\\b|\\bfeat\\b|\\bft\\b|\\bfeaturing\\b|\\bwith\\b|\\bfrom\\b|remaster|radio edit|single version|album version|explicit|deluxe", RegexOption.IGNORE_CASE)
    private val feat = Regex("\\s(feat\\.?|ft\\.?|featuring)\\s.*", RegexOption.IGNORE_CASE)
    /** These make it a different recording, so both sides must agree on them. */
    private val versions = setOf("live", "remix", "acoustic", "cover", "karaoke", "instrumental", "slowed", "sped", "reverb", "nightcore", "demo", "unplugged", "reprise", "lofi", "mashup", "orchestral", "stripped", "extended")

    fun words(s: String): List<String> = Normalizer.normalize(s.lowercase(), Normalizer.Form.NFD)
        .replace(Regex("\\p{InCombiningDiacriticalMarks}"), "").let { Normalizer.normalize(it, Normalizer.Form.NFC) }
        .replace(Regex("['’`]"), "").replace("&", " and ").replace("lo-fi", "lofi")
        .split(Regex("[^\\p{L}\\p{M}\\p{N}]+")).filter { it.isNotEmpty() }

    /** Drops "(Official Video)", "- 2011 Remaster", "feat. X" but leaves "(Live)" and "(Remix)" alone. */
    fun clean(title: String): String {
        fun versioned(s: String) = words(s).any { it in versions }
        var t = title.replace(Regex("[(\\[]([^)\\]]*)[)\\]]")) { if (noise.containsMatchIn(it.value) && !versioned(it.value)) " " else it.value }
        val parts = t.split(Regex("\\s[-–|]\\s"))
        t = parts.filterIndexed { i, p -> i == 0 || !noise.containsMatchIn(p) || versioned(p) }.joinToString(" - ")
        return t.replace(feat, "").replace(Regex("\\s+"), " ").trim().ifBlank { title }
    }

    fun queries(t: Track): List<String> {
        val title = words(clean(t.title)).joinToString(" ")
        val artist = words(t.artists.split(Regex(",| & ")).first()).joinToString(" ")
        return listOf("$title $artist".trim(), title).distinct().filter { it.isNotBlank() }
    }

    private fun score(t: Track, c: Candidate): Int? {
        val want = words(clean(t.title)); val got = words(clean(c.title))
        if (want.isEmpty() || got.isEmpty()) return null
        if (want.filter { it in versions }.toSet() != got.filter { it in versions }.toSet()) return null

        val credit = " " + words(t.artists).joinToString(" ") + " "
        val rawTitle = " " + words(t.title).joinToString(" ") + " "
        val names = c.artists.map { words(it) }.filter { it.isNotEmpty() }
        val credited = names.filter { " ${it.joinToString(" ")} " in credit }
        // Video uploads put the artist in the title and the channel in the artist field
        val titled = names.filter { " ${it.joinToString(" ")} " in rawTitle }
        if (credited.isEmpty() && titled.isEmpty()) return null

        val bare = want.toMutableList().apply { if (credited.isEmpty() || " - " in t.title) titled.flatten().forEach { remove(it) } }
        val exact = want == got || bare == got
        if (!exact) {
            if (bare.filter { w -> w.all(Char::isDigit) }.toSet() != got.filter { w -> w.all(Char::isDigit) }.toSet()) return null
            val same = bare.toSet().intersect(got.toSet()).size
            if (2.0 * same / (bare.toSet().size + got.toSet().size) < .8) return null
        }
        val gap = if (t.seconds > 0 && c.seconds > 0) abs(t.seconds - c.seconds) else 5
        if (gap > 15) return null
        return gap + (if (exact) 0 else 10) + (if (credited.isNotEmpty()) 0 else 5)
    }

    fun best(t: Track, found: List<Candidate>): Candidate? =
        found.mapNotNull { c -> score(t, c)?.let { it to c } }.minByOrNull { it.first }?.second
}
