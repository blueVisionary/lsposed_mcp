package org.matrix.frame;

import org.matrix.frame.impl.core.FrameStartup;
import org.matrix.frame.ipc.IFrameworkService;
import org.matrix.frame.util.Utils;

public final class Startup {
    private static boolean startsSystemServer;

    private Startup() { }

    public static void bootstrapRuntime(boolean systemServerStarted) {
        try {
            FrameStartup.bootstrap(startsSystemServer, systemServerStarted);
        } catch (Throwable error) {
            Utils.logE("Error during framework initialization", error);
        }
    }

    public static void trackLoadedApk(Object loadedApk) {
        FrameStartup.trackLoadedApk(loadedApk);
    }

    public static void initRuntime(
            boolean isSystem, String processName, String appDir, IFrameworkService service) {
        startsSystemServer = isSystem;
        FrameStartup.init(isSystem, processName, appDir, service);
    }
}
