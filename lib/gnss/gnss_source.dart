/// Galileo signal bands, identified by carrier frequency.
enum GalileoBand {
  e1('E1', 1575.42e6),
  e5a('E5a', 1176.45e6),
  e5b('E5b', 1207.14e6),
  e6('E6', 1278.75e6),
  unknown('?', 0);

  const GalileoBand(this.label, this.freqHz);
  final String label;
  final double freqHz;

  static GalileoBand fromFrequency(double? hz) {
    if (hz == null) return unknown;
    for (final b in values) {
      if (b != unknown && (b.freqHz - hz).abs() < 2e6) return b;
    }
    return unknown;
  }
}

/// One Galileo satellite on one band. Filled from whichever source is active.
class GalileoObservation {
  GalileoObservation({
    required this.svid,
    required this.band,
    this.cn0DbHz,
    this.basebandCn0DbHz,
    this.agcDb,
    this.elevationDeg,
    this.azimuthDeg,
    this.usedInFix,
    this.pseudorangeRateMps,
    this.multipathIndicator,
  });

  final int svid;
  final GalileoBand band;
  final double? cn0DbHz;
  final double? basebandCn0DbHz;
  final double? agcDb;
  final double? elevationDeg;
  final double? azimuthDeg;
  final bool? usedInFix;
  final double? pseudorangeRateMps;
  final int? multipathIndicator;

  String get key => 'E$svid-${band.label}';
}

class GalileoSnapshot {
  GalileoSnapshot(this.timeNanos, this.observations);
  final int timeNanos;
  final List<GalileoObservation> observations;

  List<double> get _cn0 =>
      observations.map((o) => o.cn0DbHz).whereType<double>().toList();

  int get tracked => observations.length;
  int get usedInFix => observations.where((o) => o.usedInFix == true).length;
  double? get meanCn0 =>
      _cn0.isEmpty ? null : _cn0.reduce((a, b) => a + b) / _cn0.length;
  double? get maxCn0 => _cn0.isEmpty ? null : _cn0.reduce((a, b) => a > b ? a : b);
  double? get minCn0 => _cn0.isEmpty ? null : _cn0.reduce((a, b) => a < b ? a : b);

  Map<GalileoBand, int> get perBand {
    final m = <GalileoBand, int>{};
    for (final o in observations) {
      m[o.band] = (m[o.band] ?? 0) + 1;
    }
    return m;
  }
}

/// Anything that can produce Galileo observations.
/// Today: [AndroidGnssSource]. Later: a USB serial source parsing NMEA/UBX.
abstract class GnssSource {
  Stream<GalileoSnapshot> get snapshots;
  Future<void> start();
  Future<void> stop();
}
