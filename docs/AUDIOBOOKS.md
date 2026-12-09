# Audiobooks

How Listen turns your folders into books, and how it streams books from torrents.

## Audiobook folders

Add one in Settings with **Add audiobook folder**. The scanner groups its files into books:

```mermaid
graph TD
    F[Audiobook folder] --> A["Dune.m4b<br/>one book"]
    F --> B["Emma/01.mp3, 02.mp3 … 10.mp3<br/>one book, in number order"]
    F --> C["Herbert/Messiah/CD 1, CD 2<br/>one book by Herbert, CD 1 then CD 2"]
```

- Files in one folder are one book, ordered `1, 2, 10`. Pick a single book's folder and you get that book.
- A folder holding only part folders (`CD 1`, `Disc 2`, `Part 3`) is one book, its own files first.
- Loose files beside book folders are one book each, such as a lone `.m4b`.
- The title is the album tag most parts share, else the folder or file name without tags like `[MP3 64kbps]`. The author is the album artist or artist tag, else the folder above, for `Author/Title/` layouts.
- The cover is the first file's embedded picture, else `cover`, `folder`, `front` or any image in the book's folder, or the folder above a part folder.
- Chapters come from M4B `chpl` and MP3 `CHAP` tags (Android reads both; desktop reads MP3 chapters and plays an M4B as one). A file without them is one chapter.
- A book's id comes from its folder, so renaming or moving the folder makes a new book and loses its progress.
- Several books' files mixed in one folder become one book; give each book its own folder.
- A book without a cover or description gets Open Library's, matched by title and author. Its own cover and description stay. This sends the titles and authors of those books to openlibrary.org.

## Audiobooks from torrents

Search Listen and open a result under **From Open Library**. Its page shows the cover, author, year and description, and the book isn't added to your library until you play or keep it.

```mermaid
flowchart LR
  S[Listen search] --> P[Open Library book page]
  P -- Play or Keep offline --> R[Find a torrent:<br/>author and title, then title + audiobook]
  R --> W[Its files become the book's parts,<br/>one chapter each]
  W --> B[Plays as a book,<br/>joins the Books grid]
```

- Play says **Finding a copy…** while it searches. Without one it says **Not found**, with **Try again**; later automatic tries wait a while.
- The best results are tried a few at a time, and the first whose details arrive with audio in it is used. In a pack of several books, only the folder named after the book is.
- Each file is a part and a chapter, in `1, 2, 10` order. A single M4B gets its own chapters once it's cached, on Android only.
- Lengths are estimated from file sizes until each part plays once, so the time left and chapter marks can shift slightly the first time through.
- A streamed book counts as finished only at the end of its last part.
- **Keep offline** downloads every part, so the book plays without a connection.
- If a book's torrent stalls, it doesn't move to another one yet: play it again later.
- Test with public-domain books only, such as LibriVox recordings.
