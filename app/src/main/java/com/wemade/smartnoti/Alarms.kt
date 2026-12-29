package com.wemade.smartnoti

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * 시스템이 깨워 주기를 부탁하는 자리.
 *
 * 이 앱은 상주 서비스를 두지 않고 알림 리스너에 얹혀 있다. 편한 대신 프로세스가 정리되면
 * 메모리에 있던 것이 모두 사라진다. 오래 걸리는 일은 그래서 알람에 맡긴다.
 */
object Alarms {

    const val ACTION_RESUME = "com.wemade.smartnoti.RESUME_WAIT"
    const val ACTION_WATCH = "com.wemade.smartnoti.WATCH_BLUETOOTH"
    const val EXTRA_MACRO_ID = "macroId"
    const val EXTRA_DUE = "due"

    /** 이 길이를 넘는 대기는 알람에 넘긴다. 5분·30분처럼 앱이 살아 있으리라 믿기 어려운 길이다 */
    const val HANDOFF_SECONDS = 120

    /** 블루투스 상태를 다시 보는 간격. 도즈 모드에서 알람이 9분보다 촘촘히 오지 않으므로 그에 맞춘다 */
    const val WATCH_MINUTES = 10L

    /** 대기가 끝날 때 깨워 달라고 걸어 둔다 */
    fun scheduleResume(context: Context, macroId: Long, dueAt: Long) {
        set(context, dueAt, resumePending(context, macroId))
    }

    /**
     * 걸어 둔 대기를 거둔다. 스위치를 끄거나 매크로를 지울 때 부른다.
     *
     * 이게 없으면 꺼 둔 매크로가 30분 뒤에 브로드캐스트를 쏜다. 스위치는 이 앱에서
     * 「이 자동화를 지금 막는다」를 뜻하는 유일한 손잡이라, 그 손잡이가 거짓말을 하면 안 된다.
     */
    fun cancelResume(context: Context, macroId: Long) {
        val manager = context.getSystemService(AlarmManager::class.java) ?: return
        runCatching { manager.cancel(resumePending(context, macroId)) }
    }

    /** 예약을 적어 둔 것과 걸어 둔 알람을 함께 거둔다 */
    fun dropWait(context: Context, macroId: Long) {
        PendingWaits.take(context, macroId)
        cancelResume(context, macroId)
    }

    /**
     * 매크로마다 서로 다른 PendingIntent가 되게 한다.
     *
     * 요청 코드로 macroId를 넣으면 Long을 Int로 자르면서 아래 32비트만 남는다.
     * 두 매크로가 같은 값으로 잘리면 FLAG_UPDATE_CURRENT가 먼저 걸린 알람을 조용히
     * 덮어써서, 한쪽의 30분 대기가 아무 말 없이 사라진다. 그래서 data에 id를 적어
     * 인텐트 자체를 다르게 만든다 — PendingIntent 동일성은 extras가 아니라 data를 본다.
     */
    private fun resumePending(context: Context, macroId: Long): PendingIntent {
        val intent = Intent(context, AlarmReceiver::class.java)
            .setAction(ACTION_RESUME)
            .setData(android.net.Uri.parse("smartnoti://resume/$macroId"))
            .putExtra(EXTRA_MACRO_ID, macroId)
        return pending(context, macroId.toInt(), intent)
    }

    /**
     * 다음 확인을 걸어 둔다. 한 번 쓰고 사라지는 알람이라 확인할 때마다 다시 건다.
     *
     * 그사이에 도착 감시를 켜거나 끌 시각이 있으면 거기에 맞춰 먼저 깨운다. 늦게 켜면 도착을 놓치고
     * 늦게 끄면 GPS가 헛돈다.
     */
    fun scheduleWatch(context: Context) {
        val intent = Intent(context, AlarmReceiver::class.java).setAction(ACTION_WATCH)
        val arrivals = MacroStore.macros.value.filter { it.enabled }
            .flatMap { it.allTriggers() }.filterIsInstance<Trigger.Arrival>()
        val change = nextArrivalChange(arrivals, java.time.LocalDateTime.now(), WATCH_MINUTES)
            ?.atZone(java.time.ZoneId.systemDefault())?.toInstant()?.toEpochMilli()
        val usual = System.currentTimeMillis() + WATCH_MINUTES * 60_000L
        val at = minOf(usual, change ?: usual)
        val pi = pending(context, WATCH_CODE, intent.putExtra(EXTRA_DUE, at))
        if (at == usual || !setExact(context, at, pi)) set(context, at, pi)
    }

    /** 배터리 최적화에서 뺀 앱은 따로 허락받지 않아도 정확한 알람을 쓸 수 있다. 안 되면 false */
    private fun setExact(context: Context, at: Long, pi: PendingIntent): Boolean {
        val manager = context.getSystemService(AlarmManager::class.java) ?: return false
        if (android.os.Build.VERSION.SDK_INT >= 31 && !manager.canScheduleExactAlarms()) return false
        return runCatching { manager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi) }.isSuccess
    }

    /**
     * 정확한 알람(setExact)은 안드로이드 12부터 따로 허락을 받아야 한다.
     * 몇 분 늦어도 상관없는 일이라 허락이 필요 없는 쪽을 쓴다.
     */
    private fun set(context: Context, at: Long, pi: PendingIntent) {
        val manager = context.getSystemService(AlarmManager::class.java) ?: return
        runCatching { manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi) }
    }

    private fun pending(context: Context, code: Int, intent: Intent): PendingIntent =
        PendingIntent.getBroadcast(
            context, code, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    private const val WATCH_CODE = -1
}

/** 알람이 도착하는 곳. 엔진이 살아 있으면 넘기고, 없으면 적어 둔 채로 다음 시작을 기다린다 */
class AlarmReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        RunLog.attach(context)
        when (intent.action) {
            Alarms.ACTION_RESUME -> resume(context, intent)
            Alarms.ACTION_WATCH -> watch(context, intent.getLongExtra(Alarms.EXTRA_DUE, 0L))
        }
    }

    // 1. 대기가 끝났다 — 남은 단계를 엔진에 넘긴다
    private fun resume(context: Context, intent: Intent) {
        val id = intent.getLongExtra(Alarms.EXTRA_MACRO_ID, -1L)
        if (id < 0) return
        MacroStore.load(context)
        val service = MacroService.instance
        if (service == null) {
            // 엔진이 아직 안 붙었다. 적어 둔 것은 그대로 두고, 엔진이 뜨면서 챙긴다
            RunLog.add("대기가 끝났지만 엔진이 아직 꺼져 있음 · 켜지면 이어서 합니다")
            return
        }
        val at = PendingWaits.take(context, id) ?: return
        val macro = MacroStore.find(id) ?: return
        // 기다리는 사이에 꺼 두었을 수 있다. 그때는 이어가지 않는다
        if (!macro.enabled) {
            RunLog.add("꺼 두어서 이어가지 않음 · ${macro.name}")
            return
        }
        service.resume(macro, at)
    }

    // 2. 블루투스 상태를 다시 본다 — 연결/해제 알림을 놓쳤을 때를 위한 그물이다
    private fun watch(context: Context, due: Long) {
        val late = if (due > 0) "${(System.currentTimeMillis() - due) / 1000}초 늦게 옴" else "예정 시각 모름"
        TraceLog.add("알람", late + if (MacroService.instance == null) " · 엔진이 꺼져 있음" else "")
        if (MacroService.instance == null) MacroStore.load(context)
        MacroService.instance?.recheckBluetooth()
        MacroService.instance?.refreshArrival()
        MacroService.instance?.prepareSubway()
        MacroService.instance?.watchSubway()
        MacroService.instance?.catchUpDayButton()
        MacroService.instance?.checkUpdates()
        Alarms.scheduleWatch(context)
    }
}
