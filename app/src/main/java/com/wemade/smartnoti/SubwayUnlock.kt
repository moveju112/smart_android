package com.wemade.smartnoti

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.SystemClock
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay

// 이보다 늦게 풀면 이미 열차를 타고 한참 갔을 때라 켜지 않는다. 광교중앙과 판교 사이가 20분쯤이다
internal const val UNLOCK_WAIT_MILLIS = 15 * 60_000L

// 잠겨 있던 동안 부른 것이 풀리면서 스스로 켜질 수 있다. 겹쳐 부르지 않게 잠깐 본다
private const val UNLOCK_SETTLE_MILLIS = 2_000L

private const val NAVER_GUIDE_CHANNEL = "301_PUBTRANS_ALARM"

/** 잠금이 풀린 뒤 다시 켜야 하는가. 이미 안내 중이면 다시 부르지 않고, 너무 늦었으면 그만둔다 */
internal fun shouldRetryAfterUnlock(guiding: Boolean, waitedMillis: Long): Boolean =
    !guiding && waitedMillis <= UNLOCK_WAIT_MILLIS

/**
 * 안내를 켠다. 폰이 잠겨 있어 켜지지 않았으면 알리고, 잠금이 풀리는 순간 다시 켠다.
 *
 * 네이버는 자기 화면이 앞에 떠야 안내를 시작한다. 잠긴 폰에서는 그 화면이 뜨자마자 멈춰, 시작을 불러도
 * 아무 일이 없다. 역에 걸어 들어갈 때는 대개 화면이 꺼져 있어 이것이 보통의 경우다.
 */
suspend fun startSubwayGuideWhenAble(context: Context, action: Action.SubwayWidget, name: String): SubwayStart {
    val keyguard = context.getSystemService(KeyguardManager::class.java)
    val wasLocked = keyguard.isKeyguardLocked
    val first = startSubwayGuide(context, action)
    if (first.problem != null || first.confirmed) return first
    if (isNaverGuiding()) return SubwayStart(null, confirmed = true)
    if (!wasLocked && !keyguard.isKeyguardLocked) return first

    val since = SystemClock.elapsedRealtime()
    if (keyguard.isKeyguardLocked) {
        TraceLog.add("지하철", "잠겨 있어 켜지지 않음 · 잠금이 풀리기를 기다림")
        Notify.unlockToGuide(context, name, UNLOCK_WAIT_MILLIS)
        awaitUnlock(context, keyguard)
        Notify.clearUnlockToGuide(context)
    }
    delay(UNLOCK_SETTLE_MILLIS)
    // 폰이 잠든 동안에도 흐르는 시계로 잰다
    val waited = SystemClock.elapsedRealtime() - since
    val guiding = isNaverGuiding()
    TraceLog.add("지하철", "잠금 풀림 · ${waited / 1000}초 기다림 · ${if (guiding) "이미 안내 중" else "안내 꺼져 있음"}")
    if (guiding) return SubwayStart(null, confirmed = true)
    if (!shouldRetryAfterUnlock(guiding, waited)) return SubwayStart("도착한 뒤 오래 잠겨 있어 안내를 켜지 않았습니다")
    val second = startSubwayGuide(context, action)
    return if (second.problem == null && !second.confirmed && isNaverGuiding()) second.copy(confirmed = true) else second
}

private fun isNaverGuiding(): Boolean = MacroService.instance?.isShowing(NAVER_MAP, NAVER_GUIDE_CHANNEL) == true

private suspend fun awaitUnlock(context: Context, keyguard: KeyguardManager) {
    val unlocked = CompletableDeferred<Unit>()
    val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) { unlocked.complete(Unit) }
    }
    ContextCompat.registerReceiver(
        context, receiver, IntentFilter(Intent.ACTION_USER_PRESENT), ContextCompat.RECEIVER_NOT_EXPORTED
    )
    try {
        // 듣기 시작하기 직전에 풀렸으면 신호는 다시 오지 않는다
        if (keyguard.isKeyguardLocked) unlocked.await()
    } finally {
        context.unregisterReceiver(receiver)
    }
}
