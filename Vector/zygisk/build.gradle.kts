import java.security.MessageDigest
import org.apache.commons.codec.binary.Hex
import org.apache.tools.ant.filters.ReplaceTokens

plugins {
    alias(libs.plugins.agp.app)
    alias(libs.plugins.ktfmt)
}

ktfmt { kotlinLangStyle() }

@Suppress("UNCHECKED_CAST")
val versionCodeProvider = rootProject.extra["versionCodeProvider"] as Provider<String>
@Suppress("UNCHECKED_CAST")
val versionNameProvider = rootProject.extra["versionNameProvider"] as Provider<String>
@Suppress("UNCHECKED_CAST")
val versionHashProvider = rootProject.extra["versionHashProvider"] as Provider<String>
val injectedPackageName = rootProject.extra["injectedPackageName"] as String
val injectedPackageUid = rootProject.extra["injectedPackageUid"] as Int
val defaultManagerPackageName = rootProject.extra["defaultManagerPackageName"] as String

android {
    namespace = "org.matrix.vector"

    defaultConfig {
        multiDexEnabled = false
        buildConfigField("int", "HostPackageUid", "${injectedPackageUid}")
        buildConfigField("String", "InjectedPackageName", """"${injectedPackageName}"""")
        buildConfigField("String", "ManagerPackageName", """"${defaultManagerPackageName}"""")

        val flags =
            listOf(
                "-DINJECTED_PACKAGE_NAME='\"${injectedPackageName}\"'",
                "-DINJECTED_PACKAGE_UID=${injectedPackageUid}",
                "-DMANAGER_PACKAGE_NAME='\"${defaultManagerPackageName}\"'",
            )

        externalNativeBuild {
            cmake {
                cFlags.addAll(flags)
                cppFlags.addAll(flags)
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            proguardFiles("proguard-rules.pro")
        }
    }

    externalNativeBuild { cmake { path("src/main/cpp/CMakeLists.txt") } }
}

abstract class Injected @Inject constructor(val moduleDir: String) {
    @get:Inject abstract val factory: ObjectFactory
}

dependencies {
    implementation(projects.hiddenapi.bridge)
    implementation(projects.xposed)
    implementation(projects.services.managerService)
    implementation(projects.services.daemonService)
    compileOnly(libs.androidx.annotation)
    compileOnly(projects.hiddenapi.stubs)
}

val androidNdkHome =
    providers
        .environmentVariable("ANDROID_NDK_HOME")
        .orElse(
            providers.environmentVariable("ANDROID_HOME").map {
                "$it/ndk/${rootProject.extra["androidCompileNdkVersion"]}"
            }
        )
        .orElse(
            providers.environmentVariable("ANDROID_SDK_ROOT").map {
                "$it/ndk/${rootProject.extra["androidCompileNdkVersion"]}"
            }
        )

val buildModuleMapsKpm =
    tasks.register<Exec>("buildModuleMapsKpm") {
        group = "Vector Module Packaging"
        workingDir = rootProject.file("kpm")
        environment("ANDROID_NDK_HOME", androidNdkHome.get())
        commandLine("make", "all")
        inputs.files("vector_maps.c", "control.c", "control_protocol.h", "kpm_abi.h", "Makefile")
        outputs.files("build/vector-maps.kpm", "build/vector-kpmctl")
    }

val zipAll = tasks.register("zipAll") { group = "Vector" }

androidComponents {
    onVariants(selector().all()) { variant ->
        val variantCapped = variant.name.replaceFirstChar { it.uppercase() }
        val variantLowered = variant.name.lowercase()

        // --- Define output locations and file names ---
        // Stage all files in a temporary directory inside 'build' before zipping
        val tempModuleDir = project.layout.buildDirectory.dir("module/${variant.name}")
        val zipFileName =
            "Vector-v${versionNameProvider.get()}-${versionCodeProvider.get()}-$variantCapped.zip"

        // Using Sync ensures that stale files from previous runs are removed.
        val prepareModuleFilesTask =
            tasks.register<Sync>("prepareModuleFiles$variantCapped") {
                group = "Vector Module Packaging"
                dependsOn(
                    "assemble$variantCapped",
                    ":manager:package$variantCapped",
                    ":daemon:package$variantCapped",
                    ":dex2oat:externalNativeBuild$variantCapped",
                    buildModuleMapsKpm,
                )
                into(tempModuleDir)
                from("${rootProject.projectDir}/README.md")
                from("$projectDir/module") { exclude("module.prop", "action.sh", "daemon") }
                from("$projectDir/module") {
                    include("module.prop")
                    expand(
                        "versionName" to "v${versionNameProvider.get()}",
                        "versionCode" to versionCodeProvider.get(),
                        "versionHash" to versionHashProvider.get(),
                    )
                }
                from("$projectDir/module") {
                    include("action.sh")
                    val tokens =
                        mapOf(
                            "MANAGER_PACKAGE_NAME" to defaultManagerPackageName,
                            "INJECTED_PACKAGE_NAME" to injectedPackageName,
                        )
                    filter<ReplaceTokens>("tokens" to tokens)
                }
                from("$projectDir/module") {
                    include("daemon")
                    val tokens =
                        mapOf("DEBUG" to if (variantLowered == "debug") "true" else "false")
                    filter<ReplaceTokens>("tokens" to tokens)
                }
                from(project(":manager").tasks.getByName("package$variantCapped").outputs) {
                    include("*.apk")
                    rename(".*\\.apk", "manager.apk")
                }
                from(project(":daemon").tasks.getByName("package$variantCapped").outputs) {
                    include("*.apk")
                    rename(".*\\.apk", "daemon.apk")
                }
                into("lib") {
                    val libDir = variantLowered + "/strip${variantCapped}DebugSymbols"
                    from(
                        layout.buildDirectory.dir(
                            "intermediates/stripped_native_libs/$libDir/out/lib"
                        )
                    ) {
                        include("**/libzygisk.so")
                    }
                }
                into("bin") {
                    from(
                        project(":dex2oat")
                            .layout
                            .buildDirectory
                            .dir("intermediates/cmake/$variantLowered/obj")
                    ) {
                        include("**/dex2oat")
                        include("**/liboat_hook.so")
                    }
                }
                val dexOutPath =
                    if (variantLowered == "release")
                        layout.buildDirectory.dir(
                            "intermediates/dex/$variantLowered/minify${variantCapped}WithR8"
                        )
                    else
                        layout.buildDirectory.dir(
                            "intermediates/dex/$variantLowered/mergeDex$variantCapped"
                        )
                into("framework") {
                    from(dexOutPath)
                    rename("classes.dex", "vector.dex")
                }
                into("kpm") { from(rootProject.file("kpm/build/vector-maps.kpm")) }
                into("bin/arm64-v8a") { from(rootProject.file("kpm/build/vector-kpmctl")) }
                val injected = objects.newInstance<Injected>(tempModuleDir.get().asFile.path)
                doLast {
                    injected.factory.fileTree().from(injected.moduleDir).visit {
                        if (isDirectory) return@visit
                        val md = MessageDigest.getInstance("SHA-256")
                        file.forEachBlock(4096) { bytes, size -> md.update(bytes, 0, size) }
                        File(file.path + ".sha256").writeText(Hex.encodeHexString(md.digest()))
                    }
                }
            }

        val zipTask =
            tasks.register<Zip>("zip${variantCapped}") {
                group = "Vector Module Packaging"
                dependsOn(prepareModuleFilesTask)
                archiveFileName = zipFileName
                destinationDirectory = file("$projectDir/release")
                from(tempModuleDir)
            }

        zipAll.configure { dependsOn(zipTask) }

        // A helper function to create installation tasks for different root providers.
        fun createInstallTasks(rootProvider: String, installCli: String) {
            val pushTask =
                tasks.register<Exec>("push${rootProvider}Module${variantCapped}") {
                    group = "Zygisk Module Installation"
                    description =
                        "Pushes the ${variant.name} build to the device for $rootProvider."
                    dependsOn(zipTask)
                    commandLine(
                        "adb",
                        "push",
                        zipTask.get().archiveFile.get().asFile,
                        "/data/local/tmp",
                    )
                }

            val installTask =
                tasks.register<Exec>("install${rootProvider}${variantCapped}") {
                    group = "Zygisk Module Installation"
                    description = "Installs the ${variant.name} build via $rootProvider."
                    dependsOn(pushTask)
                    commandLine(
                        "adb",
                        "shell",
                        "su",
                        "-c",
                        "$installCli /data/local/tmp/$zipFileName",
                    )
                }
            tasks.register<Exec>("install${rootProvider}AndReboot${variantCapped}") {
                group = "Zygisk Module Installation"
                description = "Installs the ${variant.name} build via $rootProvider and reboots."
                dependsOn(installTask)
                commandLine("adb", "reboot")
            }
        }

        createInstallTasks("Magisk", "magisk --install-module")
        createInstallTasks("Ksu", "ksud module install")
        createInstallTasks("Apatch", "/data/adb/apd module install")
    }
}

evaluationDependsOn(":manager")

evaluationDependsOn(":daemon")

/**
 * Fails the build when a type whose super class is generated at runtime leaks into a class that
 * does not deal with resources.
 *
 * Some framework types extend super classes that no DEX contains: they are built on the device, so
 * that they can inherit from whichever platform classes it actually provides. A type whose super
 * class does not yet exist cannot be resolved, and the runtime records the failure instead of
 * retrying it, so the damage outlives the window that caused it. The fragility is therefore
 * transitive — every class naming such a type acquires it, and is unusable in the same window and
 * unusable afterwards.
 *
 * The reach is not visible in the source. A whole-program optimiser lowers each lambda to a class
 * of its own and afterwards merges classes of the same shape, so a lambda written in a fragile
 * class can come to share its class with lambdas from anywhere in the program; the reference then
 * sits inside a class that arbitrary code instantiates. Keep rules do not help, because they govern
 * the classes one writes, not the ones an optimiser invents.
 *
 * So the invariant is checked where it is actually decided — in the optimised DEX. Every class that
 * mentions a guarded type must be one of the classes that legitimately implements it. Names are
 * recovered through the mapping file, since by this point the interesting classes are called `k`
 * and `n0`. Adding to [resourceOwners] is a deliberate act: it means a class has been given a
 * reference that only resolves once the device has generated the super class.
 */
