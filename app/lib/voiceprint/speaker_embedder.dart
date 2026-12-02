// One embedding per instruction, computed in a short-lived isolate so loading
// the speaker model does not block the YOYO panel or the composer. The same
// isolate first runs GTCRN denoising; a missing/failing denoiser falls back to
// the raw waveform. Input is canonical 16 kHz mono PCM16.

import 'dart:isolate';
import 'dart:typed_data';

import 'package:sherpa_onnx/sherpa_onnx.dart' as sherpa;

import '../voice/wav_pcm.dart';
import 'denoise_model.dart';
import 'speaker_model.dart';

class SpeakerEmbedder {
  SpeakerEmbedder({SpeakerModelStore? model, DenoiseModelStore? denoise})
    : _model = model ?? SpeakerModelStore(),
      _denoise = denoise ?? DenoiseModelStore();

  final SpeakerModelStore _model;
  final DenoiseModelStore _denoise;

  Future<Float32List?> embedWav(Uint8List wav, {String? modelName}) async {
    final pcm = wavPcm16kMono(wav);
    if (pcm == null || pcm.isEmpty) return null;
    final path = modelName == null ? await _model.ensure() : await _model.ensureFor(modelName);
    String? denoise;
    try {
      denoise = await _denoise.ensure();
    } catch (_) {
      // Denoising is an enhancement; a missing model must not block the gate.
    }
    return embedPcm(pcm, model: path, denoiseModel: denoise);
  }

  /// The model paths must already exist. Kept separate for tests and callers
  /// that resolved the stores themselves.
  static Future<Float32List?> embedPcm(Uint8List pcm16le, {required String model, String? denoiseModel}) async {
    if (pcm16le.isEmpty || pcm16le.length.isOdd) return null;
    final samples = Float32List(pcm16le.length ~/ 2);
    final data = ByteData.sublistView(pcm16le);
    for (var i = 0; i < samples.length; i++) {
      samples[i] = data.getInt16(i * 2, Endian.little) / 32768.0;
    }
    final embedding = await Isolate.run(
      () => _compute(model, denoiseModel, samples),
      debugName: 'dsh-speaker-embedding',
    );
    return embedding == null || embedding.isEmpty ? null : embedding;
  }

  static Float32List? _compute(String modelPath, String? denoisePath, Float32List input) {
    sherpa.initBindings();
    var samples = input;
    if (denoisePath != null) {
      sherpa.OfflineSpeechDenoiser? denoiser;
      try {
        denoiser = sherpa.OfflineSpeechDenoiser(
          sherpa.OfflineSpeechDenoiserConfig(
            model: sherpa.OfflineSpeechDenoiserModelConfig(
              gtcrn: sherpa.OfflineSpeechDenoiserGtcrnModelConfig(model: denoisePath),
              numThreads: 1,
              debug: false,
            ),
          ),
        );
        final clean = denoiser.run(samples: samples, sampleRate: 16000);
        if (clean.sampleRate == 16000 && clean.samples.isNotEmpty) samples = clean.samples;
      } catch (_) {
        // Keep the raw samples.
      } finally {
        denoiser?.free();
      }
    }
    sherpa.SpeakerEmbeddingExtractor? extractor;
    sherpa.OnlineStream? stream;
    try {
      extractor = sherpa.SpeakerEmbeddingExtractor(
        config: sherpa.SpeakerEmbeddingExtractorConfig(model: modelPath, numThreads: 1, debug: false),
      );
      stream = extractor.createStream();
      stream.acceptWaveform(samples: samples, sampleRate: 16000);
      stream.inputFinished();
      final embedding = extractor.compute(stream);
      return embedding.isEmpty ? null : embedding;
    } catch (_) {
      return null;
    } finally {
      stream?.free();
      extractor?.free();
    }
  }
}
