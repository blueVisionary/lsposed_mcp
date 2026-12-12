package org.matrix.vector.manager.data.model

/**
 * Which API a module was built against, and whether this framework still honours it.
 *
 * The modern LSPosed API starts at [MODULE_API_FLOOR]. Lower values belong to unsupported module
 * formats and are never loaded.
 */
object RuntimeApi {

    /** Where the supported LSPosed API scale begins. */
    const val MODULE_API_FLOOR = 100

    /** Versions that changed the modern interface incompatibly. */
    val BREAKING = listOf(101)

    /** True for the modern scale, where a version number is a libxposed version. */
    fun isModernApi(api: Int): Boolean = api >= MODULE_API_FLOOR

    /** The breaking version a module has fallen behind, or null if it has not. */
    fun brokenSince(moduleApi: Int, frameworkApi: Int): Int? {
        if (!isModernApi(moduleApi) || !isModernApi(frameworkApi)) return null
        return BREAKING.firstOrNull { breaking -> moduleApi < breaking && breaking <= frameworkApi }
    }
}
