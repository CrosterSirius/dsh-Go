// Enrolment quality gate: long enough, and enough speech over the noise floor.
// This runs on the raw WAV before denoising and before any embedding.

import 'dart:math' as math;
import 'dart:typed_data';

import '../voice/wav_pcm.dart';

enum VoiceprintQualityIssue { ok, badFormat, tooShort, silent, lowSnr }

class VoiceprintQuality {
  const VoiceprintQuality(this.issue, {this.seconds = 0, this.snrDb = 0});

  final VoiceprintQualityIssue issue;
  final double seconds;
  final double snrDb;

  bool get ok => issue == VoiceprintQualityIssue.ok;
}

/// [minSeconds] is the hard floor (the task says 6 s); the UI asks for
/// 12–15 s. Frames are 20 ms; noise/speech are the 10th/90th percentile power.
VoiceprintQuality checkVoiceprintQuality(
  Uint8List wav, {
  double minSeconds = 6,
  double minSnrDb = 8,
  int frameSamples = 320,
}) {
  final pcm = wavPcm16kMono(wav);
  if (pcm == null || pcm.length < 2) return const VoiceprintQuality(VoiceprintQualityIssue.badFormat);
  final seconds = pcm.length / (16000 * 2);
  if (seconds < minSeconds) return VoiceprintQuality(VoiceprintQualityIssue.tooShort, seconds: seconds);
  final frames = <double>[];
  final data = ByteData.sublistView(pcm);
  for (var at = 0; at + frameSamples * 2 <= pcm.length; at += frameSamples * 2) {
    var sum = 0.0;
    for (var i = 0; i < frameSamples; i++) {
      final sample = data.getInt16(at + i * 2, Endian.little) / 32768.0;
      sum += sample * sample;
    }
    frames.add(sum / frameSamples);
  }
  if (frames.isEmpty) return VoiceprintQuality(VoiceprintQualityIssue.badFormat, seconds: seconds);
  frames.sort();
  final noise = frames[(frames.length * 0.10).floor().clamp(0, frames.length - 1)];
  final speech = frames[(frames.length * 0.90).floor().clamp(0, frames.length - 1)];
  final speechRms = math.sqrt(speech);
  if (speechRms < 0.001) {
    return VoiceprintQuality(VoiceprintQualityIssue.silent, seconds: seconds);
  }
  final snr = 10 * (math.log(math.max(speech - noise, 1e-12) / math.max(noise, 1e-12)) / math.ln10);
  if (snr < minSnrDb) {
    return VoiceprintQuality(VoiceprintQualityIssue.lowSnr, seconds: seconds, snrDb: snr);
  }
  return VoiceprintQuality(VoiceprintQualityIssue.ok, seconds: seconds, snrDb: snr);
}
