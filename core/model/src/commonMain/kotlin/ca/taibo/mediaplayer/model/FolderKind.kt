package ca.taibo.mediaplayer.model

/**
 * What a picked folder holds. Each folder belongs to one kind, and the scanner reads only that
 * kind's files from it, since the same extension means different things by kind. A Listen
 * folder holds audiobooks.
 */
enum class FolderKind { Music, Watch, Listen }
