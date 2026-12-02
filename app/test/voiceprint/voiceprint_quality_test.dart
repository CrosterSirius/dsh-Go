import 'dart:math' as math;
import 'dart:typed_data';

import 'package:dsh_app/voiceprint/voiceprint_quality.dart';
import 'package:flutter_test/flutter_test.dart';

Uint8List wav(List<int> pcm) {
  final b = BytesBuilder();
  void t(String s) => b.add(s.codeUnits);
  void u32(int v) => b.add([v & 255, (v >> 8) & 255, (v >> 16) & 255, (v >> 24) & 255]);
  void u16(int v) => b.add([v & 255, (v >> 8) & 255]);
  t('RIFF');
  u32(36 + pcm.length);
  t('WAVEfmt ');
  u32(16);
  u16(1);
  u16(1);
  u32(16000);
  u32(32000);
  u16(2);
  u16(16);
  t('data');
  u32(pcm.length);
  b.add(pcm);
  return b.takeBytes();
}

List<int> samples(int seconds, {double noise = 50, double speech = 5000}) {
  final out = <int>[];
  for (var frame = 0; frame < seconds * 50; frame++) {
    final loud = frame % 5 < 2; // speech bursts with gaps
    final amp = loud ? speech : noise;
    for (var i = 0; i < 320; i++) {
      final value = (math.sin((frame * 320 + i) * 2 * math.pi * 220 / 16000) * amp).round();
      out.add(value & 0xffff);
    }
  }
  final bytes = <int>[];
  for (final v in out) {
    bytes.add(v & 255);
    bytes.add((v >> 8) & 255);
  }
  return bytes;
}

void main() {
  test('good clip passes', () {
    final q = checkVoiceprintQuality(wav(samples(12)));
    expect(q.ok, isTrue, reason: '${q.issue} snr=${q.snrDb}');
    expect(q.snrDb, greaterThan(8));
  });
  test('too short', () {
    expect(checkVoiceprintQuality(wav(samples(5))).issue, VoiceprintQualityIssue.tooShort);
  });
  test('silent', () {
    expect(checkVoiceprintQuality(wav(samples(12, noise: 0, speech: 0))).issue, VoiceprintQualityIssue.silent);
  });
  test('noisy speech fails SNR', () {
    final q = checkVoiceprintQuality(wav(samples(12, noise: 1000, speech: 1200)));
    expect(q.issue, VoiceprintQualityIssue.lowSnr, reason: '${q.snrDb}');
  });
  test('bad format', () {
    expect(checkVoiceprintQuality(Uint8List(10)).issue, VoiceprintQualityIssue.badFormat);
  });
}
