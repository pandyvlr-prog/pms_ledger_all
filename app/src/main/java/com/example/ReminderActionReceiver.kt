package com.example

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class ReminderActionReceiver : BroadcastReceiver() {
  override fun onReceive(context: Context, intent: Intent?) {
    val action = intent?.action ?: return
    val reminderId = intent.getStringExtra(ReminderNotificationManager.EXTRA_REMINDER_ID) ?: return
    if (action == ReminderNotificationManager.ACTION_DONE ||
      action == ReminderNotificationManager.ACTION_SNOOZE
    ) {
      ReminderNotificationManager.handleNotificationAction(
        context = context.applicationContext,
        reminderId = reminderId,
        action = action
      )
    }
  }
}
