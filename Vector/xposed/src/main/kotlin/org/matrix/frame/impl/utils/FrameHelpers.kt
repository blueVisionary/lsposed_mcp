package org.matrix.frame.impl.utils

import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import org.matrix.frame.impl.chain.FrameHookBuilder
import org.matrix.frame.impl.chain.FrameMethodHook
import org.matrix.frame.impl.chain.intercept

object FrameHelpers {
    @JvmStatic
    fun findClass(name: String, loader: ClassLoader?): Class<*> = Class.forName(name, false, loader)

    @JvmStatic
    fun getObjectField(target: Any?, name: String): Any? =
        field(requireNotNull(target).javaClass, name).get(target)

    @JvmStatic
    fun setObjectField(target: Any?, name: String, value: Any?) {
        field(requireNotNull(target).javaClass, name).set(target, value)
    }

    @JvmStatic
    fun getStaticObjectField(clazz: Class<*>, name: String): Any? = field(clazz, name).get(null)

    @JvmStatic
    fun setStaticObjectField(clazz: Class<*>, name: String, value: Any?) {
        field(clazz, name).set(null, value)
    }

    @JvmStatic
    fun callMethod(target: Any?, name: String, vararg args: Any?): Any? =
        invoke(requireNotNull(target).javaClass, target, name, args)

    @JvmStatic
    fun callStaticMethod(clazz: Class<*>, name: String, vararg args: Any?): Any? =
        invoke(clazz, null, name, args)

    @JvmStatic
    fun findAndHookMethod(
        clazz: Class<*>,
        methodName: String,
        vararg parameterTypesAndCallback: Any?,
    ): FrameMethodHook.Unhook {
        val callback =
            parameterTypesAndCallback.lastOrNull() as? FrameMethodHook
                ?: throw IllegalArgumentException("The last argument must be a FrameMethodHook")
        val parameterTypes =
            parameterTypesAndCallback.dropLast(1).map { declaration ->
                when (declaration) {
                    is Class<*> -> declaration
                    is String -> findClass(declaration, clazz.classLoader)
                    else -> throw IllegalArgumentException("Invalid parameter type: $declaration")
                }
            }
        val method =
            methods(clazz).firstOrNull {
                it.name == methodName &&
                    it.parameterTypes.contentEquals(parameterTypes.toTypedArray())
            } ?: throw NoSuchMethodException("${clazz.name}.$methodName")
        val handle = FrameHookBuilder(method).intercept(callback::intercept)
        return FrameMethodHook.Unhook(handle)
    }

    private fun field(clazz: Class<*>, name: String) =
        generateSequence(clazz) { it.superclass }
            .mapNotNull { owner -> runCatching { owner.getDeclaredField(name) }.getOrNull() }
            .firstOrNull()
            ?.apply { isAccessible = true } ?: throw NoSuchFieldException("${clazz.name}.$name")

    private fun methods(clazz: Class<*>) =
        generateSequence(clazz) { it.superclass }.flatMap { it.declaredMethods.asSequence() }

    private fun invoke(
        clazz: Class<*>,
        receiver: Any?,
        name: String,
        arguments: Array<out Any?>,
    ): Any? {
        val explicitTypes =
            arguments.firstOrNull()?.let { first ->
                if (first is Array<*> && first.all { it is Class<*> }) {
                    first.map { it as Class<*> }.toTypedArray()
                } else {
                    null
                }
            }
        val values = if (explicitTypes == null) arguments else arguments.drop(1).toTypedArray()
        val types =
            explicitTypes
                ?: Array<Class<*>>(values.size) { index ->
                    values[index]?.javaClass ?: Any::class.java
                }
        val method =
            methods(clazz).firstOrNull {
                it.name == name && matches(it, types, values, explicitTypes != null)
            } ?: throw NoSuchMethodException("${clazz.name}.$name")
        method.isAccessible = true
        try {
            return method.invoke(receiver, *values)
        } catch (error: InvocationTargetException) {
            throw error.cause ?: error
        }
    }

    private fun matches(
        method: Method,
        types: Array<Class<*>>,
        values: Array<out Any?>,
        exact: Boolean,
    ): Boolean {
        if (!method.parameterTypes.contentEquals(types) && exact) return false
        if (method.parameterTypes.size != values.size) return false
        return method.parameterTypes.indices.all { index ->
            val expected = method.parameterTypes[index]
            val value = values[index]
            if (exact) {
                expected == types[index]
            } else if (value == null) {
                !expected.isPrimitive
            } else {
                expected.isInstance(value) ||
                    expected.isPrimitive && boxedType(expected).isInstance(value)
            }
        }
    }

    private fun boxedType(type: Class<*>) =
        when (type) {
            Boolean::class.javaPrimitiveType -> Boolean::class.java
            Byte::class.javaPrimitiveType -> Byte::class.java
            Char::class.javaPrimitiveType -> Char::class.java
            Short::class.javaPrimitiveType -> Short::class.java
            Int::class.javaPrimitiveType -> Int::class.java
            Long::class.javaPrimitiveType -> Long::class.java
            Float::class.javaPrimitiveType -> Float::class.java
            Double::class.javaPrimitiveType -> Double::class.java
            else -> type
        }
}
