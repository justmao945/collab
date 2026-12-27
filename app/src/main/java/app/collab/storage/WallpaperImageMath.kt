package app.collab.storage

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Pure sizing/atomic-file helpers for the app-private custom wallpaper copy. */
object WallpaperImageMath {
    const val MAX_EDGE = 2560
    const val JPEG_QUALITY = 88

    fun sampleSize(width: Int, height: Int, maxEdge: Int = MAX_EDGE): Int {
        val limit = maxEdge.coerceAtLeast(1)
        val longest = maxOf(width, height).coerceAtLeast(0)
        var sample = 1
        while (longest / sample > limit && sample <= Int.MAX_VALUE / 2) {
            sample *= 2
        }
        return sample
    }

    fun scaledDimensions(width: Int, height: Int, maxEdge: Int = MAX_EDGE): Pair<Int, Int> {
        val longest = maxOf(width, height)
        if (longest <= maxEdge) return width to height
        val scale = maxEdge.toFloat() / longest
        return maxOf(1, (width * scale).toInt()) to maxOf(1, (height * scale).toInt())
    }
}

object WallpaperFiles {
    /** Moves [temp] over [target] in one step, falling back when atomic move is unsupported. */
    fun atomicReplace(temp: File, target: File) {
        try {
            Files.move(
                temp.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (_: IOException) {
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }
}
