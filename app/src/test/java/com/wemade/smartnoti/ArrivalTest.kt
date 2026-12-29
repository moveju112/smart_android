package com.wemade.smartnoti

import kotlinx.serialization.encodeToString
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDateTime

class ArrivalTest {
    /** 시간대 밖이나 다른 요일에 도착해도 실행하지 않는다 */
    @Test
    fun `설정한 요일의 시간대에서만 도착을 허용한다`() {
        val trigger = Trigger.Arrival(fromMinute = 420, toMinute = 540, days = setOf(1))
        assertTrue(trigger.isScheduled(LocalDateTime.of(2026, 10, 19, 7, 0)))
        assertTrue(trigger.isScheduled(LocalDateTime.of(2026, 10, 19, 9, 0)))
        assertFalse(trigger.isScheduled(LocalDateTime.of(2026, 10, 19, 9, 1)))
        assertFalse(trigger.isScheduled(LocalDateTime.of(2026, 10, 20, 8, 0)))
    }

    /** 새벽 구간을 다음 날 요일로 잘못 분리하지 않는다 */
    @Test
    fun `자정 넘긴 시간대는 시작한 날의 요일을 따른다`() {
        val trigger = Trigger.Arrival(fromMinute = 1380, toMinute = 60, days = setOf(1))
        assertTrue(trigger.isScheduled(LocalDateTime.of(2026, 10, 19, 23, 30)))
        assertTrue(trigger.isScheduled(LocalDateTime.of(2026, 10, 20, 0, 30)))
        assertFalse(trigger.isScheduled(LocalDateTime.of(2026, 10, 19, 0, 30)))
        assertFalse(trigger.isScheduled(LocalDateTime.of(2026, 10, 20, 1, 1)))
    }

    /** 하루 종일 GPS를 켜지 않되, 밖에 있던 기록을 남길 시간은 준다 */
    @Test
    fun `위치는 시작 10분 전부터 종료까지만 본다`() {
        val trigger = Trigger.Arrival(fromMinute = 480, toMinute = 540, days = setOf(1))
        assertFalse(trigger.isWatched(LocalDateTime.of(2026, 10, 19, 7, 49)))
        assertTrue(trigger.isWatched(LocalDateTime.of(2026, 10, 19, 7, 50)))
        assertTrue(trigger.isWatched(LocalDateTime.of(2026, 10, 19, 9, 0)))
        assertFalse(trigger.isWatched(LocalDateTime.of(2026, 10, 19, 9, 1)))
        assertFalse(trigger.isWatched(LocalDateTime.of(2026, 10, 20, 8, 0)))
    }

    /** 미리 보는 시간보다 짧은 구간에서 시작 직전이 비면 도착을 놓친다 */
    @Test
    fun `짧은 시간대도 시작 전부터 끊기지 않고 본다`() {
        val trigger = Trigger.Arrival(fromMinute = 480, toMinute = 482, days = setOf(1))
        (0L..12L).forEach { assertTrue(trigger.isWatched(LocalDateTime.of(2026, 10, 19, 7, 50).plusMinutes(it))) }
        assertFalse(trigger.isWatched(LocalDateTime.of(2026, 10, 19, 8, 3)))
    }

    /** 자정 직후에 시작하는 시간대는 전날 밤부터 봐야 한다 */
    @Test
    fun `자정 직후 시간대는 전날 밤부터 본다`() {
        val trigger = Trigger.Arrival(fromMinute = 5, toMinute = 60, days = setOf(1))
        assertTrue(trigger.isWatched(LocalDateTime.of(2026, 10, 18, 23, 55)))
        assertFalse(trigger.isWatched(LocalDateTime.of(2026, 10, 18, 23, 54)))
    }

    /** 이 이름표가 흔들리면 같은 시간대에 두 번 켜거나 다음 날을 건너뛴다 */
    @Test
    fun `한 시간대의 도착은 시작한 날 하나로 센다`() {
        val morning = Trigger.Arrival(fromMinute = 480, toMinute = 540, days = setOf(1, 2))
        val monday = java.time.LocalDate.of(2026, 10, 19)
        assertEquals(monday, morning.watchedDay(monday.atTime(7, 50)))
        assertEquals(monday, morning.watchedDay(monday.atTime(9, 0)))
        assertNull(morning.watchedDay(monday.atTime(9, 1)))
        assertEquals(monday.plusDays(1), morning.watchedDay(monday.plusDays(1).atTime(7, 55)))
        val night = Trigger.Arrival(fromMinute = 1380, toMinute = 60, days = setOf(1))
        assertEquals(monday, night.watchedDay(monday.atTime(22, 50)))
        assertEquals(monday, night.watchedDay(monday.plusDays(1).atTime(0, 30)))
    }

    /** 이름을 모르거나 다른 와이파이면 쉬지 않아야 도착을 놓치지 않는다 */
    @Test
    fun `정해 둔 와이파이에 붙어 있을 때만 쉰다`() {
        val trigger = Trigger.Arrival(restWifi = listOf("home", " office ", ""))
        assertTrue(trigger.restsOn("home"))
        assertTrue(trigger.restsOn("office"))
        assertFalse(trigger.restsOn("subway"))
        assertFalse(trigger.restsOn(""))
        assertFalse(trigger.restsOn(null))
        assertFalse(Trigger.Arrival().restsOn("home"))
    }

    /** 멀다는 것이 분명할 때만 GPS를 끈다. 애매하면 켜야 도착을 놓치지 않는다 */
    @Test
    fun `가깝거나 얼마나 먼지 모르면 GPS를 켠다`() {
        assertFalse(wantsGps(false, 5_000f, 0, true))
        assertTrue(wantsGps(false, 1_500f, 0, true))
        assertTrue(wantsGps(false, -800f, 0, true))
        assertFalse(wantsGps(false, null, 89_999, true))
        assertTrue(wantsGps(false, null, 90_000, true))
        assertTrue(wantsGps(false, 5_000f, 90_000, true))
        assertTrue(wantsGps(false, 5_000f, 0, false))
    }

    /** 같은 거리에서 켜고 끄면 경계에 서 있을 때 되풀이한다 */
    @Test
    fun `켠 GPS는 더 멀어져야 끈다`() {
        assertTrue(wantsGps(true, 2_000f, 0, true))
        assertFalse(wantsGps(false, 2_000f, 0, true))
        assertFalse(wantsGps(true, 2_501f, 0, true))
        assertTrue(wantsGps(true, null, 0, true))
    }

    /** 10분 간격 확인만 믿으면 켜고 끄는 때가 최대 10분씩 밀린다 */
    @Test
    fun `감시를 켜고 끌 시각에 맞춰 먼저 깨운다`() {
        val trigger = Trigger.Arrival(fromMinute = 480, toMinute = 540, days = setOf(1))
        val day = LocalDateTime.of(2026, 10, 19, 0, 0)
        fun next(hour: Int, minute: Int) =
            nextArrivalChange(listOf(trigger), day.withHour(hour).withMinute(minute).withSecond(40), 10)
        assertNull(next(7, 39))
        assertEquals(day.withHour(7).withMinute(50), next(7, 40))
        assertEquals(day.withHour(7).withMinute(50), next(7, 49))
        assertEquals(day.withHour(8).withMinute(0), next(7, 50))
        assertNull(next(8, 0))
        assertEquals(day.withHour(9).withMinute(1), next(8, 55))
        assertNull(next(9, 1))
        assertNull(nextArrivalChange(emptyList(), day, 10))
    }

    /** 오차와 위치 나이가 경계 출입을 잘못 뒤집지 않게 한다 */
    @Test
    fun `오래되거나 경계에 걸친 위치는 판정을 보류한다`() {
        assertEquals(true, arrivalInside(100f, 20f, 0, 200))
        assertEquals(false, arrivalInside(250f, 20f, 1000, 200))
        assertNull(arrivalInside(190f, 20f, 1000, 200))
        assertNull(arrivalInside(10f, 20f, 120001, 200))
        assertNull(arrivalInside(10f, 20f, -1, 200))
        assertNull(arrivalInside(Float.NaN, 20f, 0, 200))
    }

    /** 새로 켠 앱과 재시작은 도착 사건이 아니다 */
    @Test
    fun `밖에서 안으로 이동한 순간에만 한 번 실행한다`() {
        assertFalse(shouldFireArrival(null, true, true))
        assertFalse(shouldFireArrival(true, true, true))
        assertFalse(shouldFireArrival(false, null, true))
        assertFalse(shouldFireArrival(false, true, false))
        assertTrue(shouldFireArrival(false, true, true))
        assertFalse(shouldFireArrival(true, false, true))
    }

    /** 18:20 시작인데 18:10에 역에 들어온 날 안내가 켜지지 않았다 */
    @Test
    fun `시작 전에 들어왔으면 시작 시각에 실행한다`() {
        assertTrue(isEarlyArrival(false, true, false))
        assertFalse(isEarlyArrival(false, true, true))
        assertFalse(isEarlyArrival(null, true, false))
        assertFalse(isEarlyArrival(true, true, false))
        assertFalse(isEarlyArrival(false, null, false))
        assertTrue(shouldFireEarly(early = true, inside = true, scheduled = true, silentMillis = 60_000))
        assertFalse(shouldFireEarly(early = true, inside = true, scheduled = false, silentMillis = 0))
        assertFalse(shouldFireEarly(early = true, inside = false, scheduled = true, silentMillis = 0))
        assertFalse(shouldFireEarly(early = false, inside = true, scheduled = true, silentMillis = 0))
        assertFalse(shouldFireEarly(early = true, inside = true, scheduled = true, silentMillis = 120_001))
    }

    /** 새 타입과 옛 단일 트리거가 같이 저장되어도 복원할 수 있어야 한다 */
    @Test
    fun `도착과 지하철 액션은 기존 매크로와 함께 왕복한다`() {
        val macro = Macro(7, "지하철", trigger = Trigger.Wifi(),
            triggers = listOf(Trigger.Arrival(place = Condition.Place("역", 37.0, 127.0), restWifi = listOf("home"))),
            actions = listOf(Action.SubwayWidget("출발역", "도착역")))
        assertEquals(macro, macroJson.decodeFromString<Macro>(macroJson.encodeToString(macro)))
        assertNull(macro.saveProblem())
        assertNotNull(macro.copy(triggers = listOf(Trigger.Arrival())).saveProblem())
        assertNotNull(macro.copy(actions = listOf(Action.SubwayWidget())).saveProblem())
    }
}

class SubwayWidgetTest {
    /** 양방향 위젯이 나란히 있어도 반대 방향을 누르지 않는다 */
    @Test
    fun `위젯의 출발역과 도착역 순서가 일치해야 한다`() {
        assertTrue(matchesSubwayRoute(listOf("광교중…", "→ 판교역 …", "바로 안내시작"), "광교중", "판교역"))
        assertFalse(matchesSubwayRoute(listOf("판교역", "광교중"), "광교중", "판교역"))
        assertFalse(matchesSubwayRoute(listOf("광교중", "판교역"), "", "판교역"))
        assertFalse(matchesSubwayRoute(listOf("판교역", "판교역"), "판교역", "판교역"))
        assertFalse(matchesSubwayRoute(listOf("광교중", "다른역"), "광교중", "판교역"))
    }
}
