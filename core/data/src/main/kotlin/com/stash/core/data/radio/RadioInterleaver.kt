package com.stash.core.data.radio

/**
 * Pure ordering of a radio candidate pool into play order.
 *
 * Groups candidates by artist (preserving each artist's own order), then draws
 * across the groups with smooth weighted round-robin: an artist's "credit"
 * accumulates by its weight each slot; the highest-credit artist that is not the
 * previous one is picked and pays 1 credit. This yields frequency ∝ weight and
 * avoids back-to-back repeats while alternatives remain. No I/O — unit-testable.
 */
object RadioInterleaver {
    private const val ARTIST_COOLDOWN_WINDOW = 2

    fun order(pool: List<RadioCandidate>): List<RadioCandidate> {
        if (pool.size <= 1) return pool
        // Group by normalized primary artist so "A.R. Rahman feat. X" and "a.r. rahman"
        // share cooldown and frequency weight; sort each artist's own queue by weight
        // descending so the strongest track for that artist always plays first.
        val grouped = LinkedHashMap<String, MutableList<RadioCandidate>>()
        for (c in pool) {
            val key = primaryArtistKey(c.artist).ifEmpty { c.artist.trim().lowercase() }
            grouped.getOrPut(key) { ArrayList() }.add(c)
        }
        val queues = LinkedHashMap<String, ArrayDeque<RadioCandidate>>(grouped.size)
        val weights = LinkedHashMap<String, Float>(grouped.size)
        for ((artist, items) in grouped) {
            items.sortByDescending { it.weight }
            queues[artist] = ArrayDeque(items)
            val maxW = items.first().weight
            val meanW = items.sumOf { it.weight.toDouble() }.toFloat() / items.size
            // Blended weight prevents one strong track from over-inflating 5 weak ones.
            weights[artist] = 0.7f * maxW + 0.3f * meanW
        }
        val credit = HashMap<String, Float>().apply { queues.keys.forEach { this[it] = 0f } }
        val out = ArrayList<RadioCandidate>(pool.size)
        val recentArtists = ArrayDeque<String>(ARTIST_COOLDOWN_WINDOW + 1)
        var previous: String? = null
        repeat(pool.size) {
            for (a in queues.keys) if (queues.getValue(a).isNotEmpty()) {
                credit[a] = credit.getValue(a) + weights.getValue(a)
            }
            // Prefer artists outside the cooldown window; if all remaining artists
            // are in cooldown, avoid repeating `previous`; fall back to `previous`
            // only if it's the sole remaining non-empty artist.
            val nonEmpty = queues.keys.filter { queues.getValue(it).isNotEmpty() }
            val pick = nonEmpty.filter { it !in recentArtists }.maxByOrNull { credit.getValue(it) }
                ?: nonEmpty.filter { it != previous }.maxByOrNull { credit.getValue(it) }
                ?: nonEmpty.first()
            out.add(queues.getValue(pick).removeFirst())
            credit[pick] = credit.getValue(pick) - 1f
            previous = pick
            recentArtists.addLast(pick)
            if (recentArtists.size > ARTIST_COOLDOWN_WINDOW) recentArtists.removeFirst()
        }
        return out
    }
}
