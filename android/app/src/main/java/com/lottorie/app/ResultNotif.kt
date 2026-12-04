package com.lottorie.app

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.os.Build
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

/**
 * 추첨 결과 알림 — 토요일 밤 결과가 올라오면 '내 번호'를 채점해 알려준다.
 *
 *  흐름: 웹앱이 대기 중인 내 번호(JSON)를 saveMyNumbers()로 넘김 → 토요일 22:10에 ResultWorker 실행
 *       → Pages 의 latest.json(최신 회차)을 받아 해당 추첨일 번호를 채점 → 알림 → 다음 주 재예약.
 *       결과가 아직 없으면 WorkManager 백오프로 20분 간격 재시도(최대 8회).
 *  저장: SharedPreferences "lottorie_result" (enabled 기본 true, my_numbers JSON)
 */
object ResultNotif {
    private const val PREF = "lottorie_result"
    private const val WORK = "result_check_work"
    const val CHANNEL = "draw_results"
    private const val NOTIF_ID = 1002
    private const val CHECK_HOUR = 22
    private const val CHECK_MIN = 10
    private const val DRAW_END_MIN = 20 * 60 + 45   // 토요일 추첨 마감(웹앱과 동일 규칙)

    // ---------- 설정 ----------
    fun isEnabled(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).getBoolean("enabled", true)

    fun setEnabled(ctx: Context, on: Boolean) {
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().putBoolean("enabled", on).apply()
        schedule(ctx)
    }

    /** 웹앱이 넘긴 대기 번호 목록: [{"label","src","nums":[6개],"date":"yyyy-MM-dd","round"}] */
    fun saveMyNumbers(ctx: Context, json: String) {
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().putString("my_numbers", json).apply()
        schedule(ctx)
    }

    fun getMyNumbers(ctx: Context): JSONArray = try {
        JSONArray(ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString("my_numbers", "[]"))
    } catch (e: Exception) {
        JSONArray()
    }

    // ---------- 예약 ----------
    /** 켜져 있고 대기 번호가 있으면 다음 토요일 22:10 확인 작업 예약, 아니면 취소. */
    fun schedule(ctx: Context) {
        val wm = WorkManager.getInstance(ctx.applicationContext)
        if (!isEnabled(ctx) || getMyNumbers(ctx).length() == 0) {
            wm.cancelUniqueWork(WORK)
            return
        }
        enqueue(ctx, delayToNextCheck())
    }

    private fun enqueue(ctx: Context, delayMs: Long) {
        val req = OneTimeWorkRequestBuilder<ResultWorker>()
            .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.LINEAR, 20, TimeUnit.MINUTES)
            .build()
        WorkManager.getInstance(ctx.applicationContext)
            .enqueueUniqueWork(WORK, ExistingWorkPolicy.REPLACE, req)
    }

    /** 다음 '토요일 22:10'까지 남은 ms. 지금이 토요일 22:10 이후면 다음 주. */
    private fun delayToNextCheck(): Long {
        val now = Calendar.getInstance()
        val next = Calendar.getInstance().apply {
            set(Calendar.DAY_OF_WEEK, Calendar.SATURDAY)
            set(Calendar.HOUR_OF_DAY, CHECK_HOUR)
            set(Calendar.MINUTE, CHECK_MIN)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        while (next.timeInMillis <= now.timeInMillis + 60_000) next.add(Calendar.WEEK_OF_YEAR, 1)
        return next.timeInMillis - now.timeInMillis
    }

    /** 가장 최근에 추첨이 끝난 토요일 yyyy-MM-dd (웹앱 lastDrawDate()와 동일 규칙). */
    fun lastDrawDateIso(): String {
        val c = Calendar.getInstance()
        val dow = c.get(Calendar.DAY_OF_WEEK)            // 일=1 … 토=7
        var back = dow % 7                                // 일=1, 월=2 … 금=6, 토=0
        val minutes = c.get(Calendar.HOUR_OF_DAY) * 60 + c.get(Calendar.MINUTE)
        if (back == 0 && minutes < DRAW_END_MIN) back = 7
        c.add(Calendar.DAY_OF_MONTH, -back)
        return String.format(Locale.US, "%04d-%02d-%02d",
            c.get(Calendar.YEAR), c.get(Calendar.MONTH) + 1, c.get(Calendar.DAY_OF_MONTH))
    }

    // ---------- 채점 ----------
    data class Latest(val round: Int, val date: String, val numbers: Set<Int>, val bonus: Int)

    fun parseLatest(json: String): Latest? = try {
        val o = JSONObject(json)
        val arr = o.getJSONArray("numbers")
        Latest(o.getInt("round"), o.getString("date"),
            (0 until arr.length()).map { arr.getInt(it) }.toSet(), o.getInt("bonus"))
    } catch (e: Exception) {
        null
    }

    /** (맞은 개수, 등수 0~5) — 웹앱 grade()와 동일 규칙. */
    fun grade(nums: List<Int>, actual: Set<Int>, bonus: Int): Pair<Int, Int> {
        val m = nums.count { it in actual }
        val rank = when {
            m == 6 -> 1
            m == 5 && bonus in nums -> 2
            m == 5 -> 3
            m == 4 -> 4
            m == 3 -> 5
            else -> 0
        }
        return m to rank
    }

    /** 해당 추첨일의 내 번호를 채점해 알림 본문 줄 목록을 만든다(없으면 빈 목록). */
    fun gradeLines(ctx: Context, latest: Latest): List<String> {
        val lines = mutableListOf<String>()
        val arr = getMyNumbers(ctx)
        for (i in 0 until arr.length()) {
            val e = arr.optJSONObject(i) ?: continue
            if (e.optString("date") != latest.date) continue
            val na = e.optJSONArray("nums") ?: continue
            val nums = (0 until na.length()).map { na.getInt(it) }
            if (nums.size != 6) continue
            val (m, rank) = grade(nums, latest.numbers, latest.bonus)
            val label = e.optString("label", "")
            val src = e.optString("src", "")
            val who = buildString {
                if (label.isNotBlank()) append(label).append("님 ")
                append(if (src == "saju") "사주" else "패턴(${srcName(src)})")
            }
            lines.add(if (rank > 0) "$who: ${m}개 적중 → ${rank}등 🎉" else "$who: ${m}개 적중 · 낙첨")
        }
        return lines
    }

    private fun srcName(src: String) = when (src) {
        "hot" -> "핫넘버"; "cold" -> "콜드넘버"; "trend" -> "최근트렌드"; "overdue" -> "장기미출현"
        "balanced" -> "균형"; "perfect" -> "완벽밸런스"; "lowhigh" -> "저고균형"; "sumband" -> "합계중심"
        "ending" -> "끝수분산"; "companion" -> "궁합수"; "prime" -> "소수"; "fresh" -> "이월제외"
        "random" -> "무작위"; else -> src
    }

    // ---------- 알림 ----------
    fun ensureChannel(ctx: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(CHANNEL, "추첨 결과 · 내 번호 채점", NotificationManager.IMPORTANCE_DEFAULT)
                .apply { description = "추첨 결과(로또 토요일 · 연금복권 목요일)가 나오면 저장한 내 번호를 채점해 알려드려요" }
            ctx.getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
        }
    }

    fun show(ctx: Context, latest: Latest, lines: List<String>) {
        ensureChannel(ctx)
        val launch = ctx.packageManager.getLaunchIntentForPackage(ctx.packageName)
        val pi = PendingIntent.getActivity(ctx, 1, launch,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val best = lines.firstOrNull { it.contains("🎉") }
        val summary = best ?: lines.first()
        val win = "당첨 ${latest.numbers.sorted().joinToString(" ")} + ${latest.bonus}"
        val notif = NotificationCompat.Builder(ctx, CHANNEL)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("📣 ${latest.round}회 결과 · 내 번호 채점")
            .setContentText(summary)
            .setStyle(NotificationCompat.BigTextStyle().bigText(
                lines.joinToString("\n") + "\n\n" + win + "\n(재미로 보는 추천입니다)"))
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()
        try {
            NotificationManagerCompat.from(ctx).notify(NOTIF_ID, notif)
        } catch (e: SecurityException) {
            // 알림 권한 미허용 시 무시
        }
    }
}

/** 토요일 밤 실행: 최신 회차 확인 → 내 번호 채점 알림 → 다음 주 재예약. 결과가 아직 없으면 재시도. */
class ResultWorker(ctx: Context, params: WorkerParameters) : Worker(ctx, params) {
    override fun doWork(): Result {
        val ctx = applicationContext
        if (!ResultNotif.isEnabled(ctx)) return Result.success()
        val target = ResultNotif.lastDrawDateIso()
        val latest = try {
            SiteUpdater.fetch(SiteUpdater.REMOTE + "latest.json")?.let { ResultNotif.parseLatest(it) }
        } catch (e: Exception) {
            null
        }
        if (latest == null || latest.date != target) {
            // 아직 결과가 반영되지 않음(자동 갱신은 보통 22:00 전후) → 20분 간격 재시도, 8회 넘으면 포기
            return if (runAttemptCount < 8) Result.retry() else finish(ctx)
        }
        val lines = ResultNotif.gradeLines(ctx, latest)
        if (lines.isNotEmpty()) ResultNotif.show(ctx, latest, lines)
        // 앱 동봉 사이트도 최신본으로 (다음에 열 때 바로 채점된 홈이 보이도록)
        try { SiteUpdater.checkNow(ctx) } catch (e: Exception) { }
        return finish(ctx)
    }

    private fun finish(ctx: Context): Result {
        ResultNotif.schedule(ctx)   // 다음 주 토요일 재예약(대기 번호가 남아 있으면)
        return Result.success()
    }
}
