// The speaker profile in SharedPreferences: up to four embeddings, the switch
// and the sensitivity. No audio and no names.

import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:shared_preferences/shared_preferences.dart';

import '../voice/device_id.dart';
import 'voiceprint.dart';

class VoiceprintStore {
  VoiceprintStore({Future<SharedPreferences> Function()? prefs}) : _prefs = prefs ?? SharedPreferences.getInstance;

  static const profileKey = 'voiceprint.profile.v1';

  final Future<SharedPreferences> Function() _prefs;
  VoiceprintProfile? _cached;

  VoiceprintProfile? get cached => _cached;

  Future<VoiceprintProfile> load() async {
    final cached = _cached;
    if (cached != null) return cached;
    final prefs = await _prefs();
    final profile = VoiceprintProfile.fromJson(prefs.getString(profileKey));
    _cached = profile;
    return profile;
  }

  Future<void> save(VoiceprintProfile profile) async {
    final prefs = await _prefs();
    await prefs.setString(profileKey, profile.encode());
    _cached = profile;
  }

  Future<String> deviceId() => voiceDeviceId();
}

final voiceprintStoreProvider = Provider<VoiceprintStore>((ref) => VoiceprintStore());
