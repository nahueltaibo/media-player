package ca.taibo.mediaplayer.cast

import ca.taibo.mediaplayer.playback.MediaTrackOption

/**
 * The phone's audio and subtitle tracks matched to a cast device's track ids. A subtitle file
 * served with the video maps to its served track. Embedded subtitles map by position to the
 * text tracks the device lists beyond the served ones, and audio tracks by position to its
 * audio tracks, only when it lists as many and there is more than one. A null [Entry.receiverId]
 * is a track the device can't switch to.
 */
class TrackMap(val audio: List<Entry>, val text: List<Entry>) {
    /** [key] stays the same when the phone reloads the video: a subtitle file's id, else the option's id. */
    data class Entry(val option: MediaTrackOption, val key: String, val receiverId: Long?)

    fun audio(key: String?): Entry? = key?.let { k -> audio.firstOrNull { it.key == k || it.option.id == k } }

    fun text(key: String?): Entry? = key?.let { k -> text.firstOrNull { it.key == k || it.option.id == k } }

    companion object {
        /**
         * [text] pairs each phone subtitle option with the id of the file it was read from, or
         * null when it is embedded in the video. [served] are the files the device was given.
         */
        fun build(
            audio: List<MediaTrackOption>,
            text: List<Pair<MediaTrackOption, String?>>,
            served: List<RemoteSubtitle>,
            receiver: List<ReceiverTrack>,
        ): TrackMap {
            val servedIds = served.map { it.trackId }.toSet()
            val receiverAudio = receiver.filter { it.kind == TrackKind.Audio }
            val receiverText = receiver.filter { it.kind == TrackKind.Text && it.id !in servedIds }
            val audioSwitches = audio.size > 1 && receiverAudio.size == audio.size
            val embedded = text.filter { it.second == null }
            val embeddedMap = embedded.size == receiverText.size
            return TrackMap(
                audio.mapIndexed { i, o -> Entry(o, o.id, if (audioSwitches) receiverAudio[i].id else null) },
                text.map { (o, file) ->
                    val id = if (file != null) {
                        served.firstOrNull { it.id == file }?.trackId
                    } else {
                        receiverText.getOrNull(embedded.indexOfFirst { it.first.id == o.id })?.id?.takeIf { embeddedMap }
                    }
                    Entry(o, file ?: o.id, id)
                },
            )
        }
    }
}
