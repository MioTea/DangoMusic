package me.sorihiko.dango.music

/** 一起听歌时的播放来源限制；纯逻辑，便于单测。 */
internal object PlaybackPolicy {
    const val LOCAL_IN_PARTY = "Local music can't be shared in Listen Together. Leave the room to play it."
    const val PRIVATE_CLOUD_IN_PARTY = "Private Kugou cloud tracks cannot be shared in Listen Together. Leave the room to play them."
    const val UNSUPPORTED_SOURCE = "This source is unavailable in this room. Create a new room with the updated mod."

    fun blockMessage(source: MusicSource, cloud: Boolean, inRoom: Boolean, sourceSupported: Boolean): String? {
        if (!inRoom) return null
        if (source == MusicSource.LOCAL) return LOCAL_IN_PARTY
        if (source == MusicSource.KUGOU && cloud) return PRIVATE_CLOUD_IN_PARTY
        if (!sourceSupported) return UNSUPPORTED_SOURCE
        return null
    }
}
