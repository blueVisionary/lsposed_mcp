package org.matrix.vector.manager.data.model

/**
 * Which API a module was built against, and whether this framework still honours it.
 *
 * Two scales share one number, which is the source of most of the confusion here. Anything below
 * [LIBXPOSED_FLOOR] is a legacy module API version — 54, 82, 93 — and anything at or above it is
 * a libxposed one. They are not comparable: a module declaring 93 is not "eight behind" a
 * framework declaring 101, it is on the other scale entirely. The app therefore names the scale
 * wherever it states a number, rather than saying "API 101" and leaving the reader to know which
 * API is meant.
 */
object RuntimeApi {

    /** Where the modern scale begins. Below this is the legacy scale, and always supported. */
    const val LIBXPOSED_FLOOR = 100

    /** Versions that changed the modern interface incompatibly. */
    val BREAKING = listOf(101)

    /** True for the modern scale, where a version number is a libxposed version. */
    fun isLibxposed(api: Int): Boolean = api >= LIBXPOSED_FLOOR

    /** The breaking version a module has fallen behind, or null if it has not. */
    fun brokenSince(moduleApi: Int, frameworkApi: Int): Int? {
        if (!isLibxposed(moduleApi) || !isLibxposed(frameworkApi)) return null
        return BREAKING.firstOrNull { breaking -> moduleApi < breaking && breaking <= frameworkApi }
    }
}
