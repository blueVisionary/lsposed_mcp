package org.matrix.frame.impl.chain

object FrameBridge {
    @JvmStatic
    fun hookAllMethods(
        clazz: Class<*>,
        methodName: String,
        callback: FrameMethodHook,
    ): Set<FrameMethodHook.Unhook> =
        clazz.declaredMethods
            .filter { it.name == methodName }
            .mapTo(mutableSetOf()) { method ->
                val handle = FrameHookBuilder(method).intercept(callback::intercept)
                FrameMethodHook.Unhook(handle)
            }

    @JvmStatic
    fun hookAllConstructors(
        clazz: Class<*>,
        callback: FrameMethodHook,
    ): Set<FrameMethodHook.Unhook> =
        clazz.declaredConstructors.mapTo(mutableSetOf()) { constructor ->
            val handle = FrameHookBuilder(constructor).intercept(callback::intercept)
            FrameMethodHook.Unhook(handle)
        }
}
