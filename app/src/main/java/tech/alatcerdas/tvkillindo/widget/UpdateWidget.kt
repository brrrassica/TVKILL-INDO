/**
 * Copyright (C) 2015 Sebastian Kappes
 * Copyright (C) 2018 Jonas Lochmann
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http:></http:>//www.gnu.org/licenses/>.
 */
package tech.alatcerdas.tvkillindo.widget

import android.Manifest
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.widget.RemoteViews
import androidx.core.content.ContextCompat
import tech.alatcerdas.tvkillindo.*
import tech.alatcerdas.tvkillindo.ui.ComposeShellActivity

object UpdateWidget {
    fun updateAllWidgets(context: Context) {
        updateAllWidgets(context, AppWidgetManager.getInstance(context))
    }

    fun updateAllWidgets(context: Context, appWidgetManager: AppWidgetManager) {
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val powerOffIntent = TransmitService.buildIntent(
                TransmitServiceSendRequest(
                        TransmitServiceAction.Off,
                        false,
                        null
                ),
                context
        )
        // API 26+: getForegroundService() is the PendingIntent equivalent of
        // ContextCompat.startForegroundService(); TransmitService calls startForeground()
        // as soon as the request is handled. Older devices (API 24/25) use startService()
        // as before.
        // Android 13+ requires runtime POST_NOTIFICATIONS to show the
        // service's persistent cancel notification, but that permission is
        // only requested inside ComposeShellActivity. A transmission started
        // here on a device where it is not granted would run silently
        // suppressed (issue #48), so route those taps through the activity
        // first, where the runtime request and the in-app denied-state UI live.
        val powerOffPendingIntent = if (
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
                        PackageManager.PERMISSION_GRANTED
        ) {
            PendingIntent.getActivity(
                    context,
                    PendingIntents.WIDGET_OPEN_APP,
                    Intent(context, ComposeShellActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    },
                    flags
            )
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            PendingIntent.getForegroundService(context, PendingIntents.WIDGET_POWER_OFF, powerOffIntent, flags)
        } else {
            PendingIntent.getService(context, PendingIntents.WIDGET_POWER_OFF, powerOffIntent, flags)
        }

        val cancelIntent = TransmitService.buildIntent(TransmitServiceCancelRequest, context)
        val cancelPendingIntent = PendingIntent.getService(context, PendingIntents.WIDGET_CANCEL, cancelIntent, flags)

        val isRunning = TransmitService.status.value != null

        for (appWidgetId in Settings.with(context).getAppWidgetIds()) {
            if (isRunning) {
                val views = RemoteViews(context.packageName, R.layout.off_widget_running)

                views.setOnClickPendingIntent(R.id.killWidget, cancelPendingIntent)

                appWidgetManager.updateAppWidget(appWidgetId, views)
            } else {
                val views = RemoteViews(context.packageName, R.layout.off_widget)
                views.setOnClickPendingIntent(R.id.killWidget, powerOffPendingIntent)

                appWidgetManager.updateAppWidget(appWidgetId, views)
            }
        }
    }
}