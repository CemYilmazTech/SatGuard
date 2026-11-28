import 'dart:async';
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

class ReportSharing extends StatefulWidget {
  const ReportSharing({super.key});
  @override
  State<ReportSharing> createState() => _ReportSharingState();
}

class _ReportSharingState extends State<ReportSharing> {
  static const channel = MethodChannel('galileo_logger/control');
  Map<String, dynamic>? status;
  Timer? timer;
  bool busy = false;
  String? error;
  int revision = 0;

  @override
  void initState() {
    super.initState();
    refresh();
    timer = Timer.periodic(const Duration(seconds: 5), (_) => refresh());
  }

  Future<void> refresh() async {
    if (busy) return;
    final stamp = ++revision;
    try {
      final value = await channel.invokeMapMethod<String, dynamic>('sharingStatus');
      if (mounted && stamp == revision) setState(() { status = value; error = null; });
    } on Exception {
      if (mounted && stamp == revision) setState(() => error = 'Sharing status unavailable.');
    }
  }

  Future<void> change(bool enabled) async {
    if (busy) return;
    ++revision;
    setState(() => busy = true);
    try {
      if (enabled) {
        final allow = await showDialog<bool>(
          context: context,
          builder: (context) => AlertDialog(
            title: const Text('Share reception reports?'),
            content: const Text('While monitoring, SatGuard sends an approximate location (shifted by 20 to 30 m), signal quality, receiver type, time and a rotating device ID to the map server. Reports can be queued for up to ten minutes. Turning sharing off clears unsent reports.'),
            actions: [
              TextButton(onPressed: () => Navigator.pop(context, false), child: const Text('Cancel')),
              FilledButton(onPressed: () => Navigator.pop(context, true), child: const Text('Enable sharing')),
            ],
          ),
        );
        if (allow != true || !mounted) return;
      }
      final value = await channel.invokeMapMethod<String, dynamic>('setSharing', enabled);
      if (mounted) setState(() { status = value; error = null; });
    } on Exception {
      if (mounted) setState(() => error = 'Could not change sharing. Check the reporting configuration.');
    } finally {
      if (mounted) setState(() => busy = false);
    }
  }

  @override
  void dispose() { timer?.cancel(); super.dispose(); }

  @override
  Widget build(BuildContext context) {
    final enabled = status?['enabled'] == true;
    final configured = status?['configured'] == true;
    final sent = status?['lastUpload'] as int? ?? 0;
    final lastTime = sent == 0 ? 'No upload yet' : 'Last upload ${TimeOfDay.fromDateTime(DateTime.fromMillisecondsSinceEpoch(sent * 1000)).format(context)}';
    final note = status?['note'] as String? ?? '';
    final detail = error ?? (status == null ? 'Checking settings…' :
    !configured ? 'Reporting server is not configured for this build.' :
    !enabled ? 'Off · Reception stays on this phone.' :
    '${status?["queued"] ?? 0} queued · $lastTime${note.isEmpty ? "" : "\n$note"}');
    return SwitchListTile(
      title: const Text('Share reports with the outage map'),
      subtitle: Text(detail),
      value: enabled,
      onChanged: !busy && (enabled || configured) ? change : null,
    );
  }
}