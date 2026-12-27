package dev.quietlock

import android.app.*
import android.app.usage.*
import android.content.*
import android.os.*
import android.provider.Settings
import android.view.WindowManager
import android.widget.*
import androidx.compose.runtime.*

class LockService : Service() {
 companion object {
  var connected by mutableStateOf(false)
   private set
  var instance: LockService? = null
   private set
  val policy = LockPolicy()
  var visibleTarget: String? = null
  @Suppress("DEPRECATION")
  fun usageAllowed(c: Context) = c.getSystemService(AppOpsManager::class.java)
   .checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, android.os.Process.myUid(), c.packageName) == AppOpsManager.MODE_ALLOWED
  fun allowed(c: Context) = usageAllowed(c) && Settings.canDrawOverlays(c)
 }

 private val handler = Handler(Looper.getMainLooper())
 private val vault by lazy { Vault(this) }
 private val windows by lazy { getSystemService(WindowManager::class.java) }
 private var shield: TextView? = null
 private var shieldTarget: String? = null
 private val overview by lazy {
  val home=Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
  OverviewTracker(packageManager.queryIntentActivities(home,0).map { it.activityInfo.packageName }.toSet())
 }
 private var cursor = System.currentTimeMillis() - 2000
 private val timeline by lazy { UsageTimeline(overview,policy) }
 private var fastUntil=0L
 private var launchPending=false
 private fun expedite() {
  fastUntil=SystemClock.elapsedRealtime()+1800
  handler.removeCallbacks(poll)
  handler.postAtFrontOfQueue(poll)
 }
 private val navigation = object : BroadcastReceiver() {
  override fun onReceive(context: Context, intent: Intent) {
   if(intent.getStringExtra("reason") !in setOf("recentapps","homekey")) return
   // Observe the actual launcher transition before expiring the grant.
   expedite()
  }
 }
 private val screen = object : BroadcastReceiver() {
  override fun onReceive(context: Context, intent: Intent) {
   if(intent.action==Intent.ACTION_SCREEN_OFF) {
    handler.removeCallbacks(poll)
    policy.clear()
    val pkg=overview.top?.first
    // A normal application overlay stays below Android’s own keyguard.
    if(pkg!=null && pkg in vault.locked && allowed(this@LockService)) {
     try { cover(pkg,false) } catch (_: SecurityException) { hideShield() }
    }
   } else expedite()
  }
 }

 override fun onBind(intent: Intent?) = null
 override fun onStartCommand(intent:Intent?,flags:Int,startId:Int):Int {
  if (!vault.configured || !vault.prefs.getBoolean("monitor",false) || !allowed(this)) {
   stopSelf()
   return START_NOT_STICKY
  }
  return START_STICKY
 }
 override fun onCreate() {
  super.onCreate()
  val channel = "protection"
  getSystemService(NotificationManager::class.java).createNotificationChannel(
   NotificationChannel(channel,"App protection",NotificationManager.IMPORTANCE_LOW))
  val open = PendingIntent.getActivity(this,0,Intent(this,MainActivity::class.java),PendingIntent.FLAG_IMMUTABLE)
  startForeground(1,Notification.Builder(this,channel).setSmallIcon(R.drawable.shield)
   .setContentTitle("QuietLock is monitoring selected apps").setContentIntent(open).setOngoing(true).build())
  registerReceiver(screen,IntentFilter(Intent.ACTION_SCREEN_OFF).apply {
   addAction(Intent.ACTION_SCREEN_ON)
   addAction(Intent.ACTION_USER_PRESENT)
  })
  val navFilter=IntentFilter(Intent.ACTION_CLOSE_SYSTEM_DIALOGS)
  if(Build.VERSION.SDK_INT>=33) registerReceiver(navigation,navFilter,RECEIVER_NOT_EXPORTED)
  else registerReceiver(navigation,navFilter)
  instance=this
  policy.clear()
  handler.post(poll)
 }

 private val poll = object : Runnable {
  override fun run() {
   if (!allowed(this@LockService) || !vault.prefs.getBoolean("monitor",false)) {
    stopSelf()
    return
   }
   connected=true
   if (!getSystemService(PowerManager::class.java).isInteractive) return
   if (getSystemService(KeyguardManager::class.java).isDeviceLocked) {
    handler.postDelayed(this,if(SystemClock.elapsedRealtime()<fastUntil) 20L else 120L)
    return
   }
   try {
    checkForeground()
   } catch (_: SecurityException) {
    stopSelf()
    return
   }
   val fast=SystemClock.elapsedRealtime()<fastUntil
   handler.postDelayed(this,when {
    fast -> 16L
    overview.inOverview -> 32L
    overview.top?.first in vault.locked -> 65L
    else -> 120L
   })
  }
 }

 @Suppress("DEPRECATION")
 private fun checkForeground() {
  val now=System.currentTimeMillis()
  if(cursor>now) { timeline.resetClock(); cursor=now-2000 }
  val events=getSystemService(UsageStatsManager::class.java).queryEvents(cursor,now) ?: return
  cursor=now-2000

  val event=UsageEvents.Event()
  val delay=vault.prefs.getLong("delay",0)
  while(events.hasNextEvent()) {
   events.getNextEvent(event)
   val pkg=event.packageName ?: continue
   if(pkg==packageName && event.className==UnlockActivity::class.java.name) continue
   if(event.eventType!=UsageEvents.Event.MOVE_TO_BACKGROUND && event.eventType!=UsageEvents.Event.MOVE_TO_FOREGROUND && event.eventType!=UsageEvents.Event.ACTIVITY_STOPPED) continue
   val time=SystemClock.elapsedRealtime()-(now-event.timeStamp).coerceAtLeast(0)
   val wasOverview=overview.inOverview
   timeline.accept(event.timeStamp,pkg,event.className,event.eventType,
    event.eventType==UsageEvents.Event.MOVE_TO_FOREGROUND,time,delay)
   if(!wasOverview && overview.inOverview) fastUntil=SystemClock.elapsedRealtime()+3000
  }
  val pkg=overview.top?.first ?: return hideShield()
  if(pkg==packageName || visibleTarget!=null || !vault.configured || pkg !in vault.locked ||
     !policy.enter(pkg,SystemClock.elapsedRealtime(),delay)) {
   hideShield()
   return
  }
  cover(pkg,true)
 }

 private fun cover(pkg:String, launch:Boolean) {
  fun showPin(prepareBehindKeyguard:Boolean=false) {
   if(!prepareBehindKeyguard && (!getSystemService(PowerManager::class.java).isInteractive || getSystemService(KeyguardManager::class.java).isDeviceLocked)) return
   if(shieldTarget!=pkg || visibleTarget!=null) return
   try {
    startActivity(Intent(this,UnlockActivity::class.java).putExtra("package",pkg)
     .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_NO_ANIMATION))
   } catch (_: SecurityException) {
    shield?.text="Tap to enter your QuietLock PIN"
   }
  }
  if(shieldTarget==pkg) {
   if(launch && launchPending) {
    launchPending=false
    showPin()
    shield?.let { view -> view.postDelayed({if(shield===view) view.text="Tap to enter your QuietLock PIN"},1200) }
   }
   return
  }
  hideShield()
  // Cover the app during launch. Some devices require a tap to start an activity.
  val panel=TextView(this).apply {
   gravity=android.view.Gravity.CENTER
   setBackgroundColor(0xff10141d.toInt())
   setTextColor(android.graphics.Color.WHITE)
   textSize=20f
   setOnClickListener { showPin() }
  }
  val params=WindowManager.LayoutParams(-1,-1,WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
   WindowManager.LayoutParams.FLAG_SECURE,android.graphics.PixelFormat.OPAQUE)
  try {
   windows.addView(panel,params)
   shield=panel
   shieldTarget=pkg
   launchPending=!launch
   if(!launch) {
    // Normal activity only. Never wake the display or draw above the device lock.
    if(!getSystemService(PowerManager::class.java).isInteractive) showPin(prepareBehindKeyguard=true)
    return
   }
   showPin()
   panel.postDelayed({ if(shield===panel) panel.text="Tap to enter your QuietLock PIN" },1200)
  } catch (_: WindowManager.BadTokenException) { stopSelf() }
 }

 fun hideShield() {
  shield?.let { windows.removeViewImmediate(it) }
  shield=null
  shieldTarget=null
  launchPending=false
 }
 override fun onDestroy() {
  handler.removeCallbacks(poll)
  unregisterReceiver(navigation)
  unregisterReceiver(screen)
  hideShield()
  instance=null
  connected=false
  policy.clear()
  super.onDestroy()
 }
}








