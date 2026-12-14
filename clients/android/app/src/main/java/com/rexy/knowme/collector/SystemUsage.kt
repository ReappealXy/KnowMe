package com.rexy.knowme.collector

/** Android returns whole daily buckets, which may start before or after local midnight. */
internal object SystemUsage {
    data class Bucket(val pkg: String, val start: Long, val end: Long, val foreground: Long)
    data class Ranking(val start: Long, val apps: List<Pair<String, Long>>)

    fun ranking(
        rows: List<Bucket>, midnight: Long, now: Long, label: (String) -> String
    ): Ranking? {
        val valid = rows.filter { row ->
            // A cumulative duration cannot be prorated at a date boundary. Drop the entire
            // mixed bucket instead of attributing any of yesterday's use to today.
            row.pkg.isNotBlank() && row.start >= midnight && row.end <= now && row.end > row.start &&
                row.foreground > 0 && row.foreground <= row.end - row.start
        }
        val start = valid.minOfOrNull { it.start } ?: return null
        val apps = valid.groupBy { it.pkg }.map { (pkg, buckets) ->
            // Independent intervals can be added. Overlapping snapshots may be cumulative,
            // so only trust the largest reported value for each group of overlapping rows.
            var end = Long.MIN_VALUE
            var largest = 0L
            var total = 0L
            for (bucket in buckets.sortedBy { it.start }) {
                if (bucket.start >= end) {
                    total += largest
                    largest = 0L
                }
                end = maxOf(end, bucket.end)
                largest = maxOf(largest, bucket.foreground)
            }
            label(pkg).ifBlank { pkg } to (total + largest)
        }.sortedWith(compareByDescending<Pair<String, Long>> { it.second }.thenBy { it.first })
        return Ranking(start, apps)
    }
}
