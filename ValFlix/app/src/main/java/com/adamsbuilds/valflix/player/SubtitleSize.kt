package com.adamsbuilds.valflix.player

/** Settings › TV & Sound › Subtitle text size, also changed from the player's Subtitles panel. [scale]: times the normal size. */
enum class SubtitleSize(val key: String, val label: String, val scale: Float) {
    SMALL("small", "Small", 0.8f),
    NORMAL("normal", "Normal", 1f),
    LARGE("large", "Large", 1.25f),
    XL("xl", "Extra large", 1.5f),
    HUGE("huge", "Huge", 1.8f);

    /** The next size up, back to the smallest after the largest. */
    val next: SubtitleSize get() = entries[(ordinal + 1) % entries.size]

    companion object {
        fun of(key: String): SubtitleSize = entries.firstOrNull { it.key == key } ?: NORMAL
    }
}
