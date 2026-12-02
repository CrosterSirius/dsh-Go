// Runs before ASR: does this recording match one of the two enrolled voices?
// Fails closed when the model is missing after enrolment, so another person
// cannot bypass the gate by deleting the model.

import 'dart:typed_data';

import 'voiceprint.dart';
import 'voiceprint_store.dart';
import 'speaker_embedder.dart';
import 'speaker_model.dart';

enum VoiceprintDecision { notEnrolled, owner, other, unavailable }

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
    if (await _model.installed() == null) return const VoiceprintVerification(VoiceprintDecision.unavailable);
    final embedding = await _embedder.embedWav(wav);
    if (embedding == null) return const VoiceprintVerification(VoiceprintDecision.unavailable);
    final match = matchVoiceprint(profile, embedding);
    return VoiceprintVerification(
      match.owner ? VoiceprintDecision.owner : VoiceprintDecision.other,
      score: match.score,
      threshold: match.threshold,
    );
  }
}
