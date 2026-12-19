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
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.SystemClock
import org.json.JSONObject

internal object OfficeRule {
    const val DELAY = 60_000L
    fun schedule(target: String, current: String, network: Long, previous: Long): Boolean =
        target.isNotEmpty() && current == target && network != 0L && network != previous

    fun notifyNow(target: String, current: String, network: Long, expected: Long, due: Long, now: Long): Boolean =
        target.isNotEmpty() && current == target && network != 0L && network == expected && due > 0 && now >= due
}

class OfficeReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        OfficeWifi.receive(ctx, intent)
    }
}

object OfficeWifi {
    private const val CONNECT = "uz.daladaftari.OFFICE_CONNECTED"
    private const val REMIND = "uz.daladaftari.OFFICE_REMIND"
    private const val CHANNEL = "office_warm"
    private const val ID = 48129
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("office_wifi", Context.MODE_PRIVATE)
    private fun cm(ctx: Context) = ctx.getSystemService(ConnectivityManager::class.java)
    private fun alarms(ctx: Context) = ctx.getSystemService(AlarmManager::class.java)
    private fun notifications(ctx: Context) = ctx.getSystemService(NotificationManager::class.java)

    // Android tarmoqni EXTRA_NETWORK orqali uzatishi uchun faqat shu aniq receiver mutable.
    private fun watch(ctx: Context) = PendingIntent.getBroadcast(ctx, ID,
        Intent(ctx, OfficeReceiver::class.java).setAction(CONNECT), PendingIntent.FLAG_MUTABLE)
    private fun alarm(ctx: Context) = PendingIntent.getBroadcast(ctx, ID,
        Intent(ctx, OfficeReceiver::class.java).setAction(REMIND), PendingIntent.FLAG_IMMUTABLE)

    private fun issue(ctx: Context): String {
        fun allowed(p: String) = ctx.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED
        if (!allowed(Manifest.permission.ACCESS_FINE_LOCATION) ||
            !allowed(Manifest.permission.ACCESS_BACKGROUND_LOCATION)) return "location"
        if (!allowed(Manifest.permission.POST_NOTIFICATIONS) || !notifications(ctx).areNotificationsEnabled() ||
            notifications(ctx).getNotificationChannel(CHANNEL)?.importance == NotificationManager.IMPORTANCE_NONE) return "notif"
        if (!ctx.getSystemService(LocationManager::class.java).isLocationEnabled) return "gps"
        return ""
    }

    @Suppress("DEPRECATION")
    private fun ssid(ctx: Context): String = try {
        val name = ctx.applicationContext.getSystemService(WifiManager::class.java).connectionInfo?.ssid.orEmpty()
        if (name == WifiManager.UNKNOWN_SSID) "" else name.removeSurrounding("\"")
    } catch (_: SecurityException) { "" }

    private fun wifi(ctx: Context, net: Network) =
        cm(ctx).getNetworkCapabilities(net)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true

    private fun clear(ctx: Context) {
        alarms(ctx).cancel(alarm(ctx))
        notifications(ctx).cancel(ID)
        prefs(ctx).edit().remove("network").remove("due").remove("error").apply()
    }

    @Synchronized fun configure(ctx: Context, action: String, typed: String = ""): String {
        val pref = prefs(ctx)
        when (action) {
            "off" -> {
                pref.edit().putBoolean("on", false).apply()
                clear(ctx)
                runCatching { cm(ctx).unregisterNetworkCallback(watch(ctx)) }
            }
            "use", "manual", "on" -> {
                val problem = issue(ctx)
                if (problem.isNotEmpty()) return status(ctx, problem)
                val name = when(action) {
                    "use" -> ssid(ctx)
                    "manual" -> typed.trim().takeIf { it.toByteArray().size <= 32 }.orEmpty()
                    else -> pref.getString("name", "").orEmpty()
                }
                if (name.isEmpty()) return status(ctx, "wifi")
                if (name != pref.getString("name", "") || !pref.getBoolean("on", false)) clear(ctx)
                pref.edit().putString("name",name).putBoolean("on",true).apply()
                register(ctx)
            }
            "refresh" -> if (pref.getBoolean("on",false)) register(ctx)
        }
        return status(ctx)
    }

    private fun status(ctx: Context, error: String = ""): String {
        val p = prefs(ctx)
        val on = p.getBoolean("on",false)
        val problem = error.ifEmpty {
            if (on) issue(ctx).ifEmpty { p.getString("error","").orEmpty() } else ""
        }
        return JSONObject().put("on",on).put("name",p.getString("name",""))
            .put("error",problem).put("pending",p.getLong("due",0)>SystemClock.elapsedRealtime()).toString()
    }

    @Synchronized fun restore(ctx: Context, reboot: Boolean) {
        if (reboot) clear(ctx)
        if (prefs(ctx).getBoolean("on",false)) register(ctx)
    }

    private fun register(ctx: Context) {
        val p = prefs(ctx)
        try {
            notifications(ctx).createNotificationChannel(NotificationChannel(CHANNEL,
                "Ishxona Wi-Fi eslatmasi", NotificationManager.IMPORTANCE_HIGH))
            val request = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build()
            cm(ctx).registerNetworkCallback(request, watch(ctx))
            p.edit().remove("error").apply()
        } catch (_: RuntimeException) { p.edit().putString("error","register").apply() }
    }

    @Synchronized fun receive(ctx: Context, intent: Intent) {
        val p = prefs(ctx)
        if (!p.getBoolean("on",false)) return
        val target = p.getString("name","").orEmpty()
        val last = p.getLong("network",0)
        val now = SystemClock.elapsedRealtime()
        when (intent.action) {
            CONNECT -> {
                val net = intent.getParcelableExtra(ConnectivityManager.EXTRA_NETWORK, Network::class.java) ?: return
                if (!wifi(ctx,net) || issue(ctx).isNotEmpty()) return
                val handle = net.networkHandle
                if (!OfficeRule.schedule(target,ssid(ctx),handle,last)) return
                val due = now + OfficeRule.DELAY
                try {
                    val am = alarms(ctx)
                    if (am.canScheduleExactAlarms()) am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP,due,alarm(ctx))
                    else am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP,due,alarm(ctx))
                    p.edit().putLong("network",handle).putLong("due",due).remove("error").apply()
                } catch (_: RuntimeException) { p.edit().putString("error","alarm").apply() }
            }
            REMIND -> {
                val due = p.getLong("due",0)
                if (due == 0L || now < due || last == 0L) return
                p.edit().remove("due").apply()
                val net = Network.fromNetworkHandle(last)
                if (!wifi(ctx,net) || issue(ctx).isNotEmpty() ||
                    !OfficeRule.notifyNow(target,ssid(ctx),net.networkHandle,last,due,now)) return
                val text = "Oyog‘ingiz sovqotmasin. Issiq paypoq yoki xona poyabzalini kiyib oling."
                val notification = Notification.Builder(ctx,CHANNEL)
                    .setSmallIcon(R.drawable.ic_launcher_monochrome)
                    .setContentTitle("Ishxonada oyoqlaringizni issiq tuting")
                    .setContentText(text).setStyle(Notification.BigTextStyle().bigText(text))
                    .setCategory(Notification.CATEGORY_REMINDER).setAutoCancel(true)
                    .setContentIntent(PendingIntent.getActivity(ctx,ID,Intent(ctx,MainActivity::class.java),
                        PendingIntent.FLAG_IMMUTABLE)).build()
                try { notifications(ctx).notify(ID,notification) } catch (_: SecurityException) {}
            }
        }
    }
}
