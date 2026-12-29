package com.wemade.smartnoti

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.LocalDateTime

private const val DAY_BUTTON_PATH = "/api/device/flag"

// 와이파이에 막 붙은 순간은 인터넷이 아직 안 될 수 있다. 그래도 안 되면 10분 감시가 다시 부른다
private val RETRY_WAITS = listOf(5_000L, 20_000L)

/** 서버가 답한 오늘의 버튼 */
@Serializable
internal data class DayButtonState(
    @SerialName("flag") val on: Boolean,
    /** 다시 꺼지는 시각(초). 이때까지는 더 누를 일이 없다 */
    @SerialName("resets_at") val resetsAt: Long,
    /** 켜기 요청의 답에만 있다. 이미 켜져 있었으면 false */
    val changed: Boolean? = null
)

/** 켜기가 어떻게 끝났는지 */
internal sealed interface DayPress {
    data class Pressed(val resetsAt: Long) : DayPress
    data class AlreadyOn(val resetsAt: Long) : DayPress
    data class Held(val why: String) : DayPress
    data class Failed(val why: String) : DayPress
}

/** 다시 물어도 같은 답이 올 거절. 등록이 안 됐거나 주소가 다르다 */
internal class DayButtonRefused(message: String) : Exception(message)

internal fun Macro.dayButton(): Action.DayButton? = actions.filterIsInstance<Action.DayButton>().firstOrNull()

internal fun Action.DayButton.isOpen(now: LocalDateTime): Boolean = inSchedule(now, days, fromMinute, toMinute)

/** 열쇠를 실어 보내므로 암호화된 주소만 받는다. 이 폰 안에서 도는 시험 서버만 예외다 */
internal fun dayButtonUrl(address: String): URL? {
    val uri = runCatching { URI(address.trim().trimEnd('/')) }.getOrNull() ?: return null
    val allowed = uri.scheme == "https" || (uri.scheme == "http" && uri.host == "127.0.0.1")
    if (!allowed || uri.host.isNullOrBlank() || uri.userInfo != null) return null
    if (!uri.path.isNullOrEmpty() || uri.query != null || uri.fragment != null) return null
    return URL(uri.toString() + DAY_BUTTON_PATH)
}

/**
 * 하루에 한 번만 켠다.
 *
 * 켜기 전에 반드시 서버에 먼저 묻는다. 사람이 직접 눌렀든 앞서 켰든 이미 켜져 있으면 켜기 요청을
 * 보내지 않고, 묻지 못했으면 누르지도 않는다. 요청을 보내고 답을 못 받은 때도 다시 물어서 안다.
 *
 * @param call true면 켜기, false면 묻기만
 * @param holdBack 지금 누르면 안 되는 이유. 묻기 전과 켜기 직전에 모두 본다
 */
internal suspend fun pressOnce(
    call: suspend (press: Boolean) -> DayButtonState,
    holdBack: () -> String?,
    waits: List<Long> = RETRY_WAITS
): DayPress {
    var sent = false
    var problem = ""
    for (wait in listOf(0L) + waits) {
        delay(wait)
        holdBack()?.let { return DayPress.Held(it) }
        try {
            val now = call(false)
            if (now.on) return if (sent) DayPress.Pressed(now.resetsAt) else DayPress.AlreadyOn(now.resetsAt)
            holdBack()?.let { return DayPress.Held(it) }
            val again = sent
            sent = true
            val after = call(true)
            // 묻고 켜는 사이에 사람이 눌렀을 수도 있다
            if (after.on) return if (after.changed == false && !again) DayPress.AlreadyOn(after.resetsAt)
            else DayPress.Pressed(after.resetsAt)
            problem = "서버가 켜졌다고 답하지 않음"
        } catch (e: DayButtonRefused) {
            return DayPress.Failed(e.message.orEmpty())
        } catch (e: IOException) {
            problem = "서버에 닿지 못함"
        }
    }
    return DayPress.Failed(problem)
}

/**
 * 오늘의 버튼 서버와 주고받는 자리.
 *
 * 열쇠는 이 폰이 스스로 만들어 백업되지 않는 곳에 두고, 서버에는 그 해시만 등록한다.
 * 그래서 열쇠를 어디에 옮겨 적을 일이 없고, 매크로를 내보내도 함께 나가지 않는다.
 */
internal object DayButtons {
    private const val PREFS = "day_button"
    private const val KEY_FILE = "day_button.key"
    private const val DAY_SECONDS = 86_400L

    /** 서버에 등록할 번호. 열쇠의 해시라 보여도 열쇠를 알 수 없다 */
    fun registration(context: Context): String =
        MessageDigest.getInstance("SHA-256").digest(key(context).toByteArray()).hex()

    /** 오늘 몫이 끝났는지. 직접 누른 것을 확인한 날도 끝난 것이다 */
    fun isDone(context: Context, address: String): Boolean {
        val left = prefs(context).getLong(address, 0L) - System.currentTimeMillis() / 1000
        // 하루보다 먼 시각은 시계가 바뀐 것이다. 믿으면 영영 안 눌린다
        return left in 1..DAY_SECONDS
    }

    suspend fun press(context: Context, action: Action.DayButton, holdBack: () -> String?): DayPress {
        val result = pressOnce({ request(context, action.address, it) }, holdBack)
        val until = when (result) {
            is DayPress.Pressed -> result.resetsAt
            is DayPress.AlreadyOn -> result.resetsAt
            is DayPress.Held, is DayPress.Failed -> null
        }
        if (until != null) prefs(context).edit().putLong(action.address, until).commit()
        return result
    }

    /** 묻기만 한다. 어떤 경우에도 켜지 않는다 */
    suspend fun check(context: Context, action: Action.DayButton): String = try {
        if (request(context, action.address, press = false).on) "연결됨 · 오늘은 이미 켜져 있음"
        else "연결됨 · 오늘은 아직 꺼져 있음"
    } catch (e: DayButtonRefused) {
        e.message.orEmpty()
    } catch (e: IOException) {
        "서버에 닿지 못함"
    }

    private suspend fun request(context: Context, address: String, press: Boolean): DayButtonState =
        withContext(Dispatchers.IO) {
            val url = dayButtonUrl(address) ?: throw DayButtonRefused("주소를 확인해 주세요")
            val connection = url.openConnection() as HttpURLConnection
            try {
                connection.connectTimeout = 5_000
                connection.readTimeout = 8_000
                connection.useCaches = false
                // 와이파이 로그인 화면으로 돌려보내는 답을 따라가면 열쇠가 그쪽으로 나간다
                connection.instanceFollowRedirects = false
                connection.setRequestProperty("Authorization", "Bearer " + key(context))
                connection.setRequestProperty("User-Agent", "SmartNoti")
                if (press) {
                    connection.requestMethod = "POST"
                    connection.doOutput = true
                    connection.setFixedLengthStreamingMode(0)
                    connection.outputStream.close()
                }
                when (val code = connection.responseCode.also {
                    TraceLog.add("버튼", (if (press) "켜기 요청" else "확인 요청") + " · 응답 $it")
                }) {
                    200 -> parse(connection.inputStream.bufferedReader().use { it.readText() })
                    401 -> throw DayButtonRefused("서버에 이 폰이 등록되지 않음")
                    403, 404 -> throw DayButtonRefused("서버가 거절함 · $code")
                    else -> throw IOException("HTTP $code")
                }
            } finally {
                connection.disconnect()
            }
        }

    private fun parse(body: String): DayButtonState = try {
        macroJson.decodeFromString<DayButtonState>(body)
    } catch (e: IllegalArgumentException) {
        throw IOException("알 수 없는 답", e)
    }

    @Synchronized
    private fun key(context: Context): String {
        val file = File(context.noBackupFilesDir, KEY_FILE)
        // 있는데 못 읽으면 새로 만들지 않는다. 새 열쇠는 서버가 모르는 열쇠다
        if (file.exists()) return file.readText()
        val made = ByteArray(32).also { SecureRandom().nextBytes(it) }.hex()
        val draft = File(context.noBackupFilesDir, "$KEY_FILE.new")
        draft.writeText(made)
        if (!draft.renameTo(file)) throw IOException("열쇠를 저장하지 못함")
        return made
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }
}
