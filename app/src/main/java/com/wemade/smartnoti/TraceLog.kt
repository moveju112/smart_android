package com.wemade.smartnoti

import android.content.Context
import java.io.File
import java.io.PrintWriter
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** 이만큼 지난 날의 기록은 지운다 */
internal const val TRACE_KEEP_DAYS = 14L

/** 파일 이름 앞의 날짜로 지울 것을 고른다. 날짜로 읽히지 않는 것은 우리 것이 아니라 건드리지 않는다 */
internal fun traceToDrop(names: List<String>, today: LocalDate): List<String> = names.filter { name ->
    val day = runCatching { LocalDate.parse(name.take(10)) }.getOrNull()
    day != null && day <= today.minusDays(TRACE_KEEP_DAYS)
}

/**
 * 나중에 원인을 짚으려고 남기는 자세한 기록.
 *
 * [RunLog]는 화면에 보여 주는 것이라 짧아야 한다. 여기에는 위치를 켜고 끈 이유와 판정에 쓴 값까지 적는다.
 * 어디를 다녔는지는 남기지 않으려고 좌표 대신 정한 장소까지의 거리만 적는다.
 *
 * 다른 앱이 볼 수 없게 앱 안에만 둔다. USB로 연결한 PC에서는 최근 며칠 치를 이렇게 읽는다.
 * `adb shell dumpsys activity service com.wemade.smartnoti/.MacroService 3`
 */
object TraceLog {
    private const val FOLDER = "trace"
    private const val MAX_BYTES = 1024 * 1024L

    private val clock = DateTimeFormatter.ofPattern("HH:mm:ss.SSS")

    // 위치와 와이파이 신호는 서로 다른 스레드에서 온다. 한 줄로 세워 순서대로 적는다
    private val writer = Executors.newSingleThreadExecutor { Thread(it, "trace").apply { isDaemon = true } }

    @Volatile
    private var folder: File? = null

    @Synchronized
    fun attach(context: Context) {
        if (folder != null) return
        val home = File(context.applicationContext.filesDir, FOLDER)
        folder = home
        // 죽는 순간은 순서를 기다릴 틈이 없어 바로 적는다
        val before = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching { write(home, LocalDateTime.now(), "죽음", error.stackTraceToString().take(4000)) }
            before?.uncaughtException(thread, error)
        }
    }

    fun add(tag: String, message: String) {
        val home = folder ?: return
        val now = LocalDateTime.now()
        writer.execute { runCatching { write(home, now, tag, message) } }
    }

    private fun write(home: File, now: LocalDateTime, tag: String, message: String) {
        val today = now.toLocalDate()
        val file = File(home, "$today.txt")
        if (!file.exists()) {
            home.mkdirs()
            traceToDrop(home.list().orEmpty().toList(), today).forEach { File(home, it).delete() }
        } else if (file.length() > MAX_BYTES) {
            // 하루치가 너무 커지면 앞부분을 한 번만 떼어 둔다. 그래야 가장 최근 것이 늘 남는다
            file.renameTo(File(home, "$today-1.txt"))
        }
        file.appendText("${now.format(clock)} [$tag] $message\n")
    }

    /** 최근 [days]일 치를 오래된 것부터 적는다 */
    fun dump(out: PrintWriter, days: Int) {
        val home = folder ?: return
        runCatching { writer.submit {}.get(2, TimeUnit.SECONDS) }
        val from = LocalDate.now().minusDays(days - 1L).toString()
        home.listFiles().orEmpty().filter { it.name >= from }.sortedBy { it.name }.forEach { file ->
            out.println("== ${file.name}")
            runCatching { file.forEachLine { out.println(it) } }
        }
    }
}
