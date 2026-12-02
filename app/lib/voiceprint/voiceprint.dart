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

  /// `speaker` (no headphones) or `headset` (headphones).
  final String kind;
  final List<double> embedding;
  final int updatedAt;

  Map<String, Object?> toJson() => {'kind': kind, 'embedding': embedding, 'updatedAt': updatedAt};

  static VoiceprintSample? tryParse(Object? value) {
    if (value is! Map) return null;
    final kind = value['kind'];
    final updatedAt = value['updatedAt'];
    final raw = value['embedding'];
    if (kind is! String || (kind != 'speaker' && kind != 'headset') || updatedAt is! int || raw is! List) {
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
    this.updatedAt = 0,
  });

  static const int version = 1;

  final bool enabled;
  final VoiceprintSensitivity sensitivity;
  final List<VoiceprintSample> samples;
  final int updatedAt;

  bool get enrolled => samples.isNotEmpty;

  VoiceprintProfile copyWith({
    bool? enabled,
    VoiceprintSensitivity? sensitivity,
    List<VoiceprintSample>? samples,
    int? updatedAt,
  }) => VoiceprintProfile(
    enabled: enabled ?? this.enabled,
    sensitivity: sensitivity ?? this.sensitivity,
    samples: samples ?? this.samples,
    updatedAt: updatedAt ?? this.updatedAt,
  );

  Map<String, Object?> toJson() => {
    'version': version,
    'enabled': enabled,
    'sensitivity': sensitivity.name,
    'samples': [for (final sample in samples) sample.toJson()],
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
      updatedAt: value['updatedAt'] is int ? value['updatedAt'] as int : 0,
    );
  }
}

class VoiceprintVerdict {
  const VoiceprintVerdict({required this.owner, this.score, this.threshold});

  final bool owner;
  final double? score;
  final double? threshold;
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

/// Max similarity over the enrolled clips. No samples means the gate is not
/// armed; the caller must decide whether that means pass or unavailable.
VoiceprintVerdict matchVoiceprint(VoiceprintProfile profile, Float32List embedding) {
  final threshold = profile.sensitivity.threshold;
  var best = 0.0;
  for (final sample in profile.samples) {
    final score = cosineSimilarity(sample.embedding, embedding);
    if (score > best) best = score;
  }
  return VoiceprintVerdict(owner: best >= threshold, score: best, threshold: threshold);
}
