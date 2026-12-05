// The voice panel's last phase, shared by the panel service and the live activity.
// 'listening' shows 「在听」; 'done'/'learned' a local command's 「搞定啦」.

import 'package:flutter_riverpod/flutter_riverpod.dart';

class YoyoVoicePhase extends Notifier<String> {
  @override
  String build() => '';

  void setPhase(String phase) => state = phase;
}

final yoyoVoicePhaseProvider = NotifierProvider<YoyoVoicePhase, String>(
  YoyoVoicePhase.new,
);
