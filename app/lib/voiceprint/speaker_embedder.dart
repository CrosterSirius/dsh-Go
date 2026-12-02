// One embedding per instruction, computed in a short-lived isolate so loading
// the ~27 MB speaker model does not block the YOYO panel or the composer.
// Input is canonical 16 kHz mono PCM16 (the WAV data chunk).

import 'dart:isolate';
import 'dart:typed_data';

import 'package:sherpa_onnx/sherpa_onnx.dart' as sherpa;

import '../voice/wav_pcm.dart';
import 'speaker_model.dart';

class SpeakerEmbedder {
  SpeakerEmbedder({SpeakerModelStore? model}) : _model = model ?? SpeakerModelStore();

  final SpeakerModelStore _model;

  Future<Float32List?> embedWav(Uint8List wav) async {
    final pcm = wavPcm16kMono(wav);
    if (pcm == null || pcm.isEmpty) return null;
    final path = await _model.ensure();
    return embedPcm(pcm, model: path);
  }

  /// The model path must already exist. Kept separate for tests and for
  /// callers that just resolved [SpeakerModelStore.ensure].
  static Future<Float32List?> embedPcm(Uint8List pcm16le, {required String model}) async {
    if (pcm16le.isEmpty || pcm16le.length.isOdd) return null;
    final samples = Float32List(pcm16le.length ~/ 2);
    final data = ByteData.sublistView(pcm16le);
    for (var i = 0; i < samples.length; i++) {
      samples[i] = data.getInt16(i * 2, Endian.little) / 32768.0;
    }
    final embedding = await Isolate.run(() => _compute(model, samples), debugName: 'dsh-speaker-embedding');
    return embedding == null || embedding.isEmpty ? null : embedding;
  }

  static Float32List? _compute(String modelPath, Float32List samples) {
    sherpa.initBindings();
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
