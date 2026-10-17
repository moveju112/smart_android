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

    /** 새 타입과 옛 단일 트리거가 같이 저장되어도 복원할 수 있어야 한다 */
    @Test
    fun `도착과 지하철 액션은 기존 매크로와 함께 왕복한다`() {
        val macro = Macro(7, "지하철", trigger = Trigger.Wifi(),
            triggers = listOf(Trigger.Arrival(place = Condition.Place("역", 37.0, 127.0))),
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
