package com.rui.ruialert

import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Background monitoring:
 * - EEW (Wolfx) every ~12 s: notify for Aichi areas, forecast (予報) and warning (警報).
 * - JMA feed every ~5 min: special warnings (特別警報) for Nagoya city and
 *   linear precipitation band occurrence info (顕著な大雨に関する情報) for Aichi.
 * The NERV live stream itself never raises a notification (by design).
 */
class MonitorService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var started = false

    // EEW state
    private var eewBaselineDone = false
    private var lastEventId: String? = null
    private var notifiedLevel = 0 // 0 none, 1 forecast, 2 warning
    private var lastForecastMagnitude: Double? = null
    private var lastForecastMaxShindo: String? = null
    private var nationwideEewEventId: String? = null
    private var lastQuakeKey: String? = null
    private var lastQuakeSpokenMy = 0
    private var lastQuakeSpokenMax = 0

    // Tsunami state
    private var tsunamiBaselineDone = false
    private var lastTsunamiId: String? = null
    private var lastTsunamiRank = 0 // 0 none, 1 advisory, 2 warning, 3 major warning

    // Weather state
    private var weatherBaselineDone = false
    private var lastSpecialKey = ""
    private val seenInfoIds = mutableSetOf<String>()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        Notify.ensureChannels(this)
        val notif = Notify.fgsNotification(this)
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(Notify.FGS_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(Notify.FGS_ID, notif)
            }
        } catch (e: Exception) {
            // Never surface this as a crash record; just stop quietly.
            // START_STICKY / the next app launch will try again.
            android.util.Log.e("MonitorService", "startForeground failed", e)
            stopSelf()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!started) {
            started = true
            scope.launch { eewLoop() }
            scope.launch { weatherLoop() }
            scope.launch { tsunamiLoop() }
            scope.launch { quakeInfoLoop() }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private suspend fun eewLoop() {
        Speaker.warmUp(this)
        while (scope.isActive) {
            try {
                checkEew()
            } catch (e: Exception) {
                // network hiccups are expected; keep monitoring
            }
            delay(12_000)
        }
    }

    private fun checkEew() {
        val root = JSONObject(Http.get(Const.WOLFX_EEW_URL, 8000))
        val eventId = root.optString("EventID")
        if (eventId.isEmpty()) return
        if (!eewBaselineDone) {
            // Do not replay whatever EEW was already in flight when the service started.
            eewBaselineDone = true
            lastEventId = eventId
            return
        }
        if (root.optBoolean("isCancel") || root.optBoolean("isTraining")) {
            lastEventId = eventId
            return
        }
        if (eventId != lastEventId) {
            lastEventId = eventId
            notifiedLevel = 0
            lastForecastMagnitude = null
            lastForecastMaxShindo = null
        }
        // Freshness guard: ignore telegrams announced long ago.
        val announced = root.optString("AnnouncedTime")
        val announcedMs = parseDateTime(announced)
        if (announcedMs > 0 && System.currentTimeMillis() - announcedMs > 15 * 60_000) return

        val warnAreas = root.optJSONArray("WarnArea") ?: org.json.JSONArray()
        val loc = LocationStore.current(this)
        var best: JSONObject? = null
        var bestRank = -1
        for (i in 0 until warnAreas.length()) {
            val a = warnAreas.getJSONObject(i)
            if (!a.optString("Chiiki").startsWith(loc.prefName)) continue
            val r = shindoRank(a.optString("Shindo1"))
            if (r > bestRank) {
                bestRank = r
                best = a
            }
        }
        if (best == null) {
            // Once this event has been announced as a local EEW, later
            // telegrams that drop the user's prefecture do not re-announce
            // it as a nationwide one.
            if (notifiedLevel == 0) notifyNationwideEew(root, warnAreas, eventId)
            return
        }
        val area = best

        val isWarn = root.optBoolean("isWarn")
        val magnitude = root.optDouble("Magunitude", root.optDouble("Magnitude", 0.0))
        val maxShindo = root.optString("MaxIntensity", "-")
        if (isWarn) {
            // The warning is announced exactly once per event.
            if (notifiedLevel >= 2) return
        } else {
            // The forecast re-notifies whenever the magnitude or the maximum
            // predicted intensity changes; after a warning, nothing more.
            if (notifiedLevel >= 2) return
            if (notifiedLevel == 1 &&
                magnitude == lastForecastMagnitude &&
                maxShindo == lastForecastMaxShindo
            ) return
        }

        Notify.notifyEew(
            context = this,
            isWarn = isWarn,
            hypocenter = root.optString("Hypocenter", "-"),
            magnitude = magnitude,
            maxShindo = maxShindo,
            warnAreasText = warnAreasText(warnAreas),
            myAreaLabel = area.optString("Chiiki"),
            myShindo = area.optString("Shindo1", "-")
        )
        if (isWarn) {
            notifiedLevel = 2
        } else {
            notifiedLevel = 1
            lastForecastMagnitude = magnitude
            lastForecastMaxShindo = maxShindo
        }
    }

    private suspend fun quakeInfoLoop() {
        while (scope.isActive) {
            try {
                checkQuakeInfo()
            } catch (e: Exception) {
                // keep monitoring
            }
            delay(30_000)
        }
    }

    /**
     * Reads out a confirmed quake when the user's prefecture observed shindo 3+,
     * or the nationwide maximum reached 3+. Names the places that observed the
     * maximum shindo and whether there is a tsunami.
     */
    private fun checkQuakeInfo() {
        val d = QuakeDetailSource.fetch() ?: return
        val key = d.timeText + "|" + d.hypocenter
        val loc = LocationStore.current(this)
        val myScale = d.prefScales[loc.prefName] ?: 0
        if (lastQuakeKey == null) {
            // Baseline: never read out a quake that predates this run.
            lastQuakeKey = key
            lastQuakeSpokenMy = myScale
            lastQuakeSpokenMax = d.maxScale
            return
        }
        if (key != lastQuakeKey) {
            lastQuakeKey = key
            lastQuakeSpokenMy = 0
            lastQuakeSpokenMax = 0
        }
        val myTrigger = myScale >= 30 && myScale > lastQuakeSpokenMy
        val maxTrigger = d.maxScale >= 30 && d.maxScale > lastQuakeSpokenMax
        if (!myTrigger && !maxTrigger) return
        if (myScale > lastQuakeSpokenMy) lastQuakeSpokenMy = myScale
        if (d.maxScale > lastQuakeSpokenMax) lastQuakeSpokenMax = d.maxScale
        val places = if (d.maxScalePlaces.isNotEmpty()) {
            d.maxScalePlaces.joinToString("、")
        } else {
            d.prefScales.filter { it.value == d.maxScale }.keys.joinToString("、")
        }
        val magText = if (d.magnitude % 1.0 == 0.0) d.magnitude.toInt().toString() else d.magnitude.toString()
        val spoken = StringBuilder()
        spoken.append("地震がありました。震源は").append(d.hypocenter)
            .append("、マグニチュード").append(magText).append("。")
        spoken.append("最大震度").append(scaleText(d.maxScale)).append("を、")
            .append(places).append("で観測しました。")
        if (myScale >= 30 && myScale != d.maxScale) {
            spoken.append(loc.prefName).append("では震度").append(scaleText(myScale))
                .append("を観測しました。")
        }
        spoken.append(tsunamiSpeech(d.tsunami))
        Speaker.speak(this, spoken.toString(), critical = false)
        NotifiedLog.add(this, "地震情報（確定震度）", spoken.toString())
    }

    private fun tsunamiSpeech(tsunami: String): String = when (tsunami) {
        "津波の心配なし" -> "津波の心配はありません。"
        "津波の有無は調査中", "津波の有無を調査中" -> "津波の有無は調査中です。"
        "津波の影響はなし（若干の海面変動）" -> "津波の影響はありませんが、若干の海面変動があるかもしれません。"
        "津波情報なし" -> ""
        else -> tsunami + "。"
    }

    private fun scaleText(scale: Int): String = when (scale) {
        10 -> "1"; 20 -> "2"; 30 -> "3"; 40 -> "4"; 45 -> "5弱"
        50 -> "5強"; 55 -> "6弱"; 60 -> "6強"; 70 -> "7"
        else -> scale.toString()
    }

    /** EEWs whose target areas do not include the user's prefecture: announced once per event. */
    private fun notifyNationwideEew(root: JSONObject, warnAreas: org.json.JSONArray, eventId: String) {
        if (eventId == nationwideEewEventId) return
        // Telegrams whose predicted maximum is only shindo 3 carry an empty
        // WarnArea; fall back to the telegram-level hypocenter / MaxIntensity
        // so those forecasts are still announced instead of being dropped.
        val areasText = warnAreasText(warnAreas)
        nationwideEewEventId = eventId
        Notify.notifyEewNationwide(
            context = this,
            hypocenter = root.optString("Hypocenter", "-"),
            magnitude = root.optDouble("Magunitude", root.optDouble("Magnitude", 0.0)),
            maxShindo = root.optString("MaxIntensity", "-"),
            warnAreasText = if (areasText.isNotEmpty()) areasText
                else root.optString("Hypocenter", "-") + "周辺"
        )
    }

    /** Warning areas for display, strongest predicted shindo first. */
    private fun warnAreasText(warnAreas: org.json.JSONArray): String {
        val areas = mutableListOf<Pair<Int, String>>()
        for (i in 0 until warnAreas.length()) {
            val a = warnAreas.getJSONObject(i)
            val chiiki = a.optString("Chiiki")
            if (chiiki.isEmpty()) continue
            val shindo = a.optString("Shindo1")
            areas.add(shindoRank(shindo) to if (shindo.isEmpty()) chiiki else "$chiiki $shindo")
        }
        return areas.sortedByDescending { it.first }.joinToString("、") { it.second }
    }

    private fun shindoRank(s: String): Int = when (s) {
        "7" -> 70; "6強" -> 60; "6弱" -> 55; "5強" -> 50; "5弱" -> 45
        "4" -> 40; "3" -> 30; "2" -> 20; "1" -> 10; else -> 0
    }

    private fun secondsUntil(hhmmss: String): Int? {
        if (hhmmss.isEmpty()) return null
        return try {
            val fmt = SimpleDateFormat("HH:mm:ss", Locale.JAPAN)
            val today = SimpleDateFormat("yyyy/MM/dd", Locale.JAPAN).format(Date())
            val target = SimpleDateFormat("yyyy/MM/dd HH:mm:ss", Locale.JAPAN).parse("$today $hhmmss")
                ?: return null
            ((target.time - System.currentTimeMillis()) / 1000).toInt()
        } catch (e: Exception) {
            null
        }
    }

    private fun parseDateTime(s: String): Long {
        if (s.isEmpty()) return 0
        return try {
            SimpleDateFormat("yyyy/MM/dd HH:mm:ss", Locale.JAPAN).parse(s)?.time ?: 0
        } catch (e: Exception) {
            0
        }
    }

    private suspend fun weatherLoop() {
        while (scope.isActive) {
            try {
                checkWeather()
            } catch (e: Exception) {
                // keep monitoring
            }
            delay(5 * 60_000)
        }
    }

    private fun checkWeather() {
        val loc = LocationStore.current(this)

        // --- Special warnings for the user's prefecture (bosai warning JSON) ---
        val warn = try {
            WarningSource.fetch(loc.prefCode)
        } catch (e: Exception) {
            null
        }
        if (warn != null) {
            if (warn.specials.isEmpty()) {
                lastSpecialKey = ""
            } else {
                val key = loc.prefCode + "|" + warn.reportDatetime + "|" +
                    warn.specials.joinToString(",")
                if (weatherBaselineDone && key != lastSpecialKey) {
                    Notify.notifyWeather(
                        context = this,
                        title = warn.specials.joinToString("・"),
                        text = "${loc.prefName}に発表されています。直ちに安全を確保してください。",
                        purple = true
                    )
                }
                lastSpecialKey = key
            }
        }

        // --- Linear precipitation band (顕著な大雨に関する情報) for the user's prefecture ---
        val core = loc.prefName.removeSuffix("県").removeSuffix("府").removeSuffix("都")
        val entries = try {
            JmaFeed.fetchEntries()
        } catch (e: Exception) {
            emptyList()
        }
        for (e in entries) {
            if (e.id in seenInfoIds) continue
            val isInfoDoc = e.title.contains("気象情報") && !e.title.contains("警報・注意報")
            if (!isInfoDoc) {
                seenInfoIds += e.id
                continue
            }
            if (weatherBaselineDone) {
                val headTitle = try {
                    JmaFeed.fetchHeadTitle(e.link)
                } catch (ex: Exception) {
                    ""
                }
                if (headTitle.contains("顕著な大雨に関する") && headTitle.contains(core)) {
                    Notify.notifyWeather(
                        context = this,
                        title = "線状降水帯 発生情報",
                        text = "顕著な大雨に関する情報が発表されました（${loc.prefName}）。" +
                            "河川の増水や土砂災害に厳重に警戒してください。",
                        purple = false
                    )
                }
            }
            seenInfoIds += e.id
        }
        if (seenInfoIds.size > 400) {
            val keep = seenInfoIds.toList().takeLast(200).toSet()
            seenInfoIds.clear()
            seenInfoIds.addAll(keep)
        }

        weatherBaselineDone = true
    }

    private suspend fun tsunamiLoop() {
        while (scope.isActive) {
            try {
                checkTsunami()
            } catch (e: Exception) {
                // keep monitoring
            }
            delay(30_000)
        }
    }

    /** Tsunami telegrams (P2P 552): notify for Aichi coasts, graded, incl. escalations. */
    private fun checkTsunami() {
        val issue = fetchLatestTsunamiIssue() ?: return
        if (issue.cancelled) {
            if (issue.id == lastTsunamiId) {
                lastTsunamiId = null
                lastTsunamiRank = 0
            }
            tsunamiBaselineDone = true
            return
        }
        val loc = LocationStore.current(this)
        val core = loc.prefName.removeSuffix("県").removeSuffix("府").removeSuffix("都")
        val extraZones = TSUNAMI_EXTRA_ZONES[loc.prefName] ?: emptyList()
        val aichiAreas = issue.areas.filter {
            it.name.contains(core) || extraZones.contains(it.name)
        }
        if (aichiAreas.isEmpty()) {
            tsunamiBaselineDone = true
            return
        }
        fun rank(grade: String) = when (grade) {
            "MajorWarning" -> 3
            "Warning" -> 2
            "Watch" -> 1
            else -> 0
        }
        val top = aichiAreas.maxByOrNull { rank(it.grade) } ?: return
        val topRank = rank(top.grade)
        val isNew = issue.id != lastTsunamiId
        val escalated = !isNew && topRank > lastTsunamiRank
        if (tsunamiBaselineDone && (isNew || escalated) && topRank > 0) {
            val areasText = aichiAreas.joinToString("、") { it.name }
            Notify.notifyTsunami(this, top.grade, areasText)
        }
        lastTsunamiId = issue.id
        lastTsunamiRank = topRank
        tsunamiBaselineDone = true
    }
}

/** Tsunami forecast zones whose names do not contain their prefecture's name. */
private val TSUNAMI_EXTRA_ZONES = mapOf(
    "愛知県" to listOf("伊勢・三河湾"),
    "三重県" to listOf("伊勢・三河湾"),
    "静岡県" to listOf("遠州灘沿岸", "駿河湾沿岸"),
    "東京都" to listOf("東京湾内湾"),
    "千葉県" to listOf("東京湾内湾"),
    "神奈川県" to listOf("東京湾内湾")
)
