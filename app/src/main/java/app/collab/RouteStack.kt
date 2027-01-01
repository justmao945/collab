package app.collab

/**
 * Pure back-stack rules for the single-route UI. The stack holds the routes *behind* the current
 * route, oldest first, implicitly rooted at [AppRoute.Chat]. Kept free of Android types so the
 * push/pop contract is JVM unit-testable.
 */
internal object RouteStack {
    const val MAX_DEPTH = 16

    data class BackResult(val stack: List<AppRoute>, val route: AppRoute)

    /** Routes to keep behind the current one after navigating from [current] to [target]. */
    fun push(stack: List<AppRoute>, current: AppRoute, target: AppRoute): List<AppRoute> {
        if (target == current) return stack
        if (target == AppRoute.Chat) return emptyList()
        // Detail-to-detail navigation replaces the current detail and keeps its origin.
        if (current is AppRoute.ChildAgentDetail && target is AppRoute.ChildAgentDetail) return stack
        if (current is AppRoute.ProviderDetail && target is AppRoute.ProviderDetail) return stack
        return bounded(stack + current)
    }

    /** Pops one entry; an empty stack or Chat falls back to the Chat root. */
    fun pop(stack: List<AppRoute>, current: AppRoute): BackResult {
        if (current == AppRoute.Chat || stack.isEmpty()) {
            return BackResult(emptyList(), AppRoute.Chat)
        }
        val route = stack.last()
        val remaining = bounded(stack.dropLast(1))
        return BackResult(remaining, if (route == current) AppRoute.Chat else route)
    }

    fun encode(stack: List<AppRoute>): ArrayList<String> = ArrayList(stack.map(RouteCodec::encode))

    fun decode(encoded: List<String>?): List<AppRoute>? {
        if (encoded == null) return null
        return bounded(encoded.map(RouteCodec::decode))
    }

    /** Keeps the Chat root at the bottom and caps the history at [MAX_DEPTH]. */
    private fun bounded(stack: List<AppRoute>): List<AppRoute> {
        if (stack.isEmpty()) return emptyList()
        val capped = stack.takeLast(MAX_DEPTH)
        if (capped.first() == AppRoute.Chat) return capped
        return listOf(AppRoute.Chat) + capped.takeLast(MAX_DEPTH - 1)
    }
}
