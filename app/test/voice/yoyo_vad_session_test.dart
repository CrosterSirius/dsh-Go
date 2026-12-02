import 'dart:async';
import 'dart:typed_data';

import 'package:dsh_app/voice/streaming_pcm.dart';
import 'package:dsh_app/voice/yoyo_vad.dart';
import 'package:flutter_test/flutter_test.dart';

class _FakeModel extends YoyoVadModel {
  @override
  Future<String> ensure() async => 'fake.onnx';
}

class _FakeDetector implements YoyoVadDetector {
  bool _detected = false;
  bool _segment = false;

  @override
  bool feed(Float32List samples) {
    _detected = true;
    _segment = true;
    return true;
  }

  @override
  bool get isDetected => _detected;
  @override
  bool get hasSegment => _segment;
  @override
  void close() {}
}

class _FakeCapture extends StreamingPcmCapture {
  final controller = StreamController<Uint8List>.broadcast();
  bool stopped = false;

  @override
  Stream<Uint8List> get frames => controller.stream;
  @override
  Future<void> start(StreamingPcmSource source) async {}
  @override
  Future<void> stop() async {
    stopped = true;
  }
}

void main() {
  test('the VAD session feeds 512-sample windows and ends once', () async {
    final done = Completer<YoyoVadEnd>();
    final capture = _FakeCapture();
    final detector = _FakeDetector();
    final session = YoyoVadSession(
      session: 1,
      model: _FakeModel(),
      onEnd: (end) async {
        if (!done.isCompleted) done.complete(end);
      },
      createDetector: (_) => detector,
      createCapture: () => capture,
    );
    await session.start();
    final frame = Uint8List(640); // 320 PCM16 samples = 20 ms
    capture.controller.add(frame);
    capture.controller.add(frame);
    await Future<void>.delayed(const Duration(milliseconds: 20));
    expect(await done.future.timeout(const Duration(seconds: 1)), YoyoVadEnd.speechEnd);
    expect(capture.stopped, isTrue);
    await capture.controller.close();
  });
}
