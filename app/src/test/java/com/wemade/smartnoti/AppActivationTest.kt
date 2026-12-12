package com.wemade.smartnoti

import kotlinx.serialization.encodeToString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppActivationTest {
    private val target = Trigger.AppActive("example.mail", "메일")
    private val macro = Macro(1, "메일 정리", triggers = listOf(target, Trigger.Wifi()),
        actions = listOf(Action.Delay(), Action.ClearNotification(target.packageName, target.appLabel)))

    @Test
    fun `앱 활성화와 다른 조건을 함께 저장하고 읽어도 실행 순서와 대상이 유지된다`() {
        val restored = macroJson.decodeFromString<Macro>(macroJson.encodeToString(macro))
        assertEquals(macro, restored)
        assertEquals("메일 활성화", restored.firstTrigger()?.summary())
        assertNull(restored.saveProblem())
    }

    @Test
    fun `대상이 없는 앱 활성화는 저장하지 않고 꺼 둔 매크로는 감시하지 않는다`() {
        val missing = macro.withTriggers(listOf(Trigger.AppActive()))
        assertNotNull(missing.saveProblem())
        val inactive = listOf(missing, macro.copy(enabled = false), macro.withTriggers(listOf(Trigger.Notification())))
        assertTrue(inactive.activeAppTargets().isEmpty())
        assertEquals(setOf("example.mail"), (inactive + macro).activeAppTargets())
    }

    @Test
    fun `앱 내부 이동은 건너뛰고 다른 앱에서 돌아오면 다시 실행한다`() {
        val transitions = AppTransitions()
        assertTrue(transitions.entered(target.packageName))
        assertFalse(transitions.entered(target.packageName))
        assertFalse(transitions.entered(""))
        assertTrue(transitions.entered("example.home"))
        assertTrue(transitions.entered(target.packageName))
    }
}
