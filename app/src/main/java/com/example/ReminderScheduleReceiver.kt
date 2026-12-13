package com.example

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class ReminderScheduleReceiver : BroadcastReceiver() {
  override fun onReceive(context: Context, intent: Intent?) {
    val action = intent?.action ?: return
    if (action == ReminderNotificationManager.ACTION_DAILY_REFRESH ||
      action == Intent.ACTION_BOOT_COMPLETED ||
      action == Intent.ACTION_MY_PACKAGE_REPLACED
    ) {
      val forceAlert = action == ReminderNotificationManager.ACTION_DAILY_REFRESH
      ReminderNotificationManager.refreshAllNotifications(
        context = context.applicationContext,
        forceAlert = forceAlert
      )
    }
  }
}
