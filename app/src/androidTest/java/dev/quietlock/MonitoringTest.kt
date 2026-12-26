package dev.quietlock

import android.app.UiAutomation
import android.os.ParcelFileDescriptor
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Test
import org.junit.Assert.*

class MonitoringTest {
 @Test fun openingSelectedBrowserRequestsAuthentication() {
  org.junit.Assume.assumeTrue("Use a dedicated emulator",android.os.Build.HARDWARE in setOf("ranchu","goldfish"))
  val instrumentation=InstrumentationRegistry.getInstrumentation()
  val ui=instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
  fun shell(command:String):String = ParcelFileDescriptor.AutoCloseInputStream(ui.executeShellCommand(command)).bufferedReader().use{it.readText().trim()}
  val modes=listOf("GET_USAGE_STATS","SYSTEM_ALERT_WINDOW").associateWith { op ->
   shell("appops get dev.quietlock $op").substringAfter("$op: ","default").takeWhile { it.isLetter() }.ifBlank { "default" }
  }
  val vault=Vault(instrumentation.targetContext)
  vault.prefs.edit().clear().commit();vault.setPin("527193");vault.locked=setOf("com.android.chrome")
  try {
   modes.keys.forEach { shell("appops set dev.quietlock $it allow") }
   vault.prefs.edit().putBoolean("monitor",true).commit()
   shell("am start -n dev.quietlock/.MainActivity")
   val deadline=System.currentTimeMillis()+15000
   while(!LockService.connected && System.currentTimeMillis()<deadline) Thread.sleep(100)
   assertTrue("Monitoring service did not connect",LockService.connected)
   shell("am start -a android.intent.action.MAIN -c android.intent.category.HOME")
   shell("am start -n com.android.chrome/com.google.android.apps.chrome.Main")
   fun resumed():String = shell("dumpsys activity activities").lineSequence().filter{it.contains("ResumedActivity")}.joinToString("\n")
   fun awaitLock() {
    val end=System.currentTimeMillis()+10000
    while(!resumed().contains("dev.quietlock/.UnlockActivity") && System.currentTimeMillis()<end) {
     ui.rootInActiveWindow?.findAccessibilityNodeInfosByText("Unlock")?.firstOrNull { it.isClickable }?.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK)
     Thread.sleep(100)
    }
    assertTrue("Authentication must remain the resumed screen: "+resumed(),resumed().contains("dev.quietlock/.UnlockActivity"))
   }
   awaitLock()
   assertFalse("Fingerprint must be opt-in",vault.prefs.getBoolean("bio",false))
   shell("input keyevent 223")
   Thread.sleep(700)
   shell("input keyevent 224")
   shell("wm dismiss-keyguard")
   awaitLock()
   assertTrue("Screen cycle must not grant access",LockService.policy.enter("com.android.chrome",android.os.SystemClock.elapsedRealtime(),0))
   shell("input keyevent 3")
   val homeDeadline=System.currentTimeMillis()+10000
   while(resumed().contains("dev.quietlock/.UnlockActivity") && System.currentTimeMillis()<homeDeadline) Thread.sleep(100)
   assertFalse("Home must exit the lock screen",resumed().contains("dev.quietlock/.UnlockActivity"))
   assertFalse("Home must not expose the locked browser",resumed().contains("com.android.chrome/"))
   shell("am start -n com.android.chrome/com.google.android.apps.chrome.Main")
   awaitLock()
   shell("input keyevent 4")
   Thread.sleep(500)
   assertFalse("Back must leave the lock screen",resumed().contains("dev.quietlock/.UnlockActivity"))
   shell("am start -n com.android.chrome/com.google.android.apps.chrome.Main")
   awaitLock()
   fun findDigit(node: android.view.accessibility.AccessibilityNodeInfo?,digit:Char):android.view.accessibility.AccessibilityNodeInfo?{
    if(node==null)return null
    if(node.contentDescription?.toString()=="Digit $digit")return node
    for(i in 0 until node.childCount)findDigit(node.getChild(i),digit)?.let{return it}
    return null
   }
   for(digit in "527193"){
    val end=System.currentTimeMillis()+10000
    var key=findDigit(ui.rootInActiveWindow,digit)
    while(key==null && System.currentTimeMillis()<end){Thread.sleep(50);key=findDigit(ui.rootInActiveWindow,digit)}
    assertNotNull("Custom keypad must be available",key)
    val bounds=android.graphics.Rect();key!!.getBoundsInScreen(bounds)
    shell("input tap ${bounds.centerX()} ${bounds.centerY()}")
    Thread.sleep(60)
   }
   val unlockDeadline=System.currentTimeMillis()+10000
   while(resumed().contains("dev.quietlock/.UnlockActivity") && System.currentTimeMillis()<unlockDeadline)Thread.sleep(100)
   assertTrue("Correct PIN must return to the protected browser",resumed().contains("com.android.chrome/"))
   instrumentation.runOnMainSync {
    assertFalse("Internal screens and transient windows must preserve unlock",LockService.policy.enter("com.android.chrome",android.os.SystemClock.elapsedRealtime(),0))
   }
   shell("input keyevent 223");Thread.sleep(700);shell("input keyevent 224");shell("wm dismiss-keyguard")
   awaitLock()
   val activities=shell("dumpsys activity activities")
   assertTrue("Unlock screen was not launched",activities.contains("dev.quietlock/.UnlockActivity"))
  } finally {
   shell("am start -a android.intent.action.MAIN -c android.intent.category.HOME")
   instrumentation.targetContext.stopService(android.content.Intent(instrumentation.targetContext,LockService::class.java))
   modes.forEach { (op,mode) -> shell("appops set dev.quietlock $op $mode") }
   vault.prefs.edit().clear().commit()
  }
 }
}


