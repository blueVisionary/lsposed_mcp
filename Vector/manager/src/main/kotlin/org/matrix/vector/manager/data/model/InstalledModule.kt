package org.matrix.vector.manager.data.model

import android.content.pm.ApplicationInfo

/** An installed LSPosed module, as the Modules screen sees it. */
data class InstalledModule(
    val packageName: String,
    val userId: Int,
    val appName: String,
    val versionName: String,
    val versionCode: Long,
    val description: String,
    val minVersion: Int,
    val targetVersion: Int,
    /** False when the module declares no LSPosed API version. */
    val declaresApiVersion: Boolean,
    /** When the module was last installed or updated — how you find the one you just added. */
    val lastUpdateTime: Long,
    val isEnabled: Boolean,
    val applicationInfo: ApplicationInfo, // The row's icon is rasterised from this.
) {
    /** The target API when declared, falling back to the module's stated minimum. */
    val apiVersion: Int = if (targetVersion > 0) targetVersion else minVersion
}
