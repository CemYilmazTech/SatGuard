import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import './satguard_design_system.dart';

const _methods = MethodChannel('satguard/self_test');

/// Eight simulation buttons at the bottom of the dashboard. A button only asks the monitoring
/// service to replay its case; the readings, charts, map, alerts and notifications then arrive
/// through the same path as real ones. There is no separate screen.
class DetectorSimulations extends StatefulWidget {
  const DetectorSimulations({
    super.key,
    required this.enabled,
    required this.monitoring,
    required this.activeId,
    required this.onRun,
  });

  /// Buttons can be tapped (monitoring is on and no simulation is running).
  final bool enabled;
  final bool monitoring;
  final String? activeId;
  final ValueChanged<String> onRun;

  @override
  State<DetectorSimulations> createState() => _DetectorSimulationsState();
}

class _DetectorSimulationsState extends State<DetectorSimulations> {
  late final Future<List<Map<dynamic, dynamic>>> _cases = _methods
      .invokeListMethod<Map<dynamic, dynamic>>('cases')
      .timeout(const Duration(seconds: 5))
      .then((v) => v ?? const []);

  @override
  Widget build(BuildContext context) {
    return FutureBuilder<List<Map<dynamic, dynamic>>>(
      future: _cases,
      builder: (context, snapshot) {
        if (snapshot.hasError || (snapshot.hasData && snapshot.data!.isEmpty)) {
          return const SatNoticeBanner(
            title: 'Detector simulation unavailable',
            message: 'Stop the app and run flutter run again so the Android update is installed.',
            type: SatNoticeType.warning,
          );
        }
        final cases = snapshot.data;
        if (cases == null) return const SizedBox.shrink();
        return Column(crossAxisAlignment: CrossAxisAlignment.start, children: [
          const SatSectionHeader(
            eyebrow: 'DETECTOR SIMULATION',
            title: 'Simulated attacks and false-alarm checks',
            subtitle: 'Replays receiver readings through the live dashboard, alert log and notifications. '
                'Live phone readings pause while a case runs.',
          ),
          if (!widget.monitoring) ...[
            const SizedBox(height: 6),
            const Text('Start monitoring to run a simulation.', style: SatText.muted),
          ],
          const SizedBox(height: 10),
          LayoutBuilder(builder: (context, box) {
            final width = (box.maxWidth - 8) / 2;
            return Wrap(spacing: 8, runSpacing: 8, children: [
              for (final c in cases)
                SizedBox(
                  width: width,
                  child: _CaseButton(
                    spec: c,
                    active: widget.activeId == c['id'],
                    onPressed: widget.enabled ? () => widget.onRun(c['id'] as String) : null,
                  ),
                ),
            ]);
          }),
        ]);
      },
    );
  }
}

class _CaseButton extends StatelessWidget {
  const _CaseButton({required this.spec, required this.active, required this.onPressed});

  final Map<dynamic, dynamic> spec;
  final bool active;
  final VoidCallback? onPressed;

  @override
  Widget build(BuildContext context) {
    final alert = spec['expectAlert'] == true;
    final accent = alert ? SatColors.amber : SatColors.green;
    return OutlinedButton(
      onPressed: onPressed,
      style: OutlinedButton.styleFrom(
        alignment: Alignment.centerLeft,
        padding: const EdgeInsets.all(12),
        side: BorderSide(color: accent.withValues(alpha: active ? 1 : 0.45), width: active ? 2 : 1),
      ),
      child: Column(crossAxisAlignment: CrossAxisAlignment.start, children: [
        Text(spec['title'] as String, style: SatText.body.copyWith(fontWeight: FontWeight.w700)),
        const SizedBox(height: 4),
        Text(active ? 'Running…' : (alert ? 'Expect: alert' : 'Expect: no alert'),
            style: SatText.muted.copyWith(color: accent)),
      ]),
    );
  }
}