package org.unichat.app

data class Poll(
    val options: List<String>,
    val multi: Boolean,
    val closed: Boolean,
    val counts: List<Int>?,
    val votes: Map<String, Set<Int>>,
) {
    fun tally(): List<Int> = counts?.drop(1) ?: options.indices.map { i -> votes.values.count { i in it } }

    fun voters(): Int = counts?.first() ?: votes.count { it.value.isNotEmpty() }

    fun chosenBy(voterId: String): Set<Int> = votes[voterId].orEmpty()

    companion object {
        const val MAX_OPTIONS = 12

        const val SEP = "\u001e"

        fun parse(raw: String, rawVotes: String): Poll? {
            val parts = raw.split('\u0001', limit = 4)
            if (parts.size < 4 || parts[3].isEmpty()) return null
            val options = parts[3].split(SEP)
            val counts = parts[2].takeIf { it.isNotEmpty() }
                ?.split(',')?.map { it.toIntOrNull() ?: 0 }
                ?.takeIf { it.size == options.size + 1 }
            val votes = HashMap<String, Set<Int>>()
            for (entry in rawVotes.split('\u0003')) {
                val (voter, choices) = entry.split('\u0002').takeIf { it.size == 2 } ?: continue
                votes[voter] = choices.split(',').mapNotNullTo(HashSet()) {
                    it.toIntOrNull()?.takeIf { i -> i in options.indices }
                }
            }
            return Poll(options, parts[0] == "1", parts[1] == "1", counts, votes)
        }

        fun resolveChoices(options: List<String>, choices: String): String {
            if ('h' !in choices) return choices
            val hashes = options.map { sha256Hex(it.toByteArray()) }
            return choices.split(',').filter { it.isNotEmpty() }.joinToString(",") { token ->
                if (token.startsWith("h")) hashes.indexOf(token.substring(1)).takeIf { it >= 0 }?.toString() ?: token
                else token
            }
        }
    }
}
