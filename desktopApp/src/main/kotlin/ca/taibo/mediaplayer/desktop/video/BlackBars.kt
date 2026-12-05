package ca.taibo.mediaplayer.desktop.video

/**
 * Finds black bars that are part of a video's picture, as when a wide movie or a trailer is
 * stored in a 16:9 frame, and crops them, so the picture fills a screen of its own shape, such as
 * an ultrawide, instead of sitting in a box with black on every side.
 *
 * FFmpeg's cropdetect filter, which mpv runs as [FILTER], keeps the smallest box that has held
 * every picture so far; [check] reads it now and then and crops to it once it holds still.
 * Each file gets a fresh filter, so [reset] only forgets the last file's crop.
 */
internal class BlackBars {
    private var seen: String? = null
    private var applied: String? = null

    fun reset() {
        seen = null
        applied = null
    }

    /** Crops [mpv]'s picture to the bars found so far; nothing until two readings agree. */
    fun check(mpv: MpvCore) {
        val width = mpv.string("width")?.toIntOrNull() ?: return
        val height = mpv.string("height")?.toIntOrNull() ?: return
        val crop = cropFor(mpv.string("vf-metadata/$LABEL"), width, height) ?: NONE
        if (crop != seen) {
            seen = crop
            return
        }
        if (crop == applied) return
        // Nothing to undo before the first crop.
        if (applied == null && crop == NONE) return
        applied = crop
        mpv.set("video-crop", crop)
    }

    companion object {
        const val LABEL = "bars"

        /** mpv's `vf` option: the detector, under its label. Pixels at most 24 of 255 count as black. */
        const val FILTER = "@$LABEL:lavfi=[cropdetect=limit=24/255:round=2:reset=0]"

        /** mpv's `video-crop` for no crop. */
        const val NONE = ""

        /** Bars thinner than this share of the picture stay: cropping them changes little. */
        private const val MIN_BAR = 0.03

        /** A box smaller than this share on either side is a dark scene, not bars. */
        private const val MIN_KEPT = 0.4

        private val field = Regex("\"lavfi\\.cropdetect\\.(w|h|x|y)\"\\s*:\\s*\"(-?\\d+)\"")

        /**
         * The `video-crop` for cropdetect's [metadata] on a [width] by [height] picture, as
         * `WxH+X+Y`; null when there's no reading yet, or no bars worth cropping.
         */
        fun cropFor(metadata: String?, width: Int, height: Int): String? {
            if (metadata == null || width <= 0 || height <= 0) return null
            val values = field.findAll(metadata).associate { it.groupValues[1] to it.groupValues[2].toInt() }
            val w = values["w"] ?: return null
            val h = values["h"] ?: return null
            val x = values["x"] ?: return null
            val y = values["y"] ?: return null
            if (w <= 0 || h <= 0 || x < 0 || y < 0 || x + w > width || y + h > height) return null
            if (w < width * MIN_KEPT || h < height * MIN_KEPT) return null
            val barsX = width - w >= width * MIN_BAR
            val barsY = height - h >= height * MIN_BAR
            if (!barsX && !barsY) return null
            // Only the sides with bars are cropped, so a few dark pixels on the others stay.
            val cw = if (barsX) w else width
            val cx = if (barsX) x else 0
            val ch = if (barsY) h else height
            val cy = if (barsY) y else 0
            return "${cw}x$ch+$cx+$cy"
        }
    }
}
