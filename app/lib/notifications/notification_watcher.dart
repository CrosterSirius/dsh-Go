// 通知的「主动反应」：微信/QQ 来了先念出来；短信只转发，不朗读、不提醒。
// 记录本身由原生 DshNotificationLog 写文件，这里周期读取。
//
// 只处理消息类应用，频率受限，避免刷屏和误操作；不回声、不回发消息。

import 'dart:async';

import 'package:dsh_client/dsh_client.dart';
import 'package:flutter/services.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:shared_preferences/shared_preferences.dart';

import '../state/connection_state.dart';
import '../state/sessions_state.dart' show voiceAssistantSessionId;
import '../ui/chat/voice/voice_bridge.dart';
import '../voice_recipe/voice_assistant_tts.dart';
import '../voice_recipe/yoyo_voice_service.dart';

/// 通知主动反应开关（默认开）。
const notificationWatchEnabledPrefKey = 'notificationWatchEnabled';

/// 消息类应用：只对这些做朗读和转发。
const _watchPackages = {
  'com.tencent.mm', // 微信
  'com.tencent.mobileqq', // QQ
  'com.hihonor.mms', // 荣耀短信
  'com.android.mms', // 短信
};

/// 来电通知：这些包的响铃/来电通知由语音助手播报并听后决定接/挂。
const _callPackages = {
  'com.hihonor.incallui',
  'com.hihonor.contacts',
  'com.hihonor.phone',
  'com.android.incallui',
  'com.android.dialer',
  'com.google.android.dialer',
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
  final List<_Notice> _pending = <_Notice>[];
  DateTime? _lastCallAt;
  bool _processing = false;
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
        final category = map['cat']?.toString() ?? '';
        final isCall = category == 'call' || _callPackages.contains(pkg);
        if (isCall) {
          final key = '$ts|$pkg|$title|$text';
          if (!_seen.add(key)) continue;
          if (_seen.length > 800) _seen.clear();
          if (RegExp(r'未接|missed|已挂断|已结束').hasMatch('$title$text')) continue;
          unawaited(_handleIncomingCall(title, text));
          continue;
        }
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
        _pending.add(_Notice(
          app: app,
          title: title,
          text: text,
          speech: _speechTextFor(app, title, text),
          body: _bodyFor(title, text),
          sms: app == '短信',
        ));
        unawaited(_processPending());
      }
    } finally {
      _ticking = false;
    }
  }

  /// 来电：先念是谁来电，再听 8 秒——说“接听电话”接、说“挂断电话”挂。
  Future<void> _handleIncomingCall(String title, String text) async {
    final now = DateTime.now();
    final last = _lastCallAt;
    if (last != null && now.difference(last) < const Duration(seconds: 45)) return;
    _lastCallAt = now;
    final caller = title.trim().isEmpty ? '未知号码' : title.trim();
    await _log('call incoming caller=$caller text=${text.length}');
    final loud = await _headphonesConnected();
    await _log('call headphones=$loud');
    if (!loud) return;
    await VoiceAssistantTts.speakBlocking('$caller 来电话了。要接就说接听电话，要挂就说挂断电话。');
    await const MethodChannel('dsh/voice').invokeMethod<void>('cue').catchError((_) {});
    await Future<void>.delayed(const Duration(milliseconds: 1500));
    final heardRaw = await _ref
        .read(yoyoVoiceServiceProvider)
        .listenForConfirmation(window: const Duration(seconds: 8));
    final heard = (heardRaw ?? '').trim();
    await _log('call heard="${heard.length > 30 ? '${heard.substring(0, 30)}…' : heard}"');
    if (heard.isEmpty) return;
    if (RegExp(r'挂断|挂掉|挂电|不接|拒接|别接|挂').hasMatch(heard)) {
      await _sendShellKey('6');
      unawaited(VoiceAssistantTts.speakReply('挂了。'));
      return;
    }
    if (RegExp(r'接听|接电|接下|接通|接$|^接').hasMatch(heard)) {
      await _sendShellKey('5');
      unawaited(VoiceAssistantTts.speakReply('接了。'));
    }
  }

  /// 用 Shizuku shell 送系统电话键：5=接听，6=挂断。
  Future<void> _sendShellKey(String keyCode) async {
    try {
      await const MethodChannel('dsh/yoyo_voice').invokeMapMethod<String, Object?>('runTool', {
        'name': 'android_shell',
        'args': {'command': 'input keyevent $keyCode'},
      });
    } on Object catch (e) {
      await _log('call key error: $e');
    }
  }

  static Future<void> _endWorkVisuals() async {
    try {
      await const MethodChannel('dsh/yoyo_voice').invokeMethod<void>('endWork');
    } on Object {
      // 原生侧不在也不影响通知流程。
    }
  }

  Future<bool> _headphonesConnected() async {
    try {
      return await const MethodChannel('dsh/voice').invokeMethod<bool>('headphones') ?? false;
    } on Object {
      return false;
    }
  }

  /// 按消息内容给一条尽量贴合的回复建议；识别不出意图时给最中性的那句。
  static String _suggestReply(String text) {
    final t = text.trim();
    if (t.isEmpty) return '好的';
    if (RegExp(r'谢谢|多谢|感谢').hasMatch(t)) return '不客气～';
    if (RegExp(r'^(哈哈|呵呵|hhh|233)|[哈哈]{2,}').hasMatch(t)) return '哈哈，笑死';
    if (RegExp(r'在吗|在不在|忙吗|在么').hasMatch(t)) return '在的';
    if (RegExp(r'[?？]$|吗[?？]?$|呢[?？]?$|什么|怎么|几点|在哪|哪里|多少钱|为什么|是不是').hasMatch(t)) {
      return '我看看，马上回你';
    }
    if (RegExp(r'一起|约|聚|吃饭|吃个|喝|玩|出来|过来|来不|去不').hasMatch(t)) {
      return '好呀，什么时候？';
    }
    if (RegExp(r'帮|麻烦|拜托|能不能|可以帮我|弄一下|搞一下|发我|传我|看一下|确认一下').hasMatch(t)) {
      return '行，我看一下';
    }
    if (RegExp(r'明天|今天|晚上|中午|周末|后天|点前|点后|点半|点整').hasMatch(t)) {
      return '好，我记一下时间';
    }
    if (RegExp(r'到了|到了吗|快到了|出发|在路上|接我|接一下').hasMatch(t)) {
      return '好，我马上到';
    }
    if (RegExp(r'注意|小心|早点|休息|多穿|别忘|记得').hasMatch(t)) return '知道啦，谢谢';
    if (RegExp(r'文件|方案|报告|会议|资料|文档|合同|表格|审批|报销').hasMatch(t)) return '好，我处理一下';
    if (RegExp(r'收到|好的|好滴|知道了|明白了|嗯嗯|ok', caseSensitive: false).hasMatch(t)) return '好';
    if (t.length > 30) return '我看到了，想一下回你';
    return '好的，我看看';
  }

  /// 通知按“一条一条念”的节奏处理：读的时候新来的接在后面；
  /// 全部读完后给一次总结 + 一条建议回复，放提示音、等指令。
  Future<void> _processPending() async {
    if (_processing) return;
    _processing = true;
    try {
      var batch = 0;
      var loud = false;
      var lastApp = '';
      var contact = '';
      var latest = '';
      final parts = <String>[];
      final rawMessages = <String>[];
      // 同一个人的连续消息合在一次播报里，名字只说一遍。
      String? spokenContact;
      while (_pending.isNotEmpty) {
        final notice = _pending.removeAt(0);
        if (notice.sms) {
          // 短信不念，只记录后统一转发。
          parts.add('${notice.title}：${notice.text}');
          lastApp = notice.app;
          continue;
        }
        lastApp = notice.app;
        if (notice.text.isNotEmpty) rawMessages.add(notice.text);
        if (batch == 0) {
          loud = await _headphonesConnected();
          await _log('headphones=$loud');
          // 系统提示音会盖住播报：等它响完再开口。
          if (loud) await Future<void>.delayed(const Duration(milliseconds: 1800));
        }
        final thisContact = notice.title.replaceAll(RegExp(r'\[[^\]]*\]$'), '').trim();
        // 把队列里同一个人/同一应用的消息一起收进这次播报。
        final bodies = <String>[notice.body];
        final extra = <_Notice>[];
        for (final queued in _pending) {
          if (queued.sms) continue;
          final queuedContact = queued.title.replaceAll(RegExp(r'\[[^\]]*\]$'), '').trim();
          if (queued.app == notice.app && queuedContact == thisContact) {
            extra.add(queued);
          }
        }
        for (final queued in extra) {
          _pending.remove(queued);
          bodies.add(queued.body);
          if (queued.text.isNotEmpty) rawMessages.add(queued.text);
        }
        batch += bodies.length;
        contact = thisContact;
        latest = bodies.last;
        parts.addAll(bodies);
        final sameContact = thisContact == spokenContact;
        final speech = sameContact
            ? '又收到：${bodies.join('；')}'
            : (notice.app == '短信' ? bodies.join('；') : '${notice.app}，$thisContact：${bodies.join('；')}');
        spokenContact = thisContact;
        await _log('speak batch=$batch same=$sameContact');
        if (loud) {
          // 念的过程中又有新消息会追加进 _pending，循环继续接着念。
          await VoiceAssistantTts.speakBlocking(speech);
        }
      }
      // 2026-12-07 老板要求先取消“建议回复/语音确认发送”：先只朗读+转发，
      // 等他整理聊天记录做语气参考后再说。_offerReplyDecision 代码保留备用。
      if (batch > 0 && loud) {
        // 读完给提示音；然后开麦听老板自己说要回的内容（不生成建议）。
        await const MethodChannel('dsh/voice').invokeMethod<void>('cue').catchError((_) {});
        await _log('batch done n=$batch (suggestion disabled)');
        // 提示音本身 1 秒多；立刻开麦会把提示音切掉/录进去，等它放完再说。
        await Future<void>.delayed(const Duration(milliseconds: 1_500));
        if (contact.isNotEmpty) {
          try {
            await _listenForCustomReply(contact);
          } finally {
            // 流程收尾强制让原生收掉彩光/胶囊：原生任务簿记偶尔不干净，不能等它自己收。
            await _endWorkVisuals();
          }
        }
      }
      if (parts.isNotEmpty) {
        try {
          await _forwardBatch(lastApp, contact, batch, parts);
          await _log('forwarded');
        } on Object catch (e) {
          await _log('forward error: $e');
        }
      }
    } finally {
      _processing = false;
    }
  }

  /// 正文：去掉 [3条] 之类前缀和“对话名: ”前缀，多行只念最后一条。
  static String _bodyFor(String title, String text) {
    var body = text.replaceAll(RegExp(r'^\[\d+条\]\s*'), '').trim();
    final colon = body.indexOf(RegExp(r'[:：]'));
    if (colon > 0 && colon < 30) {
      final head = body.substring(0, colon).trim();
      if (head.isNotEmpty && (head == title || title.contains(head) || head.contains(title))) {
        body = body.substring(colon + 1).trim();
      }
    }
    final lines = body.split(RegExp(r'\n')).where((l) => l.trim().isNotEmpty).toList();
    if (lines.isNotEmpty) body = lines.last.trim();
    return body.isEmpty ? title : body;
  }

  static String _speechTextFor(String app, String title, String text) {
    final body = _bodyFor(title, text);
    return app == '短信' ? body : '$app，$title：$body';
  }

  /// 提示音后听老板自己的回复内容：说「<内容> 发送」就把这段发给对方。
  /// 不再有模型建议，所以单说「可以发送」什么也不做。
  Future<void> _listenForCustomReply(String contact) async {
    await _log('custom reply listen begin');
    String? heardRaw;
    try {
      heardRaw = await _ref
          .read(yoyoVoiceServiceProvider)
          .listenForConfirmation(window: const Duration(seconds: 8));
    } on Object catch (e) {
      await _log('custom reply listen error: $e');
      return;
    }
    final heard = (heardRaw ?? '').trim();
    await _log('custom reply heard="${heard.length > 30 ? '${heard.substring(0, 30)}…' : heard}"');
    if (heard.isEmpty) return;
    if (RegExp(r'不发|算了|不用回|取消').hasMatch(heard)) return;
    // 没有建议了：光说“可以发送”不执行任何动作。
    if (RegExp(r'^(?:好[，,]?\s*)?(?:可以发送|发送|发出去|发吧|就发)[。！!，,]*$').hasMatch(heard)) {
      await _log('custom reply: no suggestion to send, ignored');
      return;
    }
    String? outgoing;
    final change = RegExp(r'(?:改成|换成|回(?:他|她)|就说|说)\s*[:：]?\s*(.+)').firstMatch(heard);
    if (change != null) {
      outgoing = change
          .group(1)!
          .replaceAll(RegExp(r'(?:然后)?(?:发给他|发给她|发送|发出去|就发|发吧).*$'), '')
          .trim();
    } else {
      final custom = RegExp(r'^(.*?)(?:[，,。]?\s*(?:然后)?(?:发送|发出去|发给他|发给她|就发|发吧))[。！!]*$')
          .firstMatch(heard);
      if (custom != null) {
        outgoing = custom.group(1)!.replaceAll(RegExp(r'^(?:改成|换成|回(?:他|她)|就说|说)\s*[:：]?\s*'), '').trim();
      }
    }
    if (outgoing == null || outgoing.isEmpty) return;
    unawaited(VoiceAssistantTts.speakReply('正在发送。'));
    await _log('custom reply send len=${outgoing.length}');
    try {
      final result = await const MethodChannel('dsh/yoyo_voice').invokeMapMethod<String, Object?>('runTool', {
        'name': 'wechat_send',
        'args': {'name': contact, 'text': outgoing, 'confirm': 'never', 'display': 'foreground'},
      });
      final ok = result?['ok'] == true;
      await _log('custom reply result ok=$ok');
      unawaited(VoiceAssistantTts.speakReply(ok ? '已发送。' : '没发成，你看一下手机。'));
    } on Object catch (e) {
      await _log('custom reply send error: $e');
      unawaited(VoiceAssistantTts.speakReply('没发成，你看一下手机。'));
    }
  }

  /// 念出总结和唯一一条建议回复，放提示音，等 5 秒：说“发送”就发；“改成…”换内容；“算了”不发。
  Future<void> _offerReplyDecision(String app, String contact, int batch, String suggestion) async {
    await _log('decision begin batch=$batch');
    // 只说建议本身，不再解释口令；说完直接提示音等指令。
    await VoiceAssistantTts.speakBlocking('建议回：$suggestion。');
    await _log('suggestion spoken');
    await const MethodChannel('dsh/voice').invokeMethod<void>('cue').catchError((_) {});
    // 提示音本身 1 秒多，等它放完再开麦，别把提示音录进去。
    await Future<void>.delayed(const Duration(milliseconds: 1500));
    // 用本机离线识别（录一段 → SenseVoice），不依赖系统云端识别。
    await _log('confirm listen begin');
    String? heardRaw;
    try {
      heardRaw = await _ref.read(yoyoVoiceServiceProvider).listenForConfirmation(window: const Duration(seconds: 8));
    } on Object catch (e) {
      await _log('confirm listen error: $e');
      heardRaw = null;
    }
    final heard = (heardRaw ?? '').trim();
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
    // 1) 明确“可以发送”（或旧的 发送/发吧）= 发建议的那条。
    final plainSend = RegExp(
      r'^(?:好[，,]?\s*)?(?:可以发送|发送|发出去|发吧|就发|发给他|发给她|就这样发)[。！!，,]*$',
    );
    final change = RegExp(r'(?:改成|换成|回(?:他|她)|就说|说)\s*[:：]?\s*(.+)').firstMatch(heard);
    if (plainSend.hasMatch(heard)) {
      outgoing = suggestion;
    } else if (change != null) {
      outgoing = change
          .group(1)!
          .replaceAll(RegExp(r'(?:然后)?(?:发给他|发给她|发送|发出去|就发|发吧).*$'), '')
          .trim();
    } else {
      // 2) “<内容> 发送”：说了自己的话再讲发送 → 发这段自定义内容，不发建议。
      final custom = RegExp(r'^(.*?)(?:[，,。]?\s*(?:然后)?(?:发送|发出去|发给他|发给她|就发|发吧))[。！!]*$').firstMatch(heard);
      if (custom != null) {
        outgoing = custom.group(1)!.replaceAll(RegExp(r'^(?:改成|换成|回(?:他|她)|就说|说)\s*[:：]?\s*'), '').trim();
      }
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

  Future<void> _forwardBatch(String app, String title, int batch, List<String> parts) async {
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
    final head = app == '短信' ? app : (batch > 1 ? '$app · $who（$batch 条）' : '$app · $who');
    final body = '〔手机通知〕$head\n${parts.join('\n')}\n$instruction';
    try {
      await client.prompt(voiceAssistantSessionId, body);
    } on Object {
      // 没连上或会话忙时不打扰。
    }
  }

}

/// 一条待播报的通知：只念最新一条，多行也取最后一行。
class _Notice {
  const _Notice({
    required this.app,
    required this.title,
    required this.text,
    required this.speech,
    required this.body,
    required this.sms,
  });

  final String app;
  final String title;
  final String text;
  final String speech;
  final String body;
  final bool sms;
}

/// 用服务端模型生成通知的建议回复：在专用会话里问一句，只等一条助手文本。
/// 连接不上、模型出错或超时都返回 null，由本地规则兜底。
class _ServerReplySuggester {
  _ServerReplySuggester(this._ref);

  final Ref _ref;
  static const _prefKey = 'notifSuggestionSessionIdV2';

  String? _sessionId;
  DateTime? _lastCallAt;

  Future<String?> suggest({required String contact, required List<String> messages}) async {
    if (messages.isEmpty) return null;
    final now = DateTime.now();
    // 同一条通知可能因重发再问一次：10 秒内只问一次。
    final last = _lastCallAt;
    if (last != null && now.difference(last) < const Duration(seconds: 10)) return null;
    _lastCallAt = now;
    final client = _ref.read(activeConnectionProvider).value?.client;
    if (client == null) return null;
    final deadline = now.add(const Duration(seconds: 12));
    try {
      final sessionId = await _ensureSession(client, deadline);
      final before = await client.history(sessionId, throughSeq: 1 << 31, maxMessages: 2);
      final baseline = before.events.isEmpty ? 0 : before.events.map((e) => e.seq).reduce((a, b) => a > b ? a : b);
      final text = '老板微信上，「$contact」刚发来这些消息：\n'
          '${messages.map((m) => '· $m').join('\n')}\n\n'
          '请以老板本人的口吻，回一条能直接发到微信里的话：\n'
          '- 先看懂对方在说什么、要干什么；问问题就回答问题，约事就接住具体时间/地点，别答非所问；\n'
          '- 具体、简短、口语，像微信聊天（一般 6~20 个字），不要“收到”“知道了”这种空话；\n'
          '- 如果对方只是通知/寒暄，就自然接一句；实在不用回也不要硬编；\n'
          '- 只输出这一条回复本身：不要多个选项、不要编号、不要解释、不要引号、不要换行、不要加名字前缀。';
      await client.prompt(sessionId, text, mode: PromptMode.queue);
      while (DateTime.now().isBefore(deadline)) {
        await Future<void>.delayed(const Duration(milliseconds: 500));
        final page = await client.history(sessionId, throughSeq: 1 << 31, maxMessages: 6);
        AssistantMessageEvent? newest;
        for (final event in page.events) {
          if (event.seq <= baseline) continue;
          if (event is AssistantMessageEvent && event.message.text.trim().isNotEmpty) newest = event;
        }
        final reply = newest?.message.text.trim();
        if (reply != null && reply.isNotEmpty) return _clean(reply);
      }
      return null;
    } on Object {
      return null;
    }
  }

  Future<String> _ensureSession(DshClient client, DateTime deadline) async {
    final cached = _sessionId;
    if (cached != null) return cached;
    try {
      final prefs = await SharedPreferences.getInstance();
      final stored = prefs.getString(_prefKey);
      if (stored != null && stored.isNotEmpty) {
        _sessionId = stored;
        return stored;
      }
      // 用语音助手项目工作区 + 标准预设：那里有老板的人设/语气说明，建议才像人话。
      final created = await client.createSession(
        cwd: '/root/projects/voice-assistant',
        agentPreset: 'standard',
      );
      _sessionId = created.sessionId;
      unawaited(prefs.setString(_prefKey, created.sessionId));
      unawaited(client.renameSession(created.sessionId, '通知建议').then((_) {}, onError: (Object _) {}));
      return created.sessionId;
    } on Object {
      rethrow;
    }
  }

  static String _clean(String raw) {
    var text = raw.trim();
    // 只要一条：取第一行、去掉编号/项目符号/引号/“建议回复：”前缀。
    text = text.split(RegExp(r'\n')).first.trim();
    text = text.replaceAll(RegExp(r'^(?:建议(?:回复|回)?\s*[:：]\s*|[-*•]\s*|\d+[.、)]\s*)'), '').trim();
    text = text.replaceAll(RegExp(r'''^["“「'\-\s]+|["”」'\s]+$'''), '').trim();
    // 模型偶尔给“A，或者B”“A / B”：只留第一种说法。
    final alt = RegExp(r'\s*(?:或者|或是|也可以|另一条|备选|\s/\s)').firstMatch(text);
    if (alt != null && alt.start > 0) text = text.substring(0, alt.start).trim();
    final sentence = RegExp(r'[。！？!?]').firstMatch(text);
    if (sentence != null && sentence.start >= 2) text = text.substring(0, sentence.start).trim();
    if (text.length > 40) text = '${text.substring(0, 40)}…';
    return text;
  }
}
