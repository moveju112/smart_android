package com.wemade.smartnoti

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.net.ConnectivityManager
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.atomic.AtomicInteger

/**
 * 매크로 엔진. 알림 리스너가 시스템에 상시 물려 있으므로 블루투스·와이파이 감시도 여기에 얹는다.
 * 지하철 위젯 클릭만 별도의 사용자 승인 접근성 서비스에 맡긴다.
 */
class MacroService : NotificationListenerService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val running = mutableMapOf<Long, Job>()   // 실행 중인 매크로 (중복 실행 방지)
    private val connectedDevices = mutableSetOf<String>()   // 지금 붙어 있는 블루투스 기기 주소
    private var connectivity: ConnectivityManager? = null
    private var seeded = false   // 붙어 있는 기기를 한 번이라도 물어봤는지
    private val arrivalMonitor by lazy { ArrivalMonitor(this, { wifi.state.name }) { launchMacro(it, force = false) } }
    private var arrivalJob: Job? = null
    private var appJob: Job? = null

    /** 권한 변경과 감시 알람이 같은 위치 구독 갱신 경로를 사용한다 */
    fun refreshArrival() { arrivalMonitor.refresh() }

    /** 곧 지하철 안내를 켤 시간이면 위젯이 비어 있지 않은지 미리 본다 */
    fun prepareSubway() {
        val now = java.time.LocalDateTime.now()
        val soon = MacroStore.macros.value.any { macro ->
            macro.enabled && macro.actions.any { it is Action.SubwayWidget } &&
                macro.allTriggers().any { it is Trigger.Arrival && it.isWatched(now) }
        }
        if (soon) scope.launch { fillSubway() }
    }

    /** 역에 도착하기 전에 알아야 고칠 수 있다. 같은 이유는 엔진이 떠 있는 동안 한 번만 알린다 */
    private suspend fun fillSubway(changed: Boolean = false) {
        val users = MacroStore.macros.value.filter { macro -> macro.enabled && macro.actions.any { it is Action.SubwayWidget } }
        if (users.isEmpty()) return
        val problem = SubwayWidgets.prepare(this)
        if (problem == subwayProblem && !changed) return
        subwayProblem = problem
        if (problem != null) RunLog.add("지하철 위젯 준비 안 됨 · $problem")
        users.forEach { if (problem != null) Notify.failed(this, it, problem) else Notify.clearFailed(this, it) }
    }

    private var subwayProblem: String? = null

    /**
     * 품은 지하철 위젯의 상태가 지난번과 달라졌으면 그때를 적고 바로 되살려 본다.
     *
     * 네이버는 사람이 건드리지 않아도 위젯의 경로를 잃는다. 언제 잃는지 알아야 까닭을 좁힐 수 있어
     * 네이버 지도의 버전과 업데이트 시각, 폰을 켠 뒤 지난 시간을 함께 남긴다.
     */
    fun watchSubway() {
        if (MacroStore.macros.value.none { macro -> macro.enabled && macro.actions.any { it is Action.SubwayWidget } }) return
        scope.launch {
            if (!SubwayWidgets.hasAny(this@MacroService)) return@launch
            val now = SubwayWidgets.conditions(this@MacroService)
            val prefs = getSharedPreferences("subway_watch", Context.MODE_PRIVATE)
            val before = prefs.getString("condition", null)
            val seenAt = prefs.getLong("at", 0L)
            prefs.edit().putString("condition", now).putLong("at", System.currentTimeMillis()).apply()
            if (now == before) return@launch
            val naver = runCatching {
                packageManager.getPackageInfo(NAVER_MAP, 0).let { "${it.versionName} (${clock(it.lastUpdateTime)} 설치)" }
            }.getOrDefault("모름")
            TraceLog.add("지하철", "위젯 상태 바뀜 · ${before ?: "처음 봄"} ⇒ $now · " +
                "지난 확인 ${if (seenAt > 0) clock(seenAt) else "없음"} · 네이버 $naver · " +
                "폰 켠 뒤 ${android.os.SystemClock.elapsedRealtime() / 60_000}분")
            if (before != null) fillSubway(changed = true)
        }
    }

    private fun clock(millis: Long) = java.time.Instant.ofEpochMilli(millis)
        .atZone(java.time.ZoneId.systemDefault()).toLocalDateTime().withNano(0).toString()

    /** 그 앱이 이 채널의 알림을 지금 띄우고 있는가 */
    fun isShowing(packageName: String, channel: String): Boolean =
        runCatching { activeNotifications.any { it.packageName == packageName && it.notification.channelId == channel } }
            .getOrDefault(false)

    /** 테스트는 조건만 읽고 도착 기록을 소비하지 않는다 */
    fun describeArrival(trigger: Trigger.Arrival): String = arrivalMonitor.describe(trigger)

    /** 엔진이 며칠째 살아 있어도 기존 감시 알람에서 하루 한 번 업데이트를 확인한다 */
    fun checkUpdates() {
        scope.launch { Updater.checkAutomatically(this@MacroService) }
    }

    // 1. 블루투스 연결/해제 브로드캐스트 — 암시적 브로드캐스트 제한 때문에 런타임 등록만 가능
    private val bluetoothReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val device = IntentCompat.getParcelableExtra(
                intent, BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java
            )
            val connected = intent.action == BluetoothDevice.ACTION_ACL_CONNECTED
            val address = device?.address
            if (address != null) {
                if (connected) connectedDevices += address else connectedDevices -= address
            }
            // 매크로가 걸리지 않아도 남긴다 — 기기 주소가 맞는지 확인하는 용도
            RunLog.add((if (connected) "블루투스 연결" else "블루투스 해제") + " · ${address ?: "알 수 없음"}")
            fireBluetooth(address, connected)
        }
    }

    /** 주소가 맞는 블루투스 매크로를 돌린다. 알림으로 알았든 다시 물어서 알았든 같은 길을 탄다 */
    private fun fireBluetooth(address: String?, connected: Boolean) {
        val matches = { trigger: Trigger ->
            trigger is Trigger.Bluetooth &&
                trigger.connected == connected &&
                (trigger.address.isBlank() || trigger.address.equals(address, ignoreCase = true))
        }
        releaseWhere(matches)
        fire(matches)
    }

    /**
     * 지금 실제로 붙어 있는 기기를 시스템에 직접 물어본다.
     *
     * 연결/해제 알림만 믿으면 놓치는 자리가 있다. 앱이 정리된 사이에 일어난 일은 오지 않고,
     * 알림이 오더라도 이 앱이 그때 살아 있어야 받는다. 차에서 내린 그 한 번을 놓치면
     * 30분 뒤에 할 일도 함께 사라진다. 그래서 알람으로 주기마다 다시 물어 그물을 하나 더 둔다.
     *
     * 오디오(A2DP)와 통화(HEADSET) 두 갈래를 본다 — 차량은 둘 중 어느 쪽으로든 붙는다.
     */
    private fun askConnectedDevices(then: (Set<String>) -> Unit) {
        if (!hasBluetoothPermission()) {
            then(emptySet())
            return
        }
        val adapter = getSystemService(BluetoothManager::class.java)?.adapter
        if (adapter == null || !adapter.isEnabled) {
            then(emptySet())
            return
        }
        val profiles = listOf(BluetoothProfile.A2DP, BluetoothProfile.HEADSET)
        val found = java.util.Collections.synchronizedSet(mutableSetOf<String>())
        val left = AtomicInteger(profiles.size)

        // 프로필마다 프록시를 얻어 목록을 읽고 곧 닫는다. 마지막 것이 끝나면 한 번만 넘긴다
        fun done() { if (left.decrementAndGet() == 0) then(found.toSet()) }

        profiles.forEach { profile ->
            val listener = object : BluetoothProfile.ServiceListener {
                override fun onServiceConnected(which: Int, proxy: BluetoothProfile) {
                    runCatching { proxy.connectedDevices.forEach { found += it.address } }
                    runCatching { adapter.closeProfileProxy(which, proxy) }
                    done()
                }

                override fun onServiceDisconnected(which: Int) = done()
            }
            val asked = runCatching { adapter.getProfileProxy(this, listener, profile) }.getOrDefault(false)
            if (!asked) done()
        }
    }

    /**
     * 물어본 결과를 기억하던 것과 견주어, 달라진 만큼 매크로를 돌린다.
     * 엔진이 막 떴을 때는 견줄 과거가 없으므로 채우기만 하고 아무것도 돌리지 않는다.
     */
    fun recheckBluetooth() {
        askConnectedDevices { now ->
            if (!seeded) {
                seeded = true
                connectedDevices.clear()
                connectedDevices += now
                RunLog.add(
                    if (now.isEmpty()) "블루투스 · 지금 붙어 있는 기기 없음"
                    else "블루투스 · 지금 붙어 있는 기기 " + now.joinToString(", ")
                )
                // 엔진이 꺼진 사이 연결이 바뀌었을 수 있다. 기다리던 상태가 이미 되었으면 지금 푼다
                releaseWhere { end ->
                    end is Trigger.Bluetooth &&
                        evaluate(Condition.Bluetooth(end.address, end.deviceName, end.connected))
                }
                return@askConnectedDevices
            }
            val gone = connectedDevices - now
            val fresh = now - connectedDevices
            connectedDevices.clear()
            connectedDevices += now
            gone.forEach { address ->
                RunLog.add("블루투스 해제 확인 · $address")
                fireBluetooth(address, connected = false)
            }
            fresh.forEach { address ->
                RunLog.add("블루투스 연결 확인 · $address")
                fireBluetooth(address, connected = true)
            }
        }
    }

    private fun hasBluetoothPermission(): Boolean =
        Build.VERSION.SDK_INT < 31 ||
            checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED

    // 2. 와이파이 연결/해제. 상태가 실제로 바뀔 때만 매크로를 돌린다
    private val wifi = WifiWatch(onSeen = ::settleWifi) { before, now ->
        if (now.name != null && now.name != before.name) RunLog.add("와이파이 연결 · ${now.name}")
        else TraceLog.add("와이파이", if (now.up) "붙음 · 이름은 아직 모름" else "끊김 · ${before.name ?: "이름 모름"}")
        val matches = { trigger: Trigger -> trigger is Trigger.Wifi && trigger.reachedBy(before, now) }
        releaseWhere(matches)
        fire(matches)
        followWifi()
    }

    /** 집·회사 와이파이에 붙으면 도착 감시를 쉬고, 떨어지면 켠다. 위치 구독은 한 스레드에서만 만진다 */
    private fun followWifi() {
        scope.launch(Dispatchers.Main) { arrivalMonitor.refresh() }
    }

    /** 지금 붙은 와이파이 이름. 편집 화면이 손으로 적지 않게 채워 준다 */
    val wifiName: String? get() = wifi.state.name

    /** 엔진이 꺼진 사이 와이파이가 바뀌었을 수 있다. 이미 풀린 상태면 지금 풀고, 놓친 버튼을 챙긴다 */
    private fun settleWifi() {
        releaseWhere { it is Trigger.Wifi && it.holds(wifi.state) == true }
        catchUpDayButton()
        followWifi()
    }

    /**
     * 붙은 순간을 놓쳤거나 시간대보다 먼저 와 있었으면 지금 켠다.
     *
     * 하루 한 번뿐인 일이라 그 한 번을 놓치면 끝이다. 오늘 몫이 끝났거나 시간대 밖이면
     * [launchMacro]가 아무것도 하지 않으므로 감시 알람마다 불러도 된다.
     */
    fun catchUpDayButton() {
        MacroStore.macros.value.filter { it.enabled && it.dayButton() != null }.forEach { macro ->
            companyWifi(macro)?.let { launchMacro(macro, force = false, trigger = it) }
        }
    }

    /** 이 매크로가 정한 이름의 와이파이에 지금 붙어 있으면 그 트리거 */
    private fun companyWifi(macro: Macro): Trigger.Wifi? = macro.allTriggers().filterIsInstance<Trigger.Wifi>()
        .firstOrNull { it.connected && it.wantedNames().isNotEmpty() && it.holds(wifi.state) == true }

    /** 지금 버튼을 켜면 안 되는 이유. 없으면 null */
    private fun whyNotPress(action: Action.DayButton, macroId: Long): String? {
        val macro = MacroStore.find(macroId)
        return when {
            macro == null || !macro.enabled -> "매크로가 꺼져 있음"
            !action.isOpen(java.time.LocalDateTime.now()) -> "정한 시간대가 아님"
            DayButtons.isDone(this, action.address) -> "오늘은 이미 끝남"
            companyWifi(macro) == null -> "정한 와이파이에 붙어 있지 않음"
            else -> null
        }
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        RunLog.attach(this)
        MacroStore.load(this)
        MacroHistory.load(this)
        PendingWaits.load(this)
        // 엔진은 화면 없이 혼자 뜰 수 있다. 켜 둔 진단을 여기서도 읽어야 한다
        Diagnostics.load(this)
        traceStart()
        val filter = IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
        }
        ContextCompat.registerReceiver(this, bluetoothReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        connectivity = getSystemService(ConnectivityManager::class.java)?.also { cm ->
            wifi.start(cm)
        }
        instance = this
        settleWifi()
        arrivalJob?.cancel()
        arrivalJob = scope.launch(Dispatchers.Main) {
            MacroStore.macros.collect { arrivalMonitor.refresh() }
        }
        appJob?.cancel()
        appJob = scope.launch {
            MacroStore.macros.map { it.activeAppTargets() }.distinctUntilChanged().collectLatest { targets ->
                if (targets.isNotEmpty()) watchAppChanges(onSettle = ::settleApps) { pkg ->
                    settleApps(pkg)
                    if (pkg in targets) fire { it is Trigger.AppActive && it.packageName == pkg }
                }
            }
        }
        EngineState.connected.value = true
        Log.i(TAG, "엔진 시작 — 매크로 ${MacroStore.macros.value.size}개")

        // 무엇을 감시하고 있는지 남긴다. 안 도는 이유를 나중에 짚으려면 이 줄이 있어야 한다
        val watching = buildString {
            append("엔진 시작 · 매크로 ").append(MacroStore.macros.value.size).append("개 · 블루투스 ")
            append(if (hasBluetoothPermission()) "감시 중" else "권한 없음(근처 기기)")
            append(" · 와이파이 ").append(if (wifi.state.up) "붙어 있음" else "끊김")
        }
        RunLog.add(watching)

        // 붙어 있는 기기를 물어 채우고, 주기 확인을 걸어 둔다
        recheckBluetooth()
        Alarms.scheduleWatch(this)

        // 폰을 다시 켠 뒤라면 품은 지하철 위젯이 비어 있다. 켜지는 동안의 혼잡이 가라앉은 뒤 채운다
        scope.launch {
            delay(WIDGET_FILL_DELAY_MILLIS)
            fillSubway()
            watchSubway()
        }

        // 알람을 놓친 사이 앱이 죽었을 수 있다. 시각이 지난 대기는 지금 이어서 한다
        val late = PendingWaits.overdue(this, System.currentTimeMillis())
        late.forEach { (id, at) ->
            val macro = MacroStore.find(id)
            if (macro == null) {
                PendingWaits.take(this, id)
            } else {
                PendingWaits.take(this, id)
                if (macro.enabled) {
                    RunLog.add("밀린 대기를 이어서 함 · ${macro.name}")
                    resume(macro, at)
                }
            }
        }

        // 하루에 한 번, 새 버전이 올라왔으면 알아서 받아 깔아둔다
        checkUpdates()
    }

    /** 엔진이 다시 뜬 이유를 짚을 수 있게, 지난번 앱이 왜 끝났는지도 함께 적는다 */
    private fun traceStart() {
        TraceLog.add("엔진", "연결됨 · 버전 ${BuildConfig.VERSION_NAME}")
        if (Build.VERSION.SDK_INT < 30) return
        runCatching {
            getSystemService(android.app.ActivityManager::class.java)
                .getHistoricalProcessExitReasons(packageName, 0, 3)
                .forEach {
                    val at = java.time.Instant.ofEpochMilli(it.timestamp).atZone(java.time.ZoneId.systemDefault())
                    TraceLog.add("엔진", "지난 종료 ${at.toLocalDateTime().withNano(0)} · 이유 ${it.reason} · ${it.description ?: ""}")
                }
        }
    }

    /** USB로 연결한 PC에서 지금 상태와 최근 며칠 치 기록을 읽는 자리. 읽는 법은 [TraceLog]에 있다 */
    override fun dump(fd: java.io.FileDescriptor?, writer: java.io.PrintWriter, args: Array<out String>?) {
        writer.println("버전 ${BuildConfig.VERSION_NAME} · 와이파이 ${if (wifi.state.up) wifi.state.name ?: "이름 모름" else "없음"}")
        writer.println(arrivalMonitor.status())
        TraceLog.dump(writer, args?.firstNotNullOfOrNull { it.toIntOrNull() } ?: 2)
    }

    override fun onListenerDisconnected() {
        TraceLog.add("엔진", "끊김")
        appJob?.cancel()
        arrivalJob?.cancel()
        arrivalMonitor.stop()
        if (instance === this) instance = null
        EngineState.connected.value = false
        runCatching { unregisterReceiver(bluetoothReceiver) }
        connectivity?.let(wifi::stop)
        super.onListenerDisconnected()
    }

    override fun onDestroy() {
        arrivalMonitor.stop()
        if (instance === this) instance = null
        EngineState.connected.value = false
        scope.cancel()
        super.onDestroy()
    }

    // 3. 알림이 뜰 때 — 알림 트리거 매칭
    override fun onNotificationPosted(sbn: StatusBarNotification) {
        val texts = sbn.allTexts()
        if (Diagnostics.peekNotifications.value) {
            RunLog.add("알림 들어옴 · ${sbn.packageName} · " + texts.joinToString(" / ") { "\"$it\"" }, secret = true)
        }
        fire { trigger ->
            trigger is Trigger.Notification &&
                (trigger.packageName.isBlank() || trigger.packageName == sbn.packageName) &&
                matchesText(trigger.text, texts)
        }
    }

    /**
     * 조건에 맞는 매크로를 모두 실행한다. 이미 돌고 있는 매크로는 건너뛴다.
     * 트리거가 여럿이면 그중 하나만 걸려도 돈다.
     */
    private fun fire(matches: (Trigger) -> Boolean) {
        MacroStore.macros.value.filter { it.enabled }.forEach { macro ->
            val trigger = macro.allTriggers().firstOrNull(matches) ?: return@forEach
            launchMacro(macro, force = false, trigger = trigger)
        }
    }

    /** 앱에서 나간 뒤 풀릴 때 단계를 돌리기까지 기다리는 것. 그 안에 돌아오면 거둔다 */
    private val leaving = mutableMapOf<Long, Job>()

    /**
     * 지금 앞에 있는 앱을 기준으로 앱 활성화로 걸린 매크로를 맞춘다.
     *
     * 나간 순간이 아니라 「지금 무엇이 앞에 있는가」로 판단한다. 엔진이 정리됐다 살아나
     * 나간 순간을 놓쳤어도, 다음에 앞에 온 앱을 보고 풀 수 있다.
     */
    @Synchronized
    private fun settleApps(foreground: String) {
        OpenRuns.all(this).forEach { (id, run) ->
            val trigger = run.trigger as? Trigger.AppActive ?: return@forEach
            // 이미 풀리는 중이면 다시 풀지 않는다. 돌아온 것은 시작 쪽([launchMacro])이 거둔다
            if (run.releasing) return@forEach
            if (trigger.packageName == foreground) {
                leaving.remove(id)?.cancel()
            } else if (leaving[id]?.isActive != true) {
                val name = trigger.appLabel.ifBlank { trigger.packageName }
                leaving[id] = scope.launch {
                    delay(LEAVE_GRACE_MILLIS)
                    leaving.remove(id)
                    release(id, name + "에서 나감")
                }
            }
        }
    }

    /** 걸려 있던 매크로 중 이 사건으로 풀리는 것을 푼다 */
    private fun releaseWhere(event: (Trigger) -> Boolean) {
        OpenRuns.all(this).forEach { (id, run) ->
            val end = run.trigger.release() ?: return@forEach
            if (!run.releasing && end !is Trigger.AppActive && event(end)) release(id, end.summary())
        }
    }

    /**
     * 풀릴 때 단계를 돈다.
     *
     * 시작 쪽이 아직 대기 중이면 거둔다 — 앱에서 이미 나갔는데 30초 뒤 터널을 켜면 안 된다.
     */
    @Synchronized
    private fun release(macroId: Long, why: String) {
        val macro = MacroStore.find(macroId)
        val run = OpenRuns.get(this, macroId) ?: return
        if (run.releasing) return
        if (macro == null || !macro.enabled) {
            OpenRuns.drop(this, macroId)
            return
        }
        OpenRuns.put(this, macroId, run.copy(releasing = true))
        running.remove(macroId)?.cancel()
        Alarms.dropWait(this, macroId)
        RunLog.add("풀림 · " + why + " · " + macro.name)
        launchMacro(macro, force = false, exit = true)
    }

    /**
     * 조건 하나를 지금 상태에 견준다.
     * 위치는 새로 잡지 않고 다른 앱이 받아 둔 마지막 값을 읽는다 — 배터리를 쓰지 않으려는 것이다.
     */
    private fun evaluate(condition: Condition): Boolean = when (condition) {
        is Condition.Bluetooth -> {
            val hit = if (condition.address.isBlank()) connectedDevices.isNotEmpty()
            else connectedDevices.any { it.equals(condition.address, ignoreCase = true) }
            hit == condition.connected
        }

        is Condition.Wifi -> wifi.state.up == condition.connected

        is Condition.TimeRange -> {
            val now = java.time.LocalTime.now().let { it.hour * 60 + it.minute }
            val from = condition.fromMinute
            val to = condition.toMinute
            // from이 to보다 크면 자정을 넘기는 구간이다
            val inside = if (from <= to) now in from..to else now >= from || now <= to
            inside == condition.inside
        }

        is Condition.Battery -> {
            val manager = getSystemService(android.os.BatteryManager::class.java)
            val level = manager?.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
            val charging = manager?.isCharging ?: false
            level in condition.atLeast..condition.atMost &&
                (condition.charging == null || condition.charging == charging)
        }

        is Condition.Place -> {
            val here = lastKnownPlace()
            if (here == null) {
                RunLog.add("위치를 알 수 없어 조건을 넘기지 못함 · 위치 권한을 확인하세요")
                false
            } else {
                val away = FloatArray(1)
                android.location.Location.distanceBetween(
                    here.first, here.second, condition.latitude, condition.longitude, away
                )
                (away[0] <= condition.radiusMeters) == condition.inside
            }
        }
    }

    /** 마지막으로 알려진 위치. 없거나 권한이 없으면 null */
    private fun lastKnownPlace(): Pair<Double, Double>? {
        if (checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION)
            != android.content.pm.PackageManager.PERMISSION_GRANTED &&
            checkSelfPermission(android.Manifest.permission.ACCESS_COARSE_LOCATION)
            != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) return null

        val manager = getSystemService(android.location.LocationManager::class.java) ?: return null
        return runCatching {
            manager.getProviders(true)
                .mapNotNull { manager.getLastKnownLocation(it) }
                .maxByOrNull { it.time }
                ?.let { it.latitude to it.longitude }
        }.getOrNull()
    }

    /**
     * 지금 화면에 떠 있는 알림을 (앱, 패키지, 제목, 본문, 지울 수 있는지)로 넘긴다.
     * 문구를 손으로 적어 맞추는 대신 눈으로 보고 고르게 하려는 것이다
     */
    fun snapshot(): List<NotificationPeek> {
        val active = runCatching { activeNotifications }.getOrNull() ?: return emptyList()
        return active.map { sbn ->
            val extras = sbn.notification.extras
            NotificationPeek(
                packageName = sbn.packageName,
                // 패키지명은 정확하지만 읽히지 않는다. 화면에는 사람이 부르는 이름을 쓴다
                appLabel = runCatching {
                    packageManager.getApplicationLabel(
                        packageManager.getApplicationInfo(sbn.packageName, 0)
                    ).toString()
                }.getOrDefault(""),
                title = extras.getCharSequence("android.title")?.toString().orEmpty(),
                text = sbn.allTexts().drop(1).joinToString(" / "),
                clearable = sbn.isClearable
            )
        }
    }

    /**
     * 지금 바로 실행. 트리거를 기다리지 않고, 대기와 조건도 건너뛴다.
     * 매크로를 손보고 결과를 곧바로 확인하려는 용도다
     */
    fun runNow(macro: Macro): Job? = launchMacro(macro, force = true)

    /**
     * 알람이 깨웠을 때, 적어 둔 단계부터 이어서 한다.
     *
     * 30분이 지났다. "아직 붙어 있으면 중단" 같은 조건을 낡은 기억으로 견주면 안 되므로,
     * 이어가기 전에 지금 붙어 있는 것이 무엇인지 먼저 다시 묻는다.
     */
    fun resume(macro: Macro, fromIndex: Int) {
        // 풀릴 때 단계의 대기는 음수로 적혀 있다 ([handOff])
        val exit = fromIndex < 0
        val index = if (exit) -fromIndex - 1 else fromIndex
        // 기다리는 사이에 꺼 두었을 수 있다. 알람 쪽에서도 보지만 여기서도 막는다 —
        // 이 문이 열려 있으면 꺼 둔 매크로가 브로드캐스트를 쏜다
        if (!macro.enabled) {
            RunLog.add("꺼 두어서 이어가지 않음 · ${macro.name}")
            return
        }
        scope.launch {
            syncConnectedQuietly()
            launchMacro(macro, force = false, fromIndex = index, exit = exit)
        }
    }

    /** 붙어 있는 기기 목록만 조용히 맞춘다. 매크로는 돌리지 않는다 */
    private suspend fun syncConnectedQuietly() {
        val now = suspendCancellableCoroutine<Set<String>> { slot ->
            askConnectedDevices { found -> if (slot.isActive) slot.resume(found) {} }
        }
        connectedDevices.clear()
        connectedDevices += now
        seeded = true
    }

    @Synchronized
    private fun launchMacro(
        macro: Macro,
        force: Boolean,
        fromIndex: Int = 0,
        trigger: Trigger? = null,
        exit: Boolean = false
    ): Job? {
        // 오늘 몫이 끝났거나 시간대 밖이면 없던 일로 한다. 돌고 멈추면 목록의 「실행」이 지워진다
        val button = macro.dayButton()
        if (button != null && !force && !exit && fromIndex == 0 &&
            (!button.isOpen(java.time.LocalDateTime.now()) || DayButtons.isDone(this, button.address))
        ) {
            TraceLog.add("버튼", "${macro.name} · 부르지 않음 · 정한 시간대가 아니거나 오늘은 이미 끝남")
            return null
        }
        // 풀릴 때 할 일이 있으면 걸린 상태를 적는다. 이미 걸려 있으면 같은 상태 안에 있는 것이라 다시 돌지 않는다
        if (!force && !exit && fromIndex == 0 && trigger?.release() != null && macro.exitActions.isNotEmpty()) {
            val open = OpenRuns.get(this, macro.id)
            if (open != null) {
                // 풀리는 도중에 돌아왔다. 아직 되돌리지 않은 것은 그대로 두고 걸린 상태로 되돌린다
                if (open.releasing) {
                    running.remove(macro.id)?.cancel()
                    Alarms.dropWait(this, macro.id)
                    OpenRuns.put(this, macro.id, open.copy(releasing = false))
                    RunLog.add("풀리던 중 돌아옴 · 남은 풀릴 때 단계를 거둠 · " + macro.name)
                }
                return null
            }
            if (running[macro.id]?.isActive == true) return null
            OpenRuns.put(this, macro.id, OpenRun(trigger, since = System.currentTimeMillis()))
        }
        if (running[macro.id]?.isActive == true) return null
        val steps = if (exit) macro.exitActions else macro.actions
        val job = scope.launch {
            EngineState.markRunning(macro.id, true)
            Log.i(TAG, "실행: ${macro.name}")
            RunLog.add(
                when {
                    force -> "▶ ${macro.name} · 지금 실행"
                    exit && fromIndex > 0 -> "▶ ${macro.name} · 풀릴 때 대기 뒤 이어서"
                    exit -> "▶ ${macro.name} · 풀릴 때"
                    fromIndex > 0 -> "▶ ${macro.name} · 대기 뒤 이어서"
                    else -> "▶ ${macro.name}"
                }
            )
            // 이번 실행이 무엇으로 끝났는지. 목록이 이 값을 한 줄로 보여 준다
            var outcome = MacroHistory.Outcome.Ran
            var handedOff = false
            // 돌아와서 거둔 풀릴 때 단계는 끝난 것이 아니다. 걸린 상태를 지우면 되돌릴 것을 잃는다
            var cancelled = false
            try {
                var at = fromIndex
                while (at < steps.size) {
                    val action = steps[at]

                    // 긴 대기는 알람에 맡기고 이 실행은 여기서 끝낸다.
                    // 프로세스가 정리돼도 시각이 되면 시스템이 깨워 남은 단계를 이어간다
                    if (!force && action is Action.Delay && action.seconds >= Alarms.HANDOFF_SECONDS) {
                        handOff(macro, if (exit) -(at + 2) else at + 1, action.seconds)
                        handedOff = true
                        break
                    }

                    when (runAction(action, force, macro.id)) {
                        Done.Stop -> {
                            Log.i(TAG, "중단: ${macro.name}")
                            RunLog.add("■ 조건이 맞지 않아 멈춤 · ${macro.name}")
                            outcome = MacroHistory.Outcome.Stopped
                            break
                        }
                        // 브로드캐스트가 막혀도 남은 단계는 돈다. 결과만 실패로 남는다
                        Done.Failed -> outcome = MacroHistory.Outcome.Failed
                        Done.Ok -> Unit
                    }
                    at++
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                cancelled = true
                throw e
            } finally {
                EngineState.markRunning(macro.id, false)
                // 풀릴 때 단계를 끝까지 돌았으면 걸린 상태도 끝난다. 중간에 멈춰도 같다 — 다시 풀 일은 없다
                if (exit && !handedOff && !cancelled) OpenRuns.drop(this@MacroService, macro.id)
                // 알람에 넘긴 것은 아직 끝난 것이 아니다. 그때는 대기 표시가 이 자리를 대신한다
                if (!handedOff) {
                    MacroHistory.record(this@MacroService, macro.id, outcome)
                    // 실패는 화면 밖에서도 알려야 한다. 앱을 열 이유는 이미 이상함을 느낀 뒤에 생긴다
                    if (outcome == MacroHistory.Outcome.Failed) {
                        val why = RunLog.lines.value.firstOrNull {
                            it.contains("브로드캐스트 보내지 못함") || it.contains("지하철 안내 실패") ||
                                it.contains("오늘의 버튼 실패")
                        }
                            ?.substringAfter("·")?.trim()
                        Notify.failed(this@MacroService, macro, why)
                    } else {
                        Notify.clearFailed(this@MacroService, macro)
                    }
                }
            }
        }
        running[macro.id] = job
        return job
    }

    /** 남은 단계를 적어 두고 알람을 건다 */
    private fun handOff(macro: Macro, nextIndex: Int, seconds: Int) {
        val dueAt = System.currentTimeMillis() + seconds * 1000L
        PendingWaits.put(this, macro.id, nextIndex, dueAt)
        Alarms.scheduleResume(this, macro.id, dueAt)
        RunLog.add("${humanSeconds(seconds)} 뒤에 이어서 함 · ${macro.name}")
    }

    /**
     * 액션 하나가 어떻게 끝났는지.
     *
     * 전에는 실패 여부를 서비스의 공유 필드에 적었다. 두 매크로가 겹쳐 도는 순간
     * 한쪽의 실패가 다른 쪽 카드를 「실패」로 물들였다. 상태줄의 정직함이 이 앱의 상품이라
     * 그 오염은 비싸다. 그래서 결과를 돌려주는 값으로 바꿨다.
     */
    private enum class Done { Ok, Failed, Stop }

    /** 액션 하나 실행 */
    private suspend fun runAction(action: Action, force: Boolean, macroId: Long): Done {
        var failed = false
        when (action) {
            is Action.SubwayWidget -> {
                // 「지금 실행」은 화면을 보며 누른 것이라 잠금을 기다릴 일이 없다
                val started = if (force) startSubwayGuide(this, action)
                else startSubwayGuideWhenAble(this, action, MacroStore.find(macroId)?.name.orEmpty())
                if (started.problem != null) {
                    RunLog.add("지하철 안내 실패 · ${started.problem}")
                    return Done.Failed
                }
                RunLog.add(
                    "지하철 안내 · ${action.departure} → ${action.destination} · " +
                        if (started.confirmed) "안내 중 확인" else "시작을 불렀지만 켜진 것은 확인 못 함 · 네이버 지도에서 확인"
                )
            }
            is Action.DayButton -> {
                // 「지금 실행」은 조건을 모두 건너뛴다. 되돌릴 수 없는 버튼이라 그때는 연결만 확인한다
                if (force) {
                    RunLog.add("오늘의 버튼 · 누르지 않고 확인만 · " + DayButtons.check(this, action))
                    return Done.Ok
                }
                when (val result = DayButtons.press(this, action) { whyNotPress(action, macroId) }) {
                    is DayPress.Pressed -> RunLog.add("오늘의 버튼 · 켰음")
                    is DayPress.AlreadyOn -> RunLog.add("오늘의 버튼 · 이미 켜져 있어 누르지 않음")
                    is DayPress.Held -> {
                        RunLog.add("오늘의 버튼 · 누르지 않음 · ${result.why}")
                        return Done.Stop
                    }
                    is DayPress.Failed -> {
                        RunLog.add("오늘의 버튼 실패 · ${result.why}")
                        return Done.Failed
                    }
                }
            }

            // ponytail: 긴 대기는 도즈 모드에서 늘어질 수 있다. 분 단위 정확도가 필요해지면 AlarmManager로 교체
            is Action.Delay -> if (!force) delay(action.seconds * 1000L)

            // 옛 매크로에만 남아 있다. "그 상태면 멈춤"이므로 뒤집어 넘긴다
            is Action.StopIfBluetooth -> {
                if (force) return Done.Ok
                val ok = evaluate(
                    Condition.Bluetooth(action.address, action.deviceName, !action.connected)
                )
                if (!ok) return Done.Stop
            }

            is Action.StopUnless -> {
                if (force) return Done.Ok
                if (!evaluate(action.condition)) return Done.Stop
            }

            is Action.ClearNotification -> {
                val active = runCatching { activeNotifications }.getOrNull() ?: return Done.Ok

                // 1. 그 앱 알림을 먼저 추려 둔다. 못 지웠을 때 무엇이 있었는지 알려주기 위함이다
                val fromApp = active.filter {
                    action.packageName.isBlank() || action.packageName == it.packageName
                }
                // 2. 문구까지 맞는 것만 고른다
                // 진행 중이라 손으로는 못 지우는 알림도 지운다. 그러라고 있는 매크로다
                val hits = fromApp.filter { sbn -> matchesText(action.text, sbn.allTexts()) }
                hits.forEach { cancelNotification(it.key) }

                when {
                    hits.isNotEmpty() -> RunLog.add("알림 ${hits.size}개 삭제")
                    fromApp.isEmpty() -> RunLog.add("지울 알림 없음 · 그 앱 알림이 하나도 없음")
                    else -> {
                        // 문구가 안 맞거나 지울 수 없는 알림이다. 실제 문구를 그대로 보여준다
                        val sample = fromApp.first()
                        val shown = sample.allTexts().joinToString(" / ") { "\"$it\"" }
                        RunLog.add("지울 알림 없음 · 그 앱 알림은 $shown", secret = true)
                    }
                }
            }

            is Action.Broadcast -> {
                val toggle = action.toggle()
                // 켜기·끄기라면 보내기 전 상태를 본다. 풀릴 때 되돌릴 것은 지금만 알 수 있다
                val before = if (toggle != null) vpnAddresses() else emptySet()
                if (toggle != null && !force) {
                    val wasOn = isTargetOn(before, VpnMarks.get(this, action.vpnKey()), toggle.first.alwaysVpn)
                    val undo = undoFor(action, wasOn)
                    if (OpenRuns.get(this, macroId) != null) {
                        if (undo != null) OpenRuns.addUndo(this, macroId, undo)
                        RunLog.add(
                            toggle.first.label + " · 전에는 " + when (wasOn) {
                                true -> "켜져 있음"
                                false -> "꺼져 있음"
                                null -> "알 수 없음 · 풀릴 때 그대로 둠"
                            }
                        )
                    }
                }
                val done = send(action)
                if (toggle != null && done == Done.Ok) learnMark(action, toggle.second, before)
                if (done != Done.Ok) return done
            }

            is Action.Restore -> {
                val run = OpenRuns.get(this, macroId)
                val undo = run?.undo.orEmpty()
                if (undo.isEmpty()) RunLog.add("되돌릴 것 없음 · 시작할 때 바꾼 것이 없음")
                // 나중에 바꾼 것부터 되돌린다
                undo.asReversed().forEach { if (send(it) != Done.Ok) failed = true }
                // 두 번 되돌리지 않게 비운다
                if (run != null) OpenRuns.put(this, macroId, run.copy(undo = emptyList()))
            }
        }
        return if (failed) Done.Failed else Done.Ok
    }

    /** 브로드캐스트 하나를 보낸다. 막힐 자리를 먼저 보고, 무엇을 보냈는지 남긴다 */
    private fun send(action: Action.Broadcast): Done {
        val intent = broadcastIntent(action)

        // 무엇을 보내는지 그대로 남긴다. 터널 이름 한 글자가 달라도 아무 일이 일어나지 않는다.
        // 비밀번호는 기록에도 남기지 않는다
        val what = buildString {
            append(action.action)
            if (action.extraName.isNotBlank()) {
                append(" · ").append(action.extraName).append("=")
                append(if (isSecretExtra(action.extraName)) "••••" else action.extraValue)
            }
        }

        // 보내기 전에 막힐 자리를 먼저 본다. 보내고 나면 실패해도 알 길이 없다
        val blocked = broadcastBlockedReason(this, action)
        if (blocked != null) {
            RunLog.add("브로드캐스트 보내지 못함 · " + blocked)
            Log.w(TAG, "브로드캐스트 막힘: " + blocked)
            return Done.Failed
        }

        return runCatching { sendBroadcast(intent) }
            .onSuccess { RunLog.add("브로드캐스트 전송 · " + what + " → " + action.packageName) }
            .onFailure {
                Log.w(TAG, "브로드캐스트 실패: " + it.message)
                RunLog.add("브로드캐스트 실패 · " + it.message)
            }
            .fold({ Done.Ok }, { Done.Failed })
    }

    /**
     * 켜기·끄기 뒤 달라진 VPN 주소를 그 대상의 것으로 적는다.
     *
     * 받는 앱이 터널을 올리는 데 몇 초 걸린다. 단계를 붙잡지 않도록 따로 지켜본다.
     */
    private fun learnMark(action: Action.Broadcast, turnsOn: Boolean, before: Set<String>) {
        scope.launch {
            repeat(20) {
                delay(500)
                val mark = learnedMark(turnsOn, before, vpnAddresses())
                if (mark.isNotEmpty()) {
                    VpnMarks.put(this@MacroService, action.vpnKey(), mark)
                    return@launch
                }
            }
        }
    }

    companion object {
        private const val TAG = "SmartNoti"

        // 화면에서 "지금 실행"을 눌렀을 때 붙잡을 손잡이. 서비스가 죽으면 null이 된다
        @Volatile
        var instance: MacroService? = null
            private set
    }
}

/**
 * 알림에서 글자가 들어갈 수 있는 칸을 모두 모은다.
 *
 * 제목·본문만 보다가 놓친 일이 있었다. 앱은 부제목, 요약, 여러 줄 목록 같은 곳에도
 * 글자를 나눠 담는다. 조건을 맞출 때는 이 전부를 봐야 한다.
 */
private fun StatusBarNotification.allTexts(): List<String> {
    val e = notification.extras
    val singles = listOf(
        "android.title", "android.title.big", "android.text", "android.bigText",
        "android.subText", "android.summaryText", "android.infoText", "android.conversationTitle"
    ).mapNotNull { e.getCharSequence(it)?.toString() }
    val lines = e.getCharSequenceArray("android.textLines")?.map { it.toString() }.orEmpty()
    val ticker = notification.tickerText?.toString()
    return (singles + lines + listOfNotNull(ticker))
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .distinct()
}


/**
 * 브로드캐스트 하나를 인텐트로 만든다.
 *
 * 엔진과 편집 화면이 같은 인텐트를 봐야 한다. 편집 화면이 다르게 만들면
 * "지금은 괜찮다"고 말한 뒤 실제로는 막히는 일이 생긴다.
 */
internal fun broadcastIntent(action: Action.Broadcast): Intent {
    val intent = Intent(action.action.ifBlank { null })
    if (action.packageName.isNotBlank() && action.className.isNotBlank()) {
        intent.setClassName(action.packageName, action.className)
    } else if (action.packageName.isNotBlank()) {
        intent.setPackage(action.packageName)
    }
    if (action.extraName.isNotBlank()) intent.putExtra(action.extraName, action.extraValue)
    return intent
}

/**
 * 보내도 아무 일이 없을 자리를 미리 짚는다.
 *
 * 브로드캐스트는 받는 쪽 사정으로 조용히 버려진다 — 리시버 이름이 틀렸거나, 그 쪽이 걸어 둔
 * 권한이 없거나. 어느 쪽이든 예외가 나지 않아서 "보냈다"는 기록만 남고 끝난다.
 * 그래서 실행할 때도 이걸 보고, 만들 때도 이걸 본다.
 */
internal fun broadcastBlockedReason(context: Context, action: Action.Broadcast): String? {
    if (action.action.isBlank() && action.packageName.isBlank()) return null   // 아직 안 적은 것은 짚지 않는다
    val intent = broadcastIntent(action)

    // 1. 받을 리시버가 실제로 있는지
    val targets = runCatching {
        context.packageManager.queryBroadcastReceivers(intent, 0)
    }.getOrDefault(emptyList())
    if (targets.isEmpty()) {
        return if (action.className.isNotBlank())
            "받을 곳이 없습니다 · ${action.packageName}/${action.className} 이 맞는지 확인하세요"
        else
            "받을 곳이 없습니다 · ${action.packageName} 이 깔려 있는지 확인하세요"
    }

    // 2. 그 리시버가 요구하는 권한을 우리가 받았는지
    val needed = targets.firstNotNullOfOrNull { it.activityInfo?.permission }
    if (needed != null &&
        context.checkSelfPermission(needed) != PackageManager.PERMISSION_GRANTED
    ) {
        return "권한이 없습니다 · $needed · 앱을 열면 물어봅니다. 이미 거부했다면 안드로이드 설정 → 앱 → 권한에서 켜세요"
    }
    return null
}
