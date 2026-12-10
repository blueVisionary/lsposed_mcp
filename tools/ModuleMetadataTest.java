import android.content.pm.ApplicationInfo;
import android.os.Bundle;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import org.matrix.vector.daemon.data.FileSystem;
import org.matrix.vector.daemon.data.ModuleLoad;
import org.matrix.vector.ipc.ModuleCode;
import org.matrix.vector.ui.module.ModuleDetection;
import org.matrix.vector.ui.module.ModuleManifest;

public final class ModuleMetadataTest {
    private static boolean inspectManager;
    private static android.content.pm.PackageManager packageManager;
    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static void entry(ZipOutputStream archive, String name, byte[] bytes) throws Exception {
        archive.putNextEntry(new ZipEntry(name));
        archive.write(bytes);
        archive.closeEntry();
    }

    private static File fixture(File directory, byte[] dex, String name, String metadata,
                                int api, boolean legacy, boolean both) throws Exception {
        File file = new File(directory, name + ".apk");
        try (ZipOutputStream archive = new ZipOutputStream(new FileOutputStream(file))) {
            entry(archive, "classes.dex", dex);
            if (legacy) entry(archive, "assets/xposed_init", "example.thirdparty.Entry\n".getBytes(StandardCharsets.UTF_8));
            else {
                entry(archive, metadata + "/java_init.list", "example.thirdparty.Entry\n".getBytes(StandardCharsets.UTF_8));
                entry(archive, metadata + "/native_init.list", "libexample.so\n".getBytes(StandardCharsets.UTF_8));
                entry(archive, metadata + "/module.prop", ("targetApiVersion=" + api
                        + "\nminApiVersion=" + api + "\nstaticScope=true\n").getBytes(StandardCharsets.UTF_8));
                entry(archive, metadata + "/scope.list", "example.target\n".getBytes(StandardCharsets.UTF_8));
                if (both) {
                    entry(archive, "META-INF/xposed/java_init.list", "example.other.Entry\n".getBytes(StandardCharsets.UTF_8));
                    entry(archive, "META-INF/xposed/module.prop", "targetApiVersion=100\n".getBytes(StandardCharsets.UTF_8));
                }
            }
        }
        return file;
    }

    private static void verify(File file, int api, boolean legacy) throws Exception {
        System.out.println("Checking " + file.getName());
        ModuleLoad loaded = FileSystem.INSTANCE.loadModule(file.getPath(), false);
        System.out.println("Daemon result: " + loaded.getClass().getSimpleName());
        if (api == 100) {
            require(loaded instanceof ModuleLoad.UnsupportedApi, "API 100 must remain explicitly unsupported");
            return;
        }
        require(loaded instanceof ModuleLoad.Loaded, "module not loaded: " + file);
        ModuleCode code = ((ModuleLoad.Loaded) loaded).getApk();
        require(code.moduleClassNames.equals(java.util.List.of("example.thirdparty.Entry")), "entry mismatch");
        require(code.legacy == legacy && code.targetApiVersion == api, "API/legacy mismatch");
        require(code.preLoadedDexes.size() == 1, "DEX was not loaded");
        ApplicationInfo info = new ApplicationInfo();
        info.packageName = "example.thirdparty.module";
        info.sourceDir = file.getPath();
        info.metaData = new Bundle();
        if (legacy) info.metaData.putInt("xposedminversion", 93);
        if (inspectManager) {
            ModuleManifest manifest = ModuleDetection.INSTANCE.inspect(info, packageManager);
            require(manifest.isModule() && manifest.isLegacy() == legacy, "manager did not recognize module");
            if (!legacy) {
                require(manifest.getTargetApiVersion() == api, "manager API mismatch");
                require(manifest.getStaticScope() && manifest.getScope().equals(java.util.List.of("example.target")), "manager scope mismatch");
            }
        }
        if (!legacy) {
            require(code.moduleLibraryNames.equals(java.util.List.of("libexample.so")), "native entry mismatch");
            require(FileSystem.INSTANCE.readStaticScope(file.getPath()).equals(Set.of("example.target")), "daemon scope mismatch");
        }
        for (android.os.SharedMemory memory : code.preLoadedDexes) memory.close();
    }

    public static void main(String[] arguments) throws Exception {
        inspectManager = arguments.length > 2 && "manager".equals(arguments[2]);
        if (inspectManager) {
            android.os.Looper.prepareMainLooper();
            Class<?> activityThreadClass = Class.forName("android.app.ActivityThread");
            Object activityThread = activityThreadClass.getMethod("systemMain").invoke(null);
            android.content.Context context = (android.content.Context)
                    activityThreadClass.getMethod("getSystemContext").invoke(activityThread);
            packageManager = context.getPackageManager();
        }
        File directory = new File(arguments[0]);
        byte[] dex;
        try (ZipFile source = new ZipFile(arguments[1])) {
            dex = source.getInputStream(source.getEntry("classes.dex")).readAllBytes();
        }
        verify(fixture(directory, dex, "modern101", "META-INF/xposed", 101, false, false), 101, false);
        verify(fixture(directory, dex, "modern102", "META-INF/xposed", 102, false, false), 102, false);
        verify(fixture(directory, dex, "runtime102", "META-INF/runtime", 102, false, false), 102, false);
        verify(fixture(directory, dex, "both", "META-INF/runtime", 102, false, true), 102, false);
        verify(fixture(directory, dex, "legacy", "", 0, true, false), 0, true);
        verify(fixture(directory, dex, "unsupported100", "META-INF/xposed", 100, false, false), 100, false);
        System.out.println("PASS: real daemon metadata reader: third-party legacy, API 101/102, runtime compatibility, static scopes, precedence, API 100 refusal; manager=" + inspectManager);
    }
}
