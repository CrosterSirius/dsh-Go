import 'dart:typed_data';

import 'package:dsh_app/voice/wav_pcm.dart';
import 'package:flutter_test/flutter_test.dart';

Uint8List wav({int rate = 16000, int channels = 1, int bits = 16, List<int> pcm = const [0, 1, 2, 3]}) {
  final bytes = BytesBuilder();
  void text(String value) => bytes.add(value.codeUnits);
  void u32(int value) => bytes.add([value & 255, (value >> 8) & 255, (value >> 16) & 255, (value >> 24) & 255]);
  void u16(int value) => bytes.add([value & 255, (value >> 8) & 255]);
  text('RIFF');
  u32(36 + pcm.length);
  text('WAVEfmt ');
  u32(16);
  u16(1);
  u16(channels);
  u32(rate);
  u32(rate * channels * bits ~/ 8);
  u16(channels * bits ~/ 8);
  u16(bits);
  text('data');
  u32(pcm.length);
  bytes.add(pcm);
  return bytes.takeBytes();
}

void main() {
  test('reads the data chunk of the canonical recorder wav', () {
    expect(wavPcm(wav()), [0, 1, 2, 3]);
    expect(wavPcm16kMono(wav()), [0, 1, 2, 3]);
  });

  test('the voiceprint gate rejects other formats', () {
    expect(wavPcm16kMono(wav(rate: 48000)), isNull);
    expect(wavPcm16kMono(wav(channels: 2)), isNull);
    expect(wavPcm16kMono(wav(bits: 8)), isNull);
    expect(wavPcm(Uint8List(10)), isNull);
  });
}
