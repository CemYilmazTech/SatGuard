import 'package:flutter/material.dart';
import 'package:url_launcher/url_launcher.dart';
import 'package:webview_flutter/webview_flutter.dart';

import './satguard_design_system.dart';

const outageMapHost = 'cassini.cemyilmaz.tech';

/// The outage map website shown inside the app. The page is created the first time the tab is
/// opened and then kept alive, xso switching tabs does not reload it.
class OutageMapPage extends StatefulWidget {
  const OutageMapPage({super.key, required this.active, this.fix});

  /// True while the Outage map tab is selected.
  final bool active;

  /// Latest phone position ({'lat': double, 'lon': double, ...}), used only as the start view.
  final Map<String, dynamic>? fix;

  @override
  State<OutageMapPage> createState() => _OutageMapPageState();
}

class _OutageMapPageState extends State<OutageMapPage> {
  WebViewController? _controller;
  bool _loading = true;
  String? _error;

  @override
  void initState() {
    super.initState();
    if (widget.active) _create();
  }

  @override
  void didUpdateWidget(OutageMapPage old) {
    super.didUpdateWidget(old);
    if (widget.active && _controller == null) _create();
  }

  // The start view travels in the URL fragment, which is never sent to the server.
  Uri _url() {
    final lat = widget.fix?['lat'];
    final lon = widget.fix?['lon'];
    final view = lat is double && lon is double && lat.isFinite && lon.isFinite
        ? 'lat=${lat.toStringAsFixed(3)}&lon=${lon.toStringAsFixed(3)}&z=11'
        : null;
    return Uri(scheme: 'https', host: outageMapHost, path: '/', queryParameters: {'embed': '1'}, fragment: view);
  }

  void _create() {
    _controller = WebViewController()
      ..setJavaScriptMode(JavaScriptMode.unrestricted)
      ..setBackgroundColor(SatColors.navy)
      ..setNavigationDelegate(NavigationDelegate(
        onPageStarted: (_) {
          if (mounted) setState(() { _loading = true; _error = null; });
        },
        onPageFinished: (_) {
          if (mounted) setState(() => _loading = false);
        },
        onWebResourceError: (e) {
          if (mounted && e.isForMainFrame != false) {
            setState(() { _loading = false; _error = 'The outage map could not be loaded. Check your internet connection.'; });
          }
        },
        onNavigationRequest: (request) {
          final uri = Uri.tryParse(request.url);
          if (uri != null && uri.host == outageMapHost) return NavigationDecision.navigate;
          if (uri != null && uri.scheme == 'https') launchUrl(uri, mode: LaunchMode.externalApplication);
          return NavigationDecision.prevent;
        },
      ))
      ..loadRequest(_url());
  }

  @override
  Widget build(BuildContext context) {
    final controller = _controller;
    if (controller == null) return const SizedBox.shrink();
    return Stack(children: [
      Positioned.fill(child: WebViewWidget(controller: controller)),
      if (_loading) const Positioned(top: 0, left: 0, right: 0, child: LinearProgressIndicator(minHeight: 3)),
      if (_error != null)
        Positioned.fill(
          child: ColoredBox(
            color: SatColors.navy,
            child: Padding(
              padding: const EdgeInsets.all(16),
              child: Column(mainAxisAlignment: MainAxisAlignment.center, children: [
                SatNoticeBanner(title: 'Outage map unavailable', message: _error!, type: SatNoticeType.error),
                const SizedBox(height: 12),
                FilledButton.icon(
                  icon: const Icon(Icons.refresh),
                  label: const Text('Try again'),
                  onPressed: () {
                    setState(() { _error = null; _loading = true; });
                    controller.loadRequest(_url());
                  },
                ),
              ]),
            ),
          ),
        ),
    ]);
  }
}
