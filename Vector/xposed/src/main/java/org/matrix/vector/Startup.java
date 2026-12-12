package org.matrix.vector;

import org.matrix.vector.impl.core.VectorStartup;
import org.matrix.vector.ipc.IFrameworkService;
import org.matrix.vector.util.Utils;

public final class Startup {
    private static boolean startsSystemServer;

    private Startup() { }

    public static void bootstrapRuntime(boolean systemServerStarted) {
        try {
            VectorStartup.bootstrap(startsSystemServer, systemServerStarted);
        } catch (Throwable error) {
            Utils.logE("Error during framework initialization", error);
        }
    }

    public static void trackLoadedApk(Object loadedApk) {
        VectorStartup.trackLoadedApk(loadedApk);
    }

    public static void initRuntime(
            boolean isSystem, String processName, String appDir, IFrameworkService service) {
        startsSystemServer = isSystem;
        VectorStartup.init(isSystem, processName, appDir, service);
    }
}
