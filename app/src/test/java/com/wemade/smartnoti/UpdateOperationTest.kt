package com.wemade.smartnoti

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class UpdateOperationTest {
    /** 다운로드 중 수동 확인이 진행 상태를 덮어쓰지 않는다 */
    @Test
    fun `진행 중인 업데이트에는 중복 요청이 끼어들지 못한다`() = runBlocking {
        Updater.state.value = null
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val job = launch {
            Updater.runUpdate {
                Updater.state.value = UpdateState.Downloading("1.0", 30)
                entered.complete(Unit)
                release.await()
            }
        }
        entered.await()
        assertFalse(Updater.runUpdate { fail("중복 실행됨") })
        assertEquals(UpdateState.Downloading("1.0", 30), Updater.state.value)
        release.complete(Unit)
        job.join()
        Updater.state.value = null
    }

    /** 화면 취소 뒤 다시 확인할 수 있도록 잠금과 상태를 모두 복원한다 */
    @Test
    fun `취소하면 이전 상태로 돌아가고 재시도가 가능하다`() = runBlocking {
        val available = UpdateState.Available("1.0", "https://example.com/app.apk", "변경 내역")
        Updater.state.value = available
        val entered = CompletableDeferred<Unit>()
        val job = launch {
            Updater.runUpdate {
                Updater.state.value = UpdateState.Checking
                entered.complete(Unit)
                CompletableDeferred<Unit>().await()
            }
        }
        entered.await()
        job.cancelAndJoin()
        assertEquals(available, Updater.state.value)
        assertTrue(Updater.runUpdate { Updater.state.value = UpdateState.UpToDate })
        Updater.state.value = null
    }

    /** 설치 결과를 받기 전에는 중복 설치나 확인을 시작하지 않는다 */
    @Test
    fun `설치 중에는 다른 업데이트를 막고 실패 후에는 다시 시도한다`() = runBlocking {
        Updater.state.value = UpdateState.Installing("1.0")
        assertFalse(Updater.runUpdate { fail("설치 중 재실행됨") })
        Updater.state.value = null
        assertFalse(Updater.runUpdate { error("테스트 실패") })
        assertTrue(Updater.state.value is UpdateState.Failed)
        assertTrue(Updater.runUpdate { Updater.state.value = UpdateState.UpToDate })
        Updater.state.value = null
    }
}
