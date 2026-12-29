package com.wemade.smartnoti

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 문구는 네이버 지도 6.14.1.5 위젯이 실제로 보여 준 순서 그대로다 */
class SubwayWidgetsTest {
    private val route = listOf("[대중교통] 길안내", "고정한 경로", "광교중앙역 신분당선", " → ", "판교역 신분당선", "설정")
    private val footer = listOf("네이버지도", "오후 12:40", "새로고침 하세요.")

    @Test
    fun `안내 시작 버튼이 보이면 바로 부를 수 있다고 읽는다`() {
        val labels = route + listOf("20분", "오후 8:58 - 오후 9:18", "고정한 경로", "바로 안내시작", "바로 안내시작") + footer
        assertEquals(SubwayWidgetState.Ready, subwayWidgetState(labels))
    }

    @Test
    fun `오래된 위젯은 새로고침이 먼저라고 읽는다`() {
        assertEquals(SubwayWidgetState.Stale, subwayWidgetState(route + "탭하여 새로고침 하세요." + footer))
    }

    @Test
    fun `늘 붙어 있는 새로고침 아이콘만으로는 낡았다고 보지 않는다`() {
        assertEquals(SubwayWidgetState.Unknown, subwayWidgetState(route + footer))
    }

    @Test
    fun `안내 종료가 보이면 시작 문구가 함께 있어도 안내 중으로 읽는다`() {
        assertEquals(SubwayWidgetState.Running, subwayWidgetState(route + "안내 종료" + footer))
        assertEquals(SubwayWidgetState.Running, subwayWidgetState(route + "바로 안내시작" + "안내종료" + footer))
    }

    @Test
    fun `화살표 양옆을 출발역과 도착역으로 읽는다`() {
        assertEquals("광교중앙역 신분당선" to "판교역 신분당선", subwayRouteOf(route + footer))
    }

    @Test
    fun `경로를 고르지 않은 위젯에서는 경로를 지어내지 않는다`() {
        assertNull(subwayRouteOf(listOf("[대중교통] 길안내") + footer))
        assertNull(subwayRouteOf(listOf("→", "판교역 신분당선")))
        assertNull(subwayRouteOf(listOf("광교중앙역 신분당선", "→")))
    }

    @Test
    fun `경로를 잃은 위젯을 알아본다`() {
        val lost = listOf("[대중교통] 길안내", "네이버지도", "설정", "위젯 정보를 재설정 하세요.")
        assertTrue(subwayRouteLost(lost))
        assertNull(subwayRouteOf(lost))
        assertTrue(!subwayRouteLost(route + "탭하여 새로고침 하세요." + footer))
    }

    /** 시각이 바뀔 때마다 적히면 정작 경로를 잃은 순간이 묻힌다 */
    @Test
    fun `위젯 상태는 경로가 달라질 때만 달라진다`() {
        val ready = subwayCondition(route + listOf("20분", "오후 8:58 - 오후 9:18", "바로 안내시작") + footer)
        assertEquals(ready, subwayCondition(route + "탭하여 새로고침 하세요." + footer))
        assertEquals("광교중앙역 신분당선 → 판교역 신분당선", ready)
        assertEquals("경로 잃음", subwayCondition(listOf("설정", "위젯 정보를 재설정 하세요.")))
        assertEquals("못 읽음", subwayCondition(emptyList()))
    }

    /** 안내 중에 다시 부르면 꺼질 수 있고, 내릴 때가 되어 켜면 쓸모가 없다 */
    @Test
    fun `잠금이 풀리면 늦지 않았고 꺼져 있을 때만 다시 켠다`() {
        assertTrue(shouldRetryAfterUnlock(guiding = false, waitedMillis = 190_000))
        assertTrue(!shouldRetryAfterUnlock(guiding = true, waitedMillis = 1_000))
        assertTrue(!shouldRetryAfterUnlock(guiding = false, waitedMillis = UNLOCK_WAIT_MILLIS + 1))
    }

    @Test
    fun `읽은 경로를 그대로 고르면 같은 방향의 위젯만 맞는다`() {
        val (departure, destination) = subwayRouteOf(route)!!
        assertTrue(matchesSubwayRoute(route, departure, destination))
        assertTrue(!matchesSubwayRoute(route, destination, departure))
    }
}
