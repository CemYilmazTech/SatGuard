package com.satguard.app

import android.content.Intent
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodChannel
import java.util.concurrent.Executors

class MainActivity : FlutterActivity() {

    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)
        val messenger = flutterEngine.dartExecutor.binaryMessenger

        // Events (measurements, status, alerts, simulation state) from the service to the UI.
        EventChannel(messenger, "galileo_logger/gnss").setStreamHandler(
            object : EventChannel.StreamHandler {
                override fun onListen(arguments: Any?, events: EventChannel.EventSink?) {
                    // Sends the session anchor, then replays USB state, trend, latest and alerts.
                    GnssMonitorService.attach(events)
                }

                override fun onCancel(arguments: Any?) {
                    GnssMonitorService.sink = null
                }
            }
        )

        // Start/stop protection, ask whether it's running, start/stop a detector simulation.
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
                "usbConsoleSnapshot" -> result.success(GnssMonitorService.usbConsoleSnapshot())
                "isRunning" -> result.success(GnssMonitorService.running)
                "simulate" -> {
                    val id = call.argument<String>("id")
                    val service = GnssMonitorService.instance
                    when {
                        id == null -> result.error("args", "Missing case id", null)
                        service == null || !GnssMonitorService.running ->
                            result.error("not_running", "Start monitoring first", null)
                        else -> try {
                            service.startSimulation(id)
                            result.success(null)
                        } catch (e: IllegalArgumentException) {
                            result.error("unknown_case", e.message, null)
                        }
                    }
                }
                "stopSimulation" -> {
                    GnssMonitorService.instance?.stopSimulation()
                    result.success(null)
                }
                // Sharing reception reports with the outage map (see report_sharing.dart).
                "sharingStatus" -> result.success(MapReporter.get(this).status())
                "setSharing" -> {
                    val on = call.arguments as? Boolean
                    if (on == null) {
                        result.error("args", "Missing on/off flag", null)
                    } else {
                        val reporter = MapReporter.get(this)
                        try {
                            reporter.setEnabled(on)
                            result.success(reporter.status())
                        } catch (e: IllegalStateException) {
                            result.error("not_configured", e.message, null)
                        }
                    }
                }
                else -> result.notImplemented()
            }
        }

        // Startup self-test summary and the simulation case list.
        MethodChannel(messenger, "satguard/self_test").setMethodCallHandler { call, result ->
            when (call.method) {
                "run" -> background(result) { GuardSelfTest.run() }
                "cases" -> result.success(ReceiverReplay.cases())
                else -> result.notImplemented()
            }
        }
    }

    private fun background(result: MethodChannel.Result, work: () -> Any?) {
        worker.execute {
            try {
                val value = work()
                main.post { result.success(value) }
            } catch (e: Exception) {
                main.post { result.error("self_test", e.message, null) }
            }
        }
    }

    override fun onDestroy() {
        worker.shutdown()
        super.onDestroy()
    }
}