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
    this.receiver = 'phone',
  });

  final String type;
  final String title;
  final String message;
  final DateTime time;
  final String receiver; // 'phone' | 'usb'
}

/// Connection/capability state of a receiver (the USB one comes and goes).
class ReceiverInfo {
  ReceiverInfo({
    required this.id,
    required this.state,
    required this.label,
    this.protocol,
    this.baud,
    this.capabilities = const [],
    this.detectionLevel,
    this.summary = const {},
  });

  final String id;
  final String state; // 'searching' | 'connected' | 'disconnected'
  final String label;
  final String? protocol;
  final int? baud;
  final List<String> capabilities; // CN0, ELEV_AZ, AGC, RAW, NAV_PAGES ...
  final String? detectionLevel; // 'Full' | 'Reduced'

  final Map<String, dynamic> summary;
  bool get espSummary => connected && protocol == 'ESP32 GNSS summary';

  bool get connected => state == 'connected';
}

/// One receiver's view of the world. Implements [GnssSource] so existing code can use it unchanged.
class ReceiverGnssSource implements GnssSource {
  ReceiverGnssSource._(this.id, this._hub);

  final String id;
  final AndroidGnssSource _hub;

  final _controller = StreamController<GalileoSnapshot>.broadcast();
  final _guard = StreamController<String>.broadcast();
  final _inav = StreamController<Map<String, dynamic>>.broadcast();

  // GnssStatus (elevation/azimuth/used-in-fix), keyed by svid + band.
  final Map<String, Map<dynamic, dynamic>> _status = {};
  final _clock = Stopwatch()..start();
  int? _lastRawMs;
  int _statusMs = -10000;

  @override
  Stream<GalileoSnapshot> get snapshots => _controller.stream;
  Stream<String> get guardStatus => _guard.stream;
  Stream<Map<String, dynamic>> get navigationPages => _inav.stream;

  /// The hub owns the platform channel; this just makes sure it is listening.
  @override
  Future<void> start() => _hub.start();

  /// No-op: call [AndroidGnssSource.stop] to stop listening for all receivers.
  @override
  Future<void> stop() async {}

  void _reset() {
    _status.clear();
    _lastRawMs = null;
  }

  void _handle(Map<dynamic, dynamic> e) {
    switch (e['type']) {
      case 'guard':
        _guard.add(e['summary'] as String);
      case 'inav':
        _inav.add(Map<String, dynamic>.from(e));
      case 'status':
        _statusMs = _clock.elapsedMilliseconds;
        _status.clear();
        for (final s in (e['satellites'] as List)) {
          final m = s as Map<dynamic, dynamic>;
          final band = GalileoBand.fromFrequency((m['carrierFrequencyHz'] as num?)?.toDouble());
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
    }
  }

  void _onMeasurements(Map<dynamic, dynamic> e) {
    final obs = <GalileoObservation>[];
    for (final item in (e['measurements'] as List)) {
      final m = item as Map<dynamic, dynamic>;
      final band = GalileoBand.fromFrequency((m['carrierFrequencyHz'] as num?)?.toDouble());
      final st = _clock.elapsedMilliseconds - _statusMs > 3500 ? null : _status['${m['svid']}-${band.label}'];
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

/// Owns the single platform EventChannel and routes each event to its receiver by the
/// "receiver" field. The old API (snapshots, guardStatus, ...) still means "the phone".
class AndroidGnssSource implements GnssSource {
  // Data from the service to the UI (only flows while the UI is listening).
  static const _events = EventChannel('galileo_logger/gnss');
  // UI -> service: start / stop / isRunning.
  static const _control = MethodChannel('galileo_logger/control');

  final Map<String, ReceiverGnssSource> _receivers = {};
  final _alertController = StreamController<GnssAlert>.broadcast();
  final _infoController = StreamController<ReceiverInfo>.broadcast();
  StreamSubscription<dynamic>? _sub;

  /// 0 = unsupported, 1 = ready, 2 = location off, 3 = not allowed (phone GNSS)
  final supportStatus = StreamController<int>.broadcast();

  /// Per-receiver source. Ids: 'phone', 'usb'.
  ReceiverGnssSource receiver(String id) =>
      _receivers.putIfAbsent(id, () => ReceiverGnssSource._(id, this));

  ReceiverGnssSource get phone => receiver('phone');
  ReceiverGnssSource get usb => receiver('usb');

  /// Connection/capability changes of receivers (mainly the USB one).
  Stream<ReceiverInfo> get receiverInfo => _infoController.stream;

  // ---- backward compatible: these mean the phone's own GNSS ----
  @override
  Stream<GalileoSnapshot> get snapshots => phone.snapshots;
  Stream<String> get guardStatus => phone.guardStatus;
  Stream<Map<String, dynamic>> get navigationPages => phone.navigationPages;

  Stream<GnssAlert> get alerts => _alertController.stream;

  // ---------- protection (the background service) ----------

  Future<bool> isProtectionRunning() async =>
      (await _control.invokeMethod<bool>('isRunning')) ?? false;

  Future<void> startProtection() => _control.invokeMethod<void>('start');

  Future<void> stopProtection() => _control.invokeMethod<void>('stop');

  /// Replays a detector case inside the running service (real alerts and notifications).
  /// Throws a PlatformException with code 'not_running' when monitoring is off.
  Future<void> startSimulation(String id) =>
      _control.invokeMethod<void>('simulate', {'id': id});

  Future<void> stopSimulation() => _control.invokeMethod<void>('stopSimulation');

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
    for (final r in _receivers.values) {
      r._reset();
    }
  }

  final dashboard = StreamController<Map<String, dynamic>>.broadcast();
  Future<List<dynamic>> usbConsoleSnapshot() async =>
      await _control.invokeListMethod<dynamic>('usbConsoleSnapshot') ?? [];

  Future<void> locationSettings() => _control.invokeMethod<void>('locationSettings');

  void _onEvent(dynamic raw) {
    final e = raw as Map<dynamic, dynamic>;
    if (const {'usbLog','session','fix','integrity','guard','trend','alert','simulation'}.contains(e['type'])) {
      dashboard.add(Map<String, dynamic>.from(e));
    }
    final id = (e['receiver'] as String?) ?? 'phone';
    switch (e['type']) {
      case 'supportStatus':
        supportStatus.add(e['status'] as int);
      case 'receiverInfo':
        final info = ReceiverInfo(
          id: id,
          state: e['state'] as String,
          label: e['label'] as String,
          protocol: e['protocol'] as String?,
          baud: e['baud'] as int?,
          capabilities: List<String>.from((e['capabilities'] as List?) ?? const []),
          summary: Map<String, dynamic>.from((e['summary'] as Map?) ?? const {}),
          detectionLevel: e['detectionLevel'] as String?,
        );
        if (!info.connected) receiver(id)._reset();
        _infoController.add(info);
      case 'alert':
        _alertController.add(GnssAlert(
          type: e['alertType'] as String,
          title: e['title'] as String,
          message: e['message'] as String,
          time: DateTime.fromMillisecondsSinceEpoch(e['timeMs'] as int),
          receiver: id,
        ));
      default:
        receiver(id)._handle(e);
    }
  }
}