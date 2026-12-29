package com.wemade.smartnoti

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDate

class TraceLogTest {
    /** 오래된 것만 지우고, 우리가 만들지 않은 파일은 그대로 둔다 */
    @Test
    fun `두 주가 지난 기록만 지운다`() {
        val names = listOf("2026-12-11.txt", "2026-12-11-1.txt", "2026-12-12.txt", "2026-12-25.txt", "notes.txt", "")
        assertEquals(
            listOf("2026-12-11.txt", "2026-12-11-1.txt"),
            traceToDrop(names, LocalDate.of(2026, 12, 25))
        )
    }
}
