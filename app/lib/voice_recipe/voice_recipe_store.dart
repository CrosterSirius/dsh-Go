// 语音配方的本地存储：一份 JSON 放在 SharedPreferences，设备 ID 用来命名远端
// 备份文件。只存配方本身，不存识别音频或会话内容。

import 'dart:math';

import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:shared_preferences/shared_preferences.dart';

import 'voice_recipe.dart';

class VoiceRecipeStore {
  VoiceRecipeStore({Future<SharedPreferences> Function()? prefs}) : _prefs = prefs ?? SharedPreferences.getInstance;

  static const rulesKey = 'voiceRecipes.v1';
  static const deviceKey = 'voiceRecipes.deviceId';

  final Future<SharedPreferences> Function() _prefs;

  VoiceRecipeBook? _cached;

  VoiceRecipeBook? get cached => _cached;

  Future<VoiceRecipeBook> load() async {
    final cached = _cached;
    if (cached != null) return cached;
    final prefs = await _prefs();
    final raw = prefs.getString(rulesKey);
    final book = VoiceRecipeBook.fromJson(raw);
    _cached = book;
    return book;
  }

  Future<void> save(VoiceRecipeBook book) async {
    final prefs = await _prefs();
    await prefs.setString(rulesKey, book.encode());
    _cached = book;
  }

  Future<VoiceRecipeBook> upsert(VoiceRecipe rule) async {
    final book = (await load()).upsert(rule);
    await save(book);
    return book;
  }

  Future<VoiceRecipeBook> removeKey(String key) async {
    final book = (await load()).removeKey(key);
    await save(book);
    return book;
  }

  /// 稳定但随机：首次生成后不再变化，远端文件名只跟设备有关。
  Future<String> deviceId() async {
    final prefs = await _prefs();
    final existing = prefs.getString(deviceKey);
    if (existing != null && existing.length >= 32) return existing;
    final id = _uuidV4();
    await prefs.setString(deviceKey, id);
    return id;
  }

  static String _uuidV4() {
    final random = Random.secure();
    final bytes = List<int>.generate(16, (_) => random.nextInt(256));
    bytes[6] = (bytes[6] & 0x0f) | 0x40;
    bytes[8] = (bytes[8] & 0x3f) | 0x80;
    final hex = [for (final byte in bytes) byte.toRadixString(16).padLeft(2, '0')].join();
    return '${hex.substring(0, 8)}-${hex.substring(8, 12)}-${hex.substring(12, 16)}-'
        '${hex.substring(16, 20)}-${hex.substring(20)}';
  }
}

/// 整个 App 共用一份缓存；备份与学习写的是同一本书。
final voiceRecipeStoreProvider = Provider<VoiceRecipeStore>((ref) => VoiceRecipeStore());
