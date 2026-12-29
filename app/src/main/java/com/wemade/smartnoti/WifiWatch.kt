package com.wemade.smartnoti

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiInfo
import android.os.Build
import androidx.annotation.RequiresApi

/** 지금 와이파이 상태. 이름은 아직 읽지 못했거나 위치 권한이 없으면 null이다 */
internal data class WifiState(val up: Boolean = false, val name: String? = null)

/** 적어 둔 이름에서 빈 줄을 뺀 것. 비어 있으면 모든 와이파이를 뜻한다 */
internal fun Trigger.Wifi.wantedNames(): List<String> = names.withoutBlanks()

internal fun List<String>.withoutBlanks(): List<String> = map { it.trim() }.filter { it.isNotEmpty() }

/** 지금이 이 트리거가 말하는 상태인가. 이름을 봐야 하는데 아직 모르면 null이다 */
internal fun Trigger.Wifi.holds(state: WifiState): Boolean? {
    val wanted = wantedNames()
    val on = when {
        !state.up -> false
        wanted.isEmpty() -> true
        state.name == null -> return null
        else -> state.name in wanted
    }
    return on == connected
}

/**
 * 이 변화로 방금 그 상태가 되었는가.
 *
 * 붙은 직후에는 이름을 모른다. 그 틈을 「끊겨 있었음」으로 보아야 이름을 안 순간에 연결로 걸리고,
 * 끊김 트리거는 다른 와이파이에 붙었다는 이유로 걸리지 않는다.
 */
internal fun Trigger.Wifi.reachedBy(before: WifiState, now: WifiState): Boolean =
    holds(now) == true && !(holds(before) ?: !connected)

/** 시스템은 이름을 따옴표로 감싸 준다. 읽을 권한이 없으면 따옴표 없이 <unknown ssid>가 온다 */
internal fun ssidName(raw: String): String? =
    raw.takeIf { it.length > 2 && it.startsWith('"') && it.endsWith('"') }?.let { it.substring(1, it.length - 1) }

/**
 * 와이파이가 붙고 떨어지는 것과 그 이름을 지켜본다.
 *
 * 엔진이 떴을 때 이미 붙어 있던 와이파이는 사건이 아니다. 이름을 알게 되면 [onSeen]만 부르고,
 * 그 뒤에 실제로 달라진 것만 [onChange]로 넘긴다.
 */
internal class WifiWatch(
    private val onSeen: () -> Unit,
    private val onChange: (before: WifiState, now: WifiState) -> Unit
) {
    @Volatile
    var state = WifiState()
        private set

    private var current: Network? = null
    private var named: Network? = null   // 이름을 읽은 망. 망이 바뀌면 옛 이름을 물려받지 않는다
    private var seeding = false
    private var callback: ConnectivityManager.NetworkCallback? = null

    fun start(manager: ConnectivityManager) {
        stop(manager)
        val up = manager.getNetworkCapabilities(manager.activeNetwork)
            ?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        state = WifiState(up)
        seeding = up
        val request = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build()
        // 이름은 위치 정보로 다뤄진다. 안드로이드 12부터는 받겠다고 말해야 가리지 않고 준다
        callback = (if (Build.VERSION.SDK_INT >= 31) Callback(ConnectivityManager.NetworkCallback.FLAG_INCLUDE_LOCATION_INFO)
        else Callback()).also { manager.registerNetworkCallback(request, it) }
    }

    fun stop(manager: ConnectivityManager) {
        callback?.let { runCatching { manager.unregisterNetworkCallback(it) } }
        callback = null
        current = null
        named = null
    }

    private fun move(now: WifiState) {
        val before = state
        if (now == before) return
        state = now
        onChange(before, now)
    }

    private inner class Callback : ConnectivityManager.NetworkCallback {
        constructor() : super()

        @RequiresApi(31)
        constructor(flags: Int) : super(flags)

        override fun onAvailable(network: Network) {
            current = network
            if (!state.up) move(WifiState(up = true))
        }

        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            if (network != current) return
            val name = readName(capabilities) ?: state.name.takeIf { named == network }
            named = network
            if (seeding && name != null) {
                seeding = false
                state = WifiState(up = true, name = name)
                onSeen()
            } else {
                move(WifiState(up = true, name = name))
            }
        }

        override fun onLost(network: Network) {
            if (network != current) return
            current = null
            seeding = false
            move(WifiState())
        }
    }

    private fun readName(capabilities: NetworkCapabilities): String? {
        if (Build.VERSION.SDK_INT < 31) return null
        return (capabilities.transportInfo as? WifiInfo)?.ssid?.let(::ssidName)
    }
}
