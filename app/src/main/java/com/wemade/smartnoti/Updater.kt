package com.wemade.smartnoti

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/** 업데이트 확인·설치가 어디까지 갔는지 */
sealed interface UpdateState {
    data object Checking : UpdateState
    data object UpToDate : UpdateState

    /** 무엇이 왜 안 됐는지 그대로 보여준다 */
    data class Failed(val message: String) : UpdateState

    /** 설치 권한이 꺼져 있다. 설정에서 켜야 넘어간다 */
    data object NeedsInstallPermission : UpdateState

    /** 새 버전이 있다 */
    data class Available(val version: String, val apkUrl: String?, val notes: String? = null) : UpdateState

    /** 내려받는 중 */
    data class Downloading(val version: String, val percent: Int) : UpdateState

    /** 받아는 뒀다. 앱을 열었을 때 설치를 잇는다 */
    data class Downloaded(val version: String) : UpdateState

    /** 설치를 시스템에 넘겼다. 확인 화면이 뜰 수도, 조용히 끝날 수도 있다 */
    data class Installing(val version: String) : UpdateState
}

/**
 * GitHub 릴리스에서 새 버전을 가져와 스스로 갈아끼운다.
 *
 * 안드로이드는 앱이 저 혼자 설치되는 것을 막아 둔다. 다만 "이미 이 앱이 설치한 앱"을
 * 같은 서명으로 다시 설치하는 경우는 확인 화면을 건너뛸 수 있다(안드로이드 12+).
 * 그래서 처음 한 번만 확인 화면이 뜨고, 그 뒤로는 조용히 끝난다.
 */
object Updater {

    private const val OWNER_REPO = "moveju112/smart_android"
    private const val RELEASE_API = "https://api.github.com/repos/$OWNER_REPO/releases/latest"
    const val RELEASE_PAGE = "https://github.com/$OWNER_REPO/releases/latest"

    private const val PREFS = "updater"
    private const val KEY_AUTO = "auto"
    private const val KEY_LAST_CHECK = "lastCheck"
    private const val CHECK_INTERVAL_MS = 24L * 60 * 60 * 1000

    /** null이면 아직 확인해 본 적이 없다는 뜻 */
    val state = MutableStateFlow<UpdateState?>(null)
    private val operation = Mutex()

    /** 기존 자동 업데이트 설정을 그대로 읽는다 */
    fun isAutoEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_AUTO, true)

    /** 자동 갱신만 끄고 수동 확인은 계속 사용할 수 있게 한다 */
    fun setAutoEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_AUTO, enabled).apply()
    }

    /** 하루에 한 번만 스스로 확인한다. 앱이 켜질 때마다 GitHub를 두드릴 이유는 없다 */
    suspend fun checkAutomatically(context: Context) {
        if (!isAutoEnabled(context)) return
        runUpdate {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val last = prefs.getLong(KEY_LAST_CHECK, 0)
        if (System.currentTimeMillis() - last < CHECK_INTERVAL_MS) return@runUpdate

        checkUnlocked(BuildConfig.VERSION_NAME)
        val found = state.value
        if (found is UpdateState.Failed) {
            // 도장을 찍지 않는다. 다음에 서비스가 뜰 때 다시 해본다
            RunLog.add("업데이트 확인 실패")
            return@runUpdate
        }
        // 확인을 끝낸 뒤에 도장을 찍는다.
        // 먼저 찍으면 받다가 서비스가 죽었을 때 하루 내내 다시 시도하지 않는다
        prefs.edit().putLong(KEY_LAST_CHECK, System.currentTimeMillis()).apply()

        if (found is UpdateState.Available && found.apkUrl != null) {
            RunLog.add("새 버전 ${found.version} 발견, 받는 중")
            downloadUnlocked(context, found.version, found.apkUrl)
            if (state.value is UpdateState.Downloaded) RunLog.add("새 버전 ${found.version} 받음")
            // 이 앱이 스스로를 깐 적이 있으면 확인 화면 없이 끝낼 수 있다.
            // 아직 아니라면 받아만 두고, 사용자가 앱을 열었을 때 배너로 잇는다 —
            // 배경에 있는 앱은 확인 화면을 띄울 수 없기 때문이다
            if (state.value is UpdateState.Downloaded && canInstallSilently(context) && canInstallPackages(context)) {
                installUnlocked(context, found.version)
            }
        } else {
            RunLog.add("업데이트 확인 · 최신 버전")
        }
        }
    }

    /** 첫 설치를 이 앱이 했는지. 그래야 안드로이드가 확인 화면을 건너뛰게 해준다 */
    private fun canInstallSilently(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < 31) return false
        return runCatching {
            context.packageManager.getInstallSourceInfo(context.packageName).installingPackageName
        }.getOrNull() == context.packageName
    }

    /** 최신 릴리스를 조회해 지금 버전과 견준다 */
    suspend fun check(currentVersion: String) {
        runUpdate { checkUnlocked(currentVersion) }
    }

    /** 테슬라의 중복 요청 차단과 취소 복구를 자동·수동 업데이트에 공통 적용한다 */
    internal suspend fun runUpdate(block: suspend () -> Unit): Boolean {
        if (!operation.tryLock()) return false
        val previous = state.value
        try {
            if (previous is UpdateState.Installing) return false
            block()
            return true
        } catch (cancelled: CancellationException) {
            if (state.value !is UpdateState.Installing) state.value = previous
            throw cancelled
        } catch (error: Exception) {
            state.value = UpdateState.Failed("업데이트 실패 · ${error.message ?: "인터넷 연결을 확인해 주세요"}")
            return false
        } finally {
            operation.unlock()
        }
    }

    /** 이미 잠금을 잡은 흐름에서만 조회해 진행 중인 다운로드 상태를 덮어쓰지 않는다 */
    private suspend fun checkUnlocked(currentVersion: String) {
        state.value = UpdateState.Checking
        state.value = withContext(Dispatchers.IO) {
            try {
                // 응답이 안 오면 "확인 중"에 영원히 매달린다 — 연결·읽기 5초씩에 끊는다
                val connection = URL(RELEASE_API).openConnection() as HttpURLConnection
                connection.connectTimeout = 5_000
                connection.readTimeout = 5_000
                val body = try {
                    connection.inputStream.bufferedReader().use { it.readText() }
                } finally { connection.disconnect() }
                currentCoroutineContext().ensureActive()
                val json = Json.parseToJsonElement(body) as JsonObject

                val latest = (json["tag_name"] as? JsonPrimitive)?.content.orEmpty().removePrefix("v")
                val apkUrl = (json["assets"] as? JsonArray)?.firstNotNullOfOrNull { asset ->
                    ((asset as JsonObject)["browser_download_url"] as? JsonPrimitive)
                        ?.content?.takeIf { it.endsWith(".apk") }
                }

                // "다르면 새 버전"이 아니라 실제로 높은지 본다.
                // 릴리스보다 앞선 로컬 빌드에서 옛 APK를 새 버전이라고 안내하는 사고를 막는다
                val notes = (json["body"] as? JsonPrimitive)?.content?.trim()?.takeIf { it.isNotBlank() }
                if (isNewer(latest, currentVersion)) UpdateState.Available(latest, apkUrl, notes)
                else UpdateState.UpToDate
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                UpdateState.Failed("새 버전을 확인하지 못했습니다. 인터넷 연결을 확인하세요.")
            }
        }
    }

    /** 받아둔 APK. 앱을 열었을 때 이어서 설치한다 */
    fun pendingApk(context: Context): File? {
        if (!isNewer(pendingVersion(context), BuildConfig.VERSION_NAME)) return null
        return File(context.cacheDir, "update.apk").takeIf { it.length() > 0 }
    }

    /** 재시작 뒤에도 받아 둔 버전을 잃지 않는다 */
    fun pendingVersion(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("downloadedVersion", "").orEmpty()

    /** APK를 내려받는다. 설치는 앱이 화면에 있을 때 [install]로 잇는다 */
    private suspend fun downloadUnlocked(context: Context, version: String, apkUrl: String) {
        state.value = UpdateState.Downloading(version, 0)
        withContext(Dispatchers.IO) {
            val part = File(context.cacheDir, "update.apk.part")
            try {
                require(isNewer(version, BuildConfig.VERSION_NAME)) { "이미 설치된 버전입니다" }
                require(URL(apkUrl).protocol == "https") { "안전하지 않은 다운로드 주소입니다" }
                val connection = URL(apkUrl).openConnection() as HttpURLConnection
                connection.connectTimeout = 10_000
                connection.readTimeout = 30_000
                connection.instanceFollowRedirects = true
                val total = connection.contentLengthLong
                var read = 0L
                try {
                connection.inputStream.use { input ->
                    part.outputStream().use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val n = input.read(buffer)
                            if (n < 0) break
                            output.write(buffer, 0, n)
                            read += n
                            if (total > 0) {
                                state.value = UpdateState.Downloading(version, (read * 100 / total).toInt().coerceIn(0, 100))
                            }
                        }
                    }
                }
                } finally { connection.disconnect() }
                require(read > 0 && (total < 0 || total == read)) { "다운로드가 완전하지 않습니다" }
                val info = context.packageManager.getPackageArchiveInfo(part.absolutePath, 0)
                require(info?.packageName == context.packageName && info.versionName == version) {
                    "이 앱의 해당 버전 APK가 아닙니다"
                }
                currentCoroutineContext().ensureActive()
                val file = File(context.cacheDir, "update.apk")
                check(part.renameTo(file)) { "받은 APK를 저장하지 못했습니다" }
                context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                    .putString("downloadedVersion", version).commit()
                file
            } finally {
                // 미완성 파일은 정상 APK와 분리해서 다음 실행이 설치하지 않게 한다.
                part.delete()
            }
        }

        state.value = UpdateState.Downloaded(version)
    }

    /**
     * 받아둔 APK를 시스템 설치기에 넘긴다.
     * 확인 화면이 뜰 수 있으므로 앱이 화면에 있을 때만 부른다.
     */
    suspend fun install(context: Context, version: String) {
        runUpdate { installUnlocked(context, version) }
    }

    /** 시스템 설치기에 넘기기 전에도 저장된 버전을 확인한다 */
    private suspend fun installUnlocked(context: Context, version: String) {
        val apk = pendingApk(context)
        if (apk == null) {
            state.value = UpdateState.Failed("받아둔 파일이 없습니다. 다시 받아 주세요.")
            return
        }
        // 이 권한이 없으면 시스템이 설치를 아예 시작하지 않는다
        if (!canInstallPackages(context)) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putBoolean("resumeInstall", true).apply()
            state.value = UpdateState.NeedsInstallPermission
            return
        }
        require(version.isBlank() || version == pendingVersion(context)) { "받은 APK 버전이 다릅니다" }
        state.value = UpdateState.Installing(pendingVersion(context))
        // 커밋 이후 취소로 상태를 되돌리면 중복 설치가 가능해지므로 결과 수신까지 설치 상태를 보존한다.
        withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) { handToInstaller(context, apk) }
    }

    /** 권한이 없으면 다운로드 대상을 먼저 보존하고 설정 화면에서 돌아오기를 기다린다 */
    suspend fun downloadAndInstall(context: Context) {
        runUpdate {
            val available = state.value as? UpdateState.Available ?: return@runUpdate
            val url = available.apkUrl ?: error("릴리스에 APK가 없습니다")
            if (!canInstallPackages(context)) {
                context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                    .putBoolean("resumeInstall", true)
                    .putString("permissionVersion", available.version)
                    .putString("permissionUrl", url)
                    .putString("permissionNotes", available.notes).apply()
                state.value = UpdateState.NeedsInstallPermission
                return@runUpdate
            }
            downloadUnlocked(context, available.version, url)
            installUnlocked(context, available.version)
        }
    }

    /** 권한 화면에서 프로세스가 사라져도 보존한 대상의 설치를 이어간다 */
    suspend fun resumeAfterInstallPermission(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!prefs.getBoolean("resumeInstall", false)) return
        if (!canInstallPackages(context)) {
            if (state.value == null) state.value = UpdateState.NeedsInstallPermission
            return
        }
        runUpdate {
            val version = prefs.getString("permissionVersion", "").orEmpty()
            val url = prefs.getString("permissionUrl", null)
            if (isNewer(version, BuildConfig.VERSION_NAME) && url != null) {
                state.value = UpdateState.Available(version, url, prefs.getString("permissionNotes", null))
                clearPermissionWait(context)
                downloadUnlocked(context, version, url)
                installUnlocked(context, version)
            } else {
                clearPermissionWait(context)
                if (pendingApk(context) != null) installUnlocked(context, pendingVersion(context))
                else state.value = UpdateState.UpToDate
            }
        }
    }

    /** 이미 처리한 권한 대기를 다시 실행하지 않는다 */
    private fun clearPermissionWait(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .remove("resumeInstall").remove("permissionVersion").remove("permissionUrl").remove("permissionNotes").apply()
    }

    /** "알 수 없는 앱 설치" 가 이 앱에 허용돼 있는지 */
    fun canInstallPackages(context: Context): Boolean =
        runCatching { context.packageManager.canRequestPackageInstalls() }.getOrDefault(false)

    /** 복사 중 실패하면 설치 세션도 버려 불완전한 설치 대상을 남기지 않는다 */
    private fun handToInstaller(context: Context, apk: File) {
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        // 이 앱이 이 앱을 갈아끼우는 것이므로, 조건이 맞으면 확인 화면 없이 끝난다
        if (Build.VERSION.SDK_INT >= 31) {
            params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }

        val sessionId = installer.createSession(params)
        try {
        installer.openSession(sessionId).use { session ->
            session.openWrite("update", 0, apk.length()).use { output ->
                apk.inputStream().use { it.copyTo(output) }
                session.fsync(output)
            }
            val intent = Intent(context, InstallResultReceiver::class.java)
            val pending = android.app.PendingIntent.getBroadcast(
                context, sessionId, intent,
                android.app.PendingIntent.FLAG_MUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT
            )
            session.commit(pending.intentSender)
        }
        } catch (error: Exception) {
            installer.abandonSession(sessionId)
            throw error
        }
    }

    /** 점으로 나뉜 숫자 버전 비교. "-beta" 같은 꼬리표는 무시하고 자리별 숫자로 본다 */
    fun isNewer(latest: String, current: String): Boolean {
        if (latest.isBlank()) return false
        val a = latest.split(".").map { it.takeWhile(Char::isDigit).toIntOrNull() ?: 0 }
        val b = current.split(".").map { it.takeWhile(Char::isDigit).toIntOrNull() ?: 0 }
        repeat(maxOf(a.size, b.size)) { i ->
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }
}
