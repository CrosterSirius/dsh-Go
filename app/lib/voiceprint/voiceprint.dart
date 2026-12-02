// S4/S5 speaker gate: up to four enrolment embeddings (no headphones, one
// headphones clip covering wired and Bluetooth, 1–2 m away, and with a mask),
// a threshold chosen by the person, and cosine similarity. The best matching
// clip decides, so a command in one of the enrolled conditions is not diluted
// by the other three. Only the vectors are stored; audio never leaves the
// recording buffer. This file has no Flutter/plugin dependency so the gate can
// be tested on its own.

import 'dart:convert';
import 'dart:math' as math;
import 'dart:typed_data';

enum VoiceprintSensitivity {
  loose(0.50),
  normal(0.65),
  strict(0.75);

  const VoiceprintSensitivity(this.threshold);

  final double threshold;

  static VoiceprintSensitivity parse(Object? value) =>
      values.firstWhere((s) => s.name == value, orElse: () => VoiceprintSensitivity.normal);
}

class VoiceprintSample {
  const VoiceprintSample({required this.kind, required this.embedding, required this.updatedAt});

  /// New clips: `speaker` (no headphones), `headset` (wired or Bluetooth),
  /// `distance` (1–2 m) and `mask`. Older profiles may still say `bluetooth`;
  /// [tryParse] folds it into `headset`.
  final String kind;
  final List<double> embedding;
  final int updatedAt;

  static const Set<String> kinds = {'speaker', 'headset', 'distance', 'mask'};

  /// Display and enrolment order; [kinds] is the same set.
  static const List<String> order = ['speaker', 'headset', 'distance', 'mask'];

  Map<String, Object?> toJson() => {'kind': kind, 'embedding': embedding, 'updatedAt': updatedAt};

  static VoiceprintSample? tryParse(Object? value) {
    if (value is! Map) return null;
    var kind = value['kind'];
    // S5 stored wired and Bluetooth as separate clips. They are one enrolment
    // condition now; their vectors stay useful under the merged kind.
    if (kind == 'bluetooth') kind = 'headset';
    final updatedAt = value['updatedAt'];
    final raw = value['embedding'];
    if (kind is! String || !kinds.contains(kind) || updatedAt is! int || raw is! List) {
      return null;
    }
    if (raw.isEmpty || raw.length > 4096) return null;
    final embedding = <double>[];
    for (final item in raw) {
      if (item is! num) return null;
      final value = item.toDouble();
      if (!value.isFinite) return null;
      embedding.add(value);
    }
    return VoiceprintSample(kind: kind, embedding: List.unmodifiable(embedding), updatedAt: updatedAt);
  }
}

class VoiceprintProfile {
  const VoiceprintProfile({
    this.enabled = true,
    this.sensitivity = VoiceprintSensitivity.normal,
    this.samples = const [],
    this.model = '',
    this.updatedAt = 0,
  });

  static const int version = 2;

  final bool enabled;
  final VoiceprintSensitivity sensitivity;
  final List<VoiceprintSample> samples;

  /// File name of the model that produced [samples]. Empty means an S4/CAM++
  /// profile from before model upgrades; verification then uses the fallback
  /// so old vectors keep working.
  final String model;
  final int updatedAt;

  bool get enrolled => samples.isNotEmpty;

  VoiceprintProfile copyWith({
    bool? enabled,
    VoiceprintSensitivity? sensitivity,
    List<VoiceprintSample>? samples,
    String? model,
    int? updatedAt,
  }) => VoiceprintProfile(
    enabled: enabled ?? this.enabled,
    sensitivity: sensitivity ?? this.sensitivity,
    samples: samples ?? this.samples,
    model: model ?? this.model,
    updatedAt: updatedAt ?? this.updatedAt,
  );

  Map<String, Object?> toJson() => {
    'version': version,
    'enabled': enabled,
    'sensitivity': sensitivity.name,
    'samples': [for (final sample in samples) sample.toJson()],
    'model': model,
    'updatedAt': updatedAt,
  };

  String encode() => jsonEncode(toJson());

  static VoiceprintProfile fromJson(Object? value) {
    if (value is String) {
      try {
        value = jsonDecode(value);
      } on FormatException {
        return const VoiceprintProfile();
      }
    }
    if (value is! Map) return const VoiceprintProfile();
    final samples = <VoiceprintSample>[];
    final raw = value['samples'];
    if (raw is List) {
      // Four conditions today; older profiles may add a second headset vector
      // (wired + Bluetooth) that is still useful for the best-match rule.
      for (final item in raw.take(8)) {
        final sample = VoiceprintSample.tryParse(item);
        if (sample != null) samples.add(sample);
      }
    }
    return VoiceprintProfile(
      enabled: value['enabled'] != false,
      sensitivity: VoiceprintSensitivity.parse(value['sensitivity']),
      samples: List.unmodifiable(samples),
      model: value['model'] is String ? value['model'] as String : '',
      updatedAt: value['updatedAt'] is int ? value['updatedAt'] as int : 0,
    );
  }
}

class VoiceprintVerdict {
  const VoiceprintVerdict({
    required this.owner,
    required this.score,
    required this.threshold,
    required this.best,
    required this.average,
  });

  final bool owner;

  /// The best cosine similarity over the comparable enrolments. It is the
  /// score the threshold is applied to.
  final double score;
  final double threshold;
  final double best;

  /// Kept for diagnostics: the best-match rule ignores the average, but the
  /// spread over the enrolled conditions is useful when tuning thresholds.
  final double average;
}

double cosineSimilarity(List<double> a, List<double> b) {
  if (a.isEmpty || b.isEmpty || a.length != b.length) return 0;
  var dot = 0.0;
  var na = 0.0;
  var nb = 0.0;
  for (var i = 0; i < a.length; i++) {
    dot += a[i] * b[i];
    na += a[i] * a[i];
    nb += b[i] * b[i];
  }
  if (na <= 0 || nb <= 0) return 0;
  return dot / (math.sqrt(na) * math.sqrt(nb));
}

/// Applies the threshold to the best similarity over all comparable enrolled
/// clips. One enrolled condition matching well is enough: a masked or distant
/// command should not be diluted by the three clips recorded in other
/// conditions. Mismatched dimensions (an older model or a corrupt sample) are
/// skipped rather than counted as zero; with no comparable sample the score is
/// 0. No samples means the gate is not armed.
VoiceprintVerdict matchVoiceprint(VoiceprintProfile profile, Float32List embedding) {
  final threshold = profile.sensitivity.threshold;
  final scores = <double>[];
  for (final sample in profile.samples) {
    if (sample.embedding.length != embedding.length) continue;
    scores.add(cosineSimilarity(sample.embedding, embedding));
  }
  if (scores.isEmpty) {
    return VoiceprintVerdict(owner: false, score: 0, threshold: threshold, best: 0, average: 0);
  }
  var best = scores.first;
  var sum = 0.0;
  for (final score in scores) {
    if (score > best) best = score;
    sum += score;
  }
  final average = sum / scores.length;
  return VoiceprintVerdict(
    owner: best >= threshold,
    score: best,
    threshold: threshold,
    best: best,
    average: average,
  );
}
