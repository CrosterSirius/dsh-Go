import 'dart:typed_data';

import 'package:dsh_app/voiceprint/voiceprint.dart';
import 'package:flutter_test/flutter_test.dart';

void main() {
  test('sensitivity uses the documented thresholds', () {
    expect(VoiceprintSensitivity.loose.threshold, 0.50);
    expect(VoiceprintSensitivity.normal.threshold, 0.65);
    expect(VoiceprintSensitivity.strict.threshold, 0.75);
  });

  test('cosine is scale free and handles empty/mismatched input', () {
    expect(cosineSimilarity([1, 0], [2, 0]), closeTo(1, 1e-9));
    expect(cosineSimilarity([1, 0], [0, 1]), closeTo(0, 1e-9));
    expect(cosineSimilarity([], [1]), 0);
    expect(cosineSimilarity([1], [1, 2]), 0);
  });

  test('two enrolments use the best score and the selected threshold', () {
    final profile = VoiceprintProfile(
      samples: const [
        VoiceprintSample(kind: 'speaker', embedding: [1, 0, 0], updatedAt: 1),
        VoiceprintSample(kind: 'headset', embedding: [0, 1, 0], updatedAt: 1),
      ],
      updatedAt: 2,
    );
    final match = matchVoiceprint(profile, Float32List.fromList([0.2, 0.9, 0.1]));
    expect(match.owner, isTrue);
    expect(match.score, greaterThan(match.threshold));
    expect(match.best, greaterThanOrEqualTo(match.average));
    final other = matchVoiceprint(profile, Float32List.fromList([0, 0, 1]));
    expect(other.owner, isFalse);
  });

  test('three clips combine max and average with 0.65/0.35 weights', () {
    final profile = VoiceprintProfile(
      samples: const [
        VoiceprintSample(kind: 'speaker', embedding: [1, 0], updatedAt: 1),
        VoiceprintSample(kind: 'headset', embedding: [0.8, 0.6], updatedAt: 1),
        VoiceprintSample(kind: 'bluetooth', embedding: [0, 1], updatedAt: 1),
      ],
      updatedAt: 2,
    );
    final match = matchVoiceprint(profile, Float32List.fromList([1, 0]));
    expect(match.best, closeTo(1, 1e-9));
    expect(match.average, closeTo((1 + 0.8 + 0) / 3, 1e-6));
    expect(match.score, closeTo(0.65 * 1 + 0.35 * (1.8 / 3), 1e-6));
    expect(match.owner, isTrue);
  });

  test('different embedding dimensions are skipped, not scored as zero', () {
    final profile = VoiceprintProfile(
      samples: const [
        VoiceprintSample(kind: 'speaker', embedding: [1, 0], updatedAt: 1),
        VoiceprintSample(kind: 'headset', embedding: [1, 0, 0], updatedAt: 1),
      ],
      updatedAt: 2,
    );
    final match = matchVoiceprint(profile, Float32List.fromList([1, 0]));
    expect(match.best, closeTo(1, 1e-9));
    expect(match.average, closeTo(1, 1e-9));
  });

  test('profile JSON carries vectors and settings, never audio', () {
    final profile = VoiceprintProfile(
      enabled: false,
      sensitivity: VoiceprintSensitivity.strict,
      samples: const [
        VoiceprintSample(kind: 'speaker', embedding: [0.1, 0.2], updatedAt: 3),
      ],
      model: 'model.onnx',
      updatedAt: 4,
    );
    final json = profile.encode();
    expect(json, contains('"speaker"'));
    expect(json, isNot(contains('audio')));
    expect(json, isNot(contains('wav')));
    final again = VoiceprintProfile.fromJson(json);
    expect(again.enabled, isFalse);
    expect(again.sensitivity, VoiceprintSensitivity.strict);
    expect(again.samples.single.embedding, [0.1, 0.2]);
    expect(again.model, 'model.onnx');
  });

  test('invalid samples are dropped instead of guessing', () {
    final profile = VoiceprintProfile.fromJson({
      'enabled': true,
      'sensitivity': 'unknown',
      'samples': [
        {
          'kind': 'other',
          'embedding': [1],
          'updatedAt': 1,
        },
        {'kind': 'speaker', 'embedding': 'not-a-list', 'updatedAt': 1},
        {
          'kind': 'speaker',
          'embedding': [1, double.nan],
          'updatedAt': 1,
        },
      ],
      'updatedAt': 9,
    });
    expect(profile.samples, isEmpty);
    expect(profile.sensitivity, VoiceprintSensitivity.normal);
  });
}
