package dev.quietlock

import android.content.Intent
import android.app.KeyguardManager
import android.os.PowerManager
import androidx.lifecycle.Lifecycle
import android.os.Bundle
import android.provider.Settings
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.activity.OnBackPressedCallback
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.lifecycleScope
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*

import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import kotlinx.coroutines.*

fun FragmentActivity.canAcceptAuthentication(): Boolean =
 lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
 getSystemService(PowerManager::class.java).isInteractive &&
 !getSystemService(KeyguardManager::class.java).isDeviceLocked

fun FragmentActivity.biometric(done: () -> Unit, error: (String) -> Unit = {}) {
 if (BiometricManager.from(this).canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG) != BiometricManager.BIOMETRIC_SUCCESS) { error("No supported fingerprint or strong biometric is enrolled."); return }
 BiometricPrompt(this,androidx.core.content.ContextCompat.getMainExecutor(this),object: BiometricPrompt.AuthenticationCallback() {
  override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) { done() }
  override fun onAuthenticationError(code: Int, message: CharSequence) { error(message.toString()) }
 }).authenticate(BiometricPrompt.PromptInfo.Builder().setTitle("Unlock QuietLock").setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG).setNegativeButtonText("Use PIN").build())
}


data class AppEntry(val pkg: String,val name: String,val icon: android.graphics.Bitmap)

class MainActivity: FragmentActivity() {
 private var resetUntil by mutableLongStateOf(0L)
 private var authGeneration = 0
 private var authenticated by mutableStateOf(false)
 private val active get() = LockService.connected
 private lateinit var vault: Vault
 override fun onResume() { super.onResume(); resumeMonitoring(this) }
 override fun onPause() { authGeneration++; resetUntil=0L; authenticated=false; super.onPause() }
 override fun onCreate(savedInstanceState: Bundle?) {
  super.onCreate(savedInstanceState); vault=Vault(this)
  lifecycleScope.launch(Dispatchers.IO){runCatching{vault.prepareVerification()}}
  window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
  setContent {
   var mode by remember { mutableStateOf(vault.prefs.getString("theme","System")!!) }
   QuietTheme(mode) { Surface(Modifier.fillMaxSize()) {
    val scope=rememberCoroutineScope()
    var configured by remember { mutableStateOf(vault.configured) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var enrolled by remember { mutableStateOf(vault.enrolled) }
    var recovering by remember { mutableStateOf(false) }
    var removal by remember { mutableStateOf<EmailVerification?>(null) }
    var removalDeadline by remember { mutableLongStateOf(0L) }
    val registration=remember { EmailVerification(null,EmailTransport::post) }
    val resetAllowed=resetUntil>0L
    val ticket=removal
    if(ticket!=null) {
     LaunchedEffect(ticket) {
      delay((removalDeadline-android.os.SystemClock.elapsedRealtime()).coerceAtLeast(0))
      removal=null
      message="Uninstall verification expired. Please start again."
     }
     EmailScreen(ticket,false,{removal=null;message=""}) { email ->
      removal=null
      if(canAcceptAuthentication() && android.os.SystemClock.elapsedRealtime()<removalDeadline &&
         email==runCatching { vault.recoveryEmail() }.getOrNull()) {
       val uninstall=Intent(Intent.ACTION_DELETE,android.net.Uri.parse("package:$packageName"))
       runCatching { startActivity(uninstall) }.onFailure { message="Android could not open uninstall confirmation." }
      }
     }
    } else if(recovering && !resetAllowed) {
     val session=remember { runCatching { EmailVerification(vault.recoveryEmail(),EmailTransport::post) }.getOrNull() }
     EmailScreen(session,true,{recovering=false;message=""}) { address ->
      if(canAcceptAuthentication() && address==runCatching { vault.recoveryEmail() }.getOrNull()){
       resetUntil=android.os.SystemClock.elapsedRealtime()+120000L
       recovering=false
       message=""
      }
     }
    } else if(!enrolled && (!configured || authenticated)) {
     // Upgrading users must prove the current PIN before binding an address.
     EmailScreen(registration,false,if(configured) ({authenticated=false}) else null) { address ->
      if(canAcceptAuthentication() && (!configured || authenticated)) {
       runCatching { vault.registerEmail(address) }.onSuccess {
        enrolled=true
        message=""
       }.onFailure { message="Could not save the recovery address. Please verify again." }
      }
     }
     if(message.isNotBlank()) Text(message,Modifier.safeDrawingPadding().padding(16.dp))
    } else if(!configured || !authenticated || resetAllowed) {
     if(resetAllowed) {
      androidx.activity.compose.BackHandler { if(!busy) resetUntil=0L }
      LaunchedEffect(resetUntil) {
       delay((resetUntil-android.os.SystemClock.elapsedRealtime()).coerceAtLeast(0))
       resetUntil=0L
      }
     }
     PinScreen {
      if(resetAllowed) TextButton(onClick={resetUntil=0L},enabled=!busy){Text("Cancel")}
      else if(configured && enrolled) TextButton(onClick={recovering=true;message=""},enabled=!busy){Text("Forgot PIN?")}
      else if(configured) Text("Enter your current PIN to set up email recovery.",Modifier.padding(16.dp))
      key(configured,resetAllowed) {
       val setup=!configured || resetAllowed
       PinPanel(when {resetAllowed->"Choose a new PIN";configured->"Welcome back";else->"Create your PIN"},setup,{ pin ->
        val generation=authGeneration
        if(resetAllowed && android.os.SystemClock.elapsedRealtime()>=resetUntil) {
         resetUntil=0L
         message="Verification expired. Request a new code."
        } else {
         busy=true
         scope.launch {
          val result=withContext(Dispatchers.IO) {
           runCatching {
            if(setup){check(enrolled);vault.setPin(pin);true} else vault.verify(pin)
           }
          }
          busy=false
          if(result.getOrDefault(false) && setup){configured=true;resetUntil=0L;LockService.policy.clear()}
          if(result.getOrDefault(false) && generation==authGeneration && canAcceptAuthentication()) {
           authenticated=true
           message=""
          } else message=if(vault.remainingSeconds()>0) "Try again in ${vault.remainingSeconds()} seconds" else "PIN could not be verified. Try again."
         }
        }
       },busy,message,if(!setup && enrolled && vault.prefs.getBoolean("bio",false)) {{
        val generation=authGeneration
        biometric({if(generation==authGeneration && canAcceptAuthentication())authenticated=true},{message=it})
       }} else null,autoSubmitLength=if(setup)0 else vault.pinLength,largeLayout=true)
      }
     }
    } else {
     var tab by rememberSaveable { mutableIntStateOf(0) }
     var selected by remember { mutableStateOf(vault.locked) }
     var query by remember { mutableStateOf("") }
     var lockedFirst by rememberSaveable { mutableStateOf(false) }
     var apps by remember { mutableStateOf<List<AppEntry>>(emptyList()) }
     var loading by remember { mutableStateOf(true) }
     var disclosure by remember { mutableStateOf(false) }
     var changePin by remember { mutableStateOf(false) }
     var removing by remember { mutableStateOf(false) }
     var requestedLength by remember { mutableIntStateOf(vault.pinLength.coerceIn(4,6)) }
     var savedLength by remember { mutableIntStateOf(vault.pinLength) }
     var changeAuthorized by remember { mutableStateOf(false) }
     LaunchedEffect(Unit) {
      apps=withContext(Dispatchers.IO) {
       val excluded=mutableSetOf(packageName,"com.android.settings","com.android.systemui")
       val home=Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
       packageManager.queryIntentActivities(home,0).forEach{excluded.add(it.activityInfo.packageName)}
       val telecom=getSystemService(android.telecom.TelecomManager::class.java)
       telecom.defaultDialerPackage?.let{excluded.add(it)}
       packageManager.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER),0)
        .distinctBy{it.activityInfo.packageName}.filter{it.activityInfo.packageName !in excluded}.mapNotNull {
         runCatching { AppEntry(it.activityInfo.packageName,it.loadLabel(packageManager).toString(),it.loadIcon(packageManager).toBitmap(48,48)) }.getOrNull()
        }.sortedBy{it.name.lowercase()}
      };loading=false
     }
     if(removing) {
      androidx.activity.compose.BackHandler { if(!busy) removing=false }
      PinScreen {
       TextButton(onClick={removing=false;message=""},enabled=!busy){Text("Cancel")}
       Text("Next, verify your registered email.",style=MaterialTheme.typography.bodyMedium)
       PinPanel("PIN to uninstall",largeLayout=true,autoSubmitLength=vault.pinLength,
        busy=busy,message=message,onSubmit={ pin ->
         val generation=authGeneration
         busy=true
         scope.launch {
          val email=withContext(Dispatchers.IO) {
           runCatching { if(vault.verify(pin)) vault.recoveryEmail() else null }.getOrNull()
          }
          busy=false
          if(email!=null && generation==authGeneration && canAcceptAuthentication() && authenticated){
           removalDeadline=android.os.SystemClock.elapsedRealtime()+10*60_000L
           removal=EmailVerification(email,EmailTransport::post,removal=true)
           authenticated=false
           message=""
          } else message=if(vault.remainingSeconds()>0) "Try again in ${vault.remainingSeconds()} seconds" else "Could not verify your PIN and registered address."
         }
        })
      }
     } else if(changePin) {
      androidx.activity.compose.BackHandler { if(!busy) changePin=false }
      Surface(Modifier.fillMaxSize()) {
       PinScreen {
        TextButton(onClick={changePin=false},enabled=!busy){Text("Cancel")}
        key(changeAuthorized) {
         PinPanel(
          if(changeAuthorized) "New $requestedLength-digit PIN" else "Verify current PIN",
          setup=changeAuthorized, largeLayout=true, selectedLength=requestedLength,
          autoSubmitLength=if(changeAuthorized)0 else vault.pinLength,
          busy=busy,message=message,onSubmit={pin->
           val saving=changeAuthorized
           busy=true
           scope.launch {
            val result=withContext(Dispatchers.IO){
             runCatching{if(saving){vault.setPin(pin);true}else vault.verify(pin)}
            }
            busy=false
            if(result.getOrDefault(false)){
             if(saving){savedLength=vault.pinLength;changePin=false;LockService.policy.clear()}
             else changeAuthorized=true
             message=""
            }else message="Could not verify. Retry after ${vault.remainingSeconds()} seconds."
           }
          })
        }
       }
      }
     } else Dashboard(tab,{tab=it}) {
      androidx.activity.compose.BackHandler(enabled=tab==1){tab=0}
      if(tab==0) {
       AppDirectory(apps,selected,loading,active,{disclosure=true},query,{query=it},lockedFirst,{lockedFirst=it}) {
        selected=it
        vault.locked=it
        LockService.policy.clear()
       }
      } else {
       var bio by remember{mutableStateOf(vault.prefs.getBoolean("bio",false))}
       var delay by remember{mutableLongStateOf(vault.prefs.getLong("delay",0))}
       val address=remember { runCatching { EmailVerification(vault.recoveryEmail(),EmailTransport::post).masked }.getOrDefault("Unavailable") }
       SettingsPage(savedLength,bio,delay,active,mode,address,
        changePin={n-> requestedLength=n;changeAuthorized=false;message="";changePin=true },
        biometric={bio=it;vault.prefs.edit().putBoolean("bio",it).apply()},
        relock={delay=it;vault.prefs.edit().putLong("delay",it).apply();LockService.policy.clear()},
        monitor={enabled->
         if(enabled) disclosure=true else {
          vault.prefs.edit().putBoolean("monitor",false).apply()
          rememberBootChoice(this@MainActivity,false)
          stopService(Intent(this@MainActivity,LockService::class.java))
         }
        },
        theme={mode=it;vault.prefs.edit().putString("theme",it).apply()},
        usage={startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))},
        uninstall={message="";removing=true})
      }
     }
     if(disclosure) AlertDialog(onDismissRequest={disclosure=false},title={Text("Allow app monitoring")},text={Text("QuietLock checks recent app activity locally and displays a lock over selected apps. Grant Usage Access first, then return here and choose Set up protection again to allow Display over other apps. Monitoring can briefly lag or stop if Android restricts it.")},confirmButton={TextButton(onClick={
      disclosure=false
      vault.prefs.edit().putBoolean("monitor",true).apply()
      rememberBootChoice(this@MainActivity,true)
      when {
       !LockService.usageAllowed(this@MainActivity) -> startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
       !Settings.canDrawOverlays(this@MainActivity) -> startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,android.net.Uri.parse("package:$packageName")))
       else -> startForegroundService(Intent(this@MainActivity,LockService::class.java))
      }
     }){Text("Agree and continue")}},dismissButton={TextButton(onClick={disclosure=false}){Text("Cancel")}})
    }
   } }
  }
 }
}

@Composable
private fun PinScreen(content: @Composable ColumnScope.() -> Unit) {
 BoxWithConstraints(Modifier.fillMaxSize().safeDrawingPadding()) {
  Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).heightIn(min=maxHeight),
   verticalArrangement=Arrangement.Bottom,horizontalAlignment=Alignment.CenterHorizontally,content=content)
 }
}

class UnlockActivity: FragmentActivity() {
 private lateinit var vault: Vault
 private var generation = 0
 private var target by mutableStateOf("")
 override fun onNewIntent(intent: Intent) {super.onNewIntent(intent);generation++;setIntent(intent);target=intent.getStringExtra("package") ?: ""}
 override fun onCreate(savedInstanceState: Bundle?) {
  super.onCreate(savedInstanceState);vault=Vault(this)
  lifecycleScope.launch(Dispatchers.IO){runCatching{vault.prepareVerification()}}
  target=intent.getStringExtra("package") ?: ""
  window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
  onBackPressedDispatcher.addCallback(this,object: OnBackPressedCallback(true){override fun handleOnBackPressed(){leave()}})
  setContent { QuietTheme("Dark") { Surface(Modifier.fillMaxSize()) {
   var busy by remember{mutableStateOf(false)};var message by remember{mutableStateOf("")};val scope=rememberCoroutineScope()
   PinScreen {
    if(vault.enrolled) TextButton(enabled=!busy,onClick={
     startActivity(Intent(this@UnlockActivity,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP))
     finish()
    }){Text("Forgot PIN? Open QuietLock")}
    PinPanel("App locked",onSubmit={pin->busy=true;val requested=target;val attempt=generation;scope.launch{val good=withContext(Dispatchers.IO){runCatching{vault.verify(pin)}.getOrDefault(false)};busy=false;if(good && requested==target && attempt==generation && canAcceptAuthentication())unlock()else message=if(vault.remainingSeconds()>0)"Try again in ${vault.remainingSeconds()} seconds" else "Incorrect PIN"}},busy=busy,message=message,onBiometric=if(vault.prefs.getBoolean("bio",false)){{val requested=target;val attempt=generation;biometric({if(requested==target && attempt==generation && canAcceptAuthentication() && vault.prefs.getBoolean("bio",false))unlock()},{message=it})}}else null,autoSubmitLength=vault.pinLength,largeLayout=true)
   }
  } } }
 }
 override fun onUserLeaveHint(){super.onUserLeaveHint()}
 override fun onResume(){super.onResume();LockService.visibleTarget=target;LockService.instance?.hideShield()}
 override fun onPause(){generation++;if(LockService.visibleTarget==target)LockService.visibleTarget=null;super.onPause()}

 private fun unlock(){if(!canAcceptAuthentication())return;if(target.isNotEmpty())LockService.policy.unlock(target);finish();overridePendingTransition(0,0)}
 private fun leave(){startActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));finish()}
}











