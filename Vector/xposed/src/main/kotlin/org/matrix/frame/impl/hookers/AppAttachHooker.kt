package org.matrix.frame.impl.hookers

import io.github.libxposed.api.XposedInterface
import org.matrix.frame.impl.core.FrameModuleManager

/** Loads the process's LSPosed modules after ActivityThread has attached. */
object AppAttachHooker : XposedInterface.Hooker {
    override fun intercept(chain: XposedInterface.Chain): Any? {
        val result = chain.proceed()
        chain.thisObject?.let(FrameModuleManager::loadModules)
        return result
    }
}
