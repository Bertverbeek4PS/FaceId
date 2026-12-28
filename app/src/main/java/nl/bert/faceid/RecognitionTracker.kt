package nl.bert.faceid

/** One observation per identity per analysed frame. A missing frame breaks confirmation,
 * but brief detection gaps must not re-announce someone who is still in view. */
internal class RecognitionTracker {
    data class Identity(val name: String?, val track: Int? = null)
    private class Presence(var seen: Long, var count: Int = 0, var announced: Boolean = false)
    private val present = mutableMapOf<Identity, Presence>()
    private val spoken = mutableMapOf<String?, Long>()

    fun reset() {
        present.clear()
        spoken.clear()
    }

    fun observe(identities: List<Identity>, now: Long): List<String?> {
        val visible = identities.toSet()
        present.entries.removeAll { now - it.value.seen >= 2_500 }
        for ((id, state) in present) {
            if (id !in visible) state.count = 0
        }
        val confirmed = visible.filter { id ->
            val state = present.getOrPut(id) { Presence(now) }
            state.seen = now
            state.count++
            state.count >= if (id.name == null) 4 else 2
        }
        if (confirmed.isNotEmpty()) {
            for ((id, state) in present) if (id !in visible) state.announced = false
        }
        val names = mutableListOf<String?>()
        for (id in confirmed) {
            val state = present.getValue(id)
            if (state.announced) continue
            val last = spoken[id.name]
            val cooldown = if (id.name == null) 7_000 else 9_000
            if (last != null && now - last < cooldown && id.name !in names) continue
            state.announced = true
            if (id.name !in names) names.add(id.name)
            spoken[id.name] = now
        }
        return names
    }
}
