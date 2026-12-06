package uz.daladaftari

import android.Manifest
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject

/** Uchrashuv eslatmalari: belgilangan vaqtda bildirishnoma (AlarmManager). */
object Meet {
    private const val PREF = "meet"
    private const val CH = "uchrashuv"
    private const val ACT = "uz.daladaftari.MEET"

    fun save(ctx: Context, json: String) {
        ctx.getSharedPreferences(PREF, 0).edit().putString("items", json).apply()
    }

    private fun items(ctx: Context): JSONArray =
        try { JSONArray(ctx.getSharedPreferences(PREF, 0).getString("items", "[]")) } catch (_: Exception) { JSONArray() }

    private fun pi(ctx: Context, id: String, flags: Int): PendingIntent? = PendingIntent.getBroadcast(
        ctx, ("m$id").hashCode(),
        Intent(ctx, MeetReceiver::class.java).setAction(ACT).putExtra("id", id),
        flags or PendingIntent.FLAG_IMMUTABLE
    )

    /** Barcha eslatmalarni qayta rejalashtiradi: "ok:N" (aniq vaqtda) yoki "inexact:N". */
    fun schedule(ctx: Context): String {
        val am = ctx.getSystemService(AlarmManager::class.java) ?: return "error"
        val prefs = ctx.getSharedPreferences(PREF, 0)
        prefs.getStringSet("ids", emptySet())?.forEach { id ->
            pi(ctx, id, PendingIntent.FLAG_NO_CREATE)?.let { am.cancel(it); it.cancel() }
        }
        val now = System.currentTimeMillis()
        val arr = items(ctx)
        val ids = HashSet<String>()
        val exact = try { am.canScheduleExactAlarms() } catch (_: Exception) { false }
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("id")
            val at = o.optLong("notifyAt")
            if (id.isEmpty() || at <= now) continue
            val p = pi(ctx, id, PendingIntent.FLAG_UPDATE_CURRENT) ?: continue
            try {
                if (exact) am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, p)
                else am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, p)
                ids += id
            } catch (_: SecurityException) {
                try { am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, p); ids += id } catch (_: Exception) {}
            }
        }
        prefs.edit().putStringSet("ids", ids).apply()
        return (if (exact) "ok:" else "inexact:") + ids.size
    }

    fun notify(ctx: Context, id: String) {
        var found: JSONObject? = null
        val arr = items(ctx)
        for (i in 0 until arr.length()) {
            val x = arr.optJSONObject(i)
            if (x?.optString("id") == id) { found = x; break }
        }
        val m = found ?: return
        if (ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(NotificationChannel(CH, "Uchrashuvlar", NotificationManager.IMPORTANCE_HIGH).apply {
            description = "Uchrashuv vaqti yaqinlashganda eslatma"
        })
        val nid = ("m$id").hashCode()
        val open = PendingIntent.getActivity(
            ctx, nid, Intent(ctx, MainActivity::class.java).putExtra("openRec", "m:$id")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val icon = Icon.createWithResource(ctx, R.drawable.ic_launcher_monochrome)
        val text = m.optString("text")
        val b = Notification.Builder(ctx, CH)
            .setSmallIcon(icon)
            .setContentTitle(m.optString("title").ifBlank { "Uchrashuv" })
            .setContentText(text.lineSequence().firstOrNull() ?: text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setCategory(Notification.CATEGORY_EVENT)
            .setWhen(m.optLong("at", System.currentTimeMillis()))
            .setShowWhen(true)
            .setAutoCancel(true)
            .setContentIntent(open)
        val tel = m.optString("tel").filter { it.isDigit() || it == '+' }
        if (tel.length >= 7) {
            val dial = PendingIntent.getActivity(
                ctx, nid + 1, Intent(Intent.ACTION_DIAL, Uri.parse("tel:$tel")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            b.addAction(Notification.Action.Builder(icon, "Qo'ng'iroq", dial).build())
        }
        val lat = m.optDouble("lat", Double.NaN)
        val lng = m.optDouble("lng", Double.NaN)
        if (!lat.isNaN() && !lng.isNaN()) {
            val nav = PendingIntent.getActivity(
                ctx, nid + 2, Intent(Intent.ACTION_VIEW, Uri.parse("geo:$lat,$lng?q=$lat,$lng")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            b.addAction(Notification.Action.Builder(icon, "Yo'l ko'rsatish", nav).build())
        }
        b.addAction(Notification.Action.Builder(icon, "Ochish", open).build())
        try { nm.notify(nid, b.build()) } catch (_: SecurityException) {}
    }
}

class MeetReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val id = intent.getStringExtra("id") ?: return
        try { Meet.notify(ctx, id) } catch (_: Exception) {}
    }
}
