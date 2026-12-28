package nl.bert.faceid

import kotlin.math.sqrt

object Matcher {

    /**
     * How much the best person must beat the second-best person by before the
     * app is willing to say a name.
     *
     * Without this rule the most annoying failure mode appears: two people who
     * look somewhat alike both score just above the threshold, and the app
     * confidently says the wrong name. Saying nothing is better than that.
     */
    const val RUNNER_UP_MARGIN = 0.05f

    data class Result(
        val name: String?,
        val score: Float,
        val runnerUpName: String?,
        val runnerUpScore: Float
    ) {
        val recognised: Boolean get() = name != null
    }

    /** Invalid or incompatible vectors never contribute positive evidence. */
    fun cosine(a: FloatArray, b: FloatArray): Float {
        if (a.size != b.size) return -1f
        var dot = 0.0
        var aa = 0.0
        var bb = 0.0
        for (i in a.indices) {
            val x = a[i].toDouble()
            val y = b[i].toDouble()
            dot += x * y
            aa += x * x
            bb += y * y
        }
        val norm = sqrt(aa * bb)
        if (norm == 0.0 || !norm.isFinite()) return -1f
        return (dot / norm).toFloat().coerceIn(-1f, 1f)
    }

    /** Require a majority at the relaxed matching threshold when adding another photo. */
    fun consistent(query: FloatArray, previous: List<FloatArray>): Boolean =
        if (previous.isEmpty()) cosine(query, query) > 0f
        else previous.count { cosine(query, it) >= 0.48f } > previous.size / 2

    /**
     * Compares [query] against everyone in [people] and returns the best match,
     * or a Result with a null name when nothing is confident enough.
     *
     * Use the weaker of the two strongest scores: both photos must support
     * the identification, and extra poor angles cannot pull the score down.
     * Existing single-photo entries still use their sole reference.
     */
    fun match(query: FloatArray, people: List<Person>, threshold: Float): Result {
        var bestName: String? = null
        var bestScore = -1f
        var secondName: String? = null
        var secondScore = -1f

        for (person in people) {
            var first = -1f
            var second = -1f
            for (vector in person.vectors) {
                val s = cosine(query, vector)
                if (s > first) {
                    second = first
                    first = s
                } else if (s > second) second = s
            }
            val personBest = if (person.vectors.size == 1) first else second
            if (personBest > bestScore) {
                secondName = bestName
                secondScore = bestScore
                bestName = person.name
                bestScore = personBest
            } else if (personBest > secondScore) {
                secondName = person.name
                secondScore = personBest
            }
        }

        val confident = bestScore >= threshold &&
            (secondScore < 0f || bestScore - secondScore >= RUNNER_UP_MARGIN)

        return Result(
            name = if (confident) bestName else null,
            score = bestScore,
            runnerUpName = secondName,
            runnerUpScore = secondScore
        )
    }
}
