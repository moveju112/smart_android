package com.wemade.smartnoti

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** WireGuard 터널을 켜고 끄려면 그 앱이 정한 권한이 있어야 브로드캐스트가 전달된다 */
const val WIREGUARD_PACKAGE = "com.wireguard.android"
const val WIREGUARD_PERMISSION = "com.wireguard.android.permission.CONTROL_TUNNELS"
const val WIREGUARD_RECEIVER = "com.wireguard.android.model.TunnelManager\$IntentReceiver"
const val ADGUARD_PACKAGE = "com.adguard.android"
const val ADGUARD_RECEIVER = "com.adguard.android.receiver.AutomationReceiver"

/** 화면을 돌릴 때 편집 중인 매크로를 잠깐 접어 두는 데 쓴다 */
internal val macroJson = Json { ignoreUnknownKeys = true }

/**
 * 매크로 하나 = 트리거 여러 개 + 액션 여러 개.
 * 트리거는 그중 아무거나 걸리면 돈다. 액션은 위에서 아래로 차례대로 실행한다.
 */
@Serializable
data class Macro(
    val id: Long,
    val name: String,
    val enabled: Boolean = true,
    /** 트리거 하나만 있던 옛 파일을 읽기 위해 남겨 둔다. 저장할 때는 [triggers]만 채운다 */
    val trigger: Trigger? = null,
    val triggers: List<Trigger> = emptyList(),
    val actions: List<Action> = emptyList(),
    /** 목록에서 묶어 두는 이름. 비어 있으면 어느 묶음에도 속하지 않는다 */
    val folder: String = "",
    /** 시작 조건이 풀릴 때(앱에서 나감, 연결이 끊김) 차례대로 실행한다 */
    val exitActions: List<Action> = emptyList()
)

/**
 * 이 매크로를 그대로 한 벌 더 만든다.
 *
 * 비슷한 매크로를 여러 개 두는 일이 잦다 — 앱만 다르고 나머지는 같은 알림 지우기 같은 것.
 * 복제본은 꺼 둔 채로 나온다. 똑같은 트리거가 둘이 한꺼번에 도는 일을 막으려는 것이다.
 */
fun Macro.duplicate(newId: Long): Macro = copy(
    id = newId,
    name = "$name 복사본",
    enabled = false
)

/** 옛 형식과 새 형식을 한 줄로 합친다 */
fun Macro.allTriggers(): List<Trigger> = triggers.ifEmpty { listOfNotNull(trigger) }

/** 첫 트리거. 화면에 한 줄로 적을 때 쓴다 */
fun Macro.firstTrigger(): Trigger? = allTriggers().firstOrNull()

/** 저장 형태를 새 형식으로 맞춘다 */
fun Macro.withTriggers(list: List<Trigger>): Macro = copy(trigger = null, triggers = list)

/**
 * 이 트리거로 시작한 상태가 끝나는 사건. 끝이 없는 트리거(알림, 도착)는 null.
 *
 * 앱 활성화는 자기 자신을 돌려준다 — 그 앱에서 나가는 것은 다른 앱이 앞에 오는 것으로 알아채므로
 * 엔진이 따로 본다.
 */
fun Trigger.release(): Trigger? = when (this) {
    is Trigger.AppActive -> this
    is Trigger.Bluetooth -> copy(connected = !connected)
    is Trigger.Wifi -> copy(connected = !connected)
    is Trigger.Notification, is Trigger.Arrival -> null
}

/** 풀릴 때 단계를 둘 수 있는 매크로인지 */
fun Macro.canRelease(): Boolean = allTriggers().any { it.release() != null }

@Serializable
sealed class Trigger {
    /** 알림이 뜰 때. text가 비면 그 앱의 모든 알림에 반응 */
    @Serializable
    data class Notification(
        val packageName: String = "",
        val appLabel: String = "",
        val text: String = ""
    ) : Trigger()

    @Serializable
    data class AppActive(
        val packageName: String = "",
        val appLabel: String = ""
    ) : Trigger()

    /** 블루투스 기기가 붙거나 떨어질 때 */
    @Serializable
    data class Bluetooth(
        val address: String = "",
        val deviceName: String = "",
        val connected: Boolean = true
    ) : Trigger()

    /** 와이파이가 붙거나 떨어질 때. 이름을 적으면 그 와이파이만 본다 */
    @Serializable
    data class Wifi(val connected: Boolean = true, val names: List<String> = emptyList()) : Trigger()

    /**
     * 시간대 안에서 장소 경계를 넘어올 때만, 시간대마다 한 번 실행한다. 요일은 월요일=1이다.
     *
     * restWifi는 집·회사처럼 나서기 전에 붙어 있는 와이파이다. 붙어 있는 동안은 위치를 보지 않는다.
     */
    @Serializable
    data class Arrival(
        val place: Condition.Place = Condition.Place(),
        val fromMinute: Int = 420,
        val toMinute: Int = 600,
        val days: Set<Int> = setOf(1, 2, 3, 4, 5),
        val restWifi: List<String> = emptyList()
    ) : Trigger()
}

@Serializable
sealed class Action {
    /** 사용자가 지하철로 저장한 네이버 위젯만 찾아 누른다 */
    @Serializable
    data class SubwayWidget(
        val departure: String = "",
        val destination: String = ""
    ) : Action()

    /**
     * 하루 한 번 켜는 「오늘의 버튼」을 서버에 직접 켜 달라고 한다. 이미 켜져 있으면 두고 간다.
     *
     * 켜면 그날은 되돌릴 수 없다. 그래서 켜도 되는 요일과 시간대를 단계 자신이 들고 있고,
     * 「지금 실행」으로는 켜지 않는다.
     */
    @Serializable
    data class DayButton(
        val address: String = "",
        val fromMinute: Int = 480,
        val toMinute: Int = 600,
        val days: Set<Int> = setOf(1, 2, 3, 4, 5)
    ) : Action()

    /** 지정한 앱의 알림을 지운다. text가 비면 그 앱 알림 전부 */
    @Serializable
    data class ClearNotification(
        val packageName: String = "",
        val appLabel: String = "",
        val text: String = ""
    ) : Action()

    /** 다른 앱에 브로드캐스트를 쏜다 (AdGuard 켜기/끄기 등) */
    @Serializable
    data class Broadcast(
        val packageName: String = "",
        val className: String = "",
        val action: String = "",
        val extraName: String = "",
        val extraValue: String = ""
    ) : Action()

    /** 다음 액션까지 기다린다 */
    @Serializable
    data class Delay(val seconds: Int = 5) : Action()

    /** 블루투스 기기 상태가 조건과 맞으면 멈춘다. 옛 매크로에만 남아 있다 ([StopUnless]로 대신한다) */
    @Serializable
    data class StopIfBluetooth(
        val address: String = "",
        val deviceName: String = "",
        val connected: Boolean = true
    ) : Action()

    /** 조건이 맞지 않으면 남은 액션을 실행하지 않고 멈춘다 */
    @Serializable
    data class StopUnless(val condition: Condition = Condition.Wifi()) : Action()

    /** 시작할 때 켜거나 끈 것을 그 전 상태로 돌린다. 풀릴 때 단계에서만 쓴다 */
    @Serializable
    data object Restore : Action()
}

/**
 * "이럴 때만 계속한다"를 적는 곳.
 *
 * 트리거는 일이 벌어진 순간을 잡고, 조건은 그 순간의 상태를 본다.
 * 둘을 합치면 "차에서 내렸고, 집이 아닐 때만" 같은 말이 된다.
 */
@Serializable
sealed class Condition {

    /** 그 기기가 붙어 있을 때만 (connected=false면 끊겨 있을 때만) */
    @Serializable
    data class Bluetooth(
        val address: String = "",
        val deviceName: String = "",
        val connected: Boolean = true
    ) : Condition()

    /** 와이파이에 붙어 있을 때만 */
    @Serializable
    data class Wifi(val connected: Boolean = true) : Condition()

    /**
     * 하루 중 이 시간대일 때만. 분 단위로 0(자정)부터 1439까지.
     * from이 to보다 크면 자정을 넘기는 구간이다 (23:00~07:00).
     */
    @Serializable
    data class TimeRange(
        val fromMinute: Int = 0,
        val toMinute: Int = 0,
        val inside: Boolean = true
    ) : Condition()

    /** 배터리가 이 범위일 때만. 충전 중인지도 함께 볼 수 있다 */
    @Serializable
    data class Battery(
        val atLeast: Int = 0,
        val atMost: Int = 100,
        val charging: Boolean? = null
    ) : Condition()

    /**
     * 이 자리 근처일 때만 (inside=false면 벗어나 있을 때만).
     *
     * 위치는 새로 잡지 않고 다른 앱이 이미 받아 둔 마지막 값을 읽는다.
     * 그래서 배터리를 쓰지 않지만, 값이 조금 묵을 수 있다.
     */
    @Serializable
    data class Place(
        val label: String = "",
        val latitude: Double = 0.0,
        val longitude: Double = 0.0,
        val radiusMeters: Int = 200,
        val inside: Boolean = true
    ) : Condition()
}

/** 조건 한 줄 요약 */
/**
 * 요약 문장의 한 토막.
 *
 * 이 앱의 요약은 「Tesla Model Y Why 블루투스 해제」처럼 사람이 고른 값과 앱이 붙인 문법이
 * 섞여 있다. 두 가지가 같은 무게로 보이면 자기가 정한 것이 무엇인지 알아보기 어렵다.
 * 문장 편집기는 채워진 칸에 색을 깔아 그 구별을 보여 주는데, 한 줄 요약에는 그럴 자리가 없다.
 * 그래서 토막으로 나눠 내보내고, 그리는 쪽이 값만 진하게 쓴다.
 *
 * 문자열이 아니라 토막을 정본으로 둔다 — summary()가 이걸 이어 붙여 만들어지므로
 * 둘이 어긋날 수 없다.
 */
sealed interface Part {
    val text: String

    /** 앱이 붙인 문법 — 「블루투스 해제」, 「알림 삭제」 */
    data class Plain(override val text: String) : Part

    /** 사람이 고르거나 적은 값 — 기기 이름, 앱 이름, 문구, 시간 */
    data class Value(override val text: String) : Part
}

/** 토막을 이어 한 줄로. 화면에 색을 못 쓰는 자리와 검사에서 쓴다 */
fun List<Part>.flat(): String = joinToString("") { it.text }

fun Condition.parts(): List<Part> = when (this) {
    is Condition.Bluetooth -> listOf(
        Part.Value(deviceName.ifBlank { address.ifBlank { "기기" } }),
        Part.Plain(" 가 " + if (connected) "붙어 있을 때만" else "끊겨 있을 때만")
    )
    is Condition.Wifi -> listOf(
        Part.Plain("와이파이에 " + if (connected) "붙어 있을 때만" else "붙어 있지 않을 때만")
    )
    is Condition.TimeRange -> listOf(
        Part.Value("${clockText(fromMinute)}~${clockText(toMinute)}"),
        Part.Plain(if (inside) " 사이일 때만" else " 를 벗어났을 때만")
    )
    is Condition.Battery -> buildList {
        add(Part.Plain("배터리 "))
        add(Part.Value("$atLeast~$atMost%"))
        when (charging) {
            true -> add(Part.Plain(", 충전 중"))
            false -> add(Part.Plain(", 충전 중이 아닐 때"))
            null -> {}
        }
        add(Part.Plain("일 때만"))
    }
    is Condition.Place -> listOf(
        Part.Value(label.ifBlank { "정한 자리" }),
        Part.Plain(" 에서 "),
        Part.Value("${radiusMeters}m"),
        Part.Plain(if (inside) " 안일 때만" else " 밖일 때만")
    )
}

fun Condition.summary(): String = parts().flat()

/** 분을 시:분으로 */
fun clockText(minuteOfDay: Int): String {
    val m = ((minuteOfDay % 1440) + 1440) % 1440
    return "%02d:%02d".format(m / 60, m % 60)
}

/**
 * 알림 지우기 규칙 — "이 앱에 이 문구가 뜨면 N초 뒤 지운다".
 *
 * 쓰던 매크로 대부분이 이 한 가지 모양이었다. 저장 형태는 그대로 트리거+액션이고,
 * 이건 그 모양을 알아보고 한 장짜리 화면으로 다루기 위한 창구다.
 */
data class ClearRule(
    val packageName: String = "",
    val appLabel: String = "",
    val text: String = "",
    val seconds: Int = 0
)

/** 이 매크로가 알림 지우기 한 장으로 다룰 수 있는 모양인지. 아니면 null */
fun Macro.asClearRule(): ClearRule? {
    // 트리거가 여럿이면 한 문장으로 접을 수 없다
    if (allTriggers().size > 1) return null
    // 풀릴 때 단계는 한 장짜리 화면에 자리가 없다
    if (exitActions.isNotEmpty()) return null
    val trig = firstTrigger() as? Trigger.Notification ?: return null
    val clear = actions.lastOrNull() as? Action.ClearNotification ?: return null
    // 앞에 올 수 있는 건 대기 하나뿐. 그 이상 엮여 있으면 직접 짜기로 다룬다
    val head = actions.dropLast(1)
    val seconds = when {
        head.isEmpty() -> 0
        head.size == 1 -> (head[0] as? Action.Delay)?.seconds ?: return null
        else -> return null
    }
    if (trig.packageName != clear.packageName) return null
    // 트리거 문구가 비어 있던 옛 매크로도 받아 준다. 저장할 때 삭제 문구로 맞춰진다
    if (trig.text.isNotBlank() && trig.text != clear.text) return null
    return ClearRule(
        packageName = clear.packageName,
        appLabel = clear.appLabel.ifBlank { trig.appLabel },
        text = clear.text,
        seconds = seconds
    )
}

/**
 * 규칙을 트리거+액션으로 되편다.
 * 트리거 문구를 삭제 문구와 같게 맞춰, 상관없는 알림에 매크로가 헛도는 일을 없앤다.
 */
fun Macro.withClearRule(rule: ClearRule): Macro = withTriggers(
    listOf(Trigger.Notification(rule.packageName, rule.appLabel, rule.text))
).copy(
    actions = buildList {
        if (rule.seconds > 0) add(Action.Delay(rule.seconds))
        add(
            Action.ClearNotification(
                packageName = rule.packageName,
                appLabel = rule.appLabel,
                text = rule.text
            )
        )
    }
)

/** 목록에 뿌릴 한 줄 — 어느 앱의 무슨 문구를 언제 지우는지 */
fun ClearRule.parts(): List<Part> = buildList {
    add(Part.Value(appLabel.ifBlank { packageName.ifBlank { "모든 앱" } }))
    add(Part.Plain(" · "))
    if (text.isBlank()) add(Part.Plain("알림 전부")) else add(Part.Value("\u201C$text\u201D"))
    add(Part.Plain(" · "))
    if (seconds > 0) {
        add(Part.Value(humanSeconds(seconds)))
        add(Part.Plain(" 뒤 지움"))
    } else {
        add(Part.Plain("바로 지움"))
    }
}

fun ClearRule.summary(): String = parts().flat()

/**
 * 이 매크로가 무엇을 하는지 한 줄로.
 * 설정을 만지는 동안 결과가 바로 보이게 하려는 것이다 — 저장하고 목록에 가서야 알 일이 아니다.
 */
fun Macro.oneLine(): String = asClearRule()?.summary()
    ?: (allTriggers().joinToString(" 또는 ") { it.summary() }.ifBlank { "언제인지 안 정함" } +
        (if (actions.isEmpty()) " · 하는 일 없음" else " · " + actions.joinToString(", ") { it.summary() }) +
        (if (exitActions.isEmpty()) "" else " · 풀리면 " + exitActions.joinToString(", ") { it.summary() }))

/**
 * 1800초가 몇 분인지 사람이 세지 않게 한다.
 * 한 시간이 넘으면 분으로 적지 않는다 — "10030분"은 읽어도 얼마인지 모른다.
 */
fun humanSeconds(seconds: Int): String = when {
    seconds <= 0 -> "기다리지 않음"
    seconds < 60 -> "${seconds}초"
    seconds < 3600 -> {
        val minutes = seconds / 60
        val rest = seconds % 60
        if (rest == 0) "${minutes}분" else "${minutes}분 ${rest}초"
    }
    else -> {
        val hours = seconds / 3600
        val minutes = (seconds % 3600) / 60
        if (minutes == 0) "${hours}시간" else "${hours}시간 ${minutes}분"
    }
}

/** 지금 떠 있는 알림 한 줄 */
data class NotificationPeek(
    val packageName: String,
    val appLabel: String,
    val title: String,
    val text: String,
    val clearable: Boolean
)

/** 알림 텍스트 매칭 — 조건이 비었으면 통과, 아니면 대소문자 무시 포함 검사 */
fun matchesText(needle: String, haystack: List<String?>): Boolean {
    if (needle.isBlank()) return true
    return haystack.any { it != null && it.contains(needle, ignoreCase = true) }
}

fun matchesText(needle: String, vararg haystack: String?): Boolean =
    matchesText(needle, haystack.toList())

/** 매크로 목록 화면에 뿌릴 한 줄 요약 */
fun Trigger.parts(): List<Part> = when (this) {
    is Trigger.AppActive -> listOf(
        Part.Value(appLabel.ifBlank { packageName.ifBlank { "대상 앱 선택" } }),
        Part.Plain(" 활성화")
    )
    is Trigger.Notification -> buildList {
        add(Part.Value(appLabel.ifBlank { packageName.ifBlank { "모든 앱" } }))
        add(Part.Plain(" 알림"))
        if (text.isNotBlank()) {
            add(Part.Plain(" "))
            add(Part.Value("\u201C$text\u201D"))
        }
    }
    is Trigger.Bluetooth -> listOf(
        Part.Value(deviceName.ifBlank { address.ifBlank { "모든 기기" } }),
        Part.Plain(" 블루투스 " + if (connected) "연결" else "해제")
    )
    is Trigger.Wifi -> buildList {
        val wanted = wantedNames()
        if (wanted.isNotEmpty()) add(Part.Value(wanted.joinToString(", ")))
        add(Part.Plain((if (wanted.isEmpty()) "" else " ") + "와이파이 " + if (connected) "연결" else "해제"))
    }
    is Trigger.Arrival -> listOf(
        Part.Value(place.label.ifBlank { "지정 장소" }),
        Part.Plain(" 도착 · "),
        Part.Value("${clockText(fromMinute)}~${clockText(toMinute)}"),
        Part.Plain(" · " + daysText(days))
    )
}

private fun daysText(days: Set<Int>): String =
    days.sorted().joinToString(" ") { listOf("월", "화", "수", "목", "금", "토", "일").getOrElse(it - 1) { "?" } }

fun Trigger.summary(): String = parts().flat()

fun Action.parts(): List<Part> = when (this) {
    is Action.SubwayWidget -> listOf(
        Part.Plain("지하철 안내 · "), Part.Value(departure.ifBlank { "출발역" }),
        Part.Plain(" → "), Part.Value(destination.ifBlank { "도착역" })
    )
    is Action.DayButton -> listOf(
        Part.Plain("오늘의 버튼 켜기 · "),
        Part.Value("${clockText(fromMinute)}~${clockText(toMinute)}"),
        Part.Plain(" · " + daysText(days))
    )
    is Action.ClearNotification -> buildList {
        add(Part.Value(appLabel.ifBlank { packageName.ifBlank { "모든 앱" } }))
        add(Part.Plain(" 알림 삭제"))
        if (text.isNotBlank()) {
            add(Part.Plain(" "))
            add(Part.Value("\u201C$text\u201D"))
        }
    }
    is Action.Broadcast -> broadcastParts()
    is Action.Delay ->
        if (seconds <= 0) listOf(Part.Plain("기다리지 않음"))
        else listOf(Part.Value(humanSeconds(seconds)), Part.Plain(" 대기"))
    is Action.StopIfBluetooth -> listOf(
        Part.Value(deviceName.ifBlank { address.ifBlank { "기기" } }),
        Part.Plain(" " + (if (connected) "연결됐으면" else "끊겼으면") + " 중단")
    )
    is Action.StopUnless -> condition.parts()
    is Action.Restore -> listOf(Part.Plain("원래대로 되돌리기"))
}

fun Action.summary(): String = parts().flat()

/**
 * 이름 뒤에 붙일 조사 — 받침이 있으면 "과", 없으면 "와".
 *
 * 매크로 이름은 사람이 적는 것이라 무엇이 올지 모른다. 조사를 고정하면 문장이 어색해진다.
 */
fun String.andParticle(): String {
    val last = lastOrNull() ?: return "와"
    val hangul = last.code in 0xAC00..0xD7A3
    return if (hangul && (last.code - 0xAC00) % 28 != 0) "과" else "와"
}

/**
 * 카드 아래에 붙는 상태 한 줄.
 *
 * 이 앱은 사람이 안 볼 때 일을 한다. 그래서 목록이 구성만 보여 주면 "무장됐는지"에 답을 못 한다.
 * 대기 중인 것이 먼저다 — 그것이 지금 살아 있는 약속이니까. 그다음이 마지막 결과다.
 *
 * 세 토막으로 나눠 준다. 이 앱은 기계값에만 고정폭을 쓰므로 시각만 따로 떼어 놓아야 한다.
 *
 * @param lead 시각 앞에 붙는 사람 말 — 「어제」처럼. 없으면 빈 문자열
 * @param stamp 시각. 여기만 고정폭으로 그린다
 * @param tail 시각 뒤에 붙는 사람 말 — 「실행」·「이어서 함」
 */
data class StatusText(val lead: String, val stamp: String, val tail: String) {
    /** 한 줄로 이어 붙인 것. 검사와 읽어 주기에 쓴다 */
    val plain: String get() = listOf(lead, stamp, tail).filter { it.isNotBlank() }.joinToString(" ")
}

fun statusLine(
    nowMillis: Long,
    dueAtMillis: Long?,
    lastAtMillis: Long?,
    lastOutcome: MacroHistory.Outcome?
): StatusText {
    // 1. 이어질 예정이 있으면 그것이 지금 가장 중요한 사실이다
    if (dueAtMillis != null) {
        val (lead, stamp) = whenParts(nowMillis, dueAtMillis)
        return StatusText(lead, stamp, "이어서 함")
    }

    // 2. 없으면 마지막으로 무엇을 했는지
    if (lastAtMillis == null || lastOutcome == null) return StatusText("", "", "아직 안 돎")
    val tail = when (lastOutcome) {
        MacroHistory.Outcome.Ran -> "실행"
        MacroHistory.Outcome.Stopped -> "조건 안 맞아 멈춤"
        MacroHistory.Outcome.Failed -> "실패"
    }
    val (lead, stamp) = whenParts(nowMillis, lastAtMillis)
    return StatusText(lead, stamp, tail)
}

/** 오늘이면 시각만, 어제·내일이면 그 말을 앞에 두고, 그보다 멀면 날짜까지 시각 쪽에 붙인다 */
private fun whenParts(nowMillis: Long, atMillis: Long): Pair<String, String> {
    val zone = java.time.ZoneId.systemDefault()
    val now = java.time.Instant.ofEpochMilli(nowMillis).atZone(zone).toLocalDate()
    val at = java.time.Instant.ofEpochMilli(atMillis).atZone(zone)
    val clock = at.format(java.time.format.DateTimeFormatter.ofPattern("HH:mm"))
    return when (at.toLocalDate()) {
        now -> "" to clock
        now.minusDays(1) -> "어제" to clock
        now.plusDays(1) -> "내일" to clock
        else -> "" to (at.format(java.time.format.DateTimeFormatter.ofPattern("MM-dd")) + " " + clock)
    }
}


/**
 * 자주 쓰는 브로드캐스트.
 *
 * 이 앱이 하는 일의 절반이 브로드캐스트인데, 지금까지는 네 칸을 손으로 적어 넣어야 했다.
 * 한 글자만 달라도 신호는 조용히 버려지고, 참고할 곳은 이 저장소의 README뿐이었다.
 * 아는 것은 앱이 채우고, 사람은 자기만 아는 값 하나만 적게 한다.
 */
data class BroadcastPreset(
    val label: String,
    val hint: String,
    val action: Action.Broadcast
)

val broadcastPresets = listOf(
    BroadcastPreset(
        "WireGuard 터널 켜기", "터널 이름만 적으면 됩니다",
        Action.Broadcast(
            packageName = WIREGUARD_PACKAGE,
            className = WIREGUARD_RECEIVER,
            action = "com.wireguard.android.action.SET_TUNNEL_UP",
            extraName = "tunnel"
        )
    ),
    BroadcastPreset(
        "WireGuard 터널 끄기", "터널 이름만 적으면 됩니다",
        Action.Broadcast(
            packageName = WIREGUARD_PACKAGE,
            className = WIREGUARD_RECEIVER,
            action = "com.wireguard.android.action.SET_TUNNEL_DOWN",
            extraName = "tunnel"
        )
    ),
    BroadcastPreset(
        "AdGuard 보호 켜기", "AdGuard 자동화 비밀번호를 적으세요",
        Action.Broadcast(
            packageName = ADGUARD_PACKAGE,
            className = ADGUARD_RECEIVER,
            action = "start",
            extraName = "password"
        )
    ),
    BroadcastPreset(
        "AdGuard 보호 끄기", "AdGuard 자동화 비밀번호를 적으세요",
        Action.Broadcast(
            packageName = ADGUARD_PACKAGE,
            className = ADGUARD_RECEIVER,
            action = "stop",
            extraName = "password"
        )
    )
)

/**
 * 켜기·끄기 짝으로 다루는 앱.
 *
 * 브로드캐스트 네 칸은 앱이 알고 있고, 사람이 정할 것은 켤지 끌지와 값 하나뿐이다.
 * 단계 목록에도 이 이름으로 보인다 — 「브로드캐스트」는 무엇을 하는지 말해 주지 않는다.
 */
data class AppToggle(
    val label: String,
    val valueLabel: String,
    val on: BroadcastPreset,
    val off: BroadcastPreset,
    /** 켜지면 늘 안드로이드 VPN으로 잡히는지. 아니면 VPN이 없다는 것만으로 꺼져 있다고 단정하지 않는다 */
    val alwaysVpn: Boolean
) {
    fun action(turnOn: Boolean): Action.Broadcast = (if (turnOn) on else off).action
}

val appToggles = listOf(
    AppToggle("WireGuard 터널", "터널 이름", broadcastPresets[0], broadcastPresets[1], alwaysVpn = true),
    // AdGuard는 VPN 없이 도는 방식도 있다. 켜질 때 VPN 주소를 한 번 본 뒤부터 상태를 판단한다
    AppToggle("AdGuard 보호", "자동화 비밀번호", broadcastPresets[2], broadcastPresets[3], alwaysVpn = false)
)

/** 이 브로드캐스트가 어느 앱을 켜는지 끄는지. 직접 적은 것이면 null */
fun Action.Broadcast.toggle(): Pair<AppToggle, Boolean>? = appToggles.firstNotNullOfOrNull { t ->
    when {
        matches(t.on) -> t to true
        matches(t.off) -> t to false
        else -> null
    }
}

/** 켜기는 끄기로, 끄기는 켜기로. 적어 둔 값은 그대로 둔다 */
fun Action.Broadcast.flipped(): Action.Broadcast? =
    toggle()?.let { (t, on) -> withPreset(if (on) t.off else t.on) }

/** 프리셋을 지금 값에 얹는다. 추가값 이름이 같으면 이미 적어 둔 값은 남긴다 — 켜기↔끄기를 바꿔도 터널 이름은 그대로다 */
fun Action.Broadcast.withPreset(preset: BroadcastPreset): Action.Broadcast =
    preset.action.copy(extraValue = if (preset.action.extraName == extraName) extraValue else "")

/** 지금 값이 이 프리셋과 같은 일을 하는지 */
fun Action.Broadcast.matches(preset: BroadcastPreset): Boolean =
    packageName == preset.action.packageName && action == preset.action.action

/**
 * 추가값 이름이 비밀을 뜻하는지.
 *
 * AdGuard 자동화는 비밀번호를 브로드캐스트로 받는다. 그 값이 편집 화면과 목록에 평문으로
 * 찍히고 있었다 — 화면을 남에게 보여 주는 순간 새어 나간다.
 */
fun isSecretExtra(extraName: String): Boolean {
    val name = extraName.lowercase()
    return listOf("password", "passwd", "pass", "pw", "secret", "token", "key", "pin")
        .any { name.contains(it) }
}

/** 사람이 읽는 브로드캐스트 한 줄. 아는 것이면 무엇을 하는지로, 모르면 액션 이름으로 */
private fun Action.Broadcast.broadcastParts(): List<Part> = buildList {
    val known = broadcastPresets.firstOrNull { matches(it) }
    if (known != null) {
        // 프리셋 이름은 앱이 붙인 말이다. 사람이 정한 것은 그 뒤의 값 하나뿐이다
        add(Part.Plain(known.label))
    } else {
        add(Part.Plain("인텐트 "))
        add(Part.Value(action.ifBlank { className.ifBlank { packageName } }))
    }
    // 비밀값은 목록에도 내보내지 않는다
    if (extraValue.isNotBlank() && !isSecretExtra(extraName)) {
        add(Part.Plain(" · "))
        add(Part.Value(extraValue))
    }
}


/**
 * 저장하면 안 되는 이유. 없으면 null.
 *
 * 경고만 띄우고 저장을 막지 않으면 "영원히 여기서 멈추는 매크로"가 만들어진다.
 * 사람은 경고를 읽고도 저장 버튼을 누른다 — 그게 잘못이 아니라, 막지 않은 쪽이 잘못이다.
 */
fun Macro.saveProblem(): String? {
    if (allTriggers().any { it is Trigger.AppActive && it.packageName.isBlank() }) {
        return "활성화를 감지할 앱을 선택해 주세요."
    }
    allTriggers().filterIsInstance<Trigger.Arrival>().forEach {
        if (it.days.isEmpty() || it.days.any { day -> day !in 1..7 }) return "실행할 요일을 골라 주세요."
        if (it.fromMinute !in 0..1439 || it.toMinute !in 0..1439) return "시간대를 확인해 주세요."
        if (!it.place.latitude.isFinite() || it.place.latitude !in -90.0..90.0 ||
            !it.place.longitude.isFinite() || it.place.longitude !in -180.0..180.0 ||
            (it.place.latitude == 0.0 && it.place.longitude == 0.0) || it.place.radiusMeters < 20
        ) return "도착 장소와 반경을 정해 주세요."
    }
    (actions + exitActions).filterIsInstance<Action.SubwayWidget>().forEach {
        if (it.departure.isBlank() || it.destination.isBlank() ||
            it.departure.trim() == it.destination.trim()
        ) return "위젯에 표시된 서로 다른 출발역과 도착역을 적어 주세요."
    }
    if (exitActions.any { it is Action.DayButton }) return "오늘의 버튼 켜기는 풀릴 때 단계에 넣을 수 없어요."
    actions.filterIsInstance<Action.DayButton>().forEach {
        if (dayButtonUrl(it.address) == null) return "오늘의 버튼 주소를 https://로 시작하는 사이트 주소로 적어 주세요."
        if (it.days.isEmpty() || it.days.any { day -> day !in 1..7 }) return "버튼을 켤 요일을 골라 주세요."
        if (it.fromMinute !in 0..1439 || it.toMinute !in 0..1439) return "시간대를 확인해 주세요."
        // 켜면 그날은 되돌릴 수 없다. 아무 데서나 걸리는 조건에는 묶지 못하게 한다
        if (allTriggers().isEmpty() || allTriggers().any { t ->
                t !is Trigger.Wifi || !t.connected || t.wantedNames().isEmpty()
            }) return "오늘의 버튼은 이름을 적은 와이파이가 연결될 때만 쓸 수 있어요."
    }
    if (exitActions.isNotEmpty() && !canRelease()) {
        return "풀릴 때 단계는 앱·블루투스·와이파이 조건에만 쓸 수 있어요. 풀릴 때 단계를 빼 주세요."
    }
    if (Action.Restore in actions) return "원래대로 되돌리기는 풀릴 때 단계에만 넣을 수 있어요."
    // 이름이 비면 신호는 가지만 받는 앱이 조용히 버린다
    (actions + exitActions).filterIsInstance<Action.Broadcast>().forEach {
        val toggle = it.toggle() ?: return@forEach
        if (it.extraValue.isBlank()) return toggle.first.label + "의 " + toggle.first.valueLabel + " 칸을 채워 주세요."
    }
    val conditions = (actions + exitActions).mapNotNull { (it as? Action.StopUnless)?.condition }
    conditions.forEach { condition ->
        if (condition is Condition.Battery && condition.atLeast > condition.atMost) {
            return "배터리 조건의 최소가 최대보다 큽니다. 이대로면 이 매크로는 늘 거기서 멈춥니다."
        }
    }
    return null
}
