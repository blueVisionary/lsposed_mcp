package io.github.vector.mapsverify;

import android.app.Activity;
import android.os.Bundle;
import android.util.Log;
import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;
import java.lang.reflect.Method;

public final class MapsVerifyEntry extends XposedModule {
    private static final String TAG = "VectorMapsVerify";
    private String processName;

    @Override
    public void onModuleLoaded(ModuleLoadedParam parameter) {
        processName = parameter.getProcessName();
        Log.i(TAG, "module_loaded process=" + processName);
    }

    @Override
    public void onPackageReady(PackageReadyParam parameter) {
        if (!parameter.getPackageName().equals(processName.split(":", 2)[0])) return;
        try {
            Method onCreate = Activity.class.getDeclaredMethod("onCreate", Bundle.class);
            hook(onCreate)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object target = chain.getThisObject();
                        Log.i(TAG, "activity_create class=" + target.getClass().getName());
                        return chain.proceed();
                    });
            Log.i(TAG, "activity_hook_installed process=" + processName);
        } catch (Throwable error) {
            Log.e(TAG, "activity_hook_failed", error);
        }
    }
}
