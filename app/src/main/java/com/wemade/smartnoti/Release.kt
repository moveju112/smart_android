package com.wemade.smartnoti

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

/** 앱에서 나갔다가 이 안에 돌아오면 나간 적이 없던 것으로 본다. 로그인 창·권한 창을 잠깐 거치는 일이 흔하다 */
const val LEAVE_GRACE_MILLIS = 5_000L

/**
 * 시작 조건이 걸린 채로 있는 매크로.
 *
 * 테슬라 앱을 켤 때 터널을 켰다면, 나갈 때 무엇을 되돌릴지는 켤 때만 안다.
 * 그 사이 안드로이드가 엔진을 정리해도 잊으면 안 되므로 파일에 적어 둔다.
 *
 * @param trigger 걸린 시작 조건. 이것이 풀리는 사건을 기다린다
 * @param undo 풀릴 때 「원래대로 되돌리기」가 보낼 것. 실제로 상태를 바꾼 단계만 들어 있다
 */
@Serializable
data class OpenRun(
    val trigger: Trigger,
    val undo: List<Action.Broadcast> = emptyList(),
    val since: Long = 0,
    /** 풀릴 때 단계가 돌고 있다. 그사이 다른 앱으로 옮겨도 다시 풀지 않고, 돌아오면 거둔다 */
    val releasing: Boolean = false
)

object OpenRuns {
    private const val PREFS = "open_runs"

    fun get(context: Context, macroId: Long): OpenRun? =
        prefs(context).getString(macroId.toString(), null)?.let {
            runCatching { macroJson.decodeFromString<OpenRun>(it) }.getOrNull()
        }

    fun all(context: Context): Map<Long, OpenRun> = prefs(context).all.mapNotNull { (key, value) ->
        val id = key.toLongOrNull() ?: return@mapNotNull null
        val run = runCatching { macroJson.decodeFromString<OpenRun>(value as String) }.getOrNull()
            ?: return@mapNotNull null
        id to run
    }.toMap()

    fun put(context: Context, macroId: Long, run: OpenRun) {
        prefs(context).edit().putString(macroId.toString(), macroJson.encodeToString(run)).commit()
    }

    /** 바꾼 것을 하나 더 적는다. 걸린 상태가 아니면 적지 않는다 — 「지금 실행」은 되돌릴 약속이 없다 */
    fun addUndo(context: Context, macroId: Long, undo: Action.Broadcast) {
        val run = get(context, macroId) ?: return
        put(context, macroId, run.copy(undo = run.undo + undo))
    }

    /** 매크로를 끄거나 지울 때도 부른다. 꺼 둔 매크로가 나중에 무언가를 되돌리면 안 된다 */
    fun drop(context: Context, macroId: Long) {
        prefs(context).edit().remove(macroId.toString()).commit()
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}

/**
 * 지금 켜져 있는 VPN의 주소들. 없으면 빈 집합.
 *
 * WireGuard는 터널이 켜졌는지 다른 앱에 알려 주지 않는다(받는 신호는 켜기·끄기·새로 고침뿐).
 * 안드로이드도 VPN 주인과 세션 이름은 가린다. 주소만은 보이므로, 그 주소로 어느 터널인지 알아본다.
 */
@Suppress("DEPRECATION")
internal fun Context.vpnAddresses(): Set<String> {
    val cm = getSystemService(ConnectivityManager::class.java) ?: return emptySet()
    return runCatching {
        cm.allNetworks
            .filter { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true }
            .flatMap { cm.getLinkProperties(it)?.linkAddresses.orEmpty() }
            .map { it.address }
            .filterNot { it.isLinkLocalAddress }
            .mapNotNull { it.hostAddress }
            .toSet()
    }.getOrDefault(emptySet())
}

/**
 * 켜고 끄는 대상마다 한 번 본 VPN 주소.
 *
 * 다른 VPN(AdGuard 등)이 켜져 있을 때 그것을 이 터널로 착각하지 않으려면 이 터널의 주소를 알아야 한다.
 * 앱이 켜기를 보낸 뒤 새로 나타난 주소, 끄기를 보낸 뒤 사라진 주소를 그 대상의 것으로 적는다.
 */
object VpnMarks {
    private const val PREFS = "vpn_marks"

    fun get(context: Context, key: String): Set<String>? =
        prefs(context).getStringSet(key, null)?.takeIf { it.isNotEmpty() }

    fun put(context: Context, key: String, addresses: Set<String>) {
        if (addresses.isEmpty()) return
        prefs(context).edit().putStringSet(key, addresses).apply()
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}

/** 대상 하나를 가리키는 이름. 비밀번호는 이름에 넣지 않는다 */
internal fun Action.Broadcast.vpnKey(): String =
    packageName + "|" + if (isSecretExtra(extraName)) "" else extraValue

/**
 * 이 대상이 지금 켜져 있는지. 모르면 null.
 *
 * 켜지면 늘 VPN이 되는 대상은 VPN이 하나도 없으면 꺼져 있는 것이 확실하다. VPN이 있는데 이 대상의 주소를 아직 본 적이 없으면
 * 다른 앱의 VPN일 수 있어 모른다고 답한다.
 */
internal fun isTargetOn(now: Set<String>, mark: Set<String>?, alwaysVpn: Boolean): Boolean? = when {
    now.isEmpty() -> if (alwaysVpn || mark != null) false else null
    mark == null -> null
    else -> now.any { it in mark }
}

/**
 * 켜기·끄기를 보내기 전 상태를 보고, 풀릴 때 보낼 것을 정한다. 되돌릴 일이 없으면 null.
 *
 * 원래 켜져 있었으면 켜기를 되돌리지 않는다. 확실하지 않으면 건드리지 않는다 —
 * 사람이 켜 둔 터널을 앱이 꺼 버리는 쪽이 덜 켜 두는 쪽보다 나쁘다.
 */
internal fun undoFor(action: Action.Broadcast, wasOn: Boolean?): Action.Broadcast? {
    val (_, turnsOn) = action.toggle() ?: return null
    return when {
        wasOn == null -> null
        turnsOn && !wasOn -> action.flipped()
        !turnsOn && wasOn -> action.flipped()
        else -> null
    }
}

/** 보낸 뒤 달라진 주소에서 이 대상의 주소를 읽는다. 알아낼 수 없으면 빈 집합 */
internal fun learnedMark(turnsOn: Boolean, before: Set<String>, after: Set<String>): Set<String> =
    if (turnsOn) after - before else before - after
