package com.satguard.app

import android.content.Intent
import androidx.core.content.ContextCompat
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodChannel

class MainActivity : FlutterActivity() {

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)
        val messenger = flutterEngine.dartExecutor.binaryMessenger

        // Events (measurements, status, alerts) from the service to the UI.
        EventChannel(messenger, "galileo_logger/gnss").setStreamHandler(
            object : EventChannel.StreamHandler {
                override fun onListen(arguments: Any?, events: EventChannel.EventSink?) {
                    GnssMonitorService.sink = events
                    // The USB receiver may have connected long before the UI attached.
                    GnssMonitorService.usbInfo?.let { events?.success(it) }
                }

                override fun onCancel(arguments: Any?) {
                    GnssMonitorService.sink = null
                }
            }
        )

        // Start/stop protection and ask whether it's running.
        MethodChannel(messenger, "galileo_logger/control").setMethodCallHandler { call, result ->
            when (call.method) {
                "start" -> {
                    ContextCompat.startForegroundService(
                        this, Intent(this, GnssMonitorService::class.java)
                    )
                    result.success(null)
                }
                "stop" -> {
                    stopService(Intent(this, GnssMonitorService::class.java))
                    result.success(null)
                }
                "isRunning" -> result.success(GnssMonitorService.running)
                else -> result.notImplemented()
            }
        }
    }
}
