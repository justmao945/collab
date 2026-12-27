package app.collab.model

/** Built-in chat wallpaper ids and the app-private custom-image selector. */
object WallpaperIds {
    const val DEFAULT = "default"
    const val MIST = "mist"
    const val SUNSET = "sunset"
    const val FOREST = "forest"
    const val AURORA = "aurora"
    const val DRIFT = "drift"
    const val CUSTOM = "custom"

    val BUILT_INS: List<String> = listOf(DEFAULT, MIST, SUNSET, FOREST, AURORA, DRIFT)

    fun normalize(value: String?): String {
        val clean = value?.trim().orEmpty()
        return if (clean == CUSTOM || clean in BUILT_INS) clean else DEFAULT
    }
}
