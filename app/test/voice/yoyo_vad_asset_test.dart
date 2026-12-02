import 'dart:io';

import 'package:crypto/crypto.dart';
import 'package:dsh_app/voice/yoyo_vad.dart';
import 'package:flutter_test/flutter_test.dart';

void main() {
  test('the bundled Silero VAD matches its size and SHA-256 pin', () async {
    final file = File('android/app/src/main/assets/speech/silero_vad.onnx');
    expect(await file.length(), yoyoVadBytes);
    expect(sha256.convert(await file.readAsBytes()).toString(), yoyoVadSha256);
  });
}
