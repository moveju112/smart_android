package com.wemade.smartnoti

import android.app.Activity
import android.appwidget.AppWidgetManager
import android.content.Intent
import android.os.Bundle
import android.widget.Toast

private const val REQUEST_BIND = 1
private const val REQUEST_CONFIGURE = 2
private const val KEY_WIDGET_ID = "widgetId"

/**
 * 네이버 지하철 위젯을 이 앱에 등록하는 두 단계를 잇는다.
 *
 * 경로를 고르는 네이버 화면은 밖에 닫혀 있어 일반 인텐트로는 열리지 않는다. 위젯을 품은 앱만
 * AppWidgetHost를 거쳐 열 수 있고, 그 결과는 액티비티로만 돌아와서 화면 없는 액티비티를 따로 둔다.
 */
class SubwayWidgetSetupActivity : Activity() {
    private var widgetId = AppWidgetManager.INVALID_APPWIDGET_ID

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 네이버 화면에 가 있는 동안 회전하면 여기부터 다시 온다. 번호를 새로 받으면 고른 경로를 잃는다
        if (savedInstanceState != null) {
            widgetId = savedInstanceState.getInt(KEY_WIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
            return
        }
        val manager = AppWidgetManager.getInstance(this)
        if (manager.installedProviders.none { it.provider == SubwayWidgets.provider }) {
            return giveUp("네이버 지도에서 대중교통 길안내 위젯을 찾지 못했습니다")
        }
        widgetId = SubwayWidgets.host(this).allocateAppWidgetId()
        if (manager.bindAppWidgetIdIfAllowed(widgetId, SubwayWidgets.provider, SubwayWidgets.options())) {
            return pickRoute()
        }
        startActivityForResult(
            Intent(AppWidgetManager.ACTION_APPWIDGET_BIND)
                .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId)
                .putExtra(AppWidgetManager.EXTRA_APPWIDGET_PROVIDER, SubwayWidgets.provider)
                .putExtra(AppWidgetManager.EXTRA_APPWIDGET_OPTIONS, SubwayWidgets.options()),
            REQUEST_BIND
        )
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(KEY_WIDGET_ID, widgetId)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        when {
            resultCode != RESULT_OK -> giveUp(null)
            requestCode == REQUEST_BIND -> pickRoute()
            else -> {
                setResult(RESULT_OK)
                finish()
            }
        }
    }

    private fun pickRoute() {
        runCatching {
            SubwayWidgets.host(this).startAppWidgetConfigureActivityForResult(this, widgetId, 0, REQUEST_CONFIGURE, null)
        }.onFailure { giveUp("네이버 지도의 경로 고르기 화면을 열지 못했습니다") }
    }

    /** 끝까지 가지 못한 번호를 남기면 빈 위젯이 목록에 쌓인다 */
    private fun giveUp(reason: String?) {
        if (widgetId != AppWidgetManager.INVALID_APPWIDGET_ID) SubwayWidgets.remove(this, widgetId)
        if (reason != null) Toast.makeText(this, reason, Toast.LENGTH_LONG).show()
        setResult(RESULT_CANCELED)
        finish()
    }
}
