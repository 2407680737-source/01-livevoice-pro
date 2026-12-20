package com.livevoice.studio

/** A volatile job key for joining synthesis in this room. Persistent audio uses AtomPool. */
internal data class AtomAddress(
    val productId: String,
    val atomId: String,
    val catalogVersion: Long
) {
    init { require(productId.isNotBlank() && atomId.isNotBlank() && catalogVersion > 0) }
    fun variants(voiceAndText: String, takes: List<Int> = listOf(0), digest: (String) -> String): AtomAudioList {
        require(takes.isNotEmpty() && takes.all { it >= 0 } && takes.distinct().size == takes.size)
        val identity = listOf(productId, atomId, catalogVersion.toString(), voiceAndText)
            .joinToString("") { it.length.toString() + ":" + it }
        return AtomAudioList(this, takes.map { digest("atom-v1|" + identity + "|" + it) })
    }
}

internal data class AtomAudioList(val address: AtomAddress, val audioKeys: List<String>) {
    val current: String get() = audioKeys.first()
}
