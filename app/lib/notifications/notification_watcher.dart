// 通知的「主动反应」：微信/QQ/短信来了，先念出来，再把内容交给私人助理判断
// 要不要提醒老板。记录本身由原生 DshNotificationLog 写文件，这里周期读取。
//
// 只处理消息类应用，频率受限，避免刷屏和误操作；不回声、不回发消息。

import 'dart:async';

import 'package:flutter/services.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:shared_preferences/shared_preferences.dart';

import '../state/connection_state.dart';
import '../state/sessions_state.dart' show privateAssistantSessionId, voiceAssistantSessionId;
import '../voice_recipe/voice_assistant_tts.dart';

/// 通知主动反应开关（默认开）。
const notificationWatchEnabledPrefKey = 'notificationWatchEnabled';

/// 消息类应用：只对这些做朗读和转发。
const _watchPackages = {
  'com.tencent.mm', // 微信
  'com.tencent.mobileqq', // QQ
  'com.hihonor.mms', // 荣耀短信
  'com.android.mms', // 短信
};

final notificationWatchProvider = Provider<NotificationWatcher>((ref) {
  final watcher = NotificationWatcher(ref);
  ref.onDispose(watcher.stop);
  return watcher;
});

class NotificationWatcher {
  NotificationWatcher(this._ref);

  final Ref _ref;
  final _channel = const MethodChannel('dsh/notification_log');
  final Set<String> _seen = <String>{};
  Timer? _timer;
  int _since = DateTime.now().millisecondsSinceEpoch;
  DateTime? _lastForward;
  bool _ticking = false;

  void start() {
    if (_timer != null) return;
    _timer = Timer.periodic(const Duration(seconds: 3), (_) => unawaited(_tick()));
  }

  void stop() {
    _timer?.cancel();
    _timer = null;
  }

  Future<void> _tick() async {
    if (_ticking) return;
    _ticking = true;
    try {
      try {
        final prefs = await SharedPreferences.getInstance();
        if (!(prefs.getBool(notificationWatchEnabledPrefKey) ?? true)) return;
      } on Object {
        // 读不到偏好就按默认（开）。
      }
      final List<dynamic>? rows;
      try {
        rows = await _channel.invokeListMethod<dynamic>('recent', {'since': _since});
      } on Object {
        return;
      }
      if (rows == null || rows.isEmpty) return;
      for (final raw in rows) {
        final map = Map<String, Object?>.from(raw as Map);
        final ts = (map['ts'] as num?)?.toInt() ?? 0;
        if (ts <= _since) continue;
        _since = ts;
        final pkg = map['pkg']?.toString() ?? '';
        if (!_watchPackages.contains(pkg)) continue;
        final title = (map['title']?.toString() ?? '').trim();
        final text = (map['text']?.toString() ?? '').trim();
        if (title.isEmpty && text.isEmpty) continue;
        final key = '$ts|$pkg|$title|$text';
        if (!_seen.add(key)) continue;
        if (_seen.length > 800) _seen.clear();
        final app = switch (pkg) {
          'com.tencent.mm' => '微信',
          'com.tencent.mobileqq' => 'QQ',
          _ => '短信',
        };
        // 1) 念出来：谁发的、说了什么（短）。
        unawaited(VoiceAssistantTts.speakReply(title.isEmpty ? '$app：$text' : '$app，$title：$text'));
        // 2) 交给私人助理判断，是否需要提醒或处理。
        unawaited(_forward(app, title, text));
      }
    } finally {
      _ticking = false;
    }
  }

  Future<void> _forward(String app, String title, String text) async {
    // 最多每 8 秒转发一条，避免通知洪水把会话刷满。
    final now = DateTime.now();
    final last = _lastForward;
    if (last != null && now.difference(last) < const Duration(seconds: 8)) return;
    final client = _ref.read(activeConnectionProvider).value?.client;
    if (client == null) return;
    _lastForward = now;
    final who = title.isEmpty ? '（无标题）' : title;
    final body = '〔手机通知〕$app · $who\n$text\n'
        '（通知监听自动转发：判断要不要提醒老板；不需要就简单记下，不要每次都操作手机。）';
    try {
      await client.prompt(privateAssistantSessionId, body);
    } on Object {
      // 没连上或会话忙时不打扰。
    }
    // 语音助手也放一份：悠悠能接着聊这条通知（它自己会念、会答）。
    try {
      await client.prompt(voiceAssistantSessionId, body);
    } on Object {
      // 同上。
    }
  }
}
