package org.matrix.vector.daemon.data

import android.util.Log
import org.matrix.vector.ipc.LoadedModule

private const val TAG = "VectorModuleMaps"

object ModuleMapsController {
  const val STATE_UNAVAILABLE = -1
  const val STATE_DISABLED = 0
  const val STATE_ENABLED = 1

  private const val PRCTL_SYNC = 1
  private const val PRCTL_STATUS = 2
  private const val STATUS_MAGIC = 0x564d0000
  private const val STATUS_MASK = 0xffff0000.toInt()
  private const val STATUS_ENABLED = 0x00008000
  private const val MAX_RULES = 256
  private const val MAX_POLICY_BYTES = 131072
  private const val MAX_PATH_BYTES = 511

  @Volatile private var lastSyncError = 0

  @Synchronized private external fun control(command: Int, policy: String?): Int

  fun status(): Int {
    val result = control(PRCTL_STATUS, null)
    if (result < 0 || result and STATUS_MASK != STATUS_MAGIC) return STATE_UNAVAILABLE
    return if (result and STATUS_ENABLED != 0) STATE_ENABLED else STATE_DISABLED
  }

  fun sync(scopes: Map<ProcessScope, List<LoadedModule>>): Boolean {
    val payload = policyPayload(scopes) ?: return false
    val result = control(PRCTL_SYNC, payload)
    if (result == 0) {
      lastSyncError = 0
      return true
    }
    if (result != lastSyncError) {
      Log.w(TAG, "Kernel maps policy sync failed: $result")
      lastSyncError = result
    }
    return false
  }

  private fun policyPayload(scopes: Map<ProcessScope, List<LoadedModule>>): String? {
    if (!PreferenceStore.isModuleMapsHidden()) return "VM1 0\n"

    val rules =
        scopes.entries
            .flatMap { (scope, modules) ->
              modules.map { module ->
                Triple(scope.uid, scope.processName.takeLast(15), module.apkPath)
              }
            }
            .distinct()
    if (rules.size > MAX_RULES) {
      Log.w(TAG, "Too many module maps rules: ${rules.size}")
      return null
    }

    val payload = StringBuilder("VM1 1\n")
    rules.forEach { (uid, processName, path) ->
      if (
          path.isNullOrEmpty() ||
              path.toByteArray().size > MAX_PATH_BYTES ||
              path.any { it == '\t' || it == '\n' || it == '\r' }
      ) {
        Log.w(TAG, "Invalid module APK path in maps policy")
        return null
      }
      payload.append(uid).append('\t').append(processName).append('\t').append(path).append('\n')
    }
    if (payload.toString().toByteArray().size > MAX_POLICY_BYTES) {
      Log.w(TAG, "Module maps policy is too large")
      return null
    }
    return payload.toString()
  }
}
