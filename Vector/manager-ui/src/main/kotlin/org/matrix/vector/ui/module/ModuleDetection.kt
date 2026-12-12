package org.matrix.vector.ui.module

import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.util.Log
import java.util.Properties
import java.util.zip.ZipFile

/**
 * Everything the manager can learn about a package by looking at it.
 *
 * Only modern LSPosed modules are recognised. Their entry point and properties are read from the
 * standard metadata directory in the APK.
 *
 * The whole inspection is one pass over the APK. Opening the zip is the expensive part, so the API
 * versions, the scope and the description are all read while it is open rather than in a pass each.
 */
data class ModuleManifest(
    val isModule: Boolean = false,
    /** The LSPosed API the module needs, or 0 when it does not say. */
    val minApiVersion: Int = 0,
    val targetApiVersion: Int = 0,
    /** Packages the module asks to hook. */
    val scope: List<String> = emptyList(),
    /**
     * True when [scope] is the outer limit of what may be hooked, not merely what is asked for.
     *
     * It fixes the set the scope is drawn from and nothing more: which of those packages end up
     * in the scope is still the user's answer, and the daemon's `ModuleDatabase.setModuleScope`
     * refuses only targets beyond the claimed set, so any subset of it is stored.
     *
     * Never true while [scope] is empty, whatever module.prop says: see [ModuleDetection.inspect].
     */
    val staticScope: Boolean = false,
    /** The module's own description, which the two generations store in different places. */
    val description: String = "",
) {
    /**
     * Either number counts as declaring one.
     *
     * A module may state only `targetApiVersion` — the one the framework loads by — and nothing
     * about it is then undeclared, so testing `minApiVersion` alone would mark it unknown.
     */
    val declaresApiVersion: Boolean
        get() = minApiVersion > 0 || targetApiVersion > 0
}

object ModuleDetection {

    private const val TAG = "ModuleDetection"

    /**
     * Reads a package's module metadata, opening each APK at most once.
     *
     * Returns [ModuleManifest] with `isModule = false` for anything that is not a module, so a
     * caller can filter and inspect in a single step.
     */
    fun inspect(info: ApplicationInfo, packageManager: PackageManager): ModuleManifest {
        val apks = buildList {
            info.splitSourceDirs?.let { addAll(it) }
            info.sourceDir?.let { add(it) }
        }

        for (apk in apks) {
            val modern =
                runCatching {
                        ZipFile(apk).use { zip ->
                            val metadataPath = when {
                                zip.getEntry("META-INF/xposed/java_init.list") != null -> "META-INF/xposed"
                                zip.getEntry("META-INF/runtime/java_init.list") != null -> "META-INF/runtime"
                                else -> return@use null
                            }

                            var minApi = 0
                            var targetApi = 0
                            var static = false
                            zip.getEntry("$metadataPath/module.prop")?.let { entry ->
                                // A malformed module.prop must cost these fields, not the whole
                                // module — Properties.load throws on a bad unicode escape.
                                runCatching {
                                        val props =
                                            Properties().apply { load(zip.getInputStream(entry)) }
                                        minApi = props.getProperty("minApiVersion").toIntOrZero()
                                        targetApi =
                                            props.getProperty("targetApiVersion").toIntOrZero()
                                        static = props.getProperty("staticScope") == "true"
                                    }
                                    .onFailure { e ->
                                        Log.w(
                                            TAG,
                                            "modules: ${info.packageName} module.prop unparsable, " +
                                                "api version and static scope unknown",
                                            e,
                                        )
                                    }
                            }

                            val scope =
                                zip.getEntry("$metadataPath/scope.list")?.let { entry ->
                                    zip.getInputStream(entry)
                                        .bufferedReader()
                                        .readLines()
                                        .map { it.trim() }
                                        .filter { it.isNotEmpty() }
                                } ?: emptyList()

                            // A module that fixes its scope and then names nothing has fixed it at
                            // "no apps at all": the picker narrows its list to the declared set, so
                            // the reader would be left with the empty-list state blaming a search
                            // they never typed, and
                            // the daemon would refuse every write and prune away the rows the user
                            // already has. It is a packaging mistake — staticScope=true with a
                            // scope.list that was never generated — so the flag is dropped and the
                            // scope stays the user's. FileSystem.readStaticScope ignores the same
                            // declaration, so the two sides agree on what such a module is allowed
                            // to hook.
                            if (static && scope.isEmpty()) {
                                Log.w(
                                    TAG,
                                    "modules: ${info.packageName} fixes its scope but names " +
                                        "nothing; ignoring staticScope and leaving the scope open",
                                )
                                static = false
                            }

                            ModuleManifest(
                                isModule = true,
                                minApiVersion = minApi,
                                targetApiVersion = targetApi,
                                scope = scope,
                                staticScope = static,
                                // A modern module uses the ordinary manifest description.
                                description = info.loadDescription(packageManager)?.toString()?.trim().orEmpty(),
                            )
                        }
                    }
                    .onFailure { e ->
                        Log.w(
                            TAG,
                            "modules: reading ${info.packageName} " +
                                "${apk.substringAfterLast('/')} failed",
                            e,
                        )
                    }
                    .getOrNull()
            if (modern != null) return modern
        }

        return ModuleManifest(isModule = false)
    }

    private fun String?.toIntOrZero(): Int =
        this?.trim()?.takeWhile { it.isDigit() }?.toIntOrNull() ?: 0
}

/**
 * What a module says it wants to hook.
 *
 * [staticScope] means the module fixes *which apps may be listed*, not which of them are hooked:
 * [packages] is the outer limit and the user cannot widen it, but which of those packages are in
 * the scope remains theirs to choose. The editor narrows its list to [packages] and leaves the
 * checkboxes live for exactly that reason, and the daemon agrees — `setModuleScope` refuses only
 * targets beyond the claimed set, so any subset of it is accepted.
 */
data class RecommendedScope(val packages: List<String>, val staticScope: Boolean) {
    val isEmpty: Boolean
        get() = packages.isEmpty()

    companion object {
        val NONE = RecommendedScope(emptyList(), staticScope = false)
    }
}

/** User ids are encoded into the uid; this is AOSP's `UserHandle.PER_USER_RANGE`. */
const val PER_USER_RANGE = 100_000

/** `PackageManager.MATCH_ANY_USER`, which is a hidden constant on the public SDK. */
const val MATCH_ANY_USER = 0x00400000
