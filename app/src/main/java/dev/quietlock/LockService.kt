package dev.quietlock

import android.app.*
import android.app.usage.*
import android.content.*
import android.os.*
import android.provider.Settings
import android.util.Log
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
 private var cursor: Long? = null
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

 private val userUnlocked get() = getSystemService(UserManager::class.java).isUserUnlocked
 private var monitoring = false
 private val firstUnlock = object : BroadcastReceiver() {
  override fun onReceive(context: Context, intent: Intent) {
   if (intent.action == Intent.ACTION_USER_UNLOCKED) startWhenReady()
  }
 }

 override fun onBind(intent: Intent?) = null
 override fun onStartCommand(intent:Intent?,flags:Int,startId:Int):Int =
  if (startWhenReady()) START_STICKY else START_NOT_STICKY

 override fun onCreate() {
  super.onCreate()
  getSystemService(NotificationManager::class.java).createNotificationChannel(
   NotificationChannel("protection","App protection",NotificationManager.IMPORTANCE_LOW))
  // Register before checking UserManager so a simultaneous unlock cannot be lost.
  registerReceiver(firstUnlock,IntentFilter(Intent.ACTION_USER_UNLOCKED))
  foreground("QuietLock is preparing app protection")
 }

 private fun foreground(title: String) {
  val open = PendingIntent.getActivity(this,0,Intent(this,MainActivity::class.java),PendingIntent.FLAG_IMMUTABLE)
  startForeground(1,Notification.Builder(this,"protection").setSmallIcon(R.drawable.shield)
   .setContentTitle(title).setContentIntent(open).setOnlyAlertOnce(true).setOngoing(true).build())
 }

 private fun startWhenReady(): Boolean {
  if (!monitoringRequested(this)) {
   stopSelf()
   return false
  }
  if (monitoring || !userUnlocked) return true
  // Always recheck the credential-protected selection after an unlock race.
  if (!vault.configured || !vault.prefs.getBoolean("monitor",false) || !allowed(this)) {
   stopSelf()
   return false
  }
  monitoring=true
  foreground("QuietLock is monitoring selected apps")
  Log.i("QuietLock","Monitoring started")
  registerReceiver(screen,IntentFilter(Intent.ACTION_SCREEN_OFF).apply {
   addAction(Intent.ACTION_SCREEN_ON)
   addAction(Intent.ACTION_USER_PRESENT)
  })
  val navFilter=IntentFilter(Intent.ACTION_CLOSE_SYSTEM_DIALOGS)
  if(Build.VERSION.SDK_INT>=33) registerReceiver(navigation,navFilter,RECEIVER_NOT_EXPORTED)
  else registerReceiver(navigation,navFilter)
  instance=this
  policy.clear()
  expedite()
  return true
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
  if((cursor ?: now)>now) { timeline.resetClock(); cursor=null }
  val from=cursor ?: initialUsageStart(now,SystemClock.elapsedRealtime())
  val events=getSystemService(UsageStatsManager::class.java).queryEvents(from,now) ?: return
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
  unregisterReceiver(firstUnlock)
  if (monitoring) {
   unregisterReceiver(navigation)
   unregisterReceiver(screen)
  }
  hideShield()
  instance=null
  connected=false
  policy.clear()
  super.onDestroy()
 }
}








