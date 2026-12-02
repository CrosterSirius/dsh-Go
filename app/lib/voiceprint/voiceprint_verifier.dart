// Runs before ASR: does this recording match one of the enrolled voices?
// Fails closed when the model is missing after enrolment, so another person
// cannot bypass the gate by deleting the model.

import 'dart:typed_data';

import '../voice/wav_pcm.dart';
import 'voiceprint.dart';
import 'voiceprint_store.dart';
import 'speaker_embedder.dart';
import 'speaker_model.dart';

enum VoiceprintDecision { notEnrolled, owner, other, unavailable, tooShort }

class VoiceprintVerification {
  const VoiceprintVerification(this.decision, {this.score, this.threshold});

  final VoiceprintDecision decision;
  final double? score;
  final double? threshold;
}

class VoiceprintVerifier {
  VoiceprintVerifier({VoiceprintStore? store, SpeakerModelStore? model, SpeakerEmbedder? embedder})
    : _store = store ?? VoiceprintStore(),
      _model = model ?? SpeakerModelStore(),
      _embedder = embedder ?? SpeakerEmbedder();

  final VoiceprintStore _store;
  final SpeakerModelStore _model;
  final SpeakerEmbedder _embedder;

  Future<VoiceprintVerification> verifyWav(Uint8List wav) async {
    final profile = await _store.load();
    if (!profile.enabled || !profile.enrolled) return const VoiceprintVerification(VoiceprintDecision.notEnrolled);
    final pcm = wavPcm16kMono(wav);
    if (pcm == null) return const VoiceprintVerification(VoiceprintDecision.unavailable);
    // A very short command has too little speaker evidence; ask for a repeat
    // rather than silently passing it through.
    if (pcm.length / (16000 * 2) < 1.2) {
      return const VoiceprintVerification(VoiceprintDecision.tooShort);
    }
    final spec = profile.model.isEmpty ? SpeakerModelStore.fallback : SpeakerModelStore.specFor(profile.model);
    if (spec == null || await _model.installedFor(spec) == null) {
      return const VoiceprintVerification(VoiceprintDecision.unavailable);
    }
    final embedding = await _embedder.embedWav(wav, modelName: profile.model);
    if (embedding == null) return const VoiceprintVerification(VoiceprintDecision.unavailable);
    final match = matchVoiceprint(profile, embedding);
    return VoiceprintVerification(
      match.owner ? VoiceprintDecision.owner : VoiceprintDecision.other,
      score: match.score,
      threshold: match.threshold,
    );
  }
}
