package org.matrix.frame.core

import android.os.IBinder
import android.os.Process
import org.matrix.frame.ipc.IFrameworkService
import org.matrix.frame.util.Log
import org.matrix.frame.util.Utils
import org.matrix.frame.BuildConfig
import org.matrix.frame.GrapheneDclHooker
import org.matrix.frame.ParasiticManagerHooker
import org.matrix.frame.ParasiticManagerSystemHooker
import org.matrix.frame.Startup
import org.matrix.frame.impl.core.FrameServiceClient

/** Main entry point for the Java-side loader, invoked via JNI from the Frame Zygisk module. */
object Main {

    /**
     * Shared initialization logic for both System Server and Application processes.
     *
     * @param isSystem True if this is the system_server process.
     * @param isLateInject True if Zygisk APIs are not invoked via hooks
     * @param niceName The process name (e.g., package name or "system").
     * @param appDir The application's data directory.
     * @param binder The Binder token associated with the application service.
     */
    @JvmStatic
    fun forkCommon(
        isSystem: Boolean,
        isLateInject: Boolean,
        niceName: String,
        appDir: String?,
        binder: IBinder,
    ) {
        // Initialize system-specific resolution hooks if in system_server
        if (isSystem) {
            ParasiticManagerSystemHooker.start()
            // Exempt the manager host from GrapheneOS DCL restriction; no-op on other systems.
            GrapheneDclHooker.start()
        }

        // Initialize runtime bridge components
        val appService = IFrameworkService.Stub.asInterface(binder)
        Startup.initRuntime(isSystem, niceName, appDir, appService)

        // Configure logging levels from the service client
        runCatching { Log.muted = FrameServiceClient.isLogMuted }
            .onFailure { t -> Utils.logE("Failed to configure logs from service", t) }

        // Check if this process is the designated Frame Manager.
        if (niceName == BuildConfig.ManagerPackageName) {
            ParasiticManagerHooker.isParasitic = Process.myUid() == BuildConfig.HostPackageUid
            val type = if (ParasiticManagerHooker.isParasitic) "parasitic" else "user-installed"
            if (ParasiticManagerHooker.start()) {
                Utils.logI("Manager ($type) loaded into host, skipping standard bootstrap.")
                return
            }
        }

        // Standard module loading for third-party apps
        Utils.logV("Loading runtime modules for $niceName (UID: ${Process.myUid()})")
        Startup.bootstrapRuntime(isSystem && isLateInject)
    }
}
