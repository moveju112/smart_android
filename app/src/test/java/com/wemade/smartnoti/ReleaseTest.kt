package com.wemade.smartnoti

import kotlinx.serialization.encodeToString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReleaseTest {
    private val app = Trigger.AppActive("example.car", "차")
    private val up = appToggles[0].action(turnOn = true).copy(extraValue = "home")
    private val macro = Macro(
        7, "차 앱 터널", triggers = listOf(app),
        actions = listOf(up), exitActions = listOf(Action.Restore)
    )

    @Test
    fun `풀릴 때 단계를 저장하고 읽어도 그대로이고 풀릴 때 단계가 없던 옛 파일도 읽힌다`() {
        assertEquals(macro, macroJson.decodeFromString<Macro>(macroJson.encodeToString(macro)))
        val old = macroJson.decodeFromString<Macro>("""{"id":1,"name":"옛것","triggers":[]}""")
        assertTrue(old.exitActions.isEmpty())
    }

    @Test
    fun `걸린 상태는 되돌릴 신호와 함께 저장하고 읽힌다`() {
        val run = OpenRun(app, listOf(up.flipped()!!), 5)
        assertEquals(run, macroJson.decodeFromString<OpenRun>(macroJson.encodeToString(run)))
    }

    @Test
    fun `앱·블루투스·와이파이만 풀리고 알림과 도착은 풀리지 않는다`() {
        assertEquals(app, app.release())
        assertEquals(Trigger.Wifi(false), Trigger.Wifi(true).release())
        assertEquals(Trigger.Bluetooth("A", "차", true), Trigger.Bluetooth("A", "차", false).release())
        assertNull(Trigger.Notification().release())
        assertNull(Trigger.Arrival().release())
    }

    @Test
    fun `풀릴 수 없는 조건의 풀릴 때 단계, 시작 단계의 되돌리기, 빈 터널 이름은 저장하지 않는다`() {
        assertNull(macro.saveProblem())
        assertNotNull(macro.withTriggers(listOf(Trigger.Notification("x"))).saveProblem())
        assertNotNull(macro.copy(actions = listOf(Action.Restore), exitActions = emptyList()).saveProblem())
        assertNotNull(macro.copy(actions = listOf(up.copy(extraValue = ""))).saveProblem())
    }

    @Test
    fun `꺼져 있던 터널만 풀릴 때 끄고 켜져 있던 터널은 그대로 둔다`() {
        val off = undoFor(up, wasOn = false)
        assertEquals("com.wireguard.android.action.SET_TUNNEL_DOWN", off?.action)
        assertEquals("home", off?.extraValue)
        assertNull(undoFor(up, wasOn = true))
        // 모르면 건드리지 않는다
        assertNull(undoFor(up, wasOn = null))
        // 끄기는 반대로 — 켜져 있었으면 풀릴 때 다시 켠다
        val down = up.flipped()!!
        assertEquals(up, undoFor(down, wasOn = true))
        assertNull(undoFor(down, wasOn = false))
        // 직접 적은 신호는 무엇을 되돌릴지 모른다
        assertNull(undoFor(Action.Broadcast(action = "x"), wasOn = false))
    }

    @Test
    fun `다른 VPN이 켜져 있으면 이 터널의 주소를 볼 때까지 켜져 있는지 모른다`() {
        assertEquals(false, isTargetOn(emptySet(), null, alwaysVpn = true))
        assertNull(isTargetOn(setOf("172.18.0.1"), null, alwaysVpn = true))
        assertEquals(false, isTargetOn(setOf("172.18.0.1"), setOf("10.88.88.2"), alwaysVpn = true))
        assertEquals(true, isTargetOn(setOf("10.88.88.2"), setOf("10.88.88.2"), alwaysVpn = true))
        // VPN 없이도 도는 앱은 VPN이 없다는 것만으로 꺼져 있다고 하지 않는다
        assertNull(isTargetOn(emptySet(), null, alwaysVpn = false))
        assertEquals(false, isTargetOn(emptySet(), setOf("172.18.0.1"), alwaysVpn = false))
    }

    @Test
    fun `켜기 뒤 새로 생긴 주소와 끄기 뒤 사라진 주소를 그 대상의 것으로 읽는다`() {
        assertEquals(setOf("10.88.88.2"), learnedMark(true, setOf("172.18.0.1"), setOf("10.88.88.2")))
        assertEquals(setOf("10.88.88.2"), learnedMark(false, setOf("10.88.88.2"), emptySet()))
        assertTrue(learnedMark(true, setOf("10.88.88.2"), setOf("10.88.88.2")).isEmpty())
    }

    @Test
    fun `켜고 끄는 앱은 비밀번호를 대상 이름에 넣지 않고 요약에도 내보내지 않는다`() {
        val adguard = appToggles[1].action(turnOn = true).copy(extraValue = "secret-pw")
        assertEquals(appToggles[1] to true, adguard.toggle())
        assertEquals("com.adguard.android|", adguard.vpnKey())
        assertFalse(adguard.summary().contains("secret-pw"))
        assertEquals("com.wireguard.android|home", up.vpnKey())
    }

    @Test
    fun `풀릴 때 단계가 있으면 알림 지우기 한 장으로 접지 않고 한 줄 요약에 풀릴 때를 적는다`() {
        val clear = Macro(1, "지우기").withClearRule(ClearRule("p", "앱", "문구", 0))
        assertNotNull(clear.asClearRule())
        assertNull(clear.copy(exitActions = listOf(Action.Restore)).asClearRule())
        assertTrue(macro.oneLine().endsWith("풀리면 원래대로 되돌리기"))
    }
}
