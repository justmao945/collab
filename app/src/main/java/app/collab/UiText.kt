package app.collab

import androidx.annotation.StringRes

/**
 * User-facing text stored as a string resource plus optional format arguments, so it can be
 * resolved in the current system locale whenever it is displayed.
 */
data class UiText(
    @StringRes val resId: Int,
    val formatArgs: List<Any> = emptyList(),
)
