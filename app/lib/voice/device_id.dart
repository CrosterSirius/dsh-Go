// One random device id names this phone's rows in the SFTP backups (voice
// recipes and voiceprints). Kept under the key S3 already used, so an existing
// install keeps its id.

import 'dart:math';

import 'package:shared_preferences/shared_preferences.dart';

const voiceDeviceIdKey = 'voiceRecipes.deviceId';

Future<String> voiceDeviceId() async {
  final prefs = await SharedPreferences.getInstance();
  final existing = prefs.getString(voiceDeviceIdKey);
  if (existing != null && existing.length >= 32) return existing;
  final id = uuidV4();
  await prefs.setString(voiceDeviceIdKey, id);
  return id;
}

String uuidV4() {
  final random = Random.secure();
  final bytes = List<int>.generate(16, (_) => random.nextInt(256));
  bytes[6] = (bytes[6] & 0x0f) | 0x40;
  bytes[8] = (bytes[8] & 0x3f) | 0x80;
  final hex = [for (final byte in bytes) byte.toRadixString(16).padLeft(2, '0')].join();
  return '${hex.substring(0, 8)}-${hex.substring(8, 12)}-${hex.substring(12, 16)}-'
      '${hex.substring(16, 20)}-${hex.substring(20)}';
}
