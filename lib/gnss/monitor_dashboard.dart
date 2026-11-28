import 'dart:math' as math;
import 'package:flutter/material.dart';
import 'package:flutter_map/flutter_map.dart';
import 'package:latlong2/latlong.dart';
import 'package:url_launcher/url_launcher.dart';
import 'satguard_design_system.dart';

class PositionMap extends StatefulWidget {
  const PositionMap({super.key, required this.fix, required this.now, required this.status, this.peerFix, this.externalReceiver = false});
  final Map<String, dynamic>? fix;
  final int now;
  final String status;
  final bool externalReceiver;
  final Map<String, dynamic>? peerFix;
  @override
  State<PositionMap> createState() => _PositionMapState();
}

class _PositionMapState extends State<PositionMap> {
  final controller = MapController();
  bool tiles = true, follow = true, ready = false, failed = false;
  LatLng? get point {
    final f = widget.fix;
    return f == null ? null : LatLng(f['lat'] as double, f['lon'] as double);
  }
  @override
  void didUpdateWidget(PositionMap old) {
    super.didUpdateWidget(old);
    if (ready && tiles && follow && (old.fix?['lat'] != widget.fix?['lat'] || old.fix?['lon'] != widget.fix?['lon']) && point != null) {
      WidgetsBinding.instance.addPostFrameCallback((_) {
        if (mounted && tiles && ready && follow && point != null) controller.move(point!, controller.camera.zoom);
      });
    }
  }
  @override
  void dispose() { controller.dispose(); super.dispose(); }

  @override
  Widget build(BuildContext context) {
    final p = point;
    final peer = widget.peerFix;
    final age = p == null ? 0 : math.max(0, (widget.now - (widget.fix!['at'] as int)) ~/ 1000);
    final stale = p != null && (widget.externalReceiver
        ? widget.now - (widget.fix!['at'] as int) > 5000 : age >= 10);
    final color = stale ? Colors.grey : SatColors.blueBright;
    final accuracy = widget.fix?['accuracy'] as double?;
    return SatPanel(child: Column(crossAxisAlignment: CrossAxisAlignment.start, children: [
      Text(stale ? 'Last known position' : widget.externalReceiver ? 'USB satellite position' : 'Phone satellite position', style: SatText.title),
      const SizedBox(height: 6),
      Text(widget.status, style: SatText.body),
      const SizedBox(height: 10),
      if (p == null) Text(widget.externalReceiver ? 'Waiting for a position fix from the USB receiver.' : 'Waiting for a satellite fix. Near a window or outdoors, the phone may have a clearer view of the sky.', style: SatText.muted)
      else ...[
        SelectableText('${p.latitude.toStringAsFixed(5)}°, ${p.longitude.toStringAsFixed(5)}°'),
        Text('${age}s ago · ${accuracy == null ? "Accuracy unavailable" : "Estimated accuracy ±${accuracy.round()} m"}', style: SatText.muted),
        if (!tiles) TextButton.icon(icon: const Icon(Icons.map_outlined), label: const Text('Show street map'), onPressed: () => setState(() => tiles = true)),
        if (tiles) const Text('Map tiles for this area are loaded from OpenStreetMap.', style: SatText.muted),
        if (tiles) ...[
          const SizedBox(height: 10),
          SizedBox(height: 220, child: ClipRRect(borderRadius: BorderRadius.circular(12), child: FlutterMap(
            mapController: controller,
            options: MapOptions(initialCenter: p, initialZoom: 15, maxZoom: 19,
              onMapReady: () => ready = true,
              onPositionChanged: (_, gesture) { if (gesture && follow) setState(() => follow = false); }),
            children: [
              TileLayer(urlTemplate: 'https://tile.openstreetmap.org/{z}/{x}/{y}.png',
                userAgentPackageName: 'com.satguard.app', maxNativeZoom: 19,
                errorTileCallback: (_, __, ___) {
                  if (!failed) WidgetsBinding.instance.addPostFrameCallback((_) { if (mounted && !failed) setState(() => failed = true); });
                }),
              if (accuracy != null && accuracy.isFinite && accuracy > 0) CircleLayer(circles: [
                CircleMarker(point: p, radius: accuracy, useRadiusInMeter: true, color: color.withValues(alpha: 0.22), borderColor: color, borderStrokeWidth: 1.5)
              ]),
              MarkerLayer(markers: [
                if (peer != null) Marker(
                  point: LatLng(peer['lat'] as double, peer['lon'] as double),
                  width: 40, height: 40, child: const Icon(Icons.smartphone, color: SatColors.amber, size: 36)),
                Marker(point: p, width: 30, height: 30, child: Icon(Icons.my_location, color: color))]),
              Align(alignment: Alignment.bottomRight, child: Material(color: Colors.black87,
                child: InkWell(onTap: () => launchUrl(Uri.parse('https://www.openstreetmap.org/copyright')),
                  child: const Padding(padding: EdgeInsets.all(4), child: Text('© OpenStreetMap contributors', style: TextStyle(color: Colors.white,fontSize: 11)))))),
            ]))),
          if (peer != null) const Text('Phone · amber handset     USB · position marker', style: SatText.muted),
          if (failed) const Text('Some map tiles could not load. Check internet access or use the coordinates above.', style: SatText.muted),
          Wrap(children: [
            TextButton(onPressed: () { if (ready) controller.move(p, 15); setState(() => follow = true); }, child: const Text('Recenter')),
            TextButton(onPressed: () => setState(() { tiles = ready = failed = false; }), child: const Text('Hide map')),
          ]),
        ],
      ],
      if (!widget.externalReceiver) const Text('The phone can combine several constellations for this position. The charts below show Galileo only.', style: SatText.muted),
    ]));
  }
}

const bandNames = {'1575':'E1','1176':'E5a','1207':'E5b','1279':'E6','1192':'E5','0':'Unknown'};
const palette = [SatColors.cyan, SatColors.amber, SatColors.green, Colors.purpleAccent, Colors.pinkAccent, Colors.white70];

class GalileoTrends extends StatefulWidget {
  const GalileoTrends({super.key, required this.samples, required this.now, required this.alerts});
  final List<Map<String,dynamic>> samples;
  final List<int> alerts;
  final int now;
  @override
  State<GalileoTrends> createState() => _GalileoTrendsState();
}

class _GalileoTrendsState extends State<GalileoTrends> {
  int? selected;
  @override
  Widget build(BuildContext context) {
    final newest = widget.samples.isEmpty ? widget.now : widget.samples.last['at'] as int;
    final end = math.max(widget.now, newest);
    final oldest = widget.samples.isEmpty ? end : widget.samples.first['at'] as int;
    final span = (end - oldest).clamp(15000, 60000).toInt();
    final start = end - span;
    final data = widget.samples.where((v) => (v['at'] as int) >= start).toList();
    if (data.isEmpty) {
      return const SatPanel(child: Text('Waiting for readings from this receiver. The charts start with the first Galileo observations.'));
    }
    final bands = <String>{for (final v in data) ...(v['levels'] as Map).keys.cast<String>()}.toList()..sort();
    final legend = {for (var i = 0; i < bands.length; i++) bands[i]:palette[i % palette.length]};
    final ranges = <String, List<double>>{};
    for (final row in data) {
      final signals = row['signals'];
      if (signals is! Map<String, double>) continue;
      for (final signal in signals.entries) {
        final range = ranges.putIfAbsent(signal.key, () => [signal.value, signal.value]);
        range[0] = math.min(range[0], signal.value);
        range[1] = math.max(range[1], signal.value);
      }
    }
    final signalKeys = ranges.keys.toList()..sort();
    final countMax = data.fold<int>(5, (m, e) => math.max(m, e['tracked'] as int));
    Widget graph(String name, Map<String,Color> series, double maxY, String unit, bool counts) {
      num? read(Map<String,dynamic> row,String key) => (counts ? row[key] : (row['levels'] as Map)[key]) as num?;
      String label(String key) => counts ? key : bandNames[key] ?? '$key MHz';
      Map<String,dynamic>? chosen;
      if (selected != null && selected! >= start) {
        for (final row in data) {
          if (((row['at'] as int) - selected!).abs() < 2500) { chosen = row; break; }
        }
      }
      final sample = selected == null || selected! < start ? data.last : chosen;
      return Column(crossAxisAlignment: CrossAxisAlignment.start,children: [
        Text(name, style: SatText.title), Text('0–${maxY.ceil()} $unit',style: SatText.muted),
        LayoutBuilder(builder:(context, box) => GestureDetector(
          onTapDown:(e) => setState(() => selected = start + (span * e.localPosition.dx / box.maxWidth).round()),
          child: SizedBox(width:double.infinity,height:84,child:CustomPaint(painter:_Plot(
            data,series,read,maxY,start,span,widget.alerts, selected))))),
        Row(mainAxisAlignment: MainAxisAlignment.spaceBetween,children:[Text('${span ~/ 1000} s ago'),const Text('Now')]),
        Wrap(spacing:12,children:[for(final e in series.entries) Text(
          '${label(e.key)} ${sample == null ? "" : (read(sample,e.key)?.toStringAsFixed(counts ? 0 : 1) ?? "—")}',
          style:TextStyle(color:e.value))]),
      ]);
    }
    return SatPanel(child:Column(crossAxisAlignment:CrossAxisAlignment.start,children:[
      Text('Latest sample · ${(end - newest) ~/ 1000} s ago · ${data.last['tracked']} Galileo satellites', style: SatText.body),
      if (bands.isEmpty) const Text('The receiver is sending readings, but no Galileo signal strength is available in this window.', style: SatText.muted)
      else graph('Galileo signal quality',legend,64,'dB-Hz',false),
      const Text('Median strength per band. Higher values mean clearer signals. Gaps indicate missing readings.',style:SatText.muted),
      const SizedBox(height:18),
      graph('Galileo satellites',{'tracked':SatColors.cyan,'used':SatColors.amber},countMax.toDouble(),'satellites',true),
      const Text('Tracked counts each satellite once. Used counts those contributing to the fix when Android reports it. Tap a chart for values. Red marks indicate alerts.',style:SatText.muted),
      if (signalKeys.isNotEmpty) ExpansionTile(
        key: const PageStorageKey<String>('satellite-statistics'),
        title: const Text('Per-satellite signal statistics'),
        subtitle: const Text('Lowest and highest strength by satellite and band in this window'),
        children: [
          for (final key in signalKeys) ListTile(
            dense: true,
            title: Text(key),
            trailing: Text('${ranges[key]![0].toStringAsFixed(1)} – ${ranges[key]![1].toStringAsFixed(1)} dB-Hz'),
          ),
        ],
      ),
    ]));
  }
}

typedef _Reading = num? Function(Map<String,dynamic>,String);
class _Plot extends CustomPainter {
  _Plot(this.data,this.series,this.read,this.maxY,this.start,this.span,this.alerts,this.selected);
  final List<Map<String,dynamic>> data;
  final Map<String,Color> series;
  final _Reading read;
  final double maxY;
  final int start, span;
  final List<int> alerts;
  final int? selected;
  @override
  void paint(Canvas canvas,Size size) {
    canvas.clipRect(Offset.zero & size);
    double x(int t) => 3 + (t-start)/span*(size.width-6);
    final pen=Paint()..color=SatColors.panelBorder;
    for (final fraction in [0.02,0.5,0.98]) {
      final y=size.height*fraction;
      canvas.drawLine(Offset(0,y),Offset(size.width,y),pen);
    }
    for(final t in alerts) {
      if (t < start || t > start + span) continue;
      canvas.drawLine(Offset(x(t),0),Offset(x(t),size.height),Paint()..color=SatColors.red);
    }
    for(final e in series.entries) {
      final line=Paint()..color=e.value..strokeWidth=2;
      Offset? prev;
      int? last;
      for(final row in data) {
        final t=row['at'] as int, v=read(row,e.key);
        if(v==null) {prev=null;continue;}
        final point=Offset(x(t),size.height-2-(size.height-4)*(v/maxY).clamp(0,1).toDouble());
        if(prev!=null && last!=null && t-last<=3500) canvas.drawLine(prev,point,line);
        else canvas.drawCircle(point,2.5,line);
        prev=point;last=t;
      }
    }
    if(selected!=null && selected! >= start && selected! <= start + span) canvas.drawLine(Offset(x(selected!),0),Offset(x(selected!),size.height),Paint()..color=Colors.white60);
  }
  @override
  bool shouldRepaint(_Plot old) => true;
}
