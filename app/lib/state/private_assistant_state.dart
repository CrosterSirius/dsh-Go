// The drawer's 「私人助理」 entry: which conversation it opens. Unset keeps the
// historical fixed session; an explicitly empty value hides the entry.

import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:shared_preferences/shared_preferences.dart';

const _prefsKey = 'privateAssistantSessionId';

class PrivateAssistantController extends AsyncNotifier<String?> {
  @override
  Future<String?> build() async {
    final prefs = await SharedPreferences.getInstance();
    return prefs.getString(_prefsKey);
  }

  /// Stores the chosen session id; '' hides the entry, null restores the default.
  Future<void> setSession(String? sessionId) async {
    final prefs = await SharedPreferences.getInstance();
    final value = sessionId?.trim();
    if (value == null) {
      await prefs.remove(_prefsKey);
      state = const AsyncData(null);
    } else {
      await prefs.setString(_prefsKey, value);
      state = AsyncData(value);
    }
  }
}

final privateAssistantProvider = AsyncNotifierProvider<PrivateAssistantController, String?>(
  PrivateAssistantController.new,
);
