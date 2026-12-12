package org.matrix.vector.impl.hookers

import io.github.libxposed.api.XposedInterface
import org.matrix.vector.impl.core.VectorModuleManager

/** Loads the process's LSPosed modules after ActivityThread has attached. */
object AppAttachHooker : XposedInterface.Hooker {
    override fun intercept(chain: XposedInterface.Chain): Any? {
        val result = chain.proceed()
        chain.thisObject?.let(VectorModuleManager::loadModules)
        return result
    }
}
