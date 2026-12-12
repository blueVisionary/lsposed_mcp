# LSPosed API implementation of the Vector framework

This module implements the [libxposed](https://github.com/JingMatrix/libxposed-api) API for the Vector framework. It serves as the primary bridge between the native ART hooking engine (`lsplant`) and modern LSPosed module developers, providing a type-safe interceptor chain architecture.

## Architectural Overview

The `xposed` module handles modern module loading and lifecycle events directly. It does not include or dispatch to the traditional `de.robv.android.xposed` API.

## Core Components

### 1. The Hooking Engine

* **`VectorHookBuilder`**: Implements the `HookBuilder` API. It validates the target `Executable`, bundles the module's `Hooker`, `priority`, and `ExceptionMode` into a `VectorHookRecord`, and registers it natively via JNI.
* **`VectorNativeHooker`**: The JNI trampoline target. When a hooked method is executed, the C++ layer invokes `callback(Array<Any?>)` on this class. It takes a type-safe snapshot of the active LSPosed hooks, constructs the root `VectorChain`, and initiates execution.
* **`VectorChain`**: Implements the recursive `proceed()` state machine and `ExceptionMode` recovery behavior.
* **`VectorMethodHook`**, **`VectorMethodReplacement`**, **`VectorBridge`**, and **`VectorHelpers`**: Vector-owned reflection and before/after hooking capabilities used by framework components. They are implemented over the modern hook engine and do not form a legacy module compatibility layer.

### 2. The Invocation System

The `Invoker` system allows modules to execute methods while bypassing standard JVM access checks, with granular control over hook execution.

* **`Type.Origin`**: Dispatches directly to JNI, bypassing all active hooks.
* **`Type.Chain`**: Constructs a localized `VectorChain` containing only hooks with a priority less than or equal to the requested `maxPriority`, allowing modules to execute partial hook chains.
* **`VectorCtorInvoker`**: Handles constructor invocation. It separates memory allocation from initialization to support safe `newInstanceSpecial` logic.

### 3. Module Loading and Lifecycle

`VectorModuleManager` loads enabled LSPosed modules after `ActivityThread` attaches and also handles late system-server injection. `VectorLifecycleManager` dispatches package and system-server events directly to modern module entries. Hot reload, hook ownership, exception modes, remote preferences, and scope handling remain modern framework capabilities.

### 4. In-Memory ClassLoading & Isolation

Modules are executed from memory using an isolated ClassLoader.
* The module APK is loaded into `SharedMemory` (ashmem). Once the Android Runtime (ART) ingests the DEX buffers, the ashmem is unmapped.
* The `VectorModuleClassLoader` is attached to the framework's classloader branch.
* `VectorURLStreamHandler` handles `jar:` requests by reading assets and resources from the module path without using Android's global `JarFile` cache.
