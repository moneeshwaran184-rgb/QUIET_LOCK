package dev.quietlock

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.UserManager
import android.util.Log

class MonitoringReceiver : BroadcastReceiver() {
 override fun onReceive(context: Context, intent: Intent) {
  if (intent.action == Intent.ACTION_BOOT_COMPLETED || intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) {
   resumeMonitoring(context)
  }
 }
}

// Both the saved app list and PIN verifier live in credential-encrypted storage.
fun resumeMonitoring(context: Context) {
 if (LockService.connected || !context.getSystemService(UserManager::class.java).isUserUnlocked) return
 val vault = Vault(context)
 if (!vault.configured || !vault.prefs.getBoolean("monitor",false) || !LockService.allowed(context)) return
 try {
  context.startForegroundService(Intent(context,LockService::class.java))
 } catch (e: IllegalStateException) {
  Log.w("QuietLock","Android blocked background start. Will retry when QuietLock opens.",e)
 } catch (e: SecurityException) {
  Log.w("QuietLock","Missing permission for app monitoring.",e)
 }
}
