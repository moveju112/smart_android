package com.wemade.smartnoti

import android.appwidget.AppWidgetHost
import android.appwidget.AppWidgetHostView
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.PowerManager
import android.view.View
import android.view.ViewGroup
import android.widget.RemoteViews
import android.widget.TextView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

const val NAVER_MAP = "com.nhn.android.nmap"
private const val NAVER_ROUTE_WIDGET =
    "com.naver.map.feature.widget.pubtrans.pubtransalarm.PubtransAlarmWidgetReceiver"
// 밖에 열려 있고, 정해진 삼성 신호가 아니면 받아도 아무 일도 하지 않는 수신기다 (네이버 지도 6.14.1.5에서 확인)
private const val NAVER_WAKE_RECEIVER = "com.naver.map.OngoingActivityReceiver"
private const val NAVER_WAKE_ACTION = "com.wemade.smartnoti.WAKE_NAVER"
private const val SUBWAY_HOST_ID = 7001

// 위젯 수신기가 밖에 열어 둔 새로고침 신호. 고정한 경로를 다시 확인하고 열차 시각까지 새로 받는다
private const val NAVER_UPDATE_ACTION = "com.nhn.android.nmap.ACTION_UPDATE_PUBTRANS_ALARM_WIDGET"
private const val UPDATE_WAIT_MS = 15_000L

// 이보다 작으면 네이버가 안내 버튼을 뺀 모양을 준다. 홈 화면에서 버튼이 보이던 크기를 그대로 쓴다
private const val WIDGET_WIDTH_DP = 200
private const val WIDGET_HEIGHT_DP = 224

private const val ROUTE_WAIT_MS = 3_000L

// 다시 그려 달라고 한 뒤 기다리는 한도. 꺼져 있던 네이버가 처음부터 뜨는 시간까지 넉넉히 준다
private const val REPAINT_WAIT_MS = 12_000L
private const val REPAINT_TRIES = 2
private const val REFRESH_WAIT_MS = 15_000L
private const val START_WAIT_MS = 10_000L
private const val BUTTON_TRIES = 3
private const val AWAKE_LIMIT_MS = 150_000L

// 물음에 답한 뒤 네이버가 안내 알림을 띄우기까지 기다리는 한도와 다시 보는 간격
private const val GUIDE_WAIT_MS = 10_000L
private const val GUIDE_POLL_MS = 500L

// 폰이 막 켜졌을 때는 메모리가 모자라 네이버가 뜨자마자 정리된다. 그 고비를 넘기고 채운다
internal const val WIDGET_FILL_DELAY_MILLIS = 60_000L

// 깨어난 네이버가 위젯을 다시 그리기까지 기다리는 한도와, 다 그렸다고 볼 만큼 잠잠한 시간
private const val REDRAW_WAIT_MS = 10_000L
private const val REDRAW_QUIET_MS = 1_000L

/** 네이버 위젯이 지금 보여 주는 모양 */
internal enum class SubwayWidgetState { Ready, Stale, Running, Unknown }

/**
 * 안내 버튼은 같은 자리에서 시작과 종료를 겸한다.
 * 종료가 보이면 무엇보다 먼저 안내 중으로 읽어야 돌고 있는 안내를 꺼 버리지 않는다.
 */
internal fun subwayWidgetState(labels: List<String>): SubwayWidgetState {
    val plain = labels.map { it.replace(" ", "") }
    return when {
        plain.any { it == "안내종료" || it == "안내중" } -> SubwayWidgetState.Running
        plain.any(::isStartLabel) -> SubwayWidgetState.Ready
        plain.any(::isStaleLabel) -> SubwayWidgetState.Stale
        else -> SubwayWidgetState.Unknown
    }
}

private fun isStartLabel(label: String) = label.replace(" ", "") == "바로안내시작"

// 새로고침 아이콘의 설명은 늘 붙어 있다. "탭하여"까지 봐야 정말 낡은 모양만 고른다
private fun isStaleLabel(label: String) = label.replace(" ", "").startsWith("탭하여새로고침")

/** 네이버가 위젯에 고른 경로를 잃었는가. 기다려도 풀리지 않고 사람이 경로를 다시 골라야 한다 */
internal fun subwayRouteLost(labels: List<String>): Boolean =
    labels.any { it.replace(" ", "").startsWith("위젯정보를재설정") }

/** 기록에 남길 위젯 하나의 상태. 열차 시각처럼 늘 바뀌는 것은 빼야 정말 달라진 때만 적힌다 */
internal fun subwayCondition(labels: List<String>): String =
    subwayRouteOf(labels)?.let { "${it.first} → ${it.second}" }
        ?: if (subwayRouteLost(labels)) "경로 잃음" else "못 읽음"

/** 화살표 양옆이 출발역과 도착역이다. 화살표가 없으면 아직 경로를 고르지 않은 위젯이다 */
internal fun subwayRouteOf(labels: List<String>): Pair<String, String>? {
    val shown = labels.map { it.trim() }.filter { it.isNotEmpty() }
    val arrow = shown.indexOf("→")
    if (arrow <= 0 || arrow == shown.lastIndex) return null
    return shown[arrow - 1] to shown[arrow + 1]
}

/** 앱이 품고 있는 위젯 하나. 경로를 아직 못 읽었으면 null이다 */
data class SubwayRoute(val widgetId: Int, val route: Pair<String, String>?)

/** 안내를 켠 결과. confirmed는 위젯이 안내 중으로 바뀐 것까지 본 경우다 */
data class SubwayStart(val problem: String?, val confirmed: Boolean = false)

/**
 * 네이버 지하철 위젯을 홈 화면이 아니라 이 앱이 품는다.
 *
 * 네이버의 안내 시작 서비스는 밖에 닫혀 있어 직접 부를 수 없다. 대신 위젯을 품은 앱은 버튼에 묶인
 * PendingIntent를 받고, 그것을 보내면 네이버 자신이 부른 것으로 처리된다. 그래서 홈 화면을 열거나
 * 좌표를 누르지 않고도 같은 함수가 돈다.
 */
object SubwayWidgets {
    // 듣기를 켜고 끄는 일이 겹치면 뒤에 온 쪽이 갱신을 못 받는다
    private val lock = Mutex()
    private var cached: RouteHost? = null

    internal fun host(context: Context): AppWidgetHost = routeHost(context)

    private fun routeHost(context: Context): RouteHost =
        cached ?: RouteHost(context.applicationContext).also { cached = it }

    internal val provider = ComponentName(NAVER_MAP, NAVER_ROUTE_WIDGET)

    /** 위젯을 품을 때 알려 주는 크기 */
    internal fun options(extraHeight: Int = 0) = Bundle().apply {
        putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, WIDGET_WIDTH_DP)
        putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH, WIDGET_WIDTH_DP)
        putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, WIDGET_HEIGHT_DP + extraHeight)
        putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, WIDGET_HEIGHT_DP + extraHeight)
    }

    /** 품기로 끝까지 정해진 위젯만 센다. 등록을 그만둔 번호는 정보가 없다 */
    private fun boundIds(context: Context): List<Int> {
        val manager = AppWidgetManager.getInstance(context)
        return routeHost(context).appWidgetIds.filter { manager.getAppWidgetInfo(it) != null }
    }

    fun hasAny(context: Context): Boolean = boundIds(context).isNotEmpty()

    fun remove(context: Context, widgetId: Int) = routeHost(context).deleteAppWidgetId(widgetId)

    /** 편집 화면에서 고를 수 있게 품은 위젯의 경로를 읽는다 */
    suspend fun routes(context: Context): List<SubwayRoute> = listening(context) { views ->
        awaitRoutes(context, views, revive = false)
        views.map { SubwayRoute(it.appWidgetId, it.route()) }
    }

    /**
     * 쓰기 전에 위젯을 미리 채워 둔다. 이미 읽히면 아무것도 하지 않는다.
     *
     * 폰을 다시 켜면 품은 위젯은 네이버가 다시 그려 줄 때까지 비어 있다. 역에 도착해서야 알면 늦다.
     *
     * @return 끝내 못 읽은 이유. 모두 읽히면 null
     */
    suspend fun prepare(context: Context): String? {
        if (!hasAny(context)) return null
        return listening(context) { views ->
            if (views.any { it.route() == null }) {
                awaitRoutes(context, views)
                TraceLog.add("지하철", "미리 채움 · 위젯 ${views.size}개 · 경로 읽힘 ${views.count { it.route() != null }}개")
            }
            views.filter { it.route() != null && it.state() == SubwayWidgetState.Unknown }.forEach { bringButton(context, it) }
            when {
                views.any { it.route() == null } -> unreadable(views)
                views.any { it.state() == SubwayWidgetState.Unknown } -> "위젯에 안내 버튼이 없습니다. 네이버 지도를 한 번 열어 주세요"
                else -> null
            }
        }
    }

    /** 품은 위젯마다의 지금 상태. 네이버를 깨우거나 새로고침하지 않고 받아 둔 모양만 읽는다 */
    suspend fun conditions(context: Context): String = listening(context) { views ->
        views.sortedBy { it.appWidgetId }.joinToString(" / ") { "${it.appWidgetId} ${subwayCondition(it.labels())}" }
    }

    private fun unreadable(views: List<RouteView>) =
        if (views.any { subwayRouteLost(it.labels()) }) "네이버 위젯이 경로를 잃었습니다. 지하철 위젯을 다시 등록해 주세요"
        else "위젯의 경로를 읽지 못했습니다. 네이버 지도를 한 번 열어 주세요"

    /**
     * 모든 위젯의 경로가 읽힐 때까지 기다린다.
     *
     * 강제 중지된 앱의 위젯은 안드로이드가 회색으로 가려 글자도 버튼도 없다. 다른 앱이 내비를 강제로
     * 끄면 네이버 지도도 이렇게 되고, 누가 다시 열 때까지 풀리지 않는다. 그래서 화면 없이 신호 하나로 깨운다.
     * 막 등록해 아직 비어 있는 위젯에도 보내지만, 받는 쪽이 무시하는 신호라 해가 없다.
     *
     * @param revive 깨우기만 해서 안 되면 되살리기까지 할지. 목록만 보여 줄 때는 오래 기다리게 하지 않는다
     * @param enough 이만큼 읽혔으면 됐다는 기준
     * @return 깨우는 신호를 보냈으면 true
     */
    private suspend fun awaitRoutes(
        context: Context,
        views: List<RouteView>,
        revive: Boolean = true,
        enough: () -> Boolean = { views.all { it.route() != null } }
    ): Boolean {
        if (enough()) return false
        context.sendBroadcast(
            Intent(NAVER_WAKE_ACTION)
                .setClassName(NAVER_MAP, NAVER_WAKE_RECEIVER)
                .addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
        )
        views.forEach { view -> view.awaitUntil(ROUTE_WAIT_MS) { view.route() != null } }
        if (!revive) return true
        if (!enough()) recheck(context, views)
        repeat(REPAINT_TRIES) { round -> if (!enough()) repaint(context, views.filter { it.route() == null }, round) }
        return true
    }

    /** 네이버에 고정한 경로를 다시 확인하게 한다. 잠깐 못 찾아 재설정하라고 떠 있던 것은 이걸로 풀린다 */
    private suspend fun recheck(context: Context, views: List<RouteView>) {
        if (views.all { it.route() != null }) return
        TraceLog.add("지하철", "경로 다시 확인 요청 · " + views.joinToString(" / ") { "${it.appWidgetId} ${it.labels().take(6)}" })
        context.sendBroadcast(Intent(NAVER_UPDATE_ACTION).setComponent(provider))
        withTimeoutOrNull(UPDATE_WAIT_MS) {
            views.forEach { view -> view.awaitUntil(UPDATE_WAIT_MS) { view.route() != null } }
        }
    }

    /**
     * 위젯의 크기가 바뀌었다고 알려 네이버가 다시 그리게 한다.
     *
     * 폰을 다시 켠 뒤 비어 있는 위젯은 네이버를 깨우기만 해서는 채워지지 않는다. 크기가 그대로면
     * 무시할 수 있어 1dp 바꿨다가 되돌린다.
     */
    private suspend fun repaint(context: Context, blank: List<RouteView>, round: Int) {
        if (blank.isEmpty()) return
        TraceLog.add("지하철", "다시 그리기 요청 ${round + 1} · " +
            blank.joinToString(" / ") { "${it.appWidgetId} ${it.labels().take(6)}" })
        val manager = AppWidgetManager.getInstance(context)
        blank.forEach {
            manager.updateAppWidgetOptions(it.appWidgetId, options(extraHeight = 1))
            manager.updateAppWidgetOptions(it.appWidgetId, options())
        }
        withTimeoutOrNull(REPAINT_WAIT_MS) {
            blank.forEach { view -> view.awaitUntil(REPAINT_WAIT_MS) { view.route() != null } }
        }
    }

    /**
     * 안내 시작이나 안내 종료 버튼이 보일 때까지 위젯을 되살린다.
     *
     * 「탭하여 새로고침」이면 그 버튼을 부르고, 버튼이 아예 없는 모양(불러오는 중, 연결 끊김 등)이거나
     * 새로고침이 듣지 않으면 네이버에 직접 새로고침을 시킨다. 지하에서는 통신이 잠깐 끊겨 여러 번 해 본다.
     */
    private suspend fun bringButton(context: Context, view: RouteView) {
        repeat(BUTTON_TRIES) { round ->
            if (view.hasButton()) return
            val how = if (round == 0 && view.state() == SubwayWidgetState.Stale && view.press(::isStaleLabel)) "새로고침 버튼"
            else {
                context.sendBroadcast(Intent(NAVER_UPDATE_ACTION).setComponent(provider))
                "새로고침 신호"
            }
            view.awaitUntil(REFRESH_WAIT_MS) { view.hasButton() }
            TraceLog.add("지하철", "$how ${round + 1} 뒤 ${view.state()} · ${view.times()}" +
                if (view.hasButton()) "" else " · ${view.labels().take(10)}")
        }
    }

    /** 경로가 맞는 위젯을 골라 필요하면 새로고침하고 안내 시작을 부른다 */
    suspend fun start(context: Context, action: Action.SubwayWidget): SubwayStart = listening(context) { views ->
        // 다른 방향의 위젯이 망가져 있어도 지금 쓸 위젯이 읽히면 바로 간다
        val woken = awaitRoutes(context, views) {
            views.any { matchesSubwayRoute(it.labels(), action.departure, action.destination) }
        }
        TraceLog.add("지하철", "위젯 ${views.size}개 · 경로 읽힘 ${views.count { it.route() != null }}개" +
            if (woken) " · 네이버를 깨움" else "")
        if (views.all { it.route() == null }) {
            return@listening SubwayStart(unreadable(views))
        }
        val found = views.filter { matchesSubwayRoute(it.labels(), action.departure, action.destination) }
        if (found.isEmpty()) return@listening SubwayStart("앱에 등록한 위젯 중 맞는 경로가 없습니다. 출발역과 도착역을 확인해 주세요")
        if (found.size > 1) return@listening SubwayStart("같은 경로의 위젯이 여러 개입니다. 하나만 남겨 주세요")
        val view = found.single()
        // 강제 중지는 버튼에 묶인 호출까지 취소한다. 가림이 풀리며 먼저 보이는 것은 그 죽은 버튼이라 새로 그린 것을 기다린다
        if (woken) view.awaitRedraw()

        TraceLog.add("지하철", "누르기 전 ${view.state()} · ${view.times()}")

        bringButton(context, view)
        when (view.state()) {
            // 한 번 더 부르면 꺼진다. 켜져 있으면 할 일이 끝난 것이다
            SubwayWidgetState.Running -> return@listening SubwayStart(null, confirmed = true)
            SubwayWidgetState.Ready -> Unit
            else -> return@listening SubwayStart(
                if (view.route() == null) unreadable(views) else "위젯에 안내 시작 버튼이 나오지 않았습니다. 네이버 지도를 한 번 열어 주세요"
            )
        }
        if (!view.press(::isStartLabel)) return@listening SubwayStart("위젯의 안내 시작을 부를 수 없습니다")
        view.awaitUntil(START_WAIT_MS) { view.state() == SubwayWidgetState.Running }
        TraceLog.add("지하철", "시작을 부른 뒤 ${view.state()} · ${view.times()}")
        // 확인이 안 됐다고 다시 부르지 않는다. 늦게 켜진 안내를 도로 끄게 된다
        SubwayStart(null, confirmed = view.state() == SubwayWidgetState.Running)
    }

    private suspend fun <T> listening(context: Context, block: suspend (List<RouteView>) -> T): T =
        withContext(Dispatchers.Main) {
            lock.withLock {
                val host = routeHost(context)
                val manager = AppWidgetManager.getInstance(context)
                // 화면이 꺼져 있으면 네이버를 기다리는 사이 폰이 잠들어 그대로 멈춘다
                val awake = context.getSystemService(PowerManager::class.java)
                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "smartnoti:subway")
                awake.acquire(AWAKE_LIMIT_MS)
                host.startListening()
                try {
                    block(boundIds(context).map { id ->
                        host.createView(context.applicationContext, id, manager.getAppWidgetInfo(id)) as RouteView
                    }.onEach { it.fit() })
                } finally {
                    host.stopListening()
                    if (awake.isHeld) awake.release()
                }
            }
        }
}

private class RouteHost(context: Context) : AppWidgetHost(context, SUBWAY_HOST_ID) {
    override fun onCreateView(context: Context, appWidgetId: Int, appWidget: AppWidgetProviderInfo?): AppWidgetHostView =
        RouteView(context)
}

/** 화면에 붙이지 않고 글자와 버튼만 쓰는 위젯 */
private class RouteView(context: Context) : AppWidgetHostView(context) {
    private val drawn = MutableStateFlow(0)

    // 경로가 처음 읽힌 것이 몇 번째로 그린 것인지
    private var readableFrom = Int.MAX_VALUE

    override fun updateAppWidget(remoteViews: RemoteViews?) {
        super.updateAppWidget(remoteViews)
        val count = drawn.value + 1
        if (readableFrom == Int.MAX_VALUE && route() != null) readableFrom = count
        drawn.value = count
    }

    /** 크기를 정해 두지 않으면 여러 모양 중 가장 작은 것이 골라져 버튼이 사라질 수 있다 */
    fun fit() {
        val density = resources.displayMetrics.density
        val width = (WIDGET_WIDTH_DP * density).toInt()
        val height = (WIDGET_HEIGHT_DP * density).toInt()
        measure(
            MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY)
        )
        layout(0, 0, width, height)
    }

    /** 다시 그려질 때마다 조건을 본다. 시간이 다 되면 그냥 돌아오고, 판단은 부른 쪽이 한다 */
    suspend fun awaitUntil(timeoutMs: Long, done: () -> Boolean) {
        withTimeoutOrNull(timeoutMs) { drawn.first { done() } }
    }

    /** 경로가 처음 읽힌 뒤에 다시 그려지고, 연달아 그리는 것까지 잠잠해지기를 기다린다 */
    suspend fun awaitRedraw() {
        withTimeoutOrNull(REDRAW_WAIT_MS) {
            drawn.first { it > readableFrom }
            do {
                val seen = drawn.value
                val more = withTimeoutOrNull(REDRAW_QUIET_MS) { drawn.first { it != seen } }
            } while (more != null)
        }
    }

    fun state() = subwayWidgetState(labels())

    fun hasButton() = state().let { it == SubwayWidgetState.Ready || it == SubwayWidgetState.Running }

    /** 위젯에 적힌 열차 시각과 갱신 시각. 다음 열차가 한 시간 넘게 남으면 네이버가 안내 대신 자기 화면을 띄운다 */
    fun times(): String = labels().filter { label -> label.any(Char::isDigit) }.distinct().joinToString(", ")

    fun route() = subwayRouteOf(labels())

    fun labels(): List<String> = shown(this).flatMap { it.ownLabels() }.toList()

    /** 문구가 맞는 자리에서 위로 올라가 처음 만나는 버튼을 부른다. 위젯 바깥은 보지 않는다 */
    fun press(matches: (String) -> Boolean): Boolean {
        val label = shown(this).firstOrNull { view -> view.ownLabels().any(matches) } ?: return false
        return generateSequence(label) { it.parent as? View }
            .takeWhile { it !== this }
            .firstOrNull { it.hasOnClickListeners() }
            ?.performClick() ?: false
    }

    private fun View.ownLabels() =
        listOfNotNull((this as? TextView)?.text?.toString(), contentDescription?.toString())

    private fun shown(view: View): Sequence<View> = sequence {
        if (view.visibility != View.VISIBLE) return@sequence
        yield(view)
        if (view is ViewGroup) for (index in 0 until view.childCount) yieldAll(shown(view.getChildAt(index)))
    }
}

/** 품은 위젯이 있으면 직접 부르고, 하나도 없을 때만 예전처럼 홈 화면의 위젯을 누른다 */
suspend fun startSubwayGuide(context: Context, action: Action.SubwayWidget): SubwayStart {
    if (SubwayWidgets.hasAny(context)) {
        val started = SubwayWidgets.start(context, action)
        // 시작을 불렀는데 켜지지 않았으면 네이버가 물음을 띄우고 멈춰 있을 수 있다
        return if (started.problem == null && !started.confirmed) answerStaleRoute() ?: started else started
    }
    val service = SubwayService.instance
        ?: return SubwayStart("앱에 네이버 지하철 위젯을 등록하거나 접근성 설정에서 지하철 위젯 안내를 켜 주세요")
    return SubwayStart(service.startWidget(action))
}

/**
 * 네이버가 안내 대신 띄운 출발 시각 물음에 답하고 안내가 켜지는지 본다.
 *
 * 위젯은 새로고침해도 고정한 경로의 열차 시각을 옛것으로 둘 때가 있다. 아침에 부르면 전날 오후 시각이
 * 남아 있어, 시작을 불러도 물음만 뜨고 안내는 켜지지 않았다.
 *
 * @return 답했으면 안내가 켜졌는지까지. 물음이 없었거나 접근성이 꺼져 있어 볼 수 없었으면 null
 */
internal suspend fun answerStaleRoute(): SubwayStart? {
    val service = SubwayService.instance ?: return null
    if (!service.answerStaleRoute()) return null
    val guiding = withTimeoutOrNull(GUIDE_WAIT_MS) {
        while (!isNaverGuiding()) delay(GUIDE_POLL_MS)
        true
    } ?: false
    TraceLog.add("지하철", "출발 시각 물음에 괜찮아요로 답함 · ${if (guiding) "안내 중" else "안내 꺼져 있음"}")
    // 켜진 것을 못 봤어도 다시 부르지 않는다. 늦게 켜진 안내를 도로 끄게 된다
    return SubwayStart(null, confirmed = guiding)
}
