package com.wemade.smartnoti

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.time.LocalDateTime

class DayButtonTest {
    /** 진짜 서버처럼 하루 한 번만 켜지는 가짜. 받은 요청을 차례로 적는다 */
    private class FakeServer(var on: Boolean = false) {
        val calls = mutableListOf<String>()
        var failNext: (Boolean) -> Exception? = { null }

        /** 요청은 처리했지만 답이 오지 않는 경우 */
        var loseNextPressReply = false

        suspend fun call(press: Boolean): DayButtonState {
            calls += if (press) "켜기" else "묻기"
            failNext(press)?.let { throw it }
            if (!press) return DayButtonState(on, 100)
            val changed = !on
            on = true
            if (loseNextPressReply) {
                loseNextPressReply = false
                throw IOException("답 없음")
            }
            return DayButtonState(true, 100, changed)
        }
    }

    private fun press(server: FakeServer, holdBack: () -> String? = { null }) =
        runBlocking { pressOnce(server::call, holdBack, waits = listOf(0L, 0L)) }

    @Test
    fun `꺼져 있으면 먼저 묻고 한 번만 켠다`() {
        val server = FakeServer()
        assertEquals(DayPress.Pressed(100), press(server))
        assertEquals(listOf("묻기", "켜기"), server.calls)
    }

    @Test
    fun `직접 눌러 둔 날은 켜기 요청을 보내지 않는다`() {
        val server = FakeServer(on = true)
        assertEquals(DayPress.AlreadyOn(100), press(server))
        assertEquals(listOf("묻기"), server.calls)
    }

    @Test
    fun `상태를 묻지 못하면 끝까지 누르지 않는다`() {
        val server = FakeServer().apply { failNext = { IOException("인터넷 없음") } }
        assertEquals(DayPress.Failed("서버에 닿지 못함"), press(server))
        assertEquals(listOf("묻기", "묻기", "묻기"), server.calls)
        assertFalse(server.on)
    }

    @Test
    fun `켜기 답을 못 받으면 다시 물어서 알고 또 누르지 않는다`() {
        val server = FakeServer().apply { loseNextPressReply = true }
        assertEquals(DayPress.Pressed(100), press(server))
        assertEquals(listOf("묻기", "켜기", "묻기"), server.calls)
    }

    @Test
    fun `묻고 켜는 사이에 사람이 눌렀으면 이미 켜진 것으로 본다`() {
        val server = FakeServer()
        val result = runBlocking {
            pressOnce({ press ->
                if (press) server.on = true
                server.call(press)
            }, { null }, waits = emptyList())
        }
        assertEquals(DayPress.AlreadyOn(100), result)
    }

    @Test
    fun `등록되지 않은 폰은 다시 묻지 않는다`() {
        val server = FakeServer().apply { failNext = { DayButtonRefused("등록 안 됨") } }
        assertEquals(DayPress.Failed("등록 안 됨"), press(server))
        assertEquals(1, server.calls.size)
    }

    @Test
    fun `누르면 안 되는 때에는 묻지도 켜지도 않는다`() {
        val server = FakeServer()
        assertEquals(DayPress.Held("와이파이 아님"), press(server) { "와이파이 아님" })
        assertTrue(server.calls.isEmpty())
    }

    @Test
    fun `묻는 사이에 와이파이가 끊기면 켜지 않는다`() {
        val server = FakeServer()
        val result = press(server) { if (server.calls.isEmpty()) null else "와이파이 끊김" }
        assertEquals(DayPress.Held("와이파이 끊김"), result)
        assertEquals(listOf("묻기"), server.calls)
        assertFalse(server.on)
    }

    @Test
    fun `평일 정한 시간대에만 열린다`() {
        val button = Action.DayButton(fromMinute = 480, toMinute = 600)
        assertTrue(button.isOpen(LocalDateTime.of(2026, 12, 28, 8, 0)))
        assertTrue(button.isOpen(LocalDateTime.of(2026, 12, 28, 10, 0)))
        assertFalse(button.isOpen(LocalDateTime.of(2026, 12, 28, 7, 59)))
        assertFalse(button.isOpen(LocalDateTime.of(2026, 12, 28, 10, 1)))
        assertFalse(button.isOpen(LocalDateTime.of(2026, 12, 27, 9, 0)))
    }

    @Test
    fun `암호화된 사이트 주소만 받는다`() {
        assertEquals("https://flag.example.test/api/device/flag", dayButtonUrl(" https://flag.example.test/ ").toString())
        assertEquals("http://127.0.0.1:18292/api/device/flag", dayButtonUrl("http://127.0.0.1:18292").toString())
        listOf("", "flag.example.test", "http://flag.example.test", "https://", "https://a@flag.example.test",
            "https://flag.example.test/path", "https://flag.example.test?x=1", "ftp://127.0.0.1", "http://127.0.0.1.example.test")
            .forEach { assertNull(it, dayButtonUrl(it)) }
    }

    private val company = Trigger.Wifi(names = listOf("office", "office_2.4G"))
    private val good = Macro(1, "출근", triggers = listOf(company),
        actions = listOf(Action.DayButton("https://flag.example.test")))

    @Test
    fun `이름을 정한 와이파이 연결에만 묶을 수 있다`() {
        assertNull(good.saveProblem())
        listOf(
            good.copy(triggers = listOf(Trigger.Wifi())),
            good.copy(triggers = listOf(Trigger.Wifi(names = listOf(" ")))),
            good.copy(triggers = listOf(company.copy(connected = false))),
            good.copy(triggers = listOf(company, Trigger.Notification("com.x"))),
            good.copy(triggers = emptyList()),
            good.copy(actions = listOf(Action.DayButton("http://flag.example.test"))),
            good.copy(actions = listOf(Action.DayButton("https://flag.example.test", days = emptySet()))),
            good.copy(exitActions = good.actions)
        ).forEach { assertNotNull(it.toString(), it.saveProblem()) }
    }

    @Test
    fun `저장했다 읽어도 같고 이름 없는 옛 와이파이 조건도 읽는다`() {
        assertEquals(good, macroJson.decodeFromString<Macro>(macroJson.encodeToString(good)))
        val old = """{"id":1,"name":"x","triggers":[{"type":"com.wemade.smartnoti.Trigger.Wifi","connected":false}]}"""
        assertEquals(listOf(Trigger.Wifi(false)), macroJson.decodeFromString<Macro>(old).triggers)
    }

    private val off = WifiState()
    private val unnamed = WifiState(up = true)
    private val office = WifiState(up = true, name = "office")
    private val slow = WifiState(up = true, name = "office_2.4G")
    private val home = WifiState(up = true, name = "home")

    @Test
    fun `정한 이름에 붙은 순간에만 걸린다`() {
        assertFalse(company.reachedBy(off, unnamed))
        assertTrue(company.reachedBy(unnamed, office))
        assertTrue(company.reachedBy(home, office))
        assertFalse(company.reachedBy(unnamed, home))
        // 같은 회사의 두 이름을 오가는 것은 새로 붙은 것이 아니다
        assertFalse(company.reachedBy(office, slow))
        assertFalse(company.reachedBy(office, off))
    }

    @Test
    fun `끊김은 정한 이름에서 떨어질 때만 걸린다`() {
        val leaving = company.release() as Trigger.Wifi
        assertTrue(leaving.reachedBy(office, off))
        assertTrue(leaving.reachedBy(office, home))
        assertFalse(leaving.reachedBy(off, unnamed))
        assertFalse(leaving.reachedBy(unnamed, home))
        assertFalse(leaving.reachedBy(office, slow))
    }

    @Test
    fun `이름을 비우면 예전처럼 모든 와이파이에 걸린다`() {
        assertTrue(Trigger.Wifi(true).reachedBy(off, unnamed))
        assertFalse(Trigger.Wifi(true).reachedBy(unnamed, office))
        assertTrue(Trigger.Wifi(false).reachedBy(office, off))
        assertFalse(Trigger.Wifi(false).reachedBy(off, unnamed))
    }

    @Test
    fun `이름을 모르면 붙어 있다고도 아니라고도 하지 않는다`() {
        assertNull(company.holds(unnamed))
        assertEquals(true, company.holds(office))
        assertEquals(false, company.holds(home))
        assertEquals("office", ssidName("\"office\""))
        assertNull(ssidName("<unknown ssid>"))
        assertNull(ssidName(""))
    }
}
