// 通知的「主动反应」：微信/QQ 来了先念出来；短信只转发，不朗读、不提醒。
// 记录本身由原生 DshNotificationLog 写文件，这里周期读取。
//
// 只处理消息类应用，频率受限，避免刷屏和误操作；不回声、不回发消息。

import 'dart:async';

import 'package:flutter/services.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:shared_preferences/shared_preferences.dart';

import '../state/connection_state.dart';
import '../state/sessions_state.dart' show voiceAssistantSessionId;
import '../ui/chat/voice/voice_bridge.dart';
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
  String _recentContent = '';
  DateTime? _recentContentAt;
  bool _ticking = false;

  /// 写诊断日志到原生 dsh-yoyo.log，用来查播报链路（不打扰用户）。
  static Future<void> _log(String message) async {
    try {
      await const MethodChannel('dsh/yoyo_voice').invokeMethod<void>('log', message);
    } on Object {
      // 日志失败不影响通知处理。
    }
  }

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
      await _log('watch tick rows=${rows.length}');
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
        // 同一条通知常被系统重发（时间戳不同），按内容去重，避免同一条播报两遍。
        final contentKey = '$app|$title|$text';
        final recentAt = _recentContentAt;
        if (contentKey == _recentContent &&
            recentAt != null &&
            DateTime.now().difference(recentAt) < const Duration(seconds: 20)) {
          await _log('skip duplicate');
          continue;
        }
        _recentContent = contentKey;
        _recentContentAt = DateTime.now();
        await _log('notify pkg=$pkg title=${title.length} text=${text.length}');
        // 短信不朗读：内容通常很长，念完又慢又吵；仍把完整原文转给语音助手，
        // 由她判断要不要提醒。微信/QQ 保留原来的先念后转发。
        try {
        if (app != '短信') {
          // 没接耳机不扩音播报：只记录和转发，不出声。
          final loud = await _headphonesConnected();
          await _log('headphones=$loud');
          // 系统自己的消息提示音会盖住播报：等它响完再开口。
          if (loud) await Future<void>.delayed(const Duration(milliseconds: 1800));
          // 先念完（微信还有建议回复和 5 秒确认），再转发给语音助手；
          // 转发会触发生成一轮对话，结束音效会打断正在念的内容。
          if (loud) {
            if (pkg == 'com.tencent.mm') {
              await _offerReply(app, title, text);
            } else {
              await VoiceAssistantTts.speakBlocking(title.isEmpty ? '$app：$text' : '$app，$title：$text');
            }
          }
        }
        } on Object catch (e) {
          await _log('notify error: $e');
        }
        // 念完（短信则直接）再交给语音助手判断，避免回合结束音把播报打断。
        try {
          await _forward(app, title, text);
          await _log('forwarded');
        } on Object catch (e) {
          await _log('forward error: $e');
        }
      }
    } finally {
      _ticking = false;
    }
  }

  Future<bool> _headphonesConnected() async {
    try {
      return await const MethodChannel('dsh/voice').invokeMethod<bool>('headphones') ?? false;
    } on Object {
      return false;
    }
  }

  static String _suggestReply(String text) {
    if (text.contains('?') || text.contains('？')) return '等我看一下，马上回你';
    if (RegExp(r'小心|注意|早点|回来|到家').hasMatch(text)) return '知道了';
    return '收到，我看到了';
  }

  /// 念出建议回复并听几秒：说“发送”就发；“改成/换成/回他 …”按新内容发；“算了/不发”就不发。
  Future<void> _offerReply(String app, String title, String text) async {
    final contact = title.replaceAll(RegExp(r'\[[^\]]*\]$'), '').trim();
    if (contact.isEmpty) return;
    final suggestion = _suggestReply(text);
    // 完整念出内容和建议，念完再放提示音，否则提示音会把内容盖掉。
    await _log('wechat speak begin');
    await VoiceAssistantTts.speakBlocking(title.isEmpty ? '$app：$text' : '$app，$title：$text');
    await _log('wechat speak content done');
    await VoiceAssistantTts.speakBlocking('要不回：$suggestion。');
    await _log('wechat speak suggestion done');
    await const MethodChannel('dsh/voice').invokeMethod<void>('cue').catchError((_) {});
    // 提示音本身 1 秒多，等它放完再开麦，别把提示音录进去。
    await Future<void>.delayed(const Duration(milliseconds: 1200));
    final bridge = MethodChannelVoiceBridge();
    final spoken = StringBuffer();
    final done = Completer<void>();
    StreamSubscription<VoiceEvent>? sub;
    Timer? timer;
    try {
      var events = 0;
      sub = bridge.events.listen((event) {
        events++;
        switch (event) {
          case VoicePartial(:final text):
            _log('voice partial=${text.length}');
            spoken
              ..clear()
              ..write(text);
          case VoiceFinal(:final text):
            _log('voice final=${text.length}');
            spoken
              ..clear()
              ..write(text);
            if (!done.isCompleted) done.complete();
          case VoiceError():
            _log('voice error event');
            if (!done.isCompleted) done.complete();
          case VoiceEnd():
            _log('voice end event events=$events');
            if (!done.isCompleted) done.complete();
          default:
            break;
        }
      });
      try {
        await bridge.startRecognizer(language: 'zh-CN');
      } on Object catch (e) {
        await _log('recognizer start error: $e');
        return;
      }
      timer = Timer(const Duration(seconds: 7), () {
        if (!done.isCompleted) done.complete();
      });
      await done.future;
    } on Object catch (e) {
      await _log('voice turn error: $e');
      return;
    } finally {
      timer?.cancel();
      unawaited(sub?.cancel());
      unawaited(bridge.stop().catchError((_) => null));
    }
    final heard = spoken.toString().trim();
    await _log('heard="${heard.length > 40 ? '${heard.substring(0, 40)}…' : heard}"');
    if (heard.isEmpty) {
      await _log('no speech heard');
      return;
    }
    if (RegExp(r'不发|算了|不用回').hasMatch(heard)) {
      unawaited(VoiceAssistantTts.speakReply('好，不发。'));
      return;
    }
    String? outgoing;
    final change = RegExp(r'(?:改成|换成|回(?:他|她)|说)\s*[:：]?\s*(.+)').firstMatch(heard);
    if (change != null) {
      outgoing = change
          .group(1)!
          .replaceAll(RegExp(r'(?:然后)?(?:发给他|发给她|发送|发出去).*$'), '')
          .trim();
    } else if (RegExp(r'发送|发出去|发给他|发给她|就发|发吧').hasMatch(heard)) {
      outgoing = suggestion;
    }
    if (outgoing == null || outgoing.isEmpty) {
      unawaited(VoiceAssistantTts.speakReply('没听清，先没发。'));
      return;
    }
    // 让老板听到反馈：正在发送 → 执行 → 已发送/没发成。
    unawaited(VoiceAssistantTts.speakReply('正在发送。'));
    await _log('wechat_send begin outgoing=${outgoing.length}');
    try {
      final channel = const MethodChannel('dsh/yoyo_voice');
      final result = await channel.invokeMapMethod<String, Object?>('runTool', {
        'name': 'wechat_send',
        'args': {'name': contact, 'text': outgoing, 'confirm': 'never', 'display': 'foreground'},
      });
      final ok = result?['ok'] == true;
      await _log('wechat_send result ok=$ok');
      unawaited(VoiceAssistantTts.speakReply(ok ? '已发送。' : '没发成，你看一下手机。'));
    } on Object catch (e) {
      await _log('wechat_send error: $e');
      unawaited(VoiceAssistantTts.speakReply('没发成，你看一下手机。'));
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
    final instruction = app == '短信'
        ? '（通知监听自动转发：短信只记录到会话，不用提醒老板，也不用回复或操作手机。）'
        : '（通知监听自动转发：判断要不要提醒老板；不需要就简单记下，不要每次都操作手机。）';
    final body = '〔手机通知〕$app · $who\n$text\n$instruction';
    try {
      await client.prompt(voiceAssistantSessionId, body);
    } on Object {
      // 没连上或会话忙时不打扰。
    }
  }
}
