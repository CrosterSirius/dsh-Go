// S4 speaker gate: two enrolment embeddings, a threshold chosen by the person,
// and cosine similarity. Only the vectors are stored; audio never leaves the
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

  /// `speaker` (no headphones), `headset` (wired headphones) or `bluetooth`.
  final String kind;
  final List<double> embedding;
  final int updatedAt;

  Map<String, Object?> toJson() => {'kind': kind, 'embedding': embedding, 'updatedAt': updatedAt};

  static VoiceprintSample? tryParse(Object? value) {
    if (value is! Map) return null;
    final kind = value['kind'];
    final updatedAt = value['updatedAt'];
    final raw = value['embedding'];
    if (kind is! String ||
        (kind != 'speaker' && kind != 'headset' && kind != 'bluetooth') ||
        updatedAt is! int ||
        raw is! List) {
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

  static const int version = 1;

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
      for (final item in raw.take(4)) {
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

  /// 0.65 × best + 0.35 × average over the comparable enrolments.
  final double score;
  final double threshold;
  final double best;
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

/// Combines the best and the average similarity over all comparable enrolled
/// clips: 0.65 × best + 0.35 × average. Mismatched dimensions (an older model
/// or a corrupt sample) are skipped rather than counted as zero; with no
/// comparable sample the score is 0. No samples means the gate is not armed.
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
  final weighted = 0.65 * best + 0.35 * average;
  return VoiceprintVerdict(
    owner: weighted >= threshold,
    score: weighted,
    threshold: threshold,
    best: best,
    average: average,
  );
}
