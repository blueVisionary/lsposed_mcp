package org.matrix.vector.impl.hooks

object VectorBridge {
    @JvmStatic
    fun hookAllMethods(
        clazz: Class<*>,
        methodName: String,
        callback: VectorMethodHook,
    ): Set<VectorMethodHook.Unhook> =
        clazz.declaredMethods
            .filter { it.name == methodName }
            .mapTo(mutableSetOf()) { method ->
                val handle = VectorHookBuilder(method).intercept(callback::intercept)
                VectorMethodHook.Unhook(handle)
            }

    @JvmStatic
    fun hookAllConstructors(
        clazz: Class<*>,
        callback: VectorMethodHook,
    ): Set<VectorMethodHook.Unhook> =
        clazz.declaredConstructors.mapTo(mutableSetOf()) { constructor ->
            val handle = VectorHookBuilder(constructor).intercept(callback::intercept)
            VectorMethodHook.Unhook(handle)
        }
}
