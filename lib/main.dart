import 'dart:async';
import 'dart:ui' show FontFeature;

import 'package:flutter/material.dart';
import 'package:permission_handler/permission_handler.dart';

import 'gnss/android_gnss_source.dart';
import 'gnss/gnss_source.dart';
import 'satguard_design_system.dart';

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

class HomePage extends StatefulWidget {
  const HomePage({super.key});

  @override
  State<HomePage> createState() => _HomePageState();
}

class _HomePageState extends State<HomePage> {
  // The UI depends on GnssSource, not on a specific transport implementation.
  final AndroidGnssSource _source = AndroidGnssSource();
  StreamSubscription<GalileoSnapshot>? _sub;
  StreamSubscription<int>? _supportSub;
  StreamSubscription<GnssAlert>? _alertSub;

  StreamSubscription<String>? _guardSub;
  String _guardSummary = 'Waiting for current GNSS observations';
  GalileoSnapshot? _snap;
  int? _support;
  bool _protected = false;
  bool _busy = false;
  bool _notificationsDenied = false;
  String? _error;
  final List<GnssAlert> _alerts = [];

  @override
  void initState() {
    super.initState();
    _init();
  }

  Future<void> _init() async {
    _guardSub = _source.guardStatus.listen((summary) {
      if (mounted && summary != _guardSummary) setState(() => _guardSummary = summary);
    });
    _sub = _source.snapshots.listen((s) {
      if (mounted) setState(() => _snap = s);
    });
    _supportSub = _source.supportStatus.stream.listen((s) {
      if (mounted) setState(() => _support = s);
    });
    _alertSub = _source.alerts.listen((a) {
      if (mounted) setState(() => _alerts.insert(0, a));
    });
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
      _error = null;
    });

    try {
      if (_protected) {
        await _source.stopProtection();
        if (!mounted) return;
        setState(() {
          _protected = false;
          _snap = null;
          _guardSummary = 'Waiting for current GNSS observations';
          _support = null;
        });
        return;
      }

      final loc = await Permission.locationWhenInUse.request();
      if (!loc.isGranted) {
        if (mounted) {
          setState(() => _error =
          'Location permission is required for raw GNSS measurements.');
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
            : 'Protection could not start. Check permissions and try again.';
      });
    } catch (e) {
      if (mounted) setState(() => _error = 'Unable to change protection state: $e');
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  @override
  void dispose() {
    _guardSub?.cancel();
    _sub?.cancel();
    _supportSub?.cancel();
    _alertSub?.cancel();
    _source.stop(); // Detaches the UI; protection itself keeps running.
    super.dispose();
  }

  String? get _supportMessage => switch (_support) {
    0 => 'Raw measurements unavailable. Satellite-status monitoring can still operate.',
    2 => 'Location is turned off. Enable it in system settings.',
    3 => 'The app is not allowed to receive GNSS measurements.',
    _ => null,
  };

  @override
  Widget build(BuildContext context) {
    final snap = _snap;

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
      body: SatPageBackground(
        child: SafeArea(
          top: false,
          child: ListView(
            padding: const EdgeInsets.fromLTRB(16, 18, 16, 32),
            children: [
              const SatSectionHeader(
                eyebrow: 'SECURITY OPERATIONS',
                title: 'System overview',
                subtitle: 'Galileo signal integrity and protection status',
              ),
              const SizedBox(height: 18),
              _ProtectionCard(
                on: _protected,
                busy: _busy,
                onPressed: _toggle,
              ),
              if (_protected) ...[
                const SizedBox(height: 12),
                SatNoticeBanner(title: 'GNSS guard', message: _guardSummary,
                    type: SatNoticeType.info),
              ],
              if (_error != null) ...[
                const SizedBox(height: 12),
                SatNoticeBanner(
                  title: 'Action required',
                  message: _error!,
                  type: SatNoticeType.error,
                ),
              ],
              if (_supportMessage != null) ...[
                const SizedBox(height: 12),
                SatNoticeBanner(
                  title: 'GNSS availability',
                  message: _supportMessage!,
                  type: SatNoticeType.warning,
                ),
              ],
              if (_notificationsDenied) ...[
                const SizedBox(height: 12),
                const SatNoticeBanner(
                  title: 'Notifications disabled',
                  message: 'Protection can run, but system notifications are disabled. '
                      'Enable notifications in system settings to see alerts outside the app.',
                  type: SatNoticeType.warning,
                ),
              ],
              if (_protected && snap == null) ...[
                const SizedBox(height: 14),
                const SatPanel(
                  child: Row(
                    children: [
                      SizedBox(
                        width: 20,
                        height: 20,
                        child: CircularProgressIndicator(strokeWidth: 2),
                      ),
                      SizedBox(width: 14),
                      Expanded(
                        child: Text(
                          'Acquiring Galileo measurements. Waiting for satellite data...',
                          style: SatText.body,
                        ),
                      ),
                    ],
                  ),
                ),
              ],
              if (_protected && snap != null) ...[
                const SizedBox(height: 18),
                _StatsCard(snap),
              ],
              if (_alerts.isNotEmpty) ...[
                const SizedBox(height: 22),
                SatSectionHeader(
                  eyebrow: 'EVENT LOG',
                  title: 'Security alerts',
                  trailing: SatStatusBadge(
                    label: '${_alerts.length} events',
                    status: SatStatus.warning,
                    showDot: false,
                  ),
                ),
                const SizedBox(height: 10),
                for (final alert in _alerts) ...[
                  _AlertTile(alert),
                  const SizedBox(height: 8),
                ],
              ],
              if (_protected && snap != null && snap.observations.isNotEmpty) ...[
                const SizedBox(height: 22),
                SatSectionHeader(
                  eyebrow: 'LIVE TELEMETRY',
                  title: 'Satellite observations',
                  trailing: SatStatusBadge(
                    label: '${snap.observations.length} signals',
                    status: SatStatus.info,
                    showDot: false,
                  ),
                ),
                const SizedBox(height: 10),
                for (final observation in snap.observations) ...[
                  _SatTile(observation),
                  const SizedBox(height: 8),
                ],
              ],
              const SizedBox(height: 12),
              const Center(
                child: Text(
                  'SATGUARD  •  GNSS INTEGRITY MONITORING',
                  style: SatText.eyebrow,
                  textAlign: TextAlign.center,
                ),
              ),
            ],
          ),
        ),
      ),
    );
  }
}

class _ProtectionCard extends StatelessWidget {
  const _ProtectionCard({
    required this.on,
    required this.busy,
    required this.onPressed,
  });

  final bool on;
  final bool busy;
  final VoidCallback onPressed;

  @override
  Widget build(BuildContext context) {
    final accent = on ? SatColors.green : SatColors.blueBright;

    return SatPanel(
      gradient: true,
      accent: on ? SatColors.green : null,
      padding: const EdgeInsets.all(20),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Row(
            children: [
              Container(
                width: 54,
                height: 54,
                decoration: BoxDecoration(
                  color: accent.withValues(alpha: 0.12),
                  borderRadius: BorderRadius.circular(16),
                  border: Border.all(color: accent.withValues(alpha: 0.38)),
                ),
                child: Icon(
                  on ? Icons.shield : Icons.shield_outlined,
                  color: accent,
                  size: 30,
                ),
              ),
              const Spacer(),
              SatStatusBadge(
                label: on ? 'Protection active' : 'System on standby',
                status: on ? SatStatus.active : SatStatus.inactive,
              ),
            ],
          ),
          const SizedBox(height: 20),
          Text(
            on ? 'PROTECTION ACTIVE' : 'PROTECTION INACTIVE',
            style: SatText.eyebrow.copyWith(color: accent, letterSpacing: 1.8),
          ),
          const SizedBox(height: 7),
          Text(
            on ? 'Your device is being monitored.' : 'GNSS monitoring is on standby.',
            style: const TextStyle(
              color: SatColors.silver,
              fontSize: 20,
              fontWeight: FontWeight.w800,
              height: 1.2,
            ),
          ),
          const SizedBox(height: 7),
          Text(
            on
                ? 'SatGuard is monitoring Galileo measurements in the background.'
                : 'Enable protection to monitor satellite reception and RF interference.',
            style: SatText.muted,
          ),
          const SizedBox(height: 20),
          SatPrimaryButton(
            label: on ? 'Disable protection' : 'Enable protection',
            icon: on ? Icons.pause_circle_outline : Icons.shield,
            onPressed: onPressed,
            busy: busy,
            style: on ? SatButtonStyle.danger : SatButtonStyle.primary,
          ),
        ],
      ),
    );
  }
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
          LayoutBuilder(
            builder: (context, constraints) {
              final width = (constraints.maxWidth - 10) / 2;
              return Wrap(
                spacing: 10,
                runSpacing: 10,
                children: [
                  SizedBox(
                    width: width,
                    child: SatMetricCard(
                      label: 'Signals tracked',
                      value: '${s.tracked}',
                      icon: Icons.satellite_alt,
                      accent: SatColors.blueBright,
                    ),
                  ),
                  SizedBox(
                    width: width,
                    child: SatMetricCard(
                      label: 'Used in fix',
                      value: '${s.usedInFix}',
                      icon: Icons.gps_fixed,
                      accent: SatColors.cyan,
                    ),
                  ),
                ],
              );
            },
          ),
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
              _TelemetryValue('MULTIPATH', '${observation.multipathIndicator ?? '-'}'),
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
