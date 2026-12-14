/**
 * Copyright (C) 2018 Jonas Lochmann
 * Copyright (C) 2018 Sebastian Kappes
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
package tech.alatcerdas.tvkillindo

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.BitmapFactory
import android.os.*
import androidx.core.app.NotificationCompat
import androidx.preference.PreferenceManager.getDefaultSharedPreferences
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.core.os.CancellationSignal
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.Observer
import tech.alatcerdas.tvkillindo.transport.ConsumerIrTvTransport
import tech.alatcerdas.tvkillindo.widget.UpdateWidget
import java.io.Serializable
import java.util.concurrent.Executors

class TransmitService : Service() {
    // helper method for starting
    companion object {
        private const val EXTRA_REQUEST = "request"
        private const val EXTRA_ACTION = "action"
        private const val EXTRA_FOREVER = "forever"
        private const val EXTRA_BRAND_NAME = "brandName"
        private const val NOTIFICATION_ID = 1
        const val NOTIFICATION_CHANNEL = "report running in background"

        private val handler = Handler(Looper.getMainLooper())

        private val isAppInForeground = MutableLiveData<Boolean>()
        val status = MutableLiveData<TransmitServiceStatus?>()

        init {
            status.value = null
            isAppInForeground.value = false
        }

        val subscribeIfRunning = object : LiveData<Void>() {
            override fun onActive() {
                super.onActive()

                isAppInForeground.value = true
            }

            override fun onInactive() {
                super.onInactive()

                isAppInForeground.value = false
            }
        }

        fun executeRequest(request: TransmitServiceRequest, context: Context) {
            val intent = buildIntent(request, context)
            if (request is TransmitServiceSendRequest) {
                // API 26+: onStartCommand promotes itself to the foreground
                // synchronously before queuing work.
                ContextCompat.startForegroundService(context, intent)
            } else {
                // Cancelling does not need to (re)start a foreground service.
                context.startService(intent)
            }
        }

        fun buildIntent(request: TransmitServiceRequest, context: Context): Intent {
            val intent = Intent(context, TransmitService::class.java)
            return when (request) {
                is TransmitServiceSendRequest -> intent
                        .putExtra(EXTRA_REQUEST, true)
                        .putExtra(EXTRA_ACTION, request.action.name)
                        .putExtra(EXTRA_FOREVER, request.forever)
                        .putExtra(EXTRA_BRAND_NAME, request.brandName)
                TransmitServiceCancelRequest -> intent
                        .putExtra(EXTRA_REQUEST, false)
            }
        }

        /**
         * Rebuilds the request from typed intent extras instead of the deprecated
         * Intent.getSerializableExtra. Sealed TransmitServiceRequest objects are
         * only used in-process; the intent carries plain primitives.
         */
        fun requestFromIntent(intent: Intent): TransmitServiceRequest {
            if (!intent.getBooleanExtra(EXTRA_REQUEST, false)) {
                return TransmitServiceCancelRequest
            }

            // A missing or unknown action extra (stale or malformed start
            // intent) degrades to a no-op cancel instead of crashing on
            // valueOf() (issue #47).
            val action = TransmitServiceAction.entries.firstOrNull {
                it.name == intent.getStringExtra(EXTRA_ACTION)
            } ?: return TransmitServiceCancelRequest

            return TransmitServiceSendRequest(
                    action,
                    intent.getBooleanExtra(EXTRA_FOREVER, false),
                    intent.getStringExtra(EXTRA_BRAND_NAME)
            )
        }
    }

    private var verboseInformation: Boolean = false

    // One cancellation signal per queued/running request; cancel() stops all.
    private val cancellationSignals = java.util.Collections.synchronizedSet(mutableSetOf<CancellationSignal>())
    private val executor = Executors.newSingleThreadExecutor()
    private lateinit var wakeLock: PowerManager.WakeLock
    private var isNotificationVisible = false
    private lateinit var notificationBuilder: NotificationCompat.Builder
    private lateinit var notificationManager: NotificationManager
    private val statusObserver = Observer<TransmitServiceStatus?> {
        updateNotification()
        UpdateWidget.updateAllWidgets(this)
    }
    private val foregroundObserver = Observer<Boolean> {
        updateNotification()
    }
    private var stopped = false
    private var pendingRequests = 0

    override fun onCreate() {
        super.onCreate()

        val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "tvkillindo:TransmitService")

        val cancelIntent = buildIntent(TransmitServiceCancelRequest, this)
        val pendingCancelIntent = PendingIntent.getService(this, PendingIntents.NOTIFICATION_CANCEL, cancelIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        notificationBuilder = NotificationCompat.Builder(this, NOTIFICATION_CHANNEL)
                .setOngoing(true)
                .setAutoCancel(false)
                .setPriority(NotificationCompat.PRIORITY_MAX)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setSmallIcon(R.drawable.ic_power_settings_new_white_48dp)
                .setLargeIcon(BitmapFactory.decodeResource(resources, R.mipmap.ic_launcher))
                // this is set later (depending on the status)
                // .setContentTitle(getString(R.string.mode_running))
                .setOnlyAlertOnce(true)
                .setProgress(100, 0, true)
                .addAction(R.drawable.ic_clear_black_48dp, getString(R.string.stop), pendingCancelIntent)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            // setup notification channel (system ignores it if already registered)
            val channel = NotificationChannel(
                    NOTIFICATION_CHANNEL,
                    getString(R.string.toast_transmission_initiated),
                    NotificationManager.IMPORTANCE_DEFAULT
            )

            channel.setSound(null, null)
            channel.vibrationPattern = null
            channel.setShowBadge(false)
            channel.enableLights(false)

            notificationManager.createNotificationChannel(channel)
        }

        status.observeForever(statusObserver)
        isAppInForeground.observeForever(foregroundObserver)

        // Keep a partial wake lock for the whole active service lifetime so the CPU stays
        // awake between transmissions in repetitive/all-brands mode, including forever
        // requests. It is released in onDestroy() once the service is stopped/cancelled.
        wakeLock.acquire()
    }

    override fun onDestroy() {
        super.onDestroy()

        if (wakeLock.isHeld) {
            wakeLock.release()
        }

        status.removeObserver(statusObserver)
        isAppInForeground.removeObserver(foregroundObserver)

        cancel()
        executor.shutdownNow()
        status.value = null
        stopped = true

        UpdateWidget.updateAllWidgets(this)

        stopForeground(true)
    }

    override fun onBind(intent: Intent?): IBinder? {
        return null
    }

    // managing of current running things
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // The platform contract allows a null intent here, and a stale or
        // malformed start must not crash the service before startForeground()
        // (issue #47); such a start degrades to a cancel/no-op instead.
        val request = intent?.let(::requestFromIntent) ?: TransmitServiceCancelRequest

        if (request is TransmitServiceSendRequest) {
            // A startForegroundService() start must call startForeground()
            // synchronously, before waiting on the single-thread executor.
            promoteToForeground(request)

            // The manifest declares the IR feature as optional, so the widget
            // can start this service on devices without an IR blaster. There
            // every send is silently skipped while the loops below still sleep
            // through the whole catalog and hold the wake lock, so check the
            // emitter availability once up front and stop immediately
            // (issue #49).
            if (!ConsumerIrTvTransport(applicationContext).isAvailable()) {
                stopSelf()
                return START_NOT_STICKY
            }

            // there is no lock because the selected executor only executes one task per time

            pendingRequests++

            val cancel = CancellationSignal()
            synchronized(cancellationSignals) { cancellationSignals.add(cancel) }

            executor.submit {
                fun execute() {
                    if (request.brandName == null) {
                        if (request.action == TransmitServiceAction.Off) {
                            verboseInformation = getDefaultSharedPreferences(this).getBoolean("show_verbose", false)

                            // check if additional patterns should be transmitted
                            var depth = 1

                            if (Settings.with(this).additionalPatterns.value!!) {
                                depth = BrandContainer.allBrands.map { it.patterns.size }.maxOrNull()!!
                            }

                            val numOfPatterns = BrandContainer.allBrands.sumOf {
                                Math.min(it.patterns.size, depth)
                            }
                            var transmittedPatterns = 0

                            // transmit all patterns
                            for (i in 0 until depth) {
                                for (brand in BrandContainer.allBrands) {
                                    if (cancel.isCanceled) {
                                        break
                                    }

                                    if (i < brand.patterns.size) {
                                        if (!request.forever) {
                                            postStatus(TransmitServiceStatus(
                                                    request,
                                                    TransmitServiceProgress(transmittedPatterns++, numOfPatterns)
                                            ))
                                        }

                                        brand.patterns[i].send(this)
                                        Brand.wait(this)
                                    }
                                }
                            }
                        } else if (request.action == TransmitServiceAction.Mute) {
                            var transmittedPatterns = 0
                            val numOfPatterns = BrandContainer.allBrands.size

                            for (brand in BrandContainer.allBrands) {
                                if (cancel.isCanceled) {
                                    break
                                }

                                if (!request.forever) {
                                    postStatus(TransmitServiceStatus(
                                            request,
                                            TransmitServiceProgress(transmittedPatterns++, numOfPatterns)
                                    ))
                                }

                                brand.mute(this)
                            }
                        } else {
                            throw IllegalStateException()
                        }
                    } else {
                        val brand = BrandContainer.brandByDesignation[request.brandName]
                                ?: throw IllegalStateException()

                        when {
                            request.action == TransmitServiceAction.Off -> brand.kill(this)
                            request.action == TransmitServiceAction.Mute -> brand.mute(this)
                            else -> throw IllegalStateException()
                        }
                    }
                }

                try {
                    postStatus(TransmitServiceStatus(request, null))  // inform about this request

                    if (request.forever) {
                        while (!cancel.isCanceled) {
                            execute()
                        }
                    } else {
                        execute()
                    }
                } finally {
                    synchronized(cancellationSignals) { cancellationSignals.remove(cancel) }
                    handler.post {
                        if (--pendingRequests == 0) {
                            status.value = null // nothing is running
                            stopSelf()
                        } else {
                            // status will be changed very soon
                        }
                    }
                }
            }
        } else if (request is TransmitServiceCancelRequest) {
            cancel()
            // A cancel-only start has no send task to reach the stopSelf() in
            // `finally`; stop now so onDestroy releases the wake lock.
            if (pendingRequests == 0) {
                status.value = null // nothing is running
                stopSelf()
            }
        } else {
            throw IllegalStateException()
        }

        return START_NOT_STICKY
    }

    private fun cancel() {
        synchronized(cancellationSignals) {
            cancellationSignals.forEach { it.cancel() }
        }
    }

    /**
     * Publishes worker-side status updates through the main-thread handler so
     * they are looper-ordered with onDestroy()'s `status.value = null`;
     * `stopped` guards the window where an already-queued post would otherwise
     * run after a system-initiated destroy and resurrect a dead request.
     */
    private fun postStatus(newStatus: TransmitServiceStatus) {
        handler.post {
            if (!stopped) {
                status.value = newStatus
            }
        }
    }

    private fun promoteToForeground(request: TransmitServiceSendRequest) {
        if (request.forever) {
            notificationBuilder.setContentTitle(getString(R.string.mode_running))
            notificationBuilder.setProgress(100, 0, true)
        } else {
            notificationBuilder.setContentTitle(getString(R.string.toast_transmission_initiated))
            notificationBuilder.setProgress(0, 0, false)
        }

        val notification = notificationBuilder.build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, 0)
        }
        isNotificationVisible = true
    }

    private fun updateNotification() {
        if (stopped) {
            return
        }

        val request = status.value
        val appRunning = isAppInForeground.value

        if (appRunning!!) {
            if (isNotificationVisible) {
                stopForeground(true)
                isNotificationVisible = false
            }
        } else {
            if (request == null)
                return
            if (request.request.forever) {
                notificationBuilder.setContentTitle(getString(R.string.mode_running))
                notificationBuilder.setProgress(100, 0, true)
            } else {
                notificationBuilder.setContentTitle(getString(R.string.toast_transmission_initiated))

                if (request.progress != null) {
                    notificationBuilder.setProgress(request.progress.max, request.progress.current, false)

                    //Also update the progress dialog (if present).
                    //The dialog is now an indeterminate Material AlertDialog, so there is
                    //no numeric progress to write into it; it is dismissed on completion.
                }
            }

            if (isNotificationVisible) {
                notificationManager.notify(NOTIFICATION_ID, notificationBuilder.build())
            } else {
                val notification = notificationBuilder.build()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    ServiceCompat.startForeground(this, NOTIFICATION_ID, notification,
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
                } else {
                    ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, 0)
                }
                isNotificationVisible = true
            }
        }
    }
}

sealed class TransmitServiceRequest : Serializable
class TransmitServiceSendRequest(val action: TransmitServiceAction, val forever: Boolean, val brandName: String?) : TransmitServiceRequest()
object TransmitServiceCancelRequest : TransmitServiceRequest()

enum class TransmitServiceAction {
    Off, Mute
}

data class TransmitServiceProgress(val current: Int, val max: Int)

class TransmitServiceStatus(val request: TransmitServiceSendRequest, val progress: TransmitServiceProgress?)