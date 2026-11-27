import 'dart:async';

import 'package:flutter/services.dart';

import 'gnss_source.dart';

/// An alert raised by the background service's anomaly detector.
class GnssAlert {
  GnssAlert({
    required this.type,
    required this.title,
    required this.message,
    required this.time,
  });

  final String type;
  final String title;
  final String message;
  final DateTime time;
}

class AndroidGnssSource implements GnssSource {
  // Data from the service to the UI (only flows while the UI is listening).
  static const _events = EventChannel('galileo_logger/gnss');
  // UI -> service: start / stop / isRunning.
  static const _control = MethodChannel('galileo_logger/control');

  final _controller = StreamController<GalileoSnapshot>.broadcast();
  final _alertController = StreamController<GnssAlert>.broadcast();
  StreamSubscription<dynamic>? _sub;

  // GnssStatus (elevation/azimuth/used-in-fix), keyed by svid + band.
  final Map<String, Map<dynamic, dynamic>> _status = {};
  final _clock = Stopwatch()..start();
  int? _lastRawMs;

  /// 0 = unsupported, 1 = ready, 2 = location off, 3 = not allowed
  final supportStatus = StreamController<int>.broadcast();

  @override
  Stream<GalileoSnapshot> get snapshots => _controller.stream;

  final _guard = StreamController<String>.broadcast();
  Stream<String> get guardStatus => _guard.stream;
  final _inav = StreamController<Map<String, dynamic>>.broadcast();
  Stream<Map<String, dynamic>> get navigationPages => _inav.stream;

  Stream<GnssAlert> get alerts => _alertController.stream;

  // ---------- protection (the background service) ----------

  Future<bool> isProtectionRunning() async =>
      (await _control.invokeMethod<bool>('isRunning')) ?? false;

  Future<void> startProtection() => _control.invokeMethod<void>('start');

  Future<void> stopProtection() => _control.invokeMethod<void>('stop');

  // ---------- UI listening (does NOT start or stop protection) ----------

  /// Start receiving events from the service. Safe to call when the service is off.
  @override
  Future<void> start() async {
    _sub ??= _events.receiveBroadcastStream().listen(_onEvent);
  }

  /// Stop receiving events. The background service keeps running.
  @override
  Future<void> stop() async {
    await _sub?.cancel();
    _sub = null;
    _status.clear();
    _lastRawMs = null;
  }

  void _onEvent(dynamic raw) {
    final e = raw as Map<dynamic, dynamic>;
    switch (e['type']) {
      case 'guard':
        _guard.add(e['summary'] as String);
      case 'inav':
        _inav.add(Map<String, dynamic>.from(e));
      case 'supportStatus':
        supportStatus.add(e['status'] as int);
      case 'status':
        _status.clear();
        for (final s in (e['satellites'] as List)) {
          final m = s as Map<dynamic, dynamic>;
          final band = GalileoBand.fromFrequency(m['carrierFrequencyHz'] as double?);
          _status['${m['svid']}-${band.label}'] = m;
        }
        final rawAge = _lastRawMs;
        if (rawAge == null || _clock.elapsedMilliseconds - rawAge > 3500) {
          final observations = _status.values.map((m) => GalileoObservation(
            svid: m['svid'] as int,
            band: GalileoBand.fromFrequency((m['carrierFrequencyHz'] as num?)?.toDouble()),
            cn0DbHz: (m['cn0DbHz'] as num?)?.toDouble(),
            elevationDeg: (m['elevationDeg'] as num?)?.toDouble(),
            azimuthDeg: (m['azimuthDeg'] as num?)?.toDouble(),
            usedInFix: m['usedInFix'] as bool?,
          )).toList()..sort((a, b) => a.svid.compareTo(b.svid));
          // Status callbacks carry no GNSS hardware clock timestamp.
          _controller.add(GalileoSnapshot(0, observations));
        }
      case 'measurements':
        _lastRawMs = _clock.elapsedMilliseconds;
        _onMeasurements(e);
      case 'alert':
        _alertController.add(GnssAlert(
          type: e['alertType'] as String,
          title: e['title'] as String,
          message: e['message'] as String,
          time: DateTime.fromMillisecondsSinceEpoch(e['timeMs'] as int),
        ));
    }
  }

  void _onMeasurements(Map<dynamic, dynamic> e) {
    final obs = <GalileoObservation>[];
    for (final item in (e['measurements'] as List)) {
      final m = item as Map<dynamic, dynamic>;
      final band = GalileoBand.fromFrequency(m['carrierFrequencyHz'] as double?);
      final st = _status['${m['svid']}-${band.label}'];
      obs.add(GalileoObservation(
        svid: m['svid'] as int,
        band: band,
        cn0DbHz: (m['cn0DbHz'] as num?)?.toDouble(),
        basebandCn0DbHz: (m['basebandCn0DbHz'] as num?)?.toDouble(),
        agcDb: (m['agcDb'] as num?)?.toDouble(),
        pseudorangeRateMps: (m['pseudorangeRateMps'] as num?)?.toDouble(),
        multipathIndicator: m['multipathIndicator'] as int?,
        elevationDeg: (st?['elevationDeg'] as num?)?.toDouble(),
        azimuthDeg: (st?['azimuthDeg'] as num?)?.toDouble(),
        usedInFix: st?['usedInFix'] as bool?,
      ));
    }
    obs.sort((a, b) => a.svid.compareTo(b.svid));
    _controller.add(GalileoSnapshot(e['timeNanos'] as int, obs));
  }
}