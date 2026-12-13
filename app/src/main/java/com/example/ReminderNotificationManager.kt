package com.example

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

object ReminderNotificationManager {

  const val CHANNEL_ID = "pms_smart_reminders_v1"
  const val GROUP_KEY = "com.example.PMS_SMART_REMINDERS_GROUP"
  const val SUMMARY_NOTIFICATION_ID = 90001
  const val ACTION_DONE = "com.example.action.REMINDER_DONE"
  const val ACTION_SNOOZE = "com.example.action.REMINDER_SNOOZE"
  const val ACTION_DAILY_REFRESH = "com.example.action.REMINDER_DAILY_REFRESH"
  const val EXTRA_REMINDER_ID = "extra_reminder_id"
  const val EXTRA_OPEN_REMINDERS = "extra_open_reminders"

  private const val PREFS_NAME = "pms_reminder_notifications"
  private const val KEY_ENABLED = "enabled"
  private const val KEY_ALWAYS_SHOW = "always_show"
  private const val KEY_SNOOZE_MODE = "snooze_mode"
  private const val KEY_REMINDERS_JSON = "reminders_json"
  private const val KEY_POSTED_IDS = "posted_ids"
  private const val KEY_PENDING_ACTIONS = "pending_actions"
  private const val DAILY_ALARM_REQUEST_CODE = 88001
  private const val SNOOZE_ALARM_REQUEST_CODE = 88002

  @Volatile
  var liveActionListener: ((reminderId: String, action: String, snoozeMode: String) -> Unit)? = null

  fun ensureChannel(context: Context) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
      val existing = manager.getNotificationChannel(CHANNEL_ID)
      if (existing != null) return
      val channel = NotificationChannel(
        CHANNEL_ID,
        context.getString(R.string.notif_channel_reminders_name),
        NotificationManager.IMPORTANCE_HIGH
      ).apply {
        description = context.getString(R.string.notif_channel_reminders_desc)
        enableLights(true)
        lightColor = 0xFF1D4ED8.toInt()
        setShowBadge(true)
      }
      manager.createNotificationChannel(channel)
    }
  }

  fun hasNotificationPermission(context: Context): Boolean {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
      ContextCompat.checkSelfPermission(
        context,
        Manifest.permission.POST_NOTIFICATIONS
      ) == PackageManager.PERMISSION_GRANTED
    } else {
      NotificationManagerCompat.from(context).areNotificationsEnabled()
    }
  }

  fun getStatusJson(context: Context): String {
    val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    val posted = parseIntSet(prefs.getString(KEY_POSTED_IDS, "[]"))
    return JSONObject().apply {
      put("granted", hasNotificationPermission(context))
      put("enabled", prefs.getBoolean(KEY_ENABLED, true))
      put("alwaysShow", prefs.getBoolean(KEY_ALWAYS_SHOW, true))
      put("snoozeMode", prefs.getString(KEY_SNOOZE_MODE, "1d") ?: "1d")
      put("activeCount", posted.size)
    }.toString()
  }

  fun syncFromWeb(context: Context, payloadJson: String, forceAlert: Boolean = false) {
    val parsed = runCatching { JSONObject(payloadJson) }.getOrNull() ?: return
    val enabled = parsed.optBoolean("enabled", true)
    val alwaysShow = parsed.optBoolean("alwaysShow", true)
    val snoozeMode = parsed.optString("snoozeMode", "1d").ifBlank { "1d" }
    val reminders = parsed.optJSONArray("reminders") ?: JSONArray()

    val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    prefs.edit()
      .putBoolean(KEY_ENABLED, enabled)
      .putBoolean(KEY_ALWAYS_SHOW, alwaysShow)
      .putString(KEY_SNOOZE_MODE, snoozeMode)
      .putString(KEY_REMINDERS_JSON, reminders.toString())
      .apply()

    refreshAllNotifications(context, forceAlert = forceAlert)
  }

  fun handleNotificationAction(context: Context, reminderId: String, action: String) {
    if (reminderId.isBlank()) return
    val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    val snoozeMode = prefs.getString(KEY_SNOOZE_MODE, "1d") ?: "1d"
    val nowMs = System.currentTimeMillis()

    // 1. Update mirrored reminder list immediately so balance notifications stay accurate
    val list = runCatching { JSONArray(prefs.getString(KEY_REMINDERS_JSON, "[]")) }
      .getOrElse { JSONArray() }
    val updated = JSONArray()
    for (i in 0 until list.length()) {
      val item = list.optJSONObject(i) ?: continue
      if (item.optString("id") == reminderId) {
        if (action == ACTION_DONE) {
          // Completed: omit from active reminders mirror
          continue
        } else if (action == ACTION_SNOOZE) {
          val nextWakeMs = computeSnoozeUntilMs(nowMs, snoozeMode)
          item.put("snoozedUntilMs", nextWakeMs)
          if (item.optString("type") == "promise" && snoozeMode != "3h") {
            val days = if (snoozeMode == "2d") 2 else 1
            item.put("dueDate", addDaysIso(todayIso(), days))
          }
          updated.put(item)
        } else {
          updated.put(item)
        }
      } else {
        updated.put(item)
      }
    }

    // 2. Queue action for WebView state sync
    val normalizedAction = if (action == ACTION_DONE) "done" else "snooze"
    val queue = runCatching { JSONArray(prefs.getString(KEY_PENDING_ACTIONS, "[]")) }
      .getOrElse { JSONArray() }
    queue.put(
      JSONObject().apply {
        put("reminderId", reminderId)
        put("action", normalizedAction)
        put("snoozeMode", snoozeMode)
        put("timestampMs", nowMs)
      }
    )

    prefs.edit()
      .putString(KEY_REMINDERS_JSON, updated.toString())
      .putString(KEY_PENDING_ACTIONS, queue.toString())
      .apply()

    // 3. Immediately dismiss this notification while keeping all remaining balance reminders active
    refreshAllNotifications(context, forceAlert = false)

    // 4. Notify live WebView immediately if MainActivity is open
    liveActionListener?.invoke(reminderId, normalizedAction, snoozeMode)
  }

  fun consumePendingActionsJson(context: Context): String {
    val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    val raw = prefs.getString(KEY_PENDING_ACTIONS, "[]") ?: "[]"
    if (raw != "[]") {
      prefs.edit().putString(KEY_PENDING_ACTIONS, "[]").apply()
    }
    return raw
  }

  fun clearPendingAction(context: Context, reminderId: String) {
    val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    val queue = runCatching { JSONArray(prefs.getString(KEY_PENDING_ACTIONS, "[]")) }
      .getOrElse { JSONArray() }
    val remaining = JSONArray()
    for (i in 0 until queue.length()) {
      val item = queue.optJSONObject(i) ?: continue
      if (item.optString("reminderId") != reminderId) {
        remaining.put(item)
      }
    }
    prefs.edit().putString(KEY_PENDING_ACTIONS, remaining.toString()).apply()
  }

  @SuppressLint("MissingPermission")
  fun refreshAllNotifications(context: Context, forceAlert: Boolean = false) {
    ensureChannel(context)
    val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    val enabled = prefs.getBoolean(KEY_ENABLED, true)
    val alwaysShow = prefs.getBoolean(KEY_ALWAYS_SHOW, true)
    val snoozeMode = prefs.getString(KEY_SNOOZE_MODE, "1d") ?: "1d"
    val previousIds = parseIntSet(prefs.getString(KEY_POSTED_IDS, "[]"))
    val nm = NotificationManagerCompat.from(context)

    if (!enabled || !hasNotificationPermission(context)) {
      previousIds.forEach { nm.cancel(it) }
      nm.cancel(SUMMARY_NOTIFICATION_ID)
      prefs.edit().putString(KEY_POSTED_IDS, "[]").apply()
      cancelScheduledAlarms(context)
      return
    }

    val list = runCatching { JSONArray(prefs.getString(KEY_REMINDERS_JSON, "[]")) }
      .getOrElse { JSONArray() }
    val nowMs = System.currentTimeMillis()
    val dueItems = mutableListOf<JSONObject>()
    var earliestFutureSnoozeMs: Long? = null

    for (i in 0 until list.length()) {
      val item = list.optJSONObject(i) ?: continue
      val snoozedUntilMs = item.optLong("snoozedUntilMs", 0L)
      if (snoozedUntilMs > nowMs) {
        if (earliestFutureSnoozeMs == null || snoozedUntilMs < earliestFutureSnoozeMs) {
          earliestFutureSnoozeMs = snoozedUntilMs
        }
        continue
      }
      if (isReminderCurrentlyDue(item, nowMs)) {
        dueItems.add(item)
      }
    }

    val newIds = mutableSetOf<Int>()
    val largeIconBitmap = loadAppLogoBitmap(context)
    val snoozeLabel = when (snoozeMode) {
      "3h" -> "${context.getString(R.string.notif_action_snooze)} 3h"
      "2d" -> "${context.getString(R.string.notif_action_snooze)} 2d"
      else -> "${context.getString(R.string.notif_action_snooze)} 1d"
    }

    dueItems.forEach { item ->
      val reminderId = item.optString("id")
      if (reminderId.isBlank()) return@forEach
      val notifId = notificationIdFor(reminderId)
      newIds.add(notifId)

      val title = item.optString("title").ifBlank {
        val name = item.optString("customerName", "Customer")
        val badge = if (item.optString("type") == "chit_needed") "Chit Alert" else "Payment Promise"
        "$name · $badge"
      }
      val body = item.optString("body").ifBlank { "Pending Smart Reminder" }

      val openIntent = Intent(context, MainActivity::class.java).apply {
        flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        putExtra(EXTRA_OPEN_REMINDERS, true)
        putExtra(EXTRA_REMINDER_ID, reminderId)
      }
      val openPendingIntent = PendingIntent.getActivity(
        context,
        notifId,
        openIntent,
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
      )

      val doneIntent = Intent(context, ReminderActionReceiver::class.java).apply {
        action = ACTION_DONE
        putExtra(EXTRA_REMINDER_ID, reminderId)
      }
      val donePendingIntent = PendingIntent.getBroadcast(
        context,
        notifId + 100000,
        doneIntent,
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
      )

      val snoozeIntent = Intent(context, ReminderActionReceiver::class.java).apply {
        action = ACTION_SNOOZE
        putExtra(EXTRA_REMINDER_ID, reminderId)
      }
      val snoozePendingIntent = PendingIntent.getBroadcast(
        context,
        notifId + 200000,
        snoozeIntent,
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
      )

      val isNewlyAppearing = !previousIds.contains(notifId)
      val builder = NotificationCompat.Builder(context, CHANNEL_ID)
        .setSmallIcon(R.drawable.ic_notification_pms)
        .setColor(0xFF1D4ED8.toInt())
        .setContentTitle(title)
        .setContentText(body)
        .setStyle(NotificationCompat.BigTextStyle().bigText(body))
        .setPriority(NotificationCompat.PRIORITY_HIGH)
        .setCategory(NotificationCompat.CATEGORY_REMINDER)
        .setGroup(GROUP_KEY)
        .setContentIntent(openPendingIntent)
        .setOngoing(alwaysShow)
        .setAutoCancel(!alwaysShow)
        .setOnlyAlertOnce(!forceAlert && !isNewlyAppearing)
        .addAction(0, "✓ ${context.getString(R.string.notif_action_done)}", donePendingIntent)
        .addAction(0, "⏰ $snoozeLabel", snoozePendingIntent)

      if (largeIconBitmap != null) {
        builder.setLargeIcon(largeIconBitmap)
      }

      runCatching { nm.notify(notifId, builder.build()) }
    }

    // Cancel any notifications that were completed, snoozed, or deleted
    previousIds.filter { it !in newIds }.forEach { obsoleteId ->
      nm.cancel(obsoleteId)
    }

    // Post or clear group summary notification so balance count stays visible
    if (dueItems.isNotEmpty()) {
      val openSummaryIntent = Intent(context, MainActivity::class.java).apply {
        flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        putExtra(EXTRA_OPEN_REMINDERS, true)
      }
      val openSummaryPending = PendingIntent.getActivity(
        context,
        SUMMARY_NOTIFICATION_ID,
        openSummaryIntent,
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
      )
      val inbox = NotificationCompat.InboxStyle()
        .setBigContentTitle(context.getString(R.string.notif_summary_title))
        .setSummaryText(context.getString(R.string.notif_summary_text, dueItems.size))
      dueItems.take(5).forEach { item ->
        inbox.addLine("${item.optString("customerName")}: ${item.optString("body")}")
      }

      val summaryBuilder = NotificationCompat.Builder(context, CHANNEL_ID)
        .setSmallIcon(R.drawable.ic_notification_pms)
        .setColor(0xFF1D4ED8.toInt())
        .setContentTitle(context.getString(R.string.notif_summary_title))
        .setContentText(context.getString(R.string.notif_summary_text, dueItems.size))
        .setStyle(inbox)
        .setNumber(dueItems.size)
        .setGroup(GROUP_KEY)
        .setGroupSummary(true)
        .setOngoing(alwaysShow)
        .setAutoCancel(!alwaysShow)
        .setOnlyAlertOnce(true)
        .setContentIntent(openSummaryPending)

      if (largeIconBitmap != null) {
        summaryBuilder.setLargeIcon(largeIconBitmap)
      }
      runCatching { nm.notify(SUMMARY_NOTIFICATION_ID, summaryBuilder.build()) }
    } else {
      nm.cancel(SUMMARY_NOTIFICATION_ID)
    }

    prefs.edit().putString(KEY_POSTED_IDS, intSetToJson(newIds)).apply()
    scheduleDailyAndSnoozeChecks(context, earliestFutureSnoozeMs)
  }

  private fun isReminderCurrentlyDue(item: JSONObject, nowMs: Long): Boolean {
    val type = item.optString("type")
    val cal = Calendar.getInstance().apply { timeInMillis = nowMs }
    val curYear = cal.get(Calendar.YEAR)
    val curMonth = cal.get(Calendar.MONTH)
    val today = todayIso(nowMs)

    return if (type == "chit_needed") {
      val targetYear = item.optInt("targetYear", curYear)
      val targetMonth = item.optInt("targetMonth", curMonth)
      targetYear < curYear || (targetYear == curYear && targetMonth <= curMonth)
    } else {
      val dueDate = item.optString("dueDate")
      dueDate.isNotBlank() && dueDate <= today
    }
  }

  private fun scheduleDailyAndSnoozeChecks(context: Context, earliestFutureSnoozeMs: Long?) {
    val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return

    // 1. Daily morning check at ~9:00 AM (inexact, Play-policy compliant)
    val morningCal = Calendar.getInstance().apply {
      set(Calendar.HOUR_OF_DAY, 9)
      set(Calendar.MINUTE, 0)
      set(Calendar.SECOND, 0)
      set(Calendar.MILLISECOND, 0)
      if (timeInMillis <= System.currentTimeMillis() + 60_000L) {
        add(Calendar.DAY_OF_YEAR, 1)
      }
    }
    val dailyIntent = Intent(context, ReminderScheduleReceiver::class.java).apply {
      action = ACTION_DAILY_REFRESH
    }
    val dailyPending = PendingIntent.getBroadcast(
      context,
      DAILY_ALARM_REQUEST_CODE,
      dailyIntent,
      PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )
    runCatching {
      alarmManager.setInexactRepeating(
        AlarmManager.RTC_WAKEUP,
        morningCal.timeInMillis,
        AlarmManager.INTERVAL_DAY,
        dailyPending
      )
    }

    // 2. Wake-up window for snoozed reminders (e.g. 3h snooze)
    val snoozeIntent = Intent(context, ReminderScheduleReceiver::class.java).apply {
      action = ACTION_DAILY_REFRESH
    }
    val snoozePending = PendingIntent.getBroadcast(
      context,
      SNOOZE_ALARM_REQUEST_CODE,
      snoozeIntent,
      PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )
    if (earliestFutureSnoozeMs != null && earliestFutureSnoozeMs > System.currentTimeMillis()) {
      runCatching {
        alarmManager.setWindow(
          AlarmManager.RTC_WAKEUP,
          earliestFutureSnoozeMs,
          15 * 60 * 1000L,
          snoozePending
        )
      }
    } else {
      alarmManager.cancel(snoozePending)
    }
  }

  private fun cancelScheduledAlarms(context: Context) {
    val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
    listOf(DAILY_ALARM_REQUEST_CODE, SNOOZE_ALARM_REQUEST_CODE).forEach { code ->
      val pi = PendingIntent.getBroadcast(
        context,
        code,
        Intent(context, ReminderScheduleReceiver::class.java).apply { action = ACTION_DAILY_REFRESH },
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
      )
      alarmManager.cancel(pi)
    }
  }

  private fun computeSnoozeUntilMs(nowMs: Long, snoozeMode: String): Long {
    if (snoozeMode == "3h") {
      return nowMs + 3L * 60L * 60L * 1000L
    }
    val days = if (snoozeMode == "2d") 2 else 1
    return Calendar.getInstance().apply {
      timeInMillis = nowMs
      add(Calendar.DAY_OF_YEAR, days)
      set(Calendar.HOUR_OF_DAY, 9)
      set(Calendar.MINUTE, 0)
      set(Calendar.SECOND, 0)
      set(Calendar.MILLISECOND, 0)
    }.timeInMillis
  }

  private fun notificationIdFor(reminderId: String): Int {
    return 10000 + (reminderId.hashCode() and 0x0FFF)
  }

  private fun loadAppLogoBitmap(context: Context): Bitmap? {
    return runCatching {
      val drawable = ContextCompat.getDrawable(context, R.mipmap.ic_launcher) ?: return null
      val size = 192
      val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
      val canvas = Canvas(bitmap)
      drawable.setBounds(0, 0, size, size)
      drawable.draw(canvas)
      bitmap
    }.getOrNull()
  }

  private fun todayIso(nowMs: Long = System.currentTimeMillis()): String {
    return SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(nowMs))
  }

  private fun addDaysIso(baseIso: String, days: Int): String {
    val sdf = SimpleDateFormat("yyyy-MM-dd", Locale.US)
    val cal = Calendar.getInstance()
    runCatching {
      val parsed = sdf.parse(baseIso)
      if (parsed != null) cal.time = parsed
    }
    cal.add(Calendar.DAY_OF_YEAR, days)
    return sdf.format(cal.time)
  }

  private fun parseIntSet(raw: String?): Set<Int> {
    val out = mutableSetOf<Int>()
    runCatching {
      val arr = JSONArray(raw ?: "[]")
      for (i in 0 until arr.length()) out.add(arr.optInt(i))
    }
    return out
  }

  private fun intSetToJson(set: Set<Int>): String {
    val arr = JSONArray()
    set.forEach { arr.put(it) }
    return arr.toString()
  }
}
