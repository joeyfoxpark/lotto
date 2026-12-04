package com.lottorie.app

import android.app.PendingIntent
import android.content.Context
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.random.Random

/**
 * 연금복권720+ 알림.
 *
 *  1) 결과 알림 — 목요일 19:05 추첨, 자동 갱신은 20:30쯤. 20:40에 PensionResultWorker 가 latest.json 의
 *     "pension" 항목을 받아 '내 번호'를 채점해 알린다. 아직 없으면 20분 간격 재시도(최대 8회).
 *     켜기/끄기는 로또 결과 알림(ResultNotif)과 같은 스위치를 쓴다.
 *  2) 주간 추천 — 로또 주간 알림(RecoWorker)과 같은 시각에 연금복권 번호(조 + 6자리)를 함께 보낸다.
 *
 *  채점 규칙(웹앱 pGrade 와 동일): 1등 조+6자리 / 2등 6자리(조 다름) / 3~7등 끝 5~1자리 / 보너스 6자리(조 무관)
 *  저장: SharedPreferences "lottorie_pension" (my_numbers, reco_enabled, saju_json)
 */
object PensionNotif {
    private const val PREF = "lottorie_pension"
    private const val WORK = "pension_result_work"
    private const val RESULT_NOTIF_ID = 1003
    private const val RECO_NOTIF_ID = 1004
    private const val CHECK_HOUR = 20
    private const val CHECK_MIN = 40
    private const val DRAW_END_MIN = 19 * 60 + 15   // 목요일 추첨 마감(웹앱 PDRAW_END_MIN 과 동일)

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)

    // ---------- 내 번호(대기) ----------
    /** 웹앱이 넘긴 대기 번호: [{"label","src","band":3,"digits":[6개],"date":"yyyy-MM-dd","round"}] */
    fun saveMyNumbers(ctx: Context, json: String) {
        prefs(ctx).edit().putString("my_numbers", json).apply()
        schedule(ctx)
    }

    fun getMyNumbers(ctx: Context): JSONArray = try {
        JSONArray(prefs(ctx).getString("my_numbers", "[]"))
    } catch (e: Exception) {
        JSONArray()
    }

    // ---------- 결과 확인 예약 ----------
    /** 결과 알림이 켜져 있고 대기 번호가 있으면 다음 목요일 20:40 확인 예약, 아니면 취소. */
    fun schedule(ctx: Context) {
        val wm = WorkManager.getInstance(ctx.applicationContext)
        if (!ResultNotif.isEnabled(ctx) || getMyNumbers(ctx).length() == 0) {
            wm.cancelUniqueWork(WORK)
            return
        }
        val req = OneTimeWorkRequestBuilder<PensionResultWorker>()
            .setInitialDelay(delayToNextCheck(), TimeUnit.MILLISECONDS)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.LINEAR, 20, TimeUnit.MINUTES)
            .build()
        wm.enqueueUniqueWork(WORK, ExistingWorkPolicy.REPLACE, req)
    }

    private fun delayToNextCheck(): Long {
        val now = Calendar.getInstance()
        val next = Calendar.getInstance().apply {
            set(Calendar.DAY_OF_WEEK, Calendar.THURSDAY)
            set(Calendar.HOUR_OF_DAY, CHECK_HOUR)
            set(Calendar.MINUTE, CHECK_MIN)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        while (next.timeInMillis <= now.timeInMillis + 60_000) next.add(Calendar.WEEK_OF_YEAR, 1)
        return next.timeInMillis - now.timeInMillis
    }

    private fun iso(c: Calendar): String = String.format(
        Locale.US, "%04d-%02d-%02d",
        c.get(Calendar.YEAR), c.get(Calendar.MONTH) + 1, c.get(Calendar.DAY_OF_MONTH)
    )

    /** 가장 최근에 추첨이 끝난 목요일 yyyy-MM-dd. */
    fun lastDrawDateIso(): String {
        val c = Calendar.getInstance()
        var back = (c.get(Calendar.DAY_OF_WEEK) - Calendar.THURSDAY + 7) % 7
        val minutes = c.get(Calendar.HOUR_OF_DAY) * 60 + c.get(Calendar.MINUTE)
        if (back == 0 && minutes < DRAW_END_MIN) back = 7
        c.add(Calendar.DAY_OF_MONTH, -back)
        return iso(c)
    }

    /** 다가오는 추첨일(목요일) yyyy-MM-dd — 웹앱 nextThursday()와 동일 규칙. */
    fun nextThursdayIso(): String {
        val c = Calendar.getInstance()
        var ahead = (Calendar.THURSDAY - c.get(Calendar.DAY_OF_WEEK) + 7) % 7
        val minutes = c.get(Calendar.HOUR_OF_DAY) * 60 + c.get(Calendar.MINUTE)
        if (ahead == 0 && minutes >= DRAW_END_MIN) ahead = 7
        c.add(Calendar.DAY_OF_MONTH, ahead)
        return iso(c)
    }

    // ---------- 채점 ----------
    data class Latest(val round: Int, val date: String, val band: Int, val number: String, val bonus: String)
    data class Grade(val tail: Int, val rank: Int, val bonus: Boolean)

    /** latest.json 의 "pension": {"round","date","band","number":"6자리","bonus":"6자리"} */
    fun parseLatest(json: String): Latest? = try {
        val o = JSONObject(json).getJSONObject("pension")
        val l = Latest(o.getInt("round"), o.getString("date"), o.getInt("band"),
            o.getString("number"), o.getString("bonus"))
        if (l.number.length == 6 && l.bonus.length == 6) l else null
    } catch (e: Exception) {
        null
    }

    /** (끝에서부터 맞은 자리 수, 등수 0~7, 보너스 당첨 여부) */
    fun grade(band: Int, digits: String, latest: Latest): Grade {
        var k = 0
        while (k < 6 && digits[5 - k] == latest.number[5 - k]) k++
        val rank = when {
            k == 6 -> if (band == latest.band) 1 else 2
            k >= 1 -> 8 - k
            else -> 0
        }
        return Grade(k, rank, digits == latest.bonus)
    }

    fun gradeLines(ctx: Context, latest: Latest): List<String> {
        val lines = mutableListOf<String>()
        val arr = getMyNumbers(ctx)
        for (i in 0 until arr.length()) {
            val e = arr.optJSONObject(i) ?: continue
            if (e.optString("date") != latest.date && e.optInt("round", -1) != latest.round) continue
            val da = e.optJSONArray("digits") ?: continue
            if (da.length() != 6) continue
            val digits = (0 until 6).joinToString("") { da.optInt(it).toString() }
            val band = e.optInt("band", 0)
            val g = grade(band, digits, latest)
            val label = e.optString("label", "")
            val src = e.optString("src", "")
            val who = buildString {
                if (label.isNotBlank()) append(label).append("님 ")
                append(if (src == "saju") "사주" else "패턴(${srcName(src)})")
                append(" ").append(band).append("조 ").append(digits)
            }
            val wins = mutableListOf<String>()
            if (g.rank > 0) wins.add("${g.rank}등 🎉")
            if (g.bonus) wins.add("보너스 🎉")
            lines.add(if (wins.isEmpty()) "$who: 낙첨" else "$who: ${wins.joinToString(" · ")}")
        }
        return lines
    }

    private fun srcName(src: String) = when (src) {
        "hot" -> "핫넘버"; "cold" -> "콜드넘버"; "trend" -> "최근트렌드"; "balanced" -> "균형"
        "unique" -> "숫자분산"; "ending" -> "끝수강세"; "random" -> "무작위"; else -> src
    }

    private fun launchIntent(ctx: Context, requestCode: Int): PendingIntent {
        val launch = ctx.packageManager.getLaunchIntentForPackage(ctx.packageName)
        return PendingIntent.getActivity(ctx, requestCode, launch,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    fun showResult(ctx: Context, latest: Latest, lines: List<String>) {
        ResultNotif.ensureChannel(ctx)
        val summary = lines.firstOrNull { it.contains("🎉") } ?: lines.first()
        val win = "1등 ${latest.band}조 ${latest.number} · 보너스 ${latest.bonus}"
        val notif = NotificationCompat.Builder(ctx, ResultNotif.CHANNEL)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("📣 연금복권 ${latest.round}회 결과 · 내 번호 채점")
            .setContentText(summary)
            .setStyle(NotificationCompat.BigTextStyle().bigText(
                lines.joinToString("\n") + "\n\n" + win + "\n(재미로 보는 추천입니다)"))
            .setAutoCancel(true)
            .setContentIntent(launchIntent(ctx, 2))
            .build()
        try {
            NotificationManagerCompat.from(ctx).notify(RESULT_NOTIF_ID, notif)
        } catch (e: SecurityException) {
            // 알림 권한 미허용 시 무시
        }
    }

    // ---------- 주간 추천 ----------
    data class Reco(val title: String, val band: Int, val digits: List<Int>, val note: String?)

    private const val DEFAULT_TITLE = "🍀 이번 주 연금복권720+ 추천번호"

    fun isRecoEnabled(ctx: Context): Boolean = prefs(ctx).getBoolean("reco_enabled", false)

    fun setRecoEnabled(ctx: Context, on: Boolean) {
        prefs(ctx).edit().putBoolean("reco_enabled", on).apply()
    }

    /**
     * 웹앱이 계산한 주차별 연금복권 사주 번호표.
     * JSON: {"label":"나","key":"saju:...","nums":{"2026-12-10":{"band":3,"digits":[..6개..]}, ...}}
     */
    fun saveSajuJson(ctx: Context, json: String) {
        prefs(ctx).edit().putString("saju_json", json).apply()
    }

    private fun randomDigits(): List<Int> = List(6) { Random.nextInt(0, 10) }

    /** 홀짝·저고(0~4/5~9) 2~4개씩, 같은 숫자는 2번까지 — 웹앱 '균형' 전략과 동일 규칙. */
    private fun balancedDigits(): List<Int> {
        repeat(2000) {
            val d = randomDigits()
            val odd = d.count { it % 2 == 1 }
            val low = d.count { it <= 4 }
            val maxDup = d.groupingBy { it }.eachCount().values.maxOrNull() ?: 0
            if (odd in 2..4 && low in 2..4 && maxDup <= 2) return d
        }
        return randomDigits()
    }

    private fun generated(strategy: String, note: String?): Reco {
        val digits = if (strategy == "random") randomDigits() else balancedDigits()
        return Reco(DEFAULT_TITLE, Random.nextInt(1, 6), digits, note)
    }

    fun recoFor(ctx: Context, strategy: String): Reco {
        if (!strategy.startsWith("saju")) return generated(strategy, null)
        val json = prefs(ctx).getString("saju_json", null)
        if (json != null) {
            try {
                val o = JSONObject(json)
                if (!o.has("key") || o.getString("key") == strategy) {
                    val key = nextThursdayIso()
                    val e = o.getJSONObject("nums").optJSONObject(key)
                    val da = e?.optJSONArray("digits")
                    val band = e?.optInt("band", 0) ?: 0
                    if (da != null && da.length() == 6 && band in 1..5) {
                        val label = o.optString("label", "")
                        val who = if (label.isNotBlank()) "${label}님의 " else "내 "
                        return Reco("🔮 ${who}이번 주 연금복권 사주 번호", band,
                            (0 until 6).map { da.getInt(it) }, "추첨일 ${key}의 기운을 반영한 번호예요")
                    }
                }
            } catch (e: Exception) {
            }
        }
        return generated("balanced", "사주 번호를 다시 받으려면 앱을 한 번 열어주세요")
    }

    fun showReco(ctx: Context, r: Reco) {
        Notif.ensureChannel(ctx)
        val text = "${r.band}조   ${r.digits.joinToString("  ")}"
        val big = StringBuilder(text).append("\n\n")
        if (!r.note.isNullOrBlank()) big.append(r.note).append("\n")
        big.append("행운을 빌어요! (재미로 보는 추천입니다)")
        val notif = NotificationCompat.Builder(ctx, Notif.CHANNEL)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(r.title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(big.toString()))
            .setAutoCancel(true)
            .setContentIntent(launchIntent(ctx, 3))
            .build()
        try {
            NotificationManagerCompat.from(ctx).notify(RECO_NOTIF_ID, notif)
        } catch (e: SecurityException) {
            // 알림 권한 미허용 시 무시
        }
    }
}

/** 목요일 밤 실행: latest.json 의 연금복권 최신 회차 확인 → 내 번호 채점 알림 → 다음 주 재예약. */
class PensionResultWorker(ctx: Context, params: WorkerParameters) : Worker(ctx, params) {
    override fun doWork(): Result {
        val ctx = applicationContext
        if (!ResultNotif.isEnabled(ctx)) return Result.success()
        val target = PensionNotif.lastDrawDateIso()
        val latest = try {
            SiteUpdater.fetch(SiteUpdater.REMOTE + "latest.json")?.let { PensionNotif.parseLatest(it) }
        } catch (e: Exception) {
            null
        }
        if (latest == null || latest.date != target) {
            // 아직 결과가 반영되지 않음(자동 갱신은 보통 20:30 전후) → 20분 간격 재시도, 8회 넘으면 포기
            return if (runAttemptCount < 8) Result.retry() else finish(ctx)
        }
        val lines = PensionNotif.gradeLines(ctx, latest)
        if (lines.isNotEmpty()) PensionNotif.showResult(ctx, latest, lines)
        try { SiteUpdater.checkNow(ctx) } catch (e: Exception) { }
        return finish(ctx)
    }

    private fun finish(ctx: Context): Result {
        PensionNotif.schedule(ctx)   // 다음 주 목요일 재예약(대기 번호가 남아 있으면)
        return Result.success()
    }
}
