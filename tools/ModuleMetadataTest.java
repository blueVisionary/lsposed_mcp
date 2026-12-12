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

    private static void modernEntries(ZipOutputStream archive, String metadata, int api,
                                      String entryClass, String library, String scope) throws Exception {
        entry(archive, metadata + "/java_init.list", (entryClass + "\n").getBytes(StandardCharsets.UTF_8));
        entry(archive, metadata + "/native_init.list", (library + "\n").getBytes(StandardCharsets.UTF_8));
        entry(archive, metadata + "/module.prop", ("targetApiVersion=" + api
                + "\nminApiVersion=" + api + "\nstaticScope=true\n").getBytes(StandardCharsets.UTF_8));
        entry(archive, metadata + "/scope.list", (scope + "\n").getBytes(StandardCharsets.UTF_8));
    }

    private static File fixture(File directory, byte[] dex, String name, String metadata,
                                int api) throws Exception {
        File file = new File(directory, name + ".apk");
        try (ZipOutputStream archive = new ZipOutputStream(new FileOutputStream(file))) {
            entry(archive, "classes.dex", dex);
            modernEntries(archive, metadata, api, "example.thirdparty.Entry", "libexample.so", "example.target");
        }
        return file;
    }

    private static File legacyFixture(File directory, byte[] dex) throws Exception {
        File file = new File(directory, "legacy.apk");
        try (ZipOutputStream archive = new ZipOutputStream(new FileOutputStream(file))) {
            entry(archive, "classes.dex", dex);
            entry(archive, "assets/xposed_init", "example.thirdparty.Entry\n".getBytes(StandardCharsets.UTF_8));
        }
        return file;
    }

    private static ApplicationInfo applicationInfo(File file, boolean legacy) {
        ApplicationInfo info = new ApplicationInfo();
        info.packageName = "example.thirdparty.module";
        info.sourceDir = file.getPath();
        info.metaData = new Bundle();
        if (legacy) info.metaData.putInt("xposedminversion", 93);
        return info;
    }

    private static void verifyModern(File file, int api) throws Exception {
        verifyModern(file, api, "example.thirdparty.Entry", "libexample.so", "example.target");
    }

    private static void verifyModern(File file, int api, String entryClass,
                                     String library, String scope) throws Exception {
        System.out.println("Checking " + file.getName());
        ModuleLoad loaded = FileSystem.INSTANCE.loadModule(file.getPath(), false);
        require(loaded instanceof ModuleLoad.Loaded, "module not loaded: " + file);
        ModuleCode code = ((ModuleLoad.Loaded) loaded).getApk();
        require(code.moduleClassNames.equals(java.util.List.of(entryClass)), "entry mismatch");
        require(code.targetApiVersion == api, "API mismatch");
        require(code.moduleLibraryNames.equals(java.util.List.of(library)), "native entry mismatch");
        require(code.preLoadedDexes.size() == 1, "DEX was not loaded");
        require(FileSystem.INSTANCE.readStaticScope(file.getPath()).equals(Set.of(scope)), "daemon scope mismatch");
        if (inspectManager) {
            ModuleManifest manifest = ModuleDetection.INSTANCE.inspect(applicationInfo(file, false), packageManager);
            require(manifest.isModule(), "manager did not recognize LSPosed module");
            require(manifest.getTargetApiVersion() == api, "manager API mismatch");
            require(manifest.getStaticScope() && manifest.getScope().equals(java.util.List.of(scope)), "manager scope mismatch");
        }
        for (android.os.SharedMemory memory : code.preLoadedDexes) memory.close();
    }

    private static void verifyUnsupported100(File file) {
        ModuleLoad loaded = FileSystem.INSTANCE.loadModule(file.getPath(), false);
        require(loaded instanceof ModuleLoad.UnsupportedApi, "API 100 must remain explicitly unsupported");
    }

    private static void verifyLegacyRejected(File file) {
        ModuleLoad loaded = FileSystem.INSTANCE.loadModule(file.getPath(), false);
        require(loaded instanceof ModuleLoad.Unusable, "legacy Xposed module must be rejected");
        if (inspectManager) {
            ModuleManifest manifest = ModuleDetection.INSTANCE.inspect(applicationInfo(file, true), packageManager);
            require(!manifest.isModule(), "manager must not recognize legacy Xposed module");
        }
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
        verifyModern(fixture(directory, dex, "modern101", "META-INF/xposed", 101), 101);
        verifyModern(fixture(directory, dex, "modern102", "META-INF/xposed", 102), 102);
        verifyModern(fixture(directory, dex, "runtime102", "META-INF/runtime", 102), 102);

        File both = new File(directory, "both.apk");
        try (ZipOutputStream archive = new ZipOutputStream(new FileOutputStream(both))) {
            entry(archive, "classes.dex", dex);
            modernEntries(archive, "META-INF/runtime", 101,
                    "example.thirdparty.Entry", "libexample.so", "example.target");
            modernEntries(archive, "META-INF/xposed", 102,
                    "example.other.Entry", "libother.so", "example.standard");
        }
        verifyModern(both, 102, "example.other.Entry", "libother.so", "example.standard");

        verifyLegacyRejected(legacyFixture(directory, dex));
        verifyUnsupported100(fixture(directory, dex, "unsupported100", "META-INF/xposed", 100));
        System.out.println("PASS: LSPosed API 101/102, runtime metadata, static scopes, standard precedence, legacy rejection, API 100 refusal; manager=" + inspectManager);
    }
}
