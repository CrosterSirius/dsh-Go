// S4 VAD: the YOYO panel's microphone is recorded natively; the same PCM tap
// used by dictation hands 20 ms / 16 kHz frames to Dart, where Silero decides
// that speech has ended. The bundled Silero model is copied out of the APK
// once (no network, no Kotlin energy threshold).
//
// The native recorder only owns the 15 s hard cap; speech end is this file's
// decision. A local file model path is passed to sherpa-onnx, which is safe on
// the UI isolate for these small frames.

import 'dart:async';
import 'dart:typed_data';
import 'dart:io';

import 'package:crypto/crypto.dart';
import 'package:flutter/services.dart';
import 'package:path_provider/path_provider.dart';
import 'package:sherpa_onnx/sherpa_onnx.dart' as sherpa;

import 'streaming_pcm.dart';

/// The Silero VAD shipped in `app/android/app/src/main/assets/speech`.
/// Size and SHA-256 are pinned so a different APK does not silently change
/// what decides speech end.
const int yoyoVadBytes = 2327524;
const String yoyoVadSha256 = '1a153a22f4509e292a94e67d6f9b85e8deb25b4988682b7e174c65279d8788e3';
const String yoyoVadAssetName = 'silero_vad.onnx';

class YoyoVadModel {
  YoyoVadModel({
    Future<Directory> Function()? support,
    Future<Uint8List> Function()? loadAsset,
    MethodChannel channel = const MethodChannel('dsh/voice'),
  }) : _support = support ?? getApplicationSupportDirectory,
       _loadAsset =
           loadAsset ??
           (() => channel.invokeMethod<Uint8List>('speechAsset', {'name': yoyoVadAssetName}).then((v) {
             if (v == null) throw StateError('Silero VAD asset is empty');
             return v;
           }));

  final Future<Directory> Function() _support;
  final Future<Uint8List> Function() _loadAsset;

  Future<Directory> _dir() async => Directory('${(await _support()).path}/speech/yoyo');

  Future<File> file() async => File('${(await _dir()).path}/$yoyoVadAssetName');

  /// The verified model file; copies the bundled asset on first use.
  Future<String> ensure() async {
    final target = await file();
    if (await target.exists() && await target.length() == yoyoVadBytes) return target.path;
    final assets = await _loadAsset();
    if (assets.length != yoyoVadBytes || sha256.convert(assets).toString() != yoyoVadSha256) {
      throw StateError('Bundled Silero VAD does not match its pin');
    }
    await target.parent.create(recursive: true);
    final temp = File('${target.path}.part');
    await temp.writeAsBytes(assets, flush: true);
    await temp.rename(target.path);
    return target.path;
  }
}

/// Thin wrapper so tests can inject a fake detector if needed.
abstract interface class YoyoVadDetector {
  /// Feeds one frame; true when speech has ended and a segment is queued.
  bool feed(Float32List samples);
  bool get isDetected;
  bool get hasSegment;
  void close();
}

class SileroYoyoVadDetector implements YoyoVadDetector {
  SileroYoyoVadDetector(String model) {
    sherpa.initBindings();
    _vad = sherpa.VoiceActivityDetector(
      config: sherpa.VadModelConfig(
        sileroVad: sherpa.SileroVadModelConfig(
          model: model,
          threshold: 0.5,
          minSilenceDuration: 0.45,
          minSpeechDuration: 0.25,
          windowSize: 512,
          maxSpeechDuration: 15.0,
        ),
        sampleRate: 16000,
        numThreads: 1,
        debug: false,
      ),
      bufferSizeInSeconds: 15,
    );
  }

  late sherpa.VoiceActivityDetector _vad;

  @override
  bool feed(Float32List samples) {
    _vad.acceptWaveform(samples);
    return _vad.isDetected() || !_vad.isEmpty();
  }

  @override
  bool get isDetected => _vad.isDetected();

  @override
  bool get hasSegment => !_vad.isEmpty();

  @override
  void close() {
    _vad.free();
  }
}

enum YoyoVadEnd { speechEnd, noSpeech, cancelled, error }

typedef YoyoVadEndHandler = FutureOr<void> Function(YoyoVadEnd end);

/// One YOYO turn's VAD: starts the `yoyo` PCM tap, feeds Silero, and reports
/// exactly one end reason. It never opens the microphone itself.
class YoyoVadSession {
  YoyoVadSession({
    required this.session,
    required this.model,
    required this.onEnd,
    YoyoVadDetector Function(String model)? createDetector,
    StreamingPcmCapture Function()? createCapture,
    this.noSpeechAfter = const Duration(milliseconds: 3500),
    this.source = StreamingPcmSource.yoyo,
  }) : _createDetector = createDetector ?? SileroYoyoVadDetector.new,
       _createCapture = createCapture ?? StreamingPcmCapture.new;

  final int session;
  final YoyoVadModel model;
  final YoyoVadEndHandler onEnd;
  final Duration noSpeechAfter;
  final StreamingPcmSource source;
  final YoyoVadDetector Function(String model) _createDetector;
  final StreamingPcmCapture Function() _createCapture;

  StreamingPcmCapture? _capture;
  YoyoVadDetector? _detector;
  StreamSubscription<Uint8List>? _frames;
  Timer? _noSpeech;
  bool _speechSeen = false;
  bool _done = false;
  final List<double> _pending = [];

  Future<void> start() async {
    try {
      final path = await model.ensure();
      if (_done) return;
      _detector = _createDetector(path);
      final capture = _capture = _createCapture();
      _frames = capture.frames.listen(_onFrame, onError: (Object _, StackTrace _) => _finish(YoyoVadEnd.error));
      if (_done) {
        await capture.dispose();
        return;
      }
      await capture.start(source);
      if (_done) return;
      _noSpeech = Timer(noSpeechAfter, () => _finish(YoyoVadEnd.noSpeech));
    } on Object {
      _finish(YoyoVadEnd.error);
    }
  }

  void _onFrame(Uint8List bytes) {
    if (_done || bytes.length.isOdd) return;
    try {
      _pending.addAll(pcm16ToFloat(bytes));
      while (_pending.length >= 512) {
        final chunk = Float32List.fromList(_pending.sublist(0, 512));
        _pending.removeRange(0, 512);
        final ended = _detector!.feed(chunk);
        if (_detector!.isDetected || _detector!.hasSegment || ended) {
          // The no-speech timer only covers the silence before the first word.
          // Once VAD sees speech, a long sentence must not be cut at 3.5 s just
          // because the person has not paused yet.
          if (!_speechSeen) _noSpeech?.cancel();
          _speechSeen = true;
        }
        if (ended && _detector!.hasSegment) {
          _noSpeech?.cancel();
          _finish(_speechSeen ? YoyoVadEnd.speechEnd : YoyoVadEnd.noSpeech);
          return;
        }
      }
    } on Object {
      _finish(YoyoVadEnd.error);
    }
  }

  /// Cancels without asking the native recorder to deliver a clip.
  Future<void> cancel() => _finish(YoyoVadEnd.cancelled);

  Future<void> _finish(YoyoVadEnd end) async {
    if (_done) return;
    _done = true;
    _noSpeech?.cancel();
    final frames = _frames;
    _frames = null;
    await frames?.cancel();
    try {
      await _capture?.dispose();
    } catch (_) {
      // The recorder may already be gone; the native side owns the WAV.
    }
    _detector?.close();
    _detector = null;
    _capture = null;
    _pending.clear();
    await onEnd(end);
  }

  static Float32List pcm16ToFloat(Uint8List bytes) {
    if (bytes.length.isOdd) throw const FormatException('PCM16 must contain whole samples');
    final samples = Float32List(bytes.length ~/ 2);
    final data = ByteData.sublistView(bytes);
    for (var i = 0; i < samples.length; i++) {
      samples[i] = data.getInt16(i * 2, Endian.little) / 32768.0;
    }
    return samples;
  }
}
