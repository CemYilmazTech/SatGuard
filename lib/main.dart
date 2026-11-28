import 'dart:async';
import 'package:flutter/services.dart';
import 'gnss/monitor_dashboard.dart';
import 'dart:ui' show FontFeature;

import 'package:flutter/material.dart';
import 'package:permission_handler/permission_handler.dart';

import 'gnss/android_gnss_source.dart';
import 'gnss/gnss_source.dart';
import 'gnss/satguard_design_system.dart';
import 'gnss/detector_demo.dart';
import 'gnss/report_sharing.dart';
import 'gnss/outage_map.dart';

void main() => runApp(const SatGuardApp());

class SatGuardApp extends StatelessWidget {
  const SatGuardApp({super.key});

  @override
  Widget build(BuildContext context) {
    return MaterialApp(
      title: 'SatGuard',
      debugShowCheckedModeBanner: false,
      theme: buildSatTheme(),
      home: const HomePage(),
    );
  }
}

const _waiting = 'Waiting for current GNSS observations';

/// Everything the screen shows for one receiver ('phone' or 'usb').
class _RxView {
  int lastSnap = -10000;
  bool gain = false;
  final samples = <Map<String,dynamic>>[];
  final markers = <int>[];
  GalileoSnapshot? snap;
  String guard = _waiting;
  ReceiverInfo? info;

  void recordSnapshot(GalileoSnapshot snapshot, int now) {
    snap = snapshot;
    lastSnap = now;
    final byBand = <String, List<double>>{};
    final bySignal = <String, double>{};
    final ids = <int>{};
    final used = <int>{};
    var hasFixStatus = false;
    for (final o in snapshot.observations) {
      ids.add(o.svid);
      if (o.usedInFix != null) hasFixStatus = true;
      if (o.usedInFix == true) used.add(o.svid);
      final cn0 = o.cn0DbHz;
      if (cn0 == null || !cn0.isFinite || cn0 <= 0) continue;
      final band = (o.band.freqHz / 1e6).round().toString();
      byBand.putIfAbsent(band, () => []).add(cn0);
      bySignal[o.key] = cn0;
    }
    final levels = <String, double>{};
    for (final entry in byBand.entries) {
      final values = entry.value..sort();
      levels[entry.key] = (values[(values.length - 1) ~/ 2] + values[values.length ~/ 2]) / 2;
    }
    addSample({'at': now, 'levels': levels, 'tracked': ids.length,
      'used': hasFixStatus ? used.length : null, 'signals': bySignal}, now);
  }

  void addSample(Map<String, dynamic> sample, int now) {
    final at = sample['at'] as int;
    if (at < now - 300000) return;
    final bucket = at ~/ 1000;
    final index = samples.indexWhere((row) => (row['at'] as int) ~/ 1000 == bucket);
    if (index >= 0) {
      if (!sample.containsKey('signals') && samples[index].containsKey('signals')) return;
      samples[index] = sample;
    } else {
      samples.add(sample);
      if (samples.length > 1 && at < (samples[samples.length - 2]['at'] as int)) {
        samples.sort((a, b) => (a['at'] as int).compareTo(b['at'] as int));
      }
    }
    samples.removeWhere((row) => (row['at'] as int) < now - 300000);
  }

  void reset() {
    lastSnap = -10000; gain = false; samples.clear(); markers.clear();
    snap = null;
    guard = _waiting;
    info = null;
  }
}

class HomePage extends StatefulWidget {
  const HomePage({super.key});

  @override
  State<HomePage> createState() => _HomePageState();
}

class _HomePageState extends State<HomePage> {
  // The UI depends on GnssSource, not on a specific transport implementation.
  final AndroidGnssSource _source = AndroidGnssSource();
  final List<StreamSubscription<dynamic>> _subs = [];
  final Map<String, _RxView> _rx = {'phone': _RxView(), 'usb': _RxView()};
  String _selected = 'phone'; // which receiver's telemetry is shown
  bool _mapTab = false; // Outage map tab selected (receiver tabs keep their own _selected)
  int? _support;
  bool _protected = false;
  bool _busy = false;
  bool _notificationsDenied = false;
  String? _error;
  String? _action;
  Timer? _tick;
  final _elapsed = Stopwatch()..start();
  int _anchor = 0;
  int get _now => _anchor + _elapsed.elapsedMilliseconds;
  Map<String,dynamic>? _fix;
  Map<String,dynamic> _integrity = {};
  Map<String,dynamic>? _sim; // latest 'simulation' event from the service
  final _usbLines = <String>[];
  final _scroll = ScrollController();

  Future<void> _copyUsbLog() async {
    final info = _rx['usb']?.info;
    final check = info?.summary['comparison'] as Map?;
    final lines = [
      'SATGUARD USB diagnostics',
      'Monitoring: $_protected',
      'Receiver: ${info?.state ?? "no status received"}',
      if (info != null) info.label,
      if (info?.baud != null) 'Baud: ${info!.baud}',
      if (info?.espSummary == true) ...[
        "Comparison: ${check?['state'] ?? 'No Android comparison result'}",
        _fixFreshness('Phone GPS', check?['phoneState'], check?['phoneAt']),
        _fixFreshness('USB', check?['usbState'], check?['usbAt']),
        "USB summary UTC: ${info?.summary['utc'] ?? 'none'}",
      ],
      'Live console entries: ${_usbLines.length}',
    ];
    try {
      final entries = await _source.usbConsoleSnapshot().timeout(const Duration(seconds: 2));
      lines.add('Native console entries: ${entries.length}');
      for (final e in entries.whereType<Map>()) {
        final at = DateTime.fromMillisecondsSinceEpoch(e['timeMs'] as int);
        lines.add("${at.toIso8601String()}  ${e['message']}");
      }
      if (entries.isEmpty) lines.addAll(_usbLines);
    } catch (error) {
      lines.add('Native console query failed: $error');
      lines.addAll(_usbLines);
    }
    final report = lines.join('\n');
    try {
      await Clipboard.setData(ClipboardData(text: report));
      if (mounted) ScaffoldMessenger.of(context).showSnackBar(
        const SnackBar(content: Text('USB diagnostics copied')));
    } on PlatformException {
      if (!mounted) return;
      await showDialog<void>(context: context, builder: (ctx) => AlertDialog(
        title: const Text('USB diagnostics'),
        content: SingleChildScrollView(child: SelectableText(report)),
        actions: [TextButton(onPressed: () => Navigator.pop(ctx), child: const Text('Close'))],
      ));
    }
  }

  void _event(Map<String,dynamic> e) {
    if (!mounted) return;
    setState(() {
      final view = _rx[e['receiver'] ?? 'phone']!;
      switch(e['type']) {
        case 'usbLog':
          final at = DateTime.fromMillisecondsSinceEpoch(e['timeMs'] as int);
          final time = at.toIso8601String().substring(11, 23);
          _usbLines.add("$time  ${e['message']}");
          if (_usbLines.length > 100) _usbLines.removeAt(0);
        case 'session':
          _usbLines.clear();
          _anchor = e['now'] as int;
          _elapsed.reset();
          for (final rx in _rx.values) { rx.reset(); }
          for (final history in _alerts.values) { history.clear(); }
          _fix = null;
          _integrity = {};
          _sim = null;
        case 'guard': view.gain = e['rf'] == true;
        case 'fix': _fix = e;
        case 'integrity': _integrity = e;
        case 'trend':
          if (_now - view.lastSnap > 3500) view.addSample(e, _now);
        case 'simulation':
          final wasRunning = _sim?['state'] == 'running';
          _sim = e['state'] == 'stopped' ? null : e;
          // The simulated readings are dropped; the live view starts again from scratch.
          if (e['state'] != 'running' && wasRunning) {
            view.reset();
            _fix = null;
            _integrity = {};
          }
        case 'alert':
          if(e['at'] is int) view.markers.add(e['at'] as int);
          if(view.markers.length > 64) view.markers.removeAt(0);
      }
    });
  }
  String _check(String key) {
    final status = _integrity[key];
    if (key == 'position') {
      if (status == 'Disagreement') return 'Position warning · satellite and network estimates differ by ${(_integrity["meters"] as num).round()} m. Cross-check a landmark or another navigation source.';
      if (status == 'Consistent') return 'Position · satellite and network estimates are consistent.';
      if (status == 'Checking') return 'Position · comparing fresh satellite and network fixes.';
      return 'Position check waiting for accurate satellite and network fixes. It may be unavailable indoors or offline.';
    }
    if (status == 'Disagreement') return 'Time warning · satellite and network time differ by ${(_integrity["seconds"] as num).abs().toStringAsFixed(1)} s. Cross-check a trusted clock.';
    if (status == 'Consistent') return 'Time · satellite and network time are consistent.';
    if (status == 'Checking') return 'Time · comparing satellite and network clocks.';
    return 'Time check waiting for usable receiver timing and a recent online time reference.';
  }
  Future<void> _settings(bool location) async {
    try {
      if(location) { await _source.locationSettings(); }
      else { await openAppSettings(); }
    } catch (_) {
      if(mounted) setState(() => _error = 'Open Android Settings, then Location or Apps → SatGuard → Permissions.');
    }
  }
  final _alerts = <String, List<GnssAlert>>{'phone': [], 'usb': []};
  late final Future<Map<String, bool>> _selfTest;

  Future<Map<String, bool>> _runSelfTest() async {
    final results = await const MethodChannel('satguard/self_test')
        .invokeMapMethod<String, bool>('run')
        .timeout(const Duration(seconds: 15));
    if (results == null || results.isEmpty) {
      throw StateError('Missing self-test results');
    }
    return results;
  }


  @override
  void initState() {
    super.initState();
    _selfTest = _runSelfTest();
    _tick = Timer.periodic(const Duration(seconds: 1), (_) {
      if (mounted && _protected) setState(() {});
    });
    _init().catchError((Object error) {
      if (mounted) setState(() => _error = 'Android monitoring could not connect. Close SatGuard, reopen it, and try again.');
    });

  }

  Future<void> _init() async {
    _subs.add(_source.dashboard.stream.listen(_event));
    // One set of subscriptions per receiver, so signals never mix between phone and USB.
    for (final id in const ['phone', 'usb']) {
      final r = _source.receiver(id);
      _subs.add(r.guardStatus.listen((summary) {
        if (mounted && summary != _rx[id]!.guard) setState(() => _rx[id]!.guard = summary);
      }));
      _subs.add(r.snapshots.listen((s) {
        if (mounted) setState(() => _rx[id]!.recordSnapshot(s, _now));
      }));
    }
    _subs.add(_source.receiverInfo.listen((i) {
      if (!mounted) return;
      setState(() {
        final v = _rx.putIfAbsent(i.id, _RxView.new);
        if (i.connected && v.info?.connected != true) v.reset();
        v.info = i;
        if (!i.connected && i.id != 'phone') {
          v.snap = null;
          v.guard = _waiting;
        }
      });
    }));
    _subs.add(_source.supportStatus.stream.listen((s) {
      if (mounted) setState(() => _support = s);
    }));
    _subs.add(_source.alerts.listen((a) {
      final history = _alerts[a.receiver];
      if (!mounted || history == null) return;
      setState(() {
        history.insert(0, a);
        if (history.length > 64) history.removeLast();
      });
    }));
    await _source.start(); // Attaches listeners; does not start protection.

    // The protection service may already be running when the UI opens.
    final running = await _source.isProtectionRunning();
    final notif = await Permission.notification.status;
    if (!mounted) return;
    setState(() {
      _protected = running;
      _notificationsDenied = !notif.isGranted;
    });
  }

  Future<void> _toggle() async {
    if (_busy) return;
    setState(() {
      _busy = true;
      _error = null; _action = null;
    });

    try {
      if (_protected) {
        await _source.stopProtection();
        if (!mounted) return;
        setState(() {
          _protected = false;
          for (final v in _rx.values) {
            v.reset();
          }
          _support = null;
          _sim = null;
          _fix = null;
          _integrity = {};
        });
        return;
      }

      final loc = await Permission.locationWhenInUse.request();
      if (!loc.isGranted) {
        if (mounted) {
          setState(() {
            _error = 'Precise location is required to read satellite signals. In app settings, allow location while using SatGuard and enable precise location.';
            _action = 'app';
          });
        }
        return;
      }

      // Notifications are not required to run protection, but are needed
      // for alerts to be visible outside the application.
      final notif = await Permission.notification.request();
      if (mounted) setState(() => _notificationsDenied = !notif.isGranted);

      await _source.startProtection();
      await Future<void>.delayed(const Duration(milliseconds: 600));
      final running = await _source.isProtectionRunning();
      if (!mounted) return;
      setState(() {
        _protected = running;
        _error = running
            ? null
            : 'Protection could not start. Turn on device location, allow precise location for SatGuard, then retry.';
      });
    } on PlatformException catch (e) {
      if (mounted) setState(() {
        _action = e.code == 'location_off' ? 'location' : 'app';
        _error = e.code == 'location_off' ? 'Device location is off. Turn it on, return here and tap Start monitoring.'
            : e.code == 'precision' ? 'SatGuard needs precise location. Allow it in app settings, then retry.'
            : 'Android could not change monitoring. Check location permissions and retry.';
      });
    } catch (_) {
      if (mounted) setState(() => _error = 'Monitoring could not connect. Restart SatGuard and try again.');
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  @override
  void dispose() {
    _tick?.cancel();
    _scroll.dispose();
    for (final sub in _subs) {
      sub.cancel();
    }
    _source.stop(); // Detaches the UI; protection itself keeps running.
    super.dispose();
  }

  Future<void> _simulate(String id) async {
    setState(() { _selected = 'phone'; _error = null; _action = null; });
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (_scroll.hasClients) {
        _scroll.animateTo(0, duration: const Duration(milliseconds: 300), curve: Curves.easeOut);
      }
    });
    try {
      await _source.startSimulation(id);
    } on PlatformException catch (e) {
      if (mounted) setState(() => _error = e.code == 'not_running'
          ? 'Start monitoring before running a simulation.'
          : 'The simulation could not start. Reinstall the Android update and try again.');
    }
  }

  Future<void> _stopSimulation() async {
    try { await _source.stopSimulation(); } catch (_) {}
  }

  /// Top-of-dashboard banner: progress while running, result afterwards.
  List<Widget> _simBanner() {
    final s = _sim;
    if (s == null) return const [];
    if (s['state'] == 'running') {
      final elapsed = _now - (s['startedAt'] as int);
      final t = elapsed < 0 ? 0 : elapsed;
      final change = s['changeAtMs'] as int;
      final phase = t < change
          ? 'Baseline · change in ${((change - t) / 1000).ceil()} s'
          : 'Change applied · +${(t - change) ~/ 1000} s';
      return [
        SatNoticeBanner(
          title: 'SIMULATION · ${s['title']} · $phase',
          message: '${s['signal']}\nExpected: ${s['expected']}\n'
              'Live phone readings are paused. Alerts and notifications use the real path and are labelled (Simulation).',
          type: SatNoticeType.warning,
        ),
        Align(
          alignment: Alignment.centerRight,
          child: TextButton.icon(
              onPressed: _stopSimulation, icon: const Icon(Icons.stop), label: const Text('Stop simulation')),
        ),
        const SizedBox(height: 8),
      ];
    }
    final passed = s['passed'] == true;
    return [
      SatNoticeBanner(
        title: passed ? 'Simulation finished · matches expected' : 'Simulation finished · differs from expected',
        message: '${s['title']}\nExpected: ${s['expected']}\nObserved: ${s['observed']}',
        type: passed ? SatNoticeType.success : SatNoticeType.error,
      ),
      Align(
        alignment: Alignment.centerRight,
        child: TextButton(onPressed: () => setState(() => _sim = null), child: const Text('Dismiss')),
      ),
      const SizedBox(height: 8),
    ];
  }

  String? get _supportMessage => switch (_support) {
    0 => 'Raw measurements unavailable. Satellite-status monitoring can still operate.',
    2 => 'Location is turned off. Enable it in system settings.',
    3 => 'The app is not allowed to receive GNSS measurements.',
    _ => null,
  };

  String _detail(String id) {
    final v = _rx[id]!;
    if (id == 'usb') {
      final i = v.info;
      if (i == null || i.state == 'disconnected') return 'Not connected';
      if (i.espSummary) return 'Connected · ESP32 GNSS';
      if (i.state == 'permissionDenied') return 'Permission needed';
      if (i.state == 'portUnavailable') return 'Port unavailable';
      if (i.state == 'searching') return 'Detecting receiver...';
    }
    if (_now - v.lastSnap > 5000) return 'Waiting for signals';
    return '${v.snap?.tracked ?? 0} signals';
  }

  String _fixFreshness(String label, dynamic state, dynamic at) {
    final age = at is int && at >= 0 ? ' · ${((_now - at).clamp(0, 1 << 50) / 1000).floor()} s ago' : '';
    return '$label · ${state ?? "Waiting"}$age';
  }

  Widget _espPanel(ReceiverInfo info) {
    final s = info.summary;
    final check = (s['comparison'] as Map?) ?? const {};
    final positionAt = (check['usbAt'] as int?) == -1 ? null
        : (check['usbAt'] as int?) ?? s['positionAt'] as int?;
    final qualityAt = s['qualityAt'] as int?;
    final positionStale = positionAt != null && _now - positionAt > 5000;
    final qualityStale = qualityAt != null && _now - qualityAt > 5000;
    final moving = s['moving'] as bool?;
    final hdop = s['hdop'] as num?;
    final motion = moving == null ? 'Unknown' : moving ? 'Moving' : 'Stationary';
    final qualityCaption = qualityAt == null ? 'Waiting for data'
        : qualityStale ? 'Last report · stale' : 'Latest report';
    return Column(crossAxisAlignment: CrossAxisAlignment.stretch, children: [
      PositionMap(
        key: const ValueKey('esp32-position'),
        externalReceiver: true,
        peerFix: check['phoneState'] == 'Fresh' && _sim?['state'] != 'running' ? _fix : null,
        now: _now,
        status: positionAt == null ? 'ESP32 GNSS' : "${s['utc']} UTC · receiver fix",
        fix: positionAt == null ? null : {
          'lat': s['latitude'], 'lon': s['longitude'], 'at': positionAt,
        },
      ),
      const SizedBox(height: 12),
      SatPanel(child: Column(crossAxisAlignment: CrossAxisAlignment.start, children: [
        SatSectionHeader(title: 'Receiver comparison',
          subtitle: check['state'] as String? ?? 'No comparison result from Android'),
        const SizedBox(height: 8),
        if (check.isEmpty) const Text('If USB values are updating, rebuild and install the Android comparison service.', style: SatText.body),
        if (check.isNotEmpty) Text(_fixFreshness('Phone', check['phoneState'], check['phoneAt']), style: SatText.body),
        if (check.isNotEmpty) Text(_fixFreshness('USB', check['usbState'], check['usbAt']), style: SatText.body),
        if (check['meters'] is num)
          Text("Latest paired separation · ${(check['meters'] as num).round()} m", style: SatText.title),
        if (check['accuracy'] is num)
          Text("Phone accuracy · ±${(check['accuracy'] as num).round()} m", style: SatText.muted),
      ])),
      const SizedBox(height: 12),
      SatPanel(child: Column(crossAxisAlignment: CrossAxisAlignment.start, children: [
        SatSectionHeader(
          eyebrow: 'USB TELEMETRY',
          title: 'Receiver overview',
          subtitle: 'ESP32 · ${info.baud} baud',
        ),
        const SizedBox(height: 16),
        _MetricGrid(cards: [
          SatMetricCard(label: 'Motion', value: motion, icon: Icons.directions_walk,
            caption: positionAt == null ? 'Waiting for a fix' : positionStale ? 'Last fix · stale' : 'At latest fix',
            accent: positionStale ? SatColors.amber : SatColors.cyan),
          SatMetricCard(label: 'Fix time', value: s['utc'] as String? ?? '—', icon: Icons.schedule,
            caption: positionStale ? 'UTC · stale' : 'UTC'),
          SatMetricCard(label: 'Used in fix', value: "${s['satellites'] ?? '—'}",
            icon: Icons.satellite_alt, caption: qualityCaption),
          SatMetricCard(label: 'HDOP', value: hdop != null && hdop > 0 ? hdop.toStringAsFixed(2) : '—',
            icon: Icons.gps_fixed, accent: SatColors.cyan, caption: qualityCaption),
        ]),
      ])),
    ]);
  }

  String get _selectedName => _selected == 'usb' ? 'USB' : 'Phone';

  /// What to say while the selected receiver has no data yet.
  String get _waitingText {
    if (_selected == 'usb') {
      final i = _rx['usb']!.info;
      if (i == null || i.state == 'disconnected') {
        return 'No USB receiver connected. Plug in the GNSS receiver and allow USB access.';
      }
      if (i.state == 'permissionDenied') return 'USB access was denied. Reconnect the receiver and allow SatGuard to use it.';
      if (i.state == 'portUnavailable') return 'Android could not open the USB port. Close other serial apps and reconnect the receiver.';
      if (i.state == 'searching') return i.baud == null ? 'USB port opened · detecting protocol…' : i.label;
      return 'Waiting for satellite data from the USB receiver...';
    }
    return 'Acquiring Galileo measurements. Waiting for satellite data...';
  }

  @override
  Widget build(BuildContext context) {
    final view = _rx[_selected]!;
    final snap = _now - view.lastSnap <= 5000 ? view.snap : null;
    final usbInfo = _rx['usb']!.info;
    final esp = _selected == 'usb' && usbInfo?.espSummary == true;
    final receiverAlerts = _alerts[_selected]!;

    return Scaffold(
      appBar: AppBar(
        toolbarHeight: 68,
        titleSpacing: 18,
        title: Row(
          children: [
            Container(
              width: 38,
              height: 38,
              decoration: BoxDecoration(
                color: SatColors.blue.withValues(alpha: 0.16),
                borderRadius: BorderRadius.circular(12),
                border: Border.all(color: SatColors.blue.withValues(alpha: 0.4)),
              ),
              child: const Icon(Icons.radar, color: SatColors.blueBright, size: 22),
            ),
            const SizedBox(width: 11),
            const Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              mainAxisSize: MainAxisSize.min,
              children: [
                Text('SATGUARD'),
                SizedBox(height: 2),
                Text(
                  'GNSS SECURITY MONITOR',
                  style: SatText.eyebrow,
                ),
              ],
            ),
          ],
        ),
        actions: [
          Padding(
            padding: const EdgeInsets.only(right: 16),
            child: Center(
              child: SatStatusBadge(
                label: _protected ? 'Monitoring' : 'Standby',
                status: _protected ? SatStatus.active : SatStatus.inactive,
              ),
            ),
          ),
        ],
      ),
      bottomNavigationBar: NavigationBar(
        selectedIndex: _mapTab ? 2 : (_selected == 'phone' ? 0 : 1),
        onDestinationSelected: (index) => setState(() {
          _mapTab = index == 2;
          if (index != 2) _selected = index == 0 ? 'phone' : 'usb';
        }),
        destinations: const [
          NavigationDestination(icon: Icon(Icons.smartphone), label: 'Phone'),
          NavigationDestination(icon: Icon(Icons.usb), label: 'USB receiver'),
          NavigationDestination(icon: Icon(Icons.map_outlined), selectedIcon: Icon(Icons.map), label: 'Outage map'),
        ],
      ),
      body: IndexedStack(
        index: _mapTab ? 1 : 0,
        children: [
          SatPageBackground(
            child: SafeArea(
              top: false,
              child: ListView(
                key: PageStorageKey(_selected),
                controller: _scroll,
                padding: const EdgeInsets.fromLTRB(16, 18, 16, 32),
                children: [
                  if (_selected == 'phone') ..._simBanner(),
                  SatSectionHeader(
                    eyebrow: 'RECEIVER',
                    title: _selected == 'phone' ? 'Phone GNSS' : 'USB receiver',
                  ),
                  const SizedBox(height: 6),
                  Text(_protected ? _detail(_selected) : 'Monitoring is off', style: SatText.body),
                  _MonitoringShield(
                    active: _protected,
                    busy: _busy,
                    onPressed: _toggle,
                  ),
                  const ReportSharing(),
                  if (!_protected) const Padding(padding:EdgeInsets.only(top:12),child:Text(
                      'Start monitoring to check the phone and any connected USB receiver. The phone map loads OpenStreetMap tiles for your location. The time check contacts Google.',style:SatText.muted)),
                  if (_protected) ...[
                    const SizedBox(height: 18),
                    if (_selected == 'phone') PositionMap(fix:_fix, now:_now,status:view.guard),
                    if (_selected == 'usb' && !esp) SatNoticeBanner(
                        title: 'GNSS guard · $_selectedName',
                        message: view.guard,
                        type: SatNoticeType.info),
                    if (_selected == 'usb' && usbInfo != null && usbInfo.connected) ...[
                      const SizedBox(height: 12),
                      if (esp) _espPanel(usbInfo) else SatNoticeBanner(
                        title: 'USB receiver',
                        message: '${usbInfo.label} · ${usbInfo.protocol ?? '?'} @ ${usbInfo.baud ?? '?'} baud · '
                            'Detection level: ${usbInfo.detectionLevel ?? '-'}'
                            '${usbInfo.detectionLevel == 'Reduced' ? '. No gain data from this receiver, so reception is monitored but interference alerts need the full data set.' : ''}',
                        type: usbInfo.detectionLevel == 'Reduced'
                            ? SatNoticeType.warning
                            : SatNoticeType.success,
                      ),
                    ],
                  ],
                  if (_error != null) ...[
                    const SizedBox(height: 12),
                    SatNoticeBanner(
                      title: 'Action required',
                      message: _error!,
                      type: SatNoticeType.error,
                    ),
                  ],
                  if (_error != null && _action != null)
                    TextButton(onPressed:() => _settings(_action == 'location'), child:Text(_action == 'location' ? 'Open location settings' : 'Open app settings')),
                  if (_selected == 'phone' && _supportMessage != null) ...[
                    const SizedBox(height: 12),
                    SatNoticeBanner(
                      title: 'GNSS availability',
                      message: _supportMessage!,
                      type: SatNoticeType.warning,
                    ),
                  ],
                  if (_protected && _notificationsDenied) ...[
                    const SizedBox(height: 12),
                    const SatNoticeBanner(
                      title: 'Notifications disabled',
                      message: 'Protection can run, but system notifications are disabled. '
                          'Enable notifications in system settings to see alerts outside the app.',
                      type: SatNoticeType.warning,
                    ),
                  ],
                  if (_protected && _notificationsDenied) TextButton(onPressed:()=>_settings(false),child:const Text('Open notification settings in app info')),
                  if (_protected && _selected == 'phone' && _support == 3) TextButton(onPressed:()=>_settings(false),child:const Text('Open app settings')),
                  if (_protected && _selected == 'phone' && _support == 2) TextButton(onPressed:()=>_settings(true),child:const Text('Open location settings')),
                  if (_protected && snap == null && _selected == 'usb' && !esp) ...[
                    const SizedBox(height: 14),
                    SatPanel(
                      child: Row(
                        children: [
                          const SizedBox(
                            width: 20,
                            height: 20,
                            child: CircularProgressIndicator(strokeWidth: 2),
                          ),
                          const SizedBox(width: 14),
                          Expanded(
                            child: Text(
                              _waitingText,
                              style: SatText.body,
                            ),
                          ),
                        ],
                      ),
                    ),
                  ],
                  if (_protected && !esp) ...[
                    const SizedBox(height:12),
                    if (_selected == 'phone') SatPanel(child:Column(crossAxisAlignment:CrossAxisAlignment.start,children:[
                      const Text('Phone navigation checks',style:SatText.title),
                      Text(view.gain ? 'Interference check · receiver gain available.' : 'Reception monitoring · waiting for usable receiver gain.',style:SatText.body),
                      const SizedBox(height:8),Text(_check('position'),style:SatText.body),
                      const SizedBox(height:8),Text(_check('time'),style:SatText.body),
                    ])),
                    if (_selected == 'usb') const Text('This NMEA driver reports satellites in view. Position and time checks use the phone receiver.',style:SatText.muted),
                    const SizedBox(height:12),
                    GalileoTrends(key:ValueKey(_selected),samples:view.samples,now:_now,alerts:view.markers),
                  ],
                  if (_protected && snap != null) ...[
                    const SizedBox(height: 18),
                    _StatsCard(snap),
                  ],
                  if (receiverAlerts.isNotEmpty) ...[
                    const SizedBox(height: 22),
                    SatSectionHeader(
                      eyebrow: 'EVENT LOG',
                      title: 'Security alerts',
                      trailing: SatStatusBadge(
                        label: '${receiverAlerts.length} events',
                        status: SatStatus.warning,
                        showDot: false,
                      ),
                    ),
                    const SizedBox(height: 10),
                    for (final alert in receiverAlerts) ...[
                      _AlertTile(alert),
                      const SizedBox(height: 8),
                    ],
                  ],
                  if (_protected && snap != null && snap.observations.isNotEmpty) ...[
                    const SizedBox(height: 22),
                    SatSectionHeader(
                      eyebrow: 'LIVE TELEMETRY · ${_selectedName.toUpperCase()}',
                      title: 'Satellite observations',
                      trailing: SatStatusBadge(
                        label: '${snap.observations.length} signals',
                        status: SatStatus.info,
                        showDot: false,
                      ),
                    ),
                    const SizedBox(height: 10),
                    ExpansionTile(
                        key: const PageStorageKey<String>('measurement-details'),
                        title: const Text('Measurement details'),
                        subtitle: const Text('Bands, strength, direction and receiver gain'),
                        children: [
                          const Padding(padding: EdgeInsets.all(12), child: Text('E identifies a Galileo satellite. E1 and E5a are radio bands. C/N₀ measures signal clarity. Elevation is angle above the horizon. Azimuth is compass direction. AGC measures receiver gain. Multipath indicates possible reflections. A dash means the receiver supplied no value.')),
                          for (final observation in snap.observations) ...[
                            _SatTile(observation),
                            const SizedBox(height: 8),
                          ]]),
                  ],
                  const SizedBox(height: 12),
                  if (_selected == 'usb') SatPanel(
                    child: ExpansionTile(
                      key: const PageStorageKey('usb-console'),
                      title: const Text('USB console', style: SatText.title),
                      children: [
                      Row(children: [
                        const Spacer(),
                        TextButton(
                          onPressed: _copyUsbLog,
                          child: const Text('Copy log'),
                        ),
                      ]),
                      if (_usbLines.isEmpty) Text(_protected
                          ? 'Waiting for the Android USB reader to report.'
                          : 'Start monitoring to see the Android USB log.', style: SatText.body)
                      else SizedBox(height: 200, child: ListView.builder(
                        // Store the scroll offset separately from the tile's expanded flag.
                        key: const PageStorageKey<String>('usb-console-scroll'),
                        primary: false,
                        reverse: true,
                        itemCount: _usbLines.length,
                        itemBuilder: (_, i) => SelectableText(
                          _usbLines[_usbLines.length - 1 - i],
                          style: const TextStyle(fontFamily: 'monospace', fontSize: 12),
                        ),
                      )),
                    ]),
                  ),
                  _SelfTestSummary(results: _selfTest),
                  const SizedBox(height: 8),
                  DetectorSimulations(
                    enabled: _protected && _sim?['state'] != 'running',
                    monitoring: _protected,
                    activeId: _sim?['state'] == 'running' ? _sim!['id'] as String : null,
                    onRun: _simulate,
                  ),
                ],
              ),
            ),
          ),
          OutageMapPage(active: _mapTab, fix: _fix),
        ],
      ),
    );
  }
}

class _SelfTestSummary extends StatelessWidget {
  const _SelfTestSummary({required this.results});

  final Future<Map<String, bool>> results;

  @override
  Widget build(BuildContext context) {
    return FutureBuilder<Map<String, bool>>(
      future: results,
      builder: (context, snapshot) {
        if (snapshot.hasError) {
          return const ListTile(
            leading: Icon(Icons.info_outline),
            title: Text('Detector self-test unavailable'),
            subtitle: Text('Close and reopen SatGuard. If this persists, check that the Android update was installed.'),
          );
        }
        final cases = snapshot.data;
        if (cases == null) {
          return const ListTile(title: Text('Running detector self-test…'));
        }
        final passed = cases.values.where((ok) => ok).length;
        return ExpansionTile(
          key: const PageStorageKey<String>('detector-self-test'),
          leading: Icon(passed == cases.length ? Icons.check_circle_outline : Icons.warning_amber),
          title: Text('Detector self-test · $passed/${cases.length} passed'),
          subtitle: const Text('Simulated readings'),
          children: [
            for (final entry in cases.entries)
              ListTile(
                dense: true,
                title: Text(entry.key),
                trailing: Text(entry.value ? 'Passed' : 'Failed'),
              ),
          ],
        );
      },
    );
  }
}

class _MonitoringShield extends StatelessWidget {
  const _MonitoringShield({
    required this.active,
    required this.busy,
    required this.onPressed,
  });

  final bool active;
  final bool busy;
  final VoidCallback onPressed;

  @override
  Widget build(BuildContext context) {
    final accent = active ? SatColors.green : SatColors.blueBright;
    final label = busy
        ? (active ? 'Stopping monitoring…' : 'Starting monitoring…')
        : (active ? 'Stop monitoring' : 'Start monitoring');

    return Center(
      child: TextButton(
        onPressed: busy ? null : onPressed,
        style: TextButton.styleFrom(
          foregroundColor: accent,
          padding: const EdgeInsets.symmetric(horizontal: 18, vertical: 12),
          shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(24)),
        ),
        child: Column(
          mainAxisSize: MainAxisSize.min,
          children: [
            Container(
              width: 96,
              height: 96,
              alignment: Alignment.center,
              decoration: BoxDecoration(
                shape: BoxShape.circle,
                border: Border.all(color: accent, width: 2),
                gradient: RadialGradient(colors: [
                  Color.alphaBlend(accent.withValues(alpha: 0.25), SatColors.navy),
                  SatColors.navy,
                ]),
              ),
              child: busy
                  ? SizedBox.square(
                dimension: 36,
                child: CircularProgressIndicator(color: accent, strokeWidth: 3),
              )
                  : Icon(
                active ? Icons.verified_user : Icons.shield_outlined,
                size: 46,
                color: accent,
              ),
            ),
            const SizedBox(height: 8),
            Text(label, textAlign: TextAlign.center),
          ],
        ),
      ),
    );
  }
}

class _MetricGrid extends StatelessWidget {
  const _MetricGrid({required this.cards});

  final List<Widget> cards;

  @override
  Widget build(BuildContext context) => LayoutBuilder(builder: (context, constraints) {
    final width = constraints.maxWidth < 220 ? constraints.maxWidth : (constraints.maxWidth - 10) / 2;
    return Wrap(spacing: 10, runSpacing: 10, children: [
      for (final card in cards) SizedBox(width: width, child: card),
    ]);
  });
}

class _StatsCard extends StatelessWidget {
  const _StatsCard(this.s);

  final GalileoSnapshot s;

  String _f(double? value) => value == null ? '-' : value.toStringAsFixed(1);

  @override
  Widget build(BuildContext context) {
    final bands = s.perBand.entries
        .map((entry) => '${entry.key.label}: ${entry.value}')
        .join('   •   ');

    return SatPanel(
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          const SatSectionHeader(
            eyebrow: 'CONSTELLATION TELEMETRY',
            title: 'Galileo signal overview',
            trailing: SatStatusBadge(
              label: 'Live',
              status: SatStatus.active,
            ),
          ),
          const SizedBox(height: 16),
          _MetricGrid(cards: [
            SatMetricCard(
            label: 'Signals tracked',
            value: '${s.tracked}',
            icon: Icons.satellite_alt,
            accent: SatColors.blueBright,
          ),
            SatMetricCard(
            label: 'Used in fix',
            value: s.observations.any((o) => o.usedInFix != null) ? '${s.observations.where((o) => o.usedInFix == true).map((o) => o.svid).toSet().length}' : '—',
            icon: Icons.gps_fixed,
            accent: SatColors.cyan,
          ),
          ]),
          const SizedBox(height: 18),
          const SatDivider(label: 'Carrier-to-noise density'),
          const SizedBox(height: 14),
          Row(
            children: [
              Expanded(child: _CompactMetric(label: 'MEAN', value: _f(s.meanCn0))),
              Expanded(child: _CompactMetric(label: 'MAX', value: _f(s.maxCn0))),
              Expanded(child: _CompactMetric(label: 'MIN', value: _f(s.minCn0))),
            ],
          ),
          const SizedBox(height: 5),
          const Text('C/N0  •  dB-Hz', style: SatText.muted),
          const SizedBox(height: 16),
          const SatDivider(label: 'Frequency bands'),
          const SizedBox(height: 12),
          Text(bands.isEmpty ? 'No band data available' : bands, style: SatText.body),
        ],
      ),
    );
  }
}

class _CompactMetric extends StatelessWidget {
  const _CompactMetric({required this.label, required this.value});

  final String label;
  final String value;

  @override
  Widget build(BuildContext context) {
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        Text(label, style: SatText.eyebrow),
        const SizedBox(height: 5),
        Text(
          value,
          style: const TextStyle(
            color: SatColors.silver,
            fontSize: 19,
            fontWeight: FontWeight.w800,
            fontFeatures: [FontFeature.tabularFigures()],
          ),
        ),
      ],
    );
  }
}

class _AlertTile extends StatelessWidget {
  const _AlertTile(this.alert);

  final GnssAlert alert;

  String _time(DateTime dateTime) =>
      '${dateTime.hour.toString().padLeft(2, '0')}:${dateTime.minute.toString().padLeft(2, '0')}:${dateTime.second.toString().padLeft(2, '0')}';

  @override
  Widget build(BuildContext context) {
    return SatPanel(
      accent: SatColors.red,
      padding: const EdgeInsets.all(14),
      child: Row(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          const Icon(Icons.warning_amber_rounded, color: SatColors.red, size: 20),
          const SizedBox(width: 12),
          Expanded(
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Text(alert.title, style: SatText.title.copyWith(fontSize: 14)),
                const SizedBox(height: 4),
                Text(alert.message, style: SatText.muted),
              ],
            ),
          ),
          const SizedBox(width: 8),
          Text(_time(alert.time), style: SatText.muted),
        ],
      ),
    );
  }
}

class _SatTile extends StatelessWidget {
  const _SatTile(this.observation);

  final GalileoObservation observation;

  @override
  Widget build(BuildContext context) {
    final cn0 = observation.cn0DbHz ?? 0;
    final inFix = observation.usedInFix == true;

    return SatPanel(
      padding: const EdgeInsets.all(14),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Row(
            children: [
              Container(
                width: 38,
                height: 38,
                alignment: Alignment.center,
                decoration: BoxDecoration(
                  color: SatColors.blue.withValues(alpha: 0.14),
                  borderRadius: BorderRadius.circular(11),
                  border: Border.all(color: SatColors.panelBorder),
                ),
                child: Text(
                  'E${observation.svid}',
                  style: const TextStyle(
                    color: SatColors.blueBright,
                    fontSize: 12,
                    fontWeight: FontWeight.w800,
                  ),
                ),
              ),
              const SizedBox(width: 11),
              Expanded(
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Text(observation.band.label, style: SatText.title),
                    const SizedBox(height: 2),
                    Text(
                      '${cn0.toStringAsFixed(1)} dB-Hz C/N0',
                      style: SatText.muted,
                    ),
                  ],
                ),
              ),
              SatStatusBadge(
                label: inFix ? 'In fix' : 'Tracked',
                status: inFix ? SatStatus.active : SatStatus.info,
                showDot: false,
              ),
            ],
          ),
          const SizedBox(height: 14),
          SatSignalBar(value: cn0 / 55),
          const SizedBox(height: 12),
          Wrap(
            spacing: 16,
            runSpacing: 7,
            children: [
              _TelemetryValue('ELEVATION', '${observation.elevationDeg?.toStringAsFixed(0) ?? '-'}°'),
              _TelemetryValue('AZIMUTH', '${observation.azimuthDeg?.toStringAsFixed(0) ?? '-'}°'),
              _TelemetryValue('AGC', '${observation.agcDb?.toStringAsFixed(1) ?? '-'} dB'),
              _TelemetryValue('MULTIPATH', switch (observation.multipathIndicator) { 1 => 'Detected', 2 => 'Clear', _ => 'Unknown' }),
            ],
          ),
        ],
      ),
    );
  }
}

class _TelemetryValue extends StatelessWidget {
  const _TelemetryValue(this.label, this.value);

  final String label;
  final String value;

  @override
  Widget build(BuildContext context) {
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      mainAxisSize: MainAxisSize.min,
      children: [
        Text(label, style: SatText.eyebrow.copyWith(fontSize: 9, letterSpacing: 1.1)),
        const SizedBox(height: 3),
        Text(value, style: SatText.body.copyWith(fontWeight: FontWeight.w700)),
      ],
    );
  }
}