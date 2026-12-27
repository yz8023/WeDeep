package com.zeroui.template.wechat

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import java.util.Calendar
import java.util.TimeZone

data class TalkerCount(val name: String, val count: Long)

/** Aggregates for one calendar year in the device's local time zone. */
data class AnnualStats(
    val year: Int,
    val total: Long,
    val sent: Long,
    val received: Long,
    val activeDays: Int,
    val longestStreak: Int,
    val categories: List<Pair<String, Long>>,
    val topTalkers: List<TalkerCount>,
    val hourly: LongArray,
    val busiestDay: Pair<String, Long>?,
    val sessionsWithMessages: Int,
)

/** Single pass over every conversation. Heavy on large databases; run off the main thread. */
fun buildAnnualStats(db: ChatDb, year: Int, zone: TimeZone = TimeZone.getDefault()): AnnualStats {
    val cal = Calendar.getInstance(zone)
    val dayMs = 86_400_000L
    var total = 0L
    var sent = 0L
    val hourly = LongArray(24)
    val categoryCounts = LinkedHashMap<ChatCategory, Long>()
    val dayCounts = HashMap<Long, Long>()
    val talkers = mutableListOf<TalkerCount>()
    var sessionsWithMessages = 0

    for (session in db.sessions()) {
        var inYear = 0L
        db.forEachMessage(session.talker) { m ->
            cal.timeInMillis = m.time
            if (cal.get(Calendar.YEAR) != year) return@forEachMessage
            inYear++
            total++
            if (m.isSend) sent++
            hourly[cal.get(Calendar.HOUR_OF_DAY)]++
            val localDay = Math.floorDiv(m.time + zone.getOffset(m.time).toLong(), dayMs)
            dayCounts[localDay] = (dayCounts[localDay] ?: 0L) + 1
            for (c in ChatCategory.entries) if (c.matches(m.content.kind)) categoryCounts[c] = (categoryCounts[c] ?: 0L) + 1
        }
        if (inYear > 0) {
            sessionsWithMessages++
            talkers += TalkerCount(db.displayName(session.talker), inYear)
        }
    }

    val days = dayCounts.keys.sorted()
    var longest = 0
    var run = 0
    var prev = Long.MIN_VALUE
    for (d in days) {
        run = if (d == prev + 1) run + 1 else 1
        if (run > longest) longest = run
        prev = d
    }
    // Day numbers are local-calendar days encoded as UTC, so a UTC calendar yields the right date.
    val utc = Calendar.getInstance(TimeZone.getTimeZone("UTC"))
    val busiest = dayCounts.maxByOrNull { it.value }?.let { (day, n) ->
        utc.timeInMillis = day * dayMs
        val label = "%04d-%02d-%02d".format(utc.get(Calendar.YEAR), utc.get(Calendar.MONTH) + 1, utc.get(Calendar.DAY_OF_MONTH))
        label to n
    }
    return AnnualStats(
        year = year,
        total = total,
        sent = sent,
        received = total - sent,
        activeDays = days.size,
        longestStreak = longest,
        categories = categoryCounts.map { (c, n) -> c.label to n }.sortedByDescending { it.second },
        topTalkers = talkers.sortedByDescending { it.count }.take(10),
        hourly = hourly,
        busiestDay = busiest,
        sessionsWithMessages = sessionsWithMessages,
    )
}

private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

/** Self-contained HTML page: no external CSS, scripts or fonts. */
fun annualHtml(s: AnnualStats, accountLabel: String): String {
    val maxHour = (s.hourly.maxOrNull() ?: 0L).coerceAtLeast(1L)
    val hourBars = (0 until 24).joinToString("") { h ->
        val pct = s.hourly[h] * 100 / maxHour
        "<div class=\"bar\" title=\"${h}:00 ${s.hourly[h]} 条\"><span style=\"height:${pct}%\"></span><i>${h}</i></div>"
    }
    val talkerRows = s.topTalkers.joinToString("") { "<tr><td>${esc(it.name)}</td><td class=\"n\">${it.count}</td></tr>" }
    val categoryRows = s.categories.joinToString("") { "<tr><td>${esc(it.first)}</td><td class=\"n\">${it.second}</td></tr>" }
    val busiest = s.busiestDay?.let { "${it.first}（${it.second} 条）" } ?: "无"
    return """<!doctype html>
<html lang="zh-CN"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>${s.year} 年度聊天总结</title>
<style>
body{margin:0;font-family:system-ui,"PingFang SC","Microsoft YaHei",sans-serif;background:#f4f6f5;color:#1d2521}
header{padding:40px 24px;background:linear-gradient(135deg,#07c160,#06ad56);color:#fff}
header h1{margin:0;font-size:32px}header p{margin:8px 0 0;opacity:.9}
main{max-width:880px;margin:0 auto;padding:24px}
.grid{display:grid;grid-template-columns:repeat(auto-fit,minmax(150px,1fr));gap:12px}
.card{background:#fff;border-radius:14px;padding:16px;box-shadow:0 1px 3px rgba(0,0,0,.06)}
.card b{display:block;font-size:26px}.card span{color:#6b7772;font-size:13px}
h2{font-size:18px;margin:28px 0 12px}
table{width:100%;border-collapse:collapse;background:#fff;border-radius:14px;overflow:hidden}
td{padding:10px 14px;border-bottom:1px solid #eef1f0}td.n{text-align:right;font-variant-numeric:tabular-nums}
.hours{display:flex;align-items:flex-end;gap:4px;height:160px;background:#fff;border-radius:14px;padding:12px}
.bar{flex:1;height:100%;display:flex;flex-direction:column;justify-content:flex-end;align-items:center}
.bar span{width:100%;background:#07c160;border-radius:4px 4px 0 0;min-height:1px}
.bar i{font-style:normal;font-size:10px;color:#6b7772;margin-top:4px}
footer{color:#6b7772;font-size:12px;text-align:center;padding:24px}
</style></head>
<body>
<header><h1>${s.year} 年度聊天总结</h1><p>${esc(accountLabel)}</p></header>
<main>
<div class="grid">
<div class="card"><b>${s.total}</b><span>消息总数</span></div>
<div class="card"><b>${s.sent}</b><span>我发送</span></div>
<div class="card"><b>${s.received}</b><span>我收到</span></div>
<div class="card"><b>${s.sessionsWithMessages}</b><span>有消息的会话</span></div>
<div class="card"><b>${s.activeDays}</b><span>活跃天数</span></div>
<div class="card"><b>${s.longestStreak}</b><span>最长连续活跃（天）</span></div>
</div>
<h2>最活跃的会话</h2>
<table>${talkerRows.ifEmpty { "<tr><td>本年度没有消息</td><td></td></tr>" }}</table>
<h2>消息类型</h2>
<table>${categoryRows.ifEmpty { "<tr><td>普通文本</td><td class=\"n\">${s.total}</td></tr>" }}</table>
<h2>一天中的消息时段</h2>
<div class="hours">$hourBars</div>
<h2>最忙的一天</h2>
<p>$busiest</p>
</main>
<footer>由 WeDeep 生成，仅包含本地数据统计。</footer>
</body></html>
"""
}

/** Writes the HTML report into the chosen folder and returns the created document. */
fun writeAnnualReport(cr: ContentResolver, treeUri: Uri, db: ChatDb, year: Int, accountLabel: String): Uri {
    val stats = buildAnnualStats(db, year)
    val html = annualHtml(stats, accountLabel)
    val treeRoot = DocumentsContract.buildDocumentUriUsingTree(treeUri, DocumentsContract.getTreeDocumentId(treeUri))
    val name = "WeDeep-annual-$year.html"
    val doc = DocumentsContract.createDocument(cr, treeRoot, "text/html", name) ?: error("cannot create $name")
    cr.openOutputStream(doc)!!.use { it.write(html.toByteArray(Charsets.UTF_8)) }
    return doc
}
