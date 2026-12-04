package ca.taibo.mediaplayer.playback

import ca.taibo.mediaplayer.model.BookPart
import ca.taibo.mediaplayer.model.MediaId
import ca.taibo.mediaplayer.model.Playable
import ca.taibo.mediaplayer.model.Track
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** Records the calls a book's controls and the sleep timer make, and holds whatever state a test sets. */
internal class FakePlayer : Player {
    val mutable = MutableStateFlow(PlayerState())
    override val state: StateFlow<PlayerState> = mutable
    override val available = true
    val calls = mutableListOf<String>()

    override fun playAll(tracks: List<Track>, start: Int, shuffle: Boolean) = Unit
    override fun restore(tracks: List<Track>, index: Int, positionMs: Long, shuffle: Boolean, repeat: RepeatMode) = Unit

    override fun playPause() {
        calls += if (mutable.value.playing) "pause" else "play"
        mutable.value = mutable.value.copy(playing = !mutable.value.playing)
    }

    override fun next() = Unit
    override fun previous() = Unit

    override fun seekTo(positionMs: Long) {
        calls += "seekTo $positionMs"
        mutable.value = mutable.value.copy(positionMs = positionMs)
    }

    override fun skipTo(entry: QueueEntry) = Unit
    override fun setShuffle(on: Boolean) = Unit
    override fun setRepeat(mode: RepeatMode) = Unit
    override fun playNext(tracks: List<Track>) = Unit
    override fun addToQueue(tracks: List<Track>) = Unit
    override fun move(entry: QueueEntry, to: Int) = Unit
    override fun remove(entry: QueueEntry) = Unit
    override fun reload() = Unit
    override fun take(snapshot: QueueSnapshot, play: Boolean) = Unit
    override fun stop() = Unit
    override fun play(item: Playable, startMs: Long, speed: Float) = Unit

    override fun playParts(parts: List<BookPart>, startMs: Long, speed: Float) {
        calls += "playParts $startMs $speed"
    }

    override fun seekToEntry(entry: QueueEntry, positionMs: Long) {
        calls += "seekToEntry ${entry.key} $positionMs"
        val s = mutable.value
        mutable.value = s.copy(index = s.queue.indexOf(entry), positionMs = positionMs)
    }

    override fun updatePartDuration(id: MediaId, durationMs: Long) {
        calls += "updatePartDuration $id $durationMs"
        mutable.value = mutable.value.copy(queue = withPartDuration(mutable.value.queue, id, durationMs))
    }

    override fun pauseAtEndOfItem(on: Boolean) {
        calls += "pauseAtEnd $on"
    }

    override fun skip(deltaMs: Long) = Unit
    override fun setSpeed(speed: Float) = Unit
    override fun setSkipSilence(on: Boolean) = Unit
    override val speedSupported = true
    override val skipSilenceSupported = true
}
