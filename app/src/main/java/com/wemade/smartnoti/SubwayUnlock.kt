package com.wemade.smartnoti

import android.app.KeyguardManager
import android.content.Context
import android.os.SystemClock
import kotlinx.coroutines.delay

// 이보다 늦게 풀면 이미 열차를 타고 한참 갔을 때라 켜지 않는다. 광교중앙과 판교 사이가 20분쯤이다
internal const val UNLOCK_WAIT_MILLIS = 15 * 60_000L

// 잠겨 있던 동안 부른 것이 풀리면서 스스로 켜질 수 있다. 겹쳐 부르지 않게 잠깐 본다
private const val UNLOCK_SETTLE_MILLIS = 2_000L

// 잠금이 풀렸는지 다시 물어보는 간격. 폰이 잠들면 이 기다림도 함께 멈춰 전지를 쓰지 않는다
private const val UNLOCK_POLL_MILLIS = 1_000L

private const val NAVER_GUIDE_CHANNEL = "301_PUBTRANS_ALARM"

/** 잠금이 풀린 뒤 다시 켜야 하는가. 이미 안내 중이면 다시 부르지 않고, 너무 늦었으면 그만둔다 */
internal fun shouldRetryAfterUnlock(guiding: Boolean, waitedMillis: Long): Boolean =
    !guiding && waitedMillis <= UNLOCK_WAIT_MILLIS

/** 잠금이 풀리기를 더 기다릴 것인가. 한도를 넘기면 잠긴 채로도 그만 기다려야 이 실행이 끝난다 */
internal fun shouldAwaitUnlock(locked: Boolean, waitedMillis: Long): Boolean =
    locked && waitedMillis <= UNLOCK_WAIT_MILLIS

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
        awaitUnlock(keyguard, since)
        Notify.clearUnlockToGuide(context)
    }
    delay(UNLOCK_SETTLE_MILLIS)
    // 폰이 잠든 동안에도 흐르는 시계로 잰다
    val waited = SystemClock.elapsedRealtime() - since
    val guiding = isNaverGuiding()
    TraceLog.add("지하철", "${if (keyguard.isKeyguardLocked) "잠긴 채 기다림을 끝냄" else "잠금 풀림"} · " +
        "${waited / 1000}초 기다림 · ${if (guiding) "이미 안내 중" else "안내 꺼져 있음"}")
    if (guiding) return SubwayStart(null, confirmed = true)
    if (!shouldRetryAfterUnlock(guiding, waited)) return SubwayStart("도착한 뒤 오래 잠겨 있어 안내를 켜지 않았습니다")
    // 잠긴 동안 부른 시작이 물음으로 남아 있으면 그것에 답한다. 다시 부르면 같은 물음이 겹쳐 뜬다
    answerStaleRoute()?.let { return it }
    val second = startSubwayGuide(context, action)
    return if (second.problem == null && !second.confirmed && isNaverGuiding()) second.copy(confirmed = true) else second
}

internal fun isNaverGuiding(): Boolean = MacroService.instance?.isShowing(NAVER_MAP, NAVER_GUIDE_CHANNEL) == true

/**
 * 잠금이 풀리거나 기다릴 만큼 기다릴 때까지 본다.
 *
 * 전에는 잠금 풀림 신호를 들었다. 그 신호는 시스템이 아니라 시스템 UI 앱이 보내서 밖에 닫아 둔 수신기에는
 * 닿지 않았고, 이 실행이 끝없이 걸려 다음 날 같은 매크로까지 돌지 못했다. 그래서 신호를 기다리지 않고 직접 묻는다.
 */
private suspend fun awaitUnlock(keyguard: KeyguardManager, since: Long) {
    while (shouldAwaitUnlock(keyguard.isKeyguardLocked, SystemClock.elapsedRealtime() - since)) {
        delay(UNLOCK_POLL_MILLIS)
    }
}
