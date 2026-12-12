package app.squeeze

/** A MediaStore item that might be the file the user picked. */
data class Candidate(val id: Long, val sameBytes: Boolean, val fromPickedId: Boolean)

sealed interface Decision {
    data class Certain(val id: Long, val how: String) : Decision
    data class Uncertain(val why: String) : Decision
}

/**
 * Deletable only if the bytes are identical AND exactly one item can be meant:
 * either the ID inside the picked link, or the only identical item found by name and size.
 */
fun decide(candidates: List<Candidate>): Decision {
    val same = candidates.filter { it.sameBytes }
    val byId = same.filter { it.fromPickedId }.map { it.id }.distinct()
    val ids = same.map { it.id }.distinct()
    return when {
        byId.size == 1 -> Decision.Certain(byId[0], "ID from the picked link, content identical")
        ids.size == 1 -> Decision.Certain(ids[0], "only item with this name, size and content")
        ids.size > 1 -> Decision.Uncertain("${ids.size} identical files; cannot tell which one you picked")
        candidates.isEmpty() -> Decision.Uncertain("no matching item found in the media library")
        else -> Decision.Uncertain("found a similar item, but its content differs")
    }
}
