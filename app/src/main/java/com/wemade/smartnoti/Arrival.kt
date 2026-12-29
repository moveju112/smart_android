package com.wemade.smartnoti

import android.Manifest
import android.app.AlarmManager
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import kotlinx.serialization.encodeToString
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.temporal.ChronoUnit

internal const val ARRIVAL_FRESH_MILLIS = 120_000L

// 도착은 밖에서 안으로 들어온 순간이라 밖에 있던 기록이 먼저 있어야 한다. 그 기록을 남길 만큼만 먼저 켠다
internal const val ARRIVAL_LEAD_MINUTES = 10L

// 집이나 회사 와이파이가 잠깐 끊겼다 붙는 것을 나선 것으로 보지 않는다
internal const val ARRIVAL_LEAVE_MILLIS = 60_000L

private const val ARRIVAL_EVERY_MILLIS = 60_000L

// 장소 가장자리까지 이만큼 남으면 GPS를 켜고, 이만큼 멀어져야 다시 끈다. 사이를 띄워 경계에서 되풀이하지 않는다
internal const val ARRIVAL_NEAR_METERS = 1_500f
internal const val ARRIVAL_FAR_METERS = 2_500f

// 위치는 1분마다 온다. 이만큼 소식이 없으면 아직 멀다고 볼 근거가 없다
internal const val ARRIVAL_SILENCE_MILLIS = 90_000L

/**
 * GPS까지 켜야 하는가. 배터리를 덜 쓰는 기지국·와이파이 위치([coarse])로 멀다는 것이 분명할 때만 끈다.
 *
 * [gap]은 오차를 뺀, 장소 가장자리까지 적어도 남은 거리다. 오차가 크면 줄어들어 저절로 GPS를 켜는 쪽이 된다.
 */
internal fun wantsGps(gpsOn: Boolean, gap: Float?, silentMillis: Long, coarse: Boolean): Boolean = when {
    !coarse || silentMillis >= ARRIVAL_SILENCE_MILLIS -> true
    gap == null -> gpsOn
    else -> gap <= if (gpsOn) ARRIVAL_FAR_METERS else ARRIVAL_NEAR_METERS
}

internal fun Trigger.Arrival.isScheduled(now: LocalDateTime): Boolean = inSchedule(now, days, fromMinute, toMinute)

internal fun inSchedule(now: LocalDateTime, days: Set<Int>, fromMinute: Int, toMinute: Int): Boolean =
    scheduleDay(now, days, fromMinute, toMinute) != null

/** 지금 들어 있는 시간대가 시작한 날. 자정을 넘긴 새벽은 전날의 것이다. 시간대 밖이면 null */
internal fun scheduleDay(now: LocalDateTime, days: Set<Int>, fromMinute: Int, toMinute: Int): LocalDate? {
    val minute = now.hour * 60 + now.minute
    val overnight = fromMinute > toMinute
    val date = if (overnight && minute <= toMinute) now.toLocalDate().minusDays(1) else now.toLocalDate()
    val inside = if (overnight) minute >= fromMinute || minute <= toMinute else minute in fromMinute..toMinute
    return date.takeIf { inside && it.dayOfWeek.value in days }
}

/** 지금 위치를 봐야 하는가. 시간대 안이거나 곧 시작할 때만 참이다 */
internal fun Trigger.Arrival.isWatched(now: LocalDateTime): Boolean = watchedDay(now) != null

/** 지금 지켜보는 시간대가 시작한 날. 시간대마다 도착을 한 번만 세는 이름표로 쓴다 */
internal fun Trigger.Arrival.watchedDay(now: LocalDateTime): LocalDate? =
    (0L..ARRIVAL_LEAD_MINUTES).firstNotNullOfOrNull { scheduleDay(now.plusMinutes(it), days, fromMinute, toMinute) }

/** 이 와이파이에 붙어 있으면 아직 나서지 않은 것이라 위치를 볼 필요가 없다 */
internal fun Trigger.Arrival.restsOn(wifiName: String?): Boolean =
    wifiName != null && wifiName in restWifi.withoutBlanks()

/** [within]분 안에 감시를 켜거나 끄거나, 미리 들어온 도착을 실행해야 하는 가장 이른 시각. 없으면 null */
internal fun nextArrivalChange(triggers: List<Trigger.Arrival>, now: LocalDateTime, within: Long): LocalDateTime? {
    val start = now.truncatedTo(ChronoUnit.MINUTES)
    return (1L..within).map { start.plusMinutes(it) }.firstOrNull { at ->
        val before = at.minusMinutes(1)
        triggers.any { it.isWatched(at) != it.isWatched(before) || it.isScheduled(at) != it.isScheduled(before) }
    }
}

/** 오차 원이 경계에 걸리거나 오래된 위치이면 이전 출입 상태를 바꾸지 않는다 */
internal fun arrivalInside(distance: Float, accuracy: Float, ageMillis: Long, radius: Int): Boolean? =
    when {
        !distance.isFinite() || !accuracy.isFinite() || distance < 0 || accuracy < 0 ||
            ageMillis !in 0..ARRIVAL_FRESH_MILLIS -> null
        distance + accuracy <= radius -> true
        distance - accuracy > radius -> false
        else -> null
    }

/** 최초 관측은 기준점일 뿐이다. 밖에서 안으로 들어온 경우에만 도착으로 본다 */
internal fun shouldFireArrival(previous: Boolean?, current: Boolean?, scheduled: Boolean): Boolean =
    previous == false && current == true && scheduled

/** 시작 전 미리 보는 동안 밖에서 안으로 들어왔는가. 시작 시각이 되면 도착으로 친다 */
internal fun isEarlyArrival(previous: Boolean?, current: Boolean?, scheduled: Boolean): Boolean =
    previous == false && current == true && !scheduled

/** 미리 들어온 곳에 시작 시각에도 있는가. 위치가 오래됐으면 그사이 떠났을 수 있어 새 위치를 기다린다 */
internal fun shouldFireEarly(early: Boolean, inside: Boolean, scheduled: Boolean, silentMillis: Long): Boolean =
    early && inside && scheduled && silentMillis <= ARRIVAL_FRESH_MILLIS

/** 리스너와 기존 감시 알람을 함께 사용하고 출입 상태는 재시작 뒤에도 보존한다 */
internal class ArrivalMonitor(
    private val context: Context,
    private val wifiName: () -> String?,
    private val onArrival: (Macro) -> Unit
) : LocationListener {
    private val manager = context.getSystemService(LocationManager::class.java)
    private val prefs = context.getSharedPreferences("arrival_state", Context.MODE_PRIVATE)
    private val alarms = context.getSystemService(AlarmManager::class.java)
    private var listening = emptySet<String>()   // 지금 위치를 받고 있는 곳. 비어 있으면 쉬는 중
    private var gpsOn = false
    private var gap: Float? = null               // 가장 가까운 장소의 가장자리까지 적어도 남은 거리
    private var gapAt = 0L                       // 그 거리를 안 때. 아직 모르면 듣기 시작한 때
    private var lastState = ""
    private var lastProblem: String? = null
    private var lastLocationNanos = -1L
    private val handler = Handler(Looper.getMainLooper())
    private var resting = emptySet<String>()   // 와이파이에 붙어 있어 쉬는 도착 조건
    private var leftAt: Long? = null           // 그 와이파이에서 떨어진 때

    // 폰이 잠들면 앱 안의 타이머도 멈춘다. 위치가 끊긴 것은 알람으로 알아챈다
    private val silence = AlarmManager.OnAlarmListener { refresh() }

    /** 설정 변경과 권한 허용 뒤 같은 진입점에서 감시를 다시 연결한다 */
    fun refresh() {
        val targets = MacroStore.macros.value.filter { it.enabled && it.allTriggers().any { t -> t is Trigger.Arrival } }
        val keys = targets.flatMap { macro ->
            macro.allTriggers().filterIsInstance<Trigger.Arrival>().map { key(macro, it) }
        }.toSet()
        prefs.all.keys.filterNot { it.removePrefix(DONE).removePrefix(EARLY) in keys }.forEach { prefs.edit().remove(it).apply() }
        val problem = permissionProblem(context)
        if (targets.isEmpty() || problem != null) {
            stop()
            if (targets.isNotEmpty() && problem != lastProblem) RunLog.add("도착 감시 중단 · $problem")
            lastProblem = problem
            return
        }
        lastProblem = null
        // GPS는 이 앱이 쓰는 배터리의 거의 전부다. 시간대 안에서, 아직 도착하지 않았고, 나선 뒤에만 켠다.
        // 감시 알람과 와이파이 변화가 여기를 다시 불러 켜고 끈다
        val now = LocalDateTime.now()
        val here = wifiName()
        fireEarly(targets, now, here)
        val waiting = targets.flatMap { macro ->
            macro.allTriggers().filterIsInstance<Trigger.Arrival>().filter { isWaiting(macro, it, now) }
                .map { key(macro, it) to it }
        }
        val (atBase, onTheWay) = waiting.partition { (_, trigger) -> trigger.restsOn(here) }
        val state = "기다리는 도착 ${onTheWay.size}개 · 와이파이로 쉬는 것 ${atBase.size}개 · 와이파이 ${here ?: "이름 없음"}"
        if (state != lastState) TraceLog.add("도착", state)
        lastState = state
        // 집이나 회사에 있다는 것은 아직 역에 들어서지 않았다는 뜻이다. 역이 바로 앞이어도 나서면 도착으로 걸린다
        atBase.forEach { (key, _) -> prefs.edit().putBoolean(key, false).remove(EARLY + key).apply() }
        val rests = atBase.map { it.first }.toSet()
        if ((resting - rests).isNotEmpty()) leftAt = SystemClock.elapsedRealtime()
        val newlyResting = (rests - resting).isNotEmpty()
        resting = rests
        if (onTheWay.isEmpty()) {
            if (newlyResting) RunLog.add("도착 감시 쉼 · $here 와이파이에 붙어 있음")
            else if (listening.isNotEmpty()) RunLog.add("도착 감시 쉼 · 이미 도착했거나 시간대가 지남")
            stop()
            return
        }
        try {
            listen()
        } catch (error: SecurityException) {
            stop()
            RunLog.add("도착 감시 중단 · 위치 권한을 확인하세요")
        }
    }

    /** 시작 전에 이미 들어와 있던 도착을 시작 시각에 실행한다 */
    private fun fireEarly(targets: List<Macro>, now: LocalDateTime, here: String?) {
        val silent = if (gap == null) Long.MAX_VALUE else SystemClock.elapsedRealtime() - gapAt
        targets.forEach { macro ->
            var fire = false
            macro.allTriggers().filterIsInstance<Trigger.Arrival>()
                .filter { isWaiting(macro, it, now) && !it.restsOn(here) }.forEach { trigger ->
                    val key = key(macro, trigger)
                    val day = trigger.watchedDay(now).toString()
                    val early = prefs.getString(EARLY + key, null) == day
                    if (shouldFireEarly(early, prefs.getBoolean(key, false), trigger.isScheduled(now), silent)) {
                        // 실행보다 먼저 기록해 프로세스가 끊겨도 같은 도착을 되풀이하지 않는다
                        if (prefs.edit().putString(DONE + key, day).remove(EARLY + key).commit()) fire = true
                        TraceLog.add("도착", "${macro.name} · 시작 전에 들어와 있었음 · 도착으로 봄")
                    }
                }
            if (fire) onArrival(macro)
        }
    }

    /** 멀 때는 기지국·와이파이 위치만 듣고, 가깝거나 얼마나 먼지 모르면 GPS까지 듣는다 */
    private fun listen() {
        val usable = manager.getProviders(true).filter {
            it == LocationManager.GPS_PROVIDER || it == LocationManager.NETWORK_PROVIDER
        }
        if (usable.isEmpty()) {
            stop()
            RunLog.add("도착 감시 중단 · 기기 위치를 켜 주세요")
            return
        }
        val started = listening.isEmpty()
        if (started) {
            gpsOn = false
            gap = null
            gapAt = SystemClock.elapsedRealtime()
        }
        val silent = SystemClock.elapsedRealtime() - gapAt
        val coarse = LocationManager.NETWORK_PROVIDER in usable
        gpsOn = wantsGps(gpsOn, gap, silent, coarse)
        val wanted = usable.filter { it != LocationManager.GPS_PROVIDER || gpsOn }.toSet()
        if (wanted != listening) {
            manager.removeUpdates(this)
            listening = wanted
            // 제자리에 있어도 받는다. 그래야 소식이 끊긴 것과 움직이지 않은 것을 가릴 수 있다
            wanted.forEach { manager.requestLocationUpdates(it, ARRIVAL_EVERY_MILLIS, 0f, this, Looper.getMainLooper()) }
            TraceLog.add("위치", "듣기 ${wanted.joinToString("+")} · " + when {
                !coarse -> "기지국 위치를 쓸 수 없음"
                silent >= ARRIVAL_SILENCE_MILLIS -> "${silent / 1000}초째 거리를 모름"
                gap == null -> "첫 위치를 기다림"
                else -> "장소까지 적어도 ${gap?.toInt()}m"
            })
            if (started) RunLog.add("도착 감시 시작 · 절전 상태에서는 위치 갱신이 늦을 수 있음")
        }
        alarms.cancel(silence)
        if (!gpsOn) alarms.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, gapAt + ARRIVAL_SILENCE_MILLIS, "arrival", silence, null)
    }

    /** 매크로를 끄거나 서비스가 끊기면 위치 구독도 거둔다 */
    fun stop() {
        manager.removeUpdates(this)
        alarms.cancel(silence)
        handler.removeCallbacksAndMessages(null)
        if (listening.isNotEmpty()) TraceLog.add("위치", "듣기 멈춤")
        listening = emptySet()
        gpsOn = false
    }

    /** USB로 꺼내 볼 지금 상태. 장소의 좌표는 적지 않는다 */
    fun status(): String {
        val now = LocalDateTime.now()
        val seen = gap?.let {
            "적어도 ${it.toInt()}m · ${(SystemClock.elapsedRealtime() - gapAt) / 1000}초 전"
        } ?: "없음"
        val lines = mutableListOf("위치 듣기: ${listening.joinToString("+").ifEmpty { "쉼" }}", "마지막 거리: $seen")
        MacroStore.macros.value.forEach { macro ->
            macro.allTriggers().filterIsInstance<Trigger.Arrival>().forEach { trigger ->
                val key = key(macro, trigger)
                val was = if (prefs.contains(key)) insideWord(prefs.getBoolean(key, false)) else "모름"
                lines += "${macro.name}: ${if (macro.enabled) "켜짐" else "꺼짐"} · " +
                    "${if (trigger.isWatched(now)) "볼 시간" else "쉴 시간"} · 마지막 판정 $was · " +
                    "마지막 도착 ${prefs.getString(DONE + key, null) ?: "없음"} · " +
                    "쉬어 갈 와이파이 ${trigger.restWifi.withoutBlanks().size}개"
            }
        }
        return lines.joinToString("\n")
    }

    private fun insideWord(inside: Boolean?) = when (inside) {
        true -> "안"
        false -> "밖"
        null -> "보류"
    }

    /** 지켜볼 시간대이고 그 시간대에 아직 도착하지 않았는가 */
    private fun isWaiting(macro: Macro, trigger: Trigger.Arrival, now: LocalDateTime): Boolean {
        val day = trigger.watchedDay(now) ?: return false
        return prefs.getString(DONE + key(macro, trigger), null) != day.toString()
    }

    /** 새 위치마다 정확도와 시간대를 검사하고 도착을 저장한 뒤 실행한다 */
    @Synchronized
    override fun onLocationChanged(location: Location) {
        if (location.elapsedRealtimeNanos <= lastLocationNanos) return
        lastLocationNanos = location.elapsedRealtimeNanos
        handler.removeCallbacksAndMessages(null)
        judge(location)
    }

    private fun judge(location: Location) {
        val now = LocalDateTime.now()
        val here = wifiName()
        // 막 와이파이에서 떨어졌으면 정말 나선 것인지 잠시 두고 본다. 움직이지 않으면 새 위치가 오지 않아 스스로 다시 본다
        val settling = leftAt?.let { it + ARRIVAL_LEAVE_MILLIS - SystemClock.elapsedRealtime() } ?: 0L
        val gaps = mutableListOf<Float>()
        MacroStore.macros.value.filter { it.enabled }.forEach { macro ->
            var fire = false
            macro.allTriggers().filterIsInstance<Trigger.Arrival>()
                .filter { isWaiting(macro, it, now) && !it.restsOn(here) }.forEach { trigger ->
                val current = inside(location, trigger)
                val distance = distance(location, trigger)
                val age = ageMillis(location)
                if (location.hasAccuracy() && age in 0..ARRIVAL_FRESH_MILLIS) {
                    gaps += distance - location.accuracy - trigger.place.radiusMeters
                }
                TraceLog.add("위치", "${location.provider} · ${macro.name} · ${distance.toInt()}m · " +
                    "오차 ${if (location.hasAccuracy()) "${location.accuracy.toInt()}m" else "모름"} · 반경 ${trigger.place.radiusMeters}m · " +
                    "${age / 1000}초 전 · ${insideWord(current)} · ${if (trigger.isScheduled(now)) "시간대 안" else "시간대 전"}" +
                    if (settling > 0) " · 와이파이에서 막 떨어짐" else "")
                if (current == true && settling > 0) {
                    handler.removeCallbacksAndMessages(null)
                    handler.postDelayed({ judge(location) }, settling)
                } else if (current != null) {
                    val key = key(macro, trigger)
                    val previous = if (prefs.contains(key)) prefs.getBoolean(key, false) else null
                    val arrives = shouldFireArrival(previous, current, trigger.isScheduled(now))
                    // 실행보다 먼저 기록해 프로세스가 끊겨도 같은 도착을 되풀이하지 않는다.
                    val early = isEarlyArrival(previous, current, trigger.isScheduled(now))
                    val record = prefs.edit().putBoolean(key, current)
                    if (early) record.putString(EARLY + key, trigger.watchedDay(now).toString())
                    if (!current) record.remove(EARLY + key)
                    if (arrives) record.putString(DONE + key, trigger.watchedDay(now).toString())
                    if (record.commit() && arrives) fire = true
                    if (current != previous) TraceLog.add("도착", "${macro.name} · ${previous?.let(::insideWord) ?: "모름"} → " +
                        "${insideWord(current)} · ${if (arrives) "도착으로 봄" else if (early) "시작 시각까지 기다림" else "도착 아님"}")
                }
            }
            if (fire) onArrival(macro)
        }
        gaps.minOrNull()?.let {
            gap = it
            gapAt = SystemClock.elapsedRealtime()
        }
        // 새 거리로 GPS를 켜거나 끄고, 도착했거나 시간대가 끝났으면 다음 알람까지 켜 두지 않고 지금 끈다
        refresh()
    }

    /** 현재 조건만 보여주며 출입 상태를 바꾸거나 실제 안내를 시작하지 않는다 */
    fun describe(trigger: Trigger.Arrival): String {
        permissionProblem(context)?.let { return it }
        val location = manager.getProviders(true).mapNotNull { manager.getLastKnownLocation(it) }
            .maxByOrNull { it.elapsedRealtimeNanos }
        val place = when (location?.let { inside(it, trigger) }) {
            true -> "장소 안"
            false -> "장소 밖"
            null -> {
                askOnce()
                "위치 판정 대기 · 잠시 뒤 다시 눌러 주세요"
            }
        }
        val time = if (trigger.isScheduled(LocalDateTime.now())) "요일·시간대 일치" else "요일·시간대 불일치"
        val here = wifiName()
        return "$time / $place" + if (trigger.restsOn(here)) " / $here 와이파이에 붙어 있어 쉼" else ""
    }

    /** 시간대 밖에서는 감시가 쉬어 새 위치가 없다. 확인 버튼을 다시 누를 때 쓰도록 한 번만 잡아 둔다 */
    private fun askOnce() {
        if (Build.VERSION.SDK_INT < 30) return
        manager.getProviders(true).filter {
            it == LocationManager.GPS_PROVIDER || it == LocationManager.NETWORK_PROVIDER
        }.forEach { provider ->
            runCatching { manager.getCurrentLocation(provider, null, context.mainExecutor) {} }
        }
    }

    /** 기기 시계 변경에 흔들리지 않도록 위치 나이는 경과 시간으로 계산한다 */
    private fun inside(location: Location, trigger: Trigger.Arrival): Boolean? {
        if (!location.hasAccuracy()) return null
        return arrivalInside(distance(location, trigger), location.accuracy, ageMillis(location), trigger.place.radiusMeters)
    }

    private fun distance(location: Location, trigger: Trigger.Arrival): Float {
        val result = FloatArray(1)
        Location.distanceBetween(location.latitude, location.longitude,
            trigger.place.latitude, trigger.place.longitude, result)
        return result[0]
    }

    private fun ageMillis(location: Location): Long =
        (SystemClock.elapsedRealtimeNanos() - location.elapsedRealtimeNanos) / 1_000_000

    /** 설정이 달라지면 예전 경계 상태를 새 장소에 적용하지 않는다 */
    private fun key(macro: Macro, trigger: Trigger.Arrival): String =
        "${macro.id}:${macroJson.encodeToString(trigger)}"

    /** 위치 제공자가 다시 켜지면 구독을 갱신한다 */
    override fun onProviderEnabled(provider: String) { stop(); refresh() }

    /** 위치가 꺼진 사실을 실행 기록에 남긴다 */
    override fun onProviderDisabled(provider: String) { stop(); refresh() }

    /** API 26의 리스너 계약을 유지한다 */
    @Deprecated("이전 안드로이드 호환")
    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit

    private companion object {
        /** 그 시간대에 이미 도착했다는 기록의 앞머리 */
        const val DONE = "done:"

        /** 시작 전에 미리 들어왔다는 기록의 앞머리 */
        const val EARLY = "early:"
    }
}

/** 배경 도착 감시는 대략적 위치나 사용 중 권한만으로 성공했다고 표시하지 않는다 */
internal fun permissionProblem(context: Context): String? = when {
    context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED ->
        "앱 설정에서 정확한 위치를 허용해 주세요"
    Build.VERSION.SDK_INT >= 29 &&
        context.checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION) != PackageManager.PERMISSION_GRANTED ->
        "앱 설정에서 위치를 항상 허용해 주세요"
    else -> null
}
