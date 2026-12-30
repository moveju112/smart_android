package com.wemade.smartnoti

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.Intent
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

// 안내 시작을 부른 뒤 네이버의 물음이 화면에 오르기를 기다리는 한도와 다시 보는 간격
private const val STALE_ASK_WAIT_MILLIS = 4_000L
private const val STALE_ASK_POLL_MILLIS = 300L

private const val STALE_KEEP_LABEL = "괜찮아요"

/**
 * 네이버가 안내 대신 띄운 「출발시간이 1시간 이상 차이」 물음인가.
 * 네이버의 다른 창에 있는 같은 버튼을 누르지 않게 제목과 두 버튼이 모두 있을 때만 맞다고 본다.
 */
internal fun isStaleRouteAsk(texts: List<String>): Boolean {
    val plain = texts.map { it.replace(" ", "") }
    return plain.any { it.startsWith("경로를다시찾아주세요") } &&
        plain.any { it == STALE_KEEP_LABEL } && plain.any { it == "경로재탐색" }
}

/** 출발·도착 순서까지 맞춰 반대 방향 위젯을 누르지 않는다 */
internal fun matchesSubwayRoute(texts: List<String>, departure: String, destination: String): Boolean {
    if (departure.isBlank() || destination.isBlank() || departure.trim() == destination.trim()) return false
    val text = texts.joinToString(" ")
    val from = text.indexOf(departure.trim())
    val to = text.indexOf(destination.trim())
    return from >= 0 && to > from + departure.trim().length - 1
}

/**
 * 지도 검색 결과를 추측하지 않고 사용자가 지하철로 등록한 위젯만 누른다.
 * ponytail: 런처가 위젯 텍스트를 접근성에 노출하지 않으면 좌표 클릭으로 우회하지 않고 실패한다.
 */
class SubwayService : AccessibilityService() {
    private var pending: CompletableDeferred<String?>? = null
    private var target: Action.SubwayWidget? = null
    private var launcherPackage: String? = null
    private var deadline = 0L

    /** 사용자에게 허용받은 서비스 인스턴스만 자동화에 사용한다 */
    override fun onServiceConnected() { instance = this }

    /** 잠금이나 동시 실행을 거부하고 홈 화면 이벤트를 기다린다 */
    suspend fun startWidget(action: Action.SubwayWidget): String? = withContext(Dispatchers.Main) {
        if (pending != null) return@withContext "다른 지하철 위젯 실행이 진행 중입니다"
        if (getSystemService(KeyguardManager::class.java).isKeyguardLocked) {
            return@withContext "화면 잠금을 풀고 매크로의 지금 실행을 눌러 주세요"
        }
        launcherPackage = packageManager.resolveActivity(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME),
            android.content.pm.PackageManager.MATCH_DEFAULT_ONLY
        )?.activityInfo?.packageName
        if (launcherPackage == null) return@withContext "기본 홈 앱을 찾지 못했습니다"
        val result = CompletableDeferred<String?>()
        pending = result
        target = action
        deadline = SystemClock.elapsedRealtime() + 8_000
        try {
            if (!performGlobalAction(GLOBAL_ACTION_HOME)) return@withContext "홈 화면을 열지 못했습니다"
            inspectWidget()
            val finished = withTimeoutOrNull(8_000) {
                result.await()
                true
            } ?: false
            if (finished) result.await()
            else "맞는 지하철 위젯을 찾지 못했습니다. 기본 홈 페이지의 위젯과 역 이름을 확인해 주세요"
        } finally {
            pending = null
            target = null
        }
    }

    /** 홈 화면이 실제로 갱신될 때만 위젯을 다시 찾는다 */
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.packageName?.toString() == launcherPackage) inspectWidget()
    }

    /** 역 이름과 단일 안내 버튼이 같은 작은 영역에 있을 때만 클릭한다 */
    private fun inspectWidget() {
        val result = pending ?: return
        val action = target ?: return
        if (result.isCompleted || SystemClock.elapsedRealtime() > deadline) return
        if (getSystemService(KeyguardManager::class.java).isKeyguardLocked) {
            result.complete("화면 잠금으로 지하철 안내를 시작하지 못했습니다")
            return
        }
        val root = rootInActiveWindow ?: return
        if (root.packageName?.toString() != launcherPackage) return
        val buttons = nodes(root).filter {
            it.isVisibleToUser && (it.text?.toString()?.replace(" ", "") == "바로안내시작" ||
                it.contentDescription?.toString()?.replace(" ", "") == "바로안내시작")
        }
        val candidates = buttons.filter { button ->
            var parent = button.parent
            // 홈 전체의 다른 위젯·앱 이름을 경로로 섞지 않고 위젯 호스트 경계에서 멈춘다.
            while (parent != null && parent.className?.toString() != android.appwidget.AppWidgetHostView::class.java.name) {
                parent = parent.parent
            }
            val children = parent?.let { nodes(it) }.orEmpty()
            val texts = children.flatMap { listOfNotNull(it.text?.toString(), it.contentDescription?.toString()) }
            children.count { it in buttons } == 1 &&
                children.any { it.packageName?.toString() == "com.nhn.android.nmap" } &&
                matchesSubwayRoute(texts, action.departure, action.destination)
        }
        if (candidates.size > 1) {
            result.complete("같은 경로의 위젯이 여러 개입니다. 하나만 남겨 주세요")
            return
        }
        val button = candidates.singleOrNull() ?: return
        var clickable: AccessibilityNodeInfo? = button
        // 버튼 자신이나 바로 위 컨테이너만 허용한다. 화면 전체를 누르는 우회는 하지 않는다.
        if (!button.isClickable) clickable = button.parent?.takeIf { it.isClickable }
        if (clickable == null || !clickable.isEnabled) {
            result.complete("위젯의 안내 버튼을 누를 수 없습니다")
            return
        }
        target = null
        val accepted = clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        result.complete(if (accepted) null else "위젯이 안내 버튼 클릭을 거부했습니다")
    }

    /**
     * 네이버가 안내 대신 띄운 출발 시각 물음에 「괜찮아요」로 답한다.
     *
     * 위젯에 고정한 경로의 열차 시각이 한 시간 넘게 낡으면, 안내 시작을 불러도 네이버는 경로를 다시 찾을지
     * 묻기만 한다. 「괜찮아요」를 눌러야 그 경로로 안내가 켜진다 (네이버 지도 6.14.2.3에서 확인).
     *
     * @return 눌렀으면 true. 물음이 뜨지 않았거나 잠겨 있어 볼 수 없으면 false
     */
    suspend fun answerStaleRoute(): Boolean = withContext(Dispatchers.Main) {
        if (getSystemService(KeyguardManager::class.java).isKeyguardLocked) return@withContext false
        var shown = false
        val pressed = withTimeoutOrNull(STALE_ASK_WAIT_MILLIS) {
            var button: AccessibilityNodeInfo? = null
            while (button == null) {
                val ask = staleRouteAsk()
                if (ask != null) shown = true
                button = ask?.let { keepButton(it) }
                if (button == null) delay(STALE_ASK_POLL_MILLIS)
            }
            button.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        }
        if (pressed == null && shown) TraceLog.add("지하철", "출발 시각 물음은 떴지만 괜찮아요를 누를 수 없음")
        pressed == true
    }

    /** 지금 앞에 있는 창이 네이버의 출발 시각 물음이면 그 안의 것들을 준다 */
    private fun staleRouteAsk(): List<AccessibilityNodeInfo>? {
        val root = rootInActiveWindow ?: return null
        if (root.packageName?.toString() != NAVER_MAP) return null
        val all = nodes(root)
        val texts = all.flatMap { listOfNotNull(it.text?.toString(), it.contentDescription?.toString()) }
        return all.takeIf { isStaleRouteAsk(texts) }
    }

    // 글자 자신이나 바로 위 컨테이너만 허용한다. 창 전체를 누르는 우회는 하지 않는다.
    private fun keepButton(ask: List<AccessibilityNodeInfo>): AccessibilityNodeInfo? {
        val label = ask.firstOrNull { it.text?.toString()?.replace(" ", "") == STALE_KEEP_LABEL } ?: return null
        val clickable = if (label.isClickable) label else label.parent?.takeIf { it.isClickable }
        return clickable?.takeIf { it.isEnabled }
    }

    /** 순서를 보존한 트리 순회로 출발역과 도착역을 구별한다 */
    private fun nodes(root: AccessibilityNodeInfo): List<AccessibilityNodeInfo> {
        val result = mutableListOf<AccessibilityNodeInfo>()
        val stack = java.util.ArrayDeque<AccessibilityNodeInfo>()
        stack.add(root)
        while (stack.isNotEmpty() && result.size < 1000) {
            val node = stack.removeLast()
            result.add(node)
            for (index in node.childCount - 1 downTo 0) node.getChild(index)?.let { stack.add(it) }
        }
        return result
    }

    /** 시스템 중단을 성공으로 남기지 않는다 */
    override fun onInterrupt() { pending?.complete("접근성 서비스가 중단되었습니다") }

    /** 서비스 해제 뒤 오래된 인스턴스를 호출하지 않는다 */
    override fun onDestroy() {
        if (instance === this) instance = null
        pending?.complete("접근성 권한이 해제되었습니다")
        super.onDestroy()
    }

    companion object {
        @Volatile var instance: SubwayService? = null
            private set
    }
}
