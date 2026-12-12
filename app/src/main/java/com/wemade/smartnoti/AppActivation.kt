package com.wemade.smartnoti

import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.PowerManager
import android.os.Process
import android.provider.Settings
import android.widget.Toast
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

internal fun List<Macro>.activeAppTargets(): Set<String> = asSequence()
    .filter { it.enabled }
    .flatMap { it.allTriggers() }
    .filterIsInstance<Trigger.AppActive>()
    .map { it.packageName }
    .filter { it.isNotBlank() }
    .toSet()

@Suppress("DEPRECATION")
internal fun Context.hasUsageAccess(): Boolean {
    val mode = getSystemService(AppOpsManager::class.java)?.checkOpNoThrow(
        AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), packageName
    )
    return mode == AppOpsManager.MODE_ALLOWED ||
        (mode == AppOpsManager.MODE_DEFAULT &&
            checkSelfPermission(android.Manifest.permission.PACKAGE_USAGE_STATS) == PackageManager.PERMISSION_GRANTED)
}

internal fun Context.openUsageSettings() {
    val intent = Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)
    runCatching { startActivity(Intent(intent).setData(Uri.parse("package:$packageName"))) }
        .recoverCatching { startActivity(intent) }
        .onFailure { Toast.makeText(this, "설정에서 사용정보 접근을 허용해 주세요.", Toast.LENGTH_LONG).show() }
}

// 앱 안에서 다른 화면을 열어도 새 액티비티가 보고된다. 다른 패키지를 거친 뒤에만 다시 실행한다.
internal class AppTransitions {
    /** 지금 앞에 있는 앱. 아직 모르면 null */
    var previous: String? = null
        private set

    fun entered(pkg: String): Boolean {
        if (pkg.isBlank() || pkg == previous) return false
        previous = pkg
        return true
    }
}

// API 26부터 같은 값인 MOVE_TO_FOREGROUND를 쓴다. 감시 시작 전 기록은 중복 판정에만 쓴다.
@Suppress("DEPRECATION")
internal suspend fun Context.watchAppChanges(onSettle: (String) -> Unit = {}, onEnter: (String) -> Unit) {
    val usage = getSystemService(UsageStatsManager::class.java) ?: return
    val power = getSystemService(PowerManager::class.java) ?: return
    val transitions = AppTransitions()
    var since = System.currentTimeMillis()
    var seed = true
    while (true) {
        delay(if (power.isInteractive) 1000L else 4000L)
        val until = System.currentTimeMillis()
        if (!hasUsageAccess() || until - since !in 1..6000L) {
            since = until
            seed = true
            continue
        }
        val events = try {
            usage.queryEvents(if (seed) since - 60_000L else since, until)
        } catch (_: SecurityException) {
            null
        }
        val event = UsageEvents.Event()
        while (events != null && events.hasNextEvent()) {
            currentCoroutineContext().ensureActive()
            events.getNextEvent(event)
            if (event.eventType != UsageEvents.Event.MOVE_TO_FOREGROUND) continue
            val pkg = event.packageName ?: continue
            if (transitions.entered(pkg) && event.timeStamp >= since) onEnter(pkg)
        }
        // 감시를 막 시작했을 때는 지난 기록으로 지금 앞에 있는 앱만 알아낸다. 그 사이 나간 앱을 풀려면 필요하다
        if (seed && events != null) transitions.previous?.let(onSettle)
        seed = events == null
        since = until
    }
}
