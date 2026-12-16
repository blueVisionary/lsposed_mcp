package org.matrix.frame.impl.chain

import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Executable

open class FrameMethodHook {
    open fun beforeHookedMethod(param: MethodHookParam<*>) {}

    open fun afterHookedMethod(param: MethodHookParam<*>) {}

    class MethodHookParam<T>(
        val method: Executable,
        val thisObject: T?,
        val args: Array<Any?>,
    ) {
        var result: Any? = null
            set(value) {
                field = value
                hasResult = true
                throwable = null
            }

        var throwable: Throwable? = null
            set(value) {
                field = value
                if (value != null) hasResult = false
            }

        internal var hasResult = false
            private set
    }

    class Unhook internal constructor(private val handle: XposedInterface.HookHandle) {
        fun unhook() = handle.unhook()
    }
}

abstract class FrameMethodReplacement : FrameMethodHook() {
    abstract fun replaceHookedMethod(param: MethodHookParam<*>): Any?
}

internal fun FrameMethodHook.intercept(chain: XposedInterface.Chain): Any? {
    val param =
        FrameMethodHook.MethodHookParam(
            chain.executable,
            chain.thisObject,
            chain.args.toTypedArray(),
        )
    if (this is FrameMethodReplacement) return replaceHookedMethod(param)

    beforeHookedMethod(param)
    if (!param.hasResult && param.throwable == null) {
        try {
            param.result = chain.proceed(param.args)
        } catch (error: Throwable) {
            param.throwable = error
        }
    }
    afterHookedMethod(param)
    param.throwable?.let { throw it }
    return param.result
}
