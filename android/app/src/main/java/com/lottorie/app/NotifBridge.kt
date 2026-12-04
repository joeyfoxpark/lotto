package com.lottorie.app

import android.content.Context
import android.webkit.JavascriptInterface
import org.json.JSONObject

/** 웹앱(JS) ↔ 네이티브 알림 브리지. window.AndroidNotif 로 노출. */
class NotifBridge(private val ctx: Context) {

    @JavascriptInterface
    fun isSupported(): Boolean = true

    @JavascriptInterface
    fun getSettings(): String {
        val s = NotifScheduler.get(ctx)
        return JSONObject()
            .put("enabled", s.enabled)
            .put("day", s.day)
            .put("hour", s.hour)
            .put("minute", s.minute)
            .put("strategy", s.strategy)
            .put("resultNotif", ResultNotif.isEnabled(ctx))
            .put("pensionReco", PensionNotif.isRecoEnabled(ctx))
            .toString()
    }

    @JavascriptInterface
    fun save(enabled: Boolean, day: Int, hour: Int, minute: Int, strategy: String) {
        NotifScheduler.save(ctx, NotifScheduler.Settings(enabled, day, hour, minute, strategy))
    }

    /**
     * 웹앱이 계산한 사주 번호표 저장.
     * JSON: {"label":"나","key":"saju:...","nums":{"2026-10-31":[..6개..], ...}}
     */
    @JavascriptInterface
    fun saveSajuNumbers(json: String) {
        NotifScheduler.saveSajuJson(ctx, json)
    }

    /** 추첨 결과 알림(내 번호 자동 채점) 켜기/끄기. */
    @JavascriptInterface
    fun setResultNotif(enabled: Boolean) {
        ResultNotif.setEnabled(ctx, enabled)
        PensionNotif.schedule(ctx)   // 연금복권 결과 알림도 같은 스위치를 따른다
    }

    /** 연금복권 '내 번호' 중 아직 추첨 전인 것들. JSON: [{"label","src","band":3,"digits":[..6개..],"date","round"}] */
    @JavascriptInterface
    fun savePensionNumbers(json: String) {
        PensionNotif.saveMyNumbers(ctx, json)
    }

    /** 주간 추천 알림에 연금복권 번호도 함께 보낼지. */
    @JavascriptInterface
    fun setPensionReco(enabled: Boolean) {
        PensionNotif.setRecoEnabled(ctx, enabled)
    }

    /** 웹앱이 계산한 연금복권 사주 번호표(목요일별 조 + 6자리). */
    @JavascriptInterface
    fun savePensionSaju(json: String) {
        PensionNotif.saveSajuJson(ctx, json)
    }

    @JavascriptInterface
    fun sendPensionTest(strategy: String) {
        PensionNotif.showReco(ctx, PensionNotif.recoFor(ctx, strategy))
    }

    /**
     * 웹앱의 '내 번호' 중 아직 추첨 전인 것들.
     * JSON: [{"label":"나","src":"saju","nums":[..6개..],"date":"yyyy-MM-dd","round":1252}, ...]
     */
    @JavascriptInterface
    fun saveMyNumbers(json: String) {
        ResultNotif.saveMyNumbers(ctx, json)
    }

    @JavascriptInterface
    fun sendTest(strategy: String) {
        val r = RecoNumbers.forStrategy(ctx, strategy)
        Notif.show(ctx, r.nums, r.title, r.note)
    }
}
