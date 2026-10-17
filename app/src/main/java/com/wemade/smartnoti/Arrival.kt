package com.wemade.smartnoti

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import kotlinx.serialization.encodeToString
import java.time.LocalDateTime

internal const val ARRIVAL_FRESH_MILLIS = 120_000L

/** 자정을 넘긴 시간대의 새벽은 시작한 날의 요일로 판단한다 */
internal fun Trigger.Arrival.isScheduled(now: LocalDateTime): Boolean {
    val minute = now.hour * 60 + now.minute
    val overnight = fromMinute > toMinute
    val date = if (overnight && minute <= toMinute) now.toLocalDate().minusDays(1) else now.toLocalDate()
    return date.dayOfWeek.value in days &&
        if (overnight) minute >= fromMinute || minute <= toMinute else minute in fromMinute..toMinute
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

/** 리스너와 기존 감시 알람을 함께 사용하고 출입 상태는 재시작 뒤에도 보존한다 */
internal class ArrivalMonitor(
    private val context: Context,
    private val onArrival: (Macro) -> Unit
) : LocationListener {
    private val manager = context.getSystemService(LocationManager::class.java)
    private val prefs = context.getSharedPreferences("arrival_state", Context.MODE_PRIVATE)
    private var registrations = false
    private var lastProblem: String? = null
    private var lastLocationNanos = -1L

    /** 설정 변경과 권한 허용 뒤 같은 진입점에서 감시를 다시 연결한다 */
    fun refresh() {
        val targets = MacroStore.macros.value.filter { it.enabled && it.allTriggers().any { t -> t is Trigger.Arrival } }
        val keys = targets.flatMap { macro ->
            macro.allTriggers().filterIsInstance<Trigger.Arrival>().map { key(macro, it) }
        }.toSet()
        prefs.all.keys.filterNot { it in keys }.forEach { prefs.edit().remove(it).apply() }
        val problem = permissionProblem(context)
        if (targets.isEmpty() || problem != null) {
            stop()
            if (targets.isNotEmpty() && problem != lastProblem) RunLog.add("도착 감시 중단 · $problem")
            lastProblem = problem
            return
        }
        lastProblem = null
        if (registrations) return
        try {
            val providers = manager.getProviders(true).filter {
                it == LocationManager.GPS_PROVIDER || it == LocationManager.NETWORK_PROVIDER
            }
            if (providers.isEmpty()) {
                RunLog.add("도착 감시 중단 · 기기 위치를 켜 주세요")
                return
            }
            providers.forEach { manager.requestLocationUpdates(it, 60_000L, 25f, this, Looper.getMainLooper()) }
            registrations = true
            RunLog.add("도착 감시 시작 · 절전 상태에서는 위치 갱신이 늦을 수 있음")
        } catch (error: SecurityException) {
            stop()
            RunLog.add("도착 감시 중단 · 위치 권한을 확인하세요")
        }
    }

    /** 매크로를 끄거나 서비스가 끊기면 위치 구독도 거둔다 */
    fun stop() {
        manager.removeUpdates(this)
        registrations = false
    }

    /** 새 위치마다 정확도와 시간대를 검사하고 도착을 저장한 뒤 실행한다 */
    @Synchronized
    override fun onLocationChanged(location: Location) {
        if (location.elapsedRealtimeNanos <= lastLocationNanos) return
        lastLocationNanos = location.elapsedRealtimeNanos
        val now = LocalDateTime.now()
        MacroStore.macros.value.filter { it.enabled }.forEach { macro ->
            var fire = false
            macro.allTriggers().filterIsInstance<Trigger.Arrival>().forEach { trigger ->
                val current = inside(location, trigger)
                if (current != null) {
                    val key = key(macro, trigger)
                    val previous = if (prefs.contains(key)) prefs.getBoolean(key, false) else null
                    // 실행보다 먼저 기록해 프로세스가 끊겨도 같은 도착을 되풀이하지 않는다.
                    if (prefs.edit().putBoolean(key, current).commit() &&
                        shouldFireArrival(previous, current, trigger.isScheduled(now))
                    ) fire = true
                }
            }
            if (fire) onArrival(macro)
        }
    }

    /** 현재 조건만 보여주며 출입 상태를 바꾸거나 실제 안내를 시작하지 않는다 */
    fun describe(trigger: Trigger.Arrival): String {
        permissionProblem(context)?.let { return it }
        val location = manager.getProviders(true).mapNotNull { manager.getLastKnownLocation(it) }
            .maxByOrNull { it.elapsedRealtimeNanos }
        val place = when (location?.let { inside(it, trigger) }) {
            true -> "장소 안"
            false -> "장소 밖"
            null -> "위치 판정 대기 · 새롭고 정확한 위치 필요"
        }
        val time = if (trigger.isScheduled(LocalDateTime.now())) "요일·시간대 일치" else "요일·시간대 불일치"
        return "$time / $place"
    }

    /** 기기 시계 변경에 흔들리지 않도록 위치 나이는 경과 시간으로 계산한다 */
    private fun inside(location: Location, trigger: Trigger.Arrival): Boolean? {
        if (!location.hasAccuracy()) return null
        val distance = FloatArray(1)
        Location.distanceBetween(location.latitude, location.longitude,
            trigger.place.latitude, trigger.place.longitude, distance)
        return arrivalInside(distance[0], location.accuracy,
            (SystemClock.elapsedRealtimeNanos() - location.elapsedRealtimeNanos) / 1_000_000,
            trigger.place.radiusMeters)
    }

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
