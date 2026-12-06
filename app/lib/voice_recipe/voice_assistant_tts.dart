// 「语音助手」的朗读：云端神经音色（Edge TTS，经服务器代理），失败时退回手机系统 TTS。
//
// 语音场景要像真人说话，不能照着屏幕念长文：只取第一段、前两三句，最多约
// 200 字；Markdown、代码块、链接、列表一律去掉。
//
// 云端音色：服务器上的 dsh-tts 服务（Edge 神经语音）合成 mp3，
// 手机按句下载后交给 companion 的音频播放器（CompanionVoice.play）排队播放。
// 断网/服务异常时自动退回系统 TTS，不会变成哑巴。

import 'dart:async';
import 'dart:collection';
import 'dart:io';

import 'package:http/http.dart' as http;
import 'package:shared_preferences/shared_preferences.dart';

import '../companion/companion_voice.dart';

/// 是否朗读语音助手的回复（默认开）。
const voiceAssistantTtsPrefKey = 'voiceAssistantTtsEnabled';

/// 云端音色（服务器 dsh-tts 的 voice 参数）：晓晓最自然。
const voiceAssistantTtsVoicePrefKey = 'voiceAssistantTtsVoice';

/// 朗读走哪条路：'system' = 手机本地 TTS 引擎（快，默认）；'cloud' = 云端神经音色（自然）。
const voiceAssistantTtsEnginePrefKey = 'voiceAssistantTtsEngine';

const _ttsEndpoint = 'https://wb.chengyousmart.com/tts';

class VoiceAssistantTts {
  VoiceAssistantTts._();

  static final CompanionVoice _voice = CompanionVoice();
  static final Queue<String> _queue = Queue<String>();
  static final Map<String, String> _prefetched = {};
  static StreamSubscription<CompanionVoiceEvent>? _events;
  static Completer<void>? _done;
  static String? _currentId;
  static bool _worker = false;
  static bool _systemReady = false;
  static bool _streamStarted = false;
  static int _lastAck = -1;
  static int _epoch = 0;

  static void _ensureEvents() {
    _events ??= _voice.events.listen((event) {
      if (event.id != _currentId) return;
      if (event.type == CompanionVoiceEventType.done ||
          event.type == CompanionVoiceEventType.stopped ||
          event.type == CompanionVoiceEventType.error) {
        _done?.complete();
      }
    });
  }

  /// 新一轮开始：清掉上一轮没念完的句子并中断播放。
  static void beginStream() {
    _epoch++;
    _queue.clear();
    _streamStarted = false;
    _currentId = null;
    _done?.complete();
    unawaited(_voice.stop());
  }

  /// 流式朗读：每一句念之前调用。
  static Future<void> speakSentence(String sentence) => _enqueue(sentence);

  /// 念一句助手回复；[raw] 是聊天里的 Markdown 原文。
  static Future<void> speakReply(String? raw) => _enqueue(raw ?? '');

  /// 像 [speakReply] 一样念，但等它真的念完才返回（通知播报后面要接提示音）。
  static Future<void> speakBlocking(String? raw) async {
    final epoch = _epoch;
    await _enqueue(raw ?? '');
    while (epoch == _epoch && (_worker || _queue.isNotEmpty)) {
      await Future<void>.delayed(const Duration(milliseconds: 60));
    }
    await Future<void>.delayed(const Duration(milliseconds: 150));
  }

  /// 收到指令时马上回一句，让老板知道听见了；每次换一个说法。
  static Future<void> speakAcknowledgment() async {
    const phrases = ['好嘞。', '收到。', '来了。', '就去。', '嗯，办着。', '好，稍等。', '行。', '好。'];
    var index = _lastAck;
    while (phrases.length > 1 && index == _lastAck) {
      index = DateTime.now().microsecondsSinceEpoch % phrases.length;
    }
    _lastAck = index;
    await speakReply(phrases[index]);
  }

  static Future<void> stop() {
    _epoch++;
    _queue.clear();
    _currentId = null;
    _done?.complete();
    return _voice.stop();
  }

  static Future<void> _enqueue(String raw) async {
    final text = speechTextForReply(raw);
    if (text.isEmpty) return;
    try {
      final prefs = await SharedPreferences.getInstance();
      if (!(prefs.getBool(voiceAssistantTtsPrefKey) ?? true)) return;
    } on Object {
      // 读不到偏好就按默认（开）处理。
    }
    _queue.add(text);
    unawaited(_pump(_epoch));
  }

  static Future<bool> _useCloud() async {
    try {
      final prefs = await SharedPreferences.getInstance();
      return prefs.getString(voiceAssistantTtsEnginePrefKey) == 'cloud';
    } on Object {
      return false;
    }
  }

  static Future<void> _pump(int epoch) async {
    if (_worker) return;
    _worker = true;
    final useCloud = await _useCloud();
    try {
      while (_queue.isNotEmpty && epoch == _epoch) {
        final text = _queue.removeFirst();
        if (!useCloud) {
          await _systemSpeak(text);
          continue;
        }
        final cached = _prefetched.remove(text);
        final path = cached ?? await _cloudAudio(text);
        // 下一句在念这句的同时先下好，句与句之间就不用在网上等。
        if (_queue.isNotEmpty) {
          final next = _queue.first;
          if (!_prefetched.containsKey(next)) {
            unawaited(_cloudAudio(next).then((prepared) {
              if (prepared != null && epoch == _epoch) _prefetched[next] = prepared;
            }));
          }
        }
        if (epoch != _epoch) return;
        if (path != null) {
          await _play(path);
        } else {
          await _systemSpeak(text);
        }
      }
    } finally {
      _worker = false;
    }
  }

  /// 下载云端合成的 mp3；失败返回 null（调用方退回系统 TTS）。
  static Future<String?> _cloudAudio(String text) async {
    try {
      final voice = await _voiceName();
      final uri = Uri.parse(
        '$_ttsEndpoint?voice=${Uri.encodeQueryComponent(voice)}&text=${Uri.encodeQueryComponent(text)}',
      );
      final response = await http.get(uri).timeout(const Duration(seconds: 8));
      if (response.statusCode != 200 || response.bodyBytes.isEmpty) return null;
      final file = File('${Directory.systemTemp.path}/dsh-tts-${DateTime.now().microsecondsSinceEpoch}.mp3');
      await file.writeAsBytes(response.bodyBytes, flush: true);
      return file.path;
    } on Object {
      return null;
    }
  }

  static Future<String> _voiceName() async {
    try {
      final prefs = await SharedPreferences.getInstance();
      return prefs.getString(voiceAssistantTtsVoicePrefKey) ?? 'xiaoxiao';
    } on Object {
      return 'xiaoxiao';
    }
  }

  static Future<void> _play(String path) async {
    _ensureEvents();
    final id = 'va-${DateTime.now().microsecondsSinceEpoch}';
    _currentId = id;
    final done = Completer<void>();
    _done = done;
    final started = await _voice.play(id, path);
    if (!started) {
      unawaited(File(path).delete().catchError((_) => File(path)));
      return;
    }
    await done.future.timeout(const Duration(seconds: 60), onTimeout: () {});
    unawaited(File(path).delete().catchError((_) => File(path)));
  }

  static Future<void> _systemSpeak(String text) async {
    if (!_systemReady) {
      _systemReady = await _voice.ready();
      if (!_systemReady) return;
    }
    final first = !_streamStarted;
    _streamStarted = true;
    final id = 'va-${DateTime.now().microsecondsSinceEpoch}';
    final done = Completer<void>();
    StreamSubscription<CompanionVoiceEvent>? sub;
    sub = _voice.events.listen((event) {
      if (event.id != id) return;
      switch (event.type) {
        case CompanionVoiceEventType.done:
        case CompanionVoiceEventType.stopped:
        case CompanionVoiceEventType.error:
        case CompanionVoiceEventType.fallback:
          if (!done.isCompleted) done.complete();
        default:
          break;
      }
    });
    final started = await _voice.speak(id, text, flush: first);
    if (!started) {
      await sub.cancel();
      return;
    }
    // 系统 TTS 的 speak() 只是排队就返回；这里等它真的念完，
    // 否则后面的提示音/开麦会打断播报（只听到“叮”没听到内容）。
    final estimateMs = 600 + text.runes.length * 150;
    try {
      await done.future.timeout(Duration(milliseconds: estimateMs.clamp(1500, 30_000)));
    } on TimeoutException {
      // 引擎没回报完成：按最大时长兜底，别让整条通知链路卡死。
    } finally {
      await sub.cancel();
    }
  }
}

/// 把助手回复原文变成适合朗读的一两句话；没有可念的内容时返回空串。
String speechTextForReply(String raw) {
  var text = raw.replaceAll(RegExp(r'```[\s\S]*?```'), ' '); // code blocks
  text = text.replaceAll(RegExp(r'`[^`\n]*`'), ' '); // inline code
  text = text.replaceAll(RegExp(r'!\[[^\]]*\]\([^)]*\)'), ' '); // images
  text = text.replaceAllMapped(RegExp(r'\[([^\]]*)\]\([^)]*\)'), (m) => m.group(1) ?? ' ');
  text = text.replaceAll(RegExp(r'https?://\S+'), ' ');
  text = text.replaceAll(RegExp(r'^\s{0,3}#{1,6}\s*', multiLine: true), '');
  text = text.replaceAll(RegExp(r'^\s*[-*+]\s+', multiLine: true), '');
  text = text.replaceAll(RegExp(r'^\s*\d+[.)]\s+', multiLine: true), '');
  text = text.replaceAll(RegExp(r'^\s*>\s?', multiLine: true), '');
  text = text.replaceAll(RegExp(r'[*_~]{1,3}'), '');
  text = text.replaceAll(RegExp(r'\|'), ' ');
  text = text.replaceAll(RegExp(r'[ \t]+'), ' ').replaceAll(RegExp(r'\n{2,}'), '\n').trim();

  // 只念第一段；第一段还长就再截前两三句。
  final firstParagraph = text.split(RegExp(r'\n\s*\n')).firstWhere(
        (p) => p.trim().isNotEmpty,
        orElse: () => '',
      );
  var spoken = firstParagraph.split('\n').first.trim();
  if (spoken.isEmpty) return '';

  const maxChars = 200;
  if (spoken.length > maxChars) {
    final cut = spoken.substring(0, maxChars);
    final end = cut.lastIndexOf(RegExp(r'[。！？!?；;]'));
    spoken = (end >= 60 ? cut.substring(0, end + 1) : cut).trim();
  }
  return spoken;
}
