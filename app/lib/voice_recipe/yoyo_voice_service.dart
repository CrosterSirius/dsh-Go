// YOYO 悬浮面板的 Dart 侧：接住原生录好的 WAV，云端识别，归一化，先查学习
// 规则再查内置规则；命中就在 App 进程内分发手机工具，未命中就发到固定会话
// 学习。面板上的状态全部由这里推回原生。

import 'dart:async';
import 'dart:math' as math;
import 'dart:typed_data';

import 'package:flutter/services.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';

import '../speech/deepseek_speech.dart';
import '../speech/voice_cloud.dart';
import '../state/streaming_asr_model_state.dart';
import '../state/voice_settings.dart';
import '../state/connection_state.dart';
import 'voice_recipe.dart';
import 'voice_recipe_backup.dart';
import 'voice_recipe_builtins.dart';
import 'voice_recipe_executor.dart';
import 'voice_recipe_learner.dart';
import 'voice_recipe_store.dart';
import '../voice/streaming_asr.dart';

class YoyoVoiceService {
  YoyoVoiceService(this._ref);

  static const MethodChannel channel = MethodChannel('dsh/yoyo_voice');

  final Ref _ref;
  final VoiceRecipeExecutor _executor = VoiceRecipeExecutor();
  final VoiceRecipeLearner _learner = VoiceRecipeLearner();

  bool _started = false;
  int _run = 0;
  int _activeSession = 0;
  Completer<void>? _learnCancel;

  void start() {
    if (_started) return;
    _started = true;
    channel.setMethodCallHandler(_handleCall);
    // 备份先挂上：等 SSH 连上后自动合并；这里只实例化监听器。
    _ref.read(voiceRecipeBackupProvider);
  }

  void dispose() {
    _run++;
    _learnCancel?.complete();
    _learnCancel = null;
    channel.setMethodCallHandler(null);
  }

  Future<Object?> _handleCall(MethodCall call) async {
    switch (call.method) {
      case 'clip':
        final args = call.arguments;
        if (args is! Map) return null;
        final session = args['session'];
        final wav = args['wav'];
        if (session is! int || wav is! Uint8List) return null;
        unawaited(_onClip(session, wav));
        return null;
      case 'cancelled':
        final args = call.arguments;
        final session = args is Map ? args['session'] : null;
        if (session is int && session > 0) _cancel(session);
        return null;
      default:
        return null;
    }
  }

  void _cancel(int session) {
    // 原生每次录音的 session 单调递增；旧 session 的取消不能停掉新一轮。
    if (session != _activeSession) return;
    _activeSession = 0;
    _run++;
    _learnCancel?.complete();
    _learnCancel = null;
    _panel('已停止', detail: '这次语音没有继续。', phase: 'stopped');
  }

  Future<void> _onClip(int session, Uint8List wav) async {
    final run = ++_run;
    _activeSession = session;
    _learnCancel?.complete();
    _learnCancel = null;
    if (wav.length <= 44) {
      _panel('没有录到声音', detail: '再说一次，或换到安静一点的地方。', phase: 'error');
      return;
    }
    _panel('识别中…', detail: '正在转成文字。', phase: 'recognizing');
    final String transcript;
    try {
      transcript = await _transcribe(wav);
    } on Object catch (error) {
      if (run != _run) return;
      _panel('识别失败', detail: _asrError(error), phase: 'error');
      return;
    }
    if (run != _run) return;
    final heard = transcript.trim();
    final text = normalizeVoiceText(heard);
    if (text.isEmpty) {
      _panel('没有识别到文字', detail: '再说一次。', phase: 'error');
      return;
    }
    _panel('识别：${_short(heard, 88)}', detail: '正在匹配规则…', phase: 'matching');

    final store = _ref.read(voiceRecipeStoreProvider);
    final VoiceRecipeBook book;
    try {
      book = await store.load();
    } on Object catch (error) {
      if (run != _run) return;
      _panel('读取规则失败', detail: _short(_describe(error), 120), phase: 'error');
      return;
    }
    if (run != _run) return;
    final stored = book[text];
    final match = stored != null ? VoiceRecipeMatch(stored, learned: true) : matchBuiltinVoiceRecipe(text);

    if (match != null) {
      final label = match.learned ? '学习规则' : '内置规则';
      _panel(
        '本地执行',
        detail: '“${_short(heard, 60)}”\n$label：${_callsSummary(match.recipe.calls)}',
        phase: 'executing',
      );
      final result = await _executor.execute(match.recipe.calls);
      if (run != _run) return;
      if (result.ok) {
        _panel('本地执行', detail: _short(result.text, 200), phase: 'done');
        return;
      }
      if (match.learned) {
        try {
          await store.removeKey(match.key);
          _ref.read(voiceRecipeBackupProvider).requestSync();
        } on Object {
          // 删除失败也继续降级：这一条这次仍然交给服务器。
        }
      }
      if (run != _run) return;
      _panel('本地执行失败', detail: '${_short(result.text, 120)}\n已把原文发给服务器。', phase: 'fallback');
      await _sendToServer(heard, run);
      return;
    }

    await _sendToServer(heard, run);
  }

  Future<void> _sendToServer(String original, int run) async {
    final connection = _ref.read(activeConnectionProvider).value;
    if (connection == null) {
      if (run == _run) _panel('无法发送', detail: '还没有连上主机。', phase: 'error');
      return;
    }
    _panel('已发送', detail: '“${_short(original, 60)}”\n等待会话回复学习配方…', phase: 'sent');
    final cancel = Completer<void>();
    _learnCancel = cancel;
    VoiceRecipeLearnResult result;
    try {
      result = await _learner.request(connection.client, original, cancel: cancel);
    } on Object catch (error) {
      if (run != _run) return;
      _panel('已发送', detail: '等回复失败：${_short(_describe(error), 120)}', phase: 'sent');
      return;
    } finally {
      if (identical(_learnCancel, cancel)) _learnCancel = null;
    }
    if (run != _run) return;
    final recipe = result.recipe;
    if (recipe != null) {
      try {
        await _ref.read(voiceRecipeStoreProvider).upsert(recipe);
        _ref.read(voiceRecipeBackupProvider).requestSync();
      } on Object catch (error) {
        if (run != _run) return;
        _panel('学习未保存', detail: _short(_describe(error), 120), phase: 'error');
        return;
      }
      if (run != _run) return;
      _panel('已学习', detail: '下次说「${recipe.text}」会在本地执行。', phase: 'learned');
      return;
    }
    _panel('已发送', detail: result.error ?? (result.foundBlock ? '配方无效，没有学习。' : '回复里没有可学习的 dsh-recipe。'), phase: 'sent');
  }

  Future<String> _transcribe(Uint8List wav) async {
    // 先本地：App 内已下载的 sherpa 模型，不依赖本机引擎、不切主机、离线可用。
    final local = await _transcribeLocal(wav);
    if (local != null && local.trim().isNotEmpty) return local;
    // 本地听不出来时才用云端识别；识别出的文字仍走本地规则，匹配不上才交给服务器执行。
    return _transcribeCloud(wav);
  }

  Future<String> _transcribeCloud(Uint8List wav) async {
    final resolver = _ref.read(voiceCloudProvider);
    final modes = <VoiceMode>[];
    try {
      final current = await _ref.read(voiceSettingsProvider.notifier).ready();
      if (current == VoiceMode.deepseek || current == VoiceMode.auto || current == VoiceMode.cloud) modes.add(current);
    } on Object {
      // 设置读取失败时仍尝试默认的云端识别。
    }
    for (final mode in [VoiceMode.deepseek, VoiceMode.cloud]) {
      if (!modes.contains(mode)) modes.add(mode);
    }
    Object? last;
    for (final mode in modes) {
      VoiceCloud? cloud;
      try {
        cloud = await resolver(mode);
      } on Object catch (error) {
        last = error;
        continue;
      }
      if (cloud == null) continue;
      try {
        final text = await cloud.transcribe(wav);
        if (text.trim().isNotEmpty) return text;
        last = const DeepSeekSpeechError(DeepSeekSpeechFailure.rejected);
      } on Object catch (error) {
        last = error;
      }
    }
    throw last ?? const DeepSeekSpeechError(DeepSeekSpeechFailure.noCredential);
  }

  /// The downloaded SenseVoice model, run in this process. Null when it is not
  /// installed or the decoder fails; the caller then asks the person to retry.
  Future<String?> _transcribeLocal(Uint8List wav) async {
    final pcm = _wavPcm(wav);
    if (pcm == null || pcm.isEmpty) return null;
    StreamingAsr? asr;
    StreamSubscription<StreamingAsrEvent>? sub;
    try {
      final store = await _ref.read(streamingAsrModelStoreProvider.future);
      final model = await store.installed();
      if (model == null) return null;
      asr = StreamingAsr();
      final finals = <String>[];
      sub = asr.events.listen((event) {
        if (event is StreamingAsrFinal && event.text.trim().isNotEmpty) finals.add(event.text.trim());
      });
      await asr.start(model);
      const chunk = 3200; // 100 ms of 16 kHz PCM16.
      for (var at = 0; at < pcm.length; at += chunk) {
        final end = math.min(at + chunk, pcm.length);
        await asr.feed(Uint8List.sublistView(pcm, at, end));
      }
      await asr.stop(finalize: true);
      await Future<void>.delayed(const Duration(milliseconds: 300));
      return finals.isEmpty ? null : finals.last;
    } catch (_) {
      return null;
    } finally {
      await sub?.cancel();
      await asr?.dispose();
    }
  }

  /// PCM bytes of a RIFF/WAVE file (the `data` chunk), or null when it is not one.
  static Uint8List? _wavPcm(Uint8List bytes) {
    if (bytes.length < 44) return null;
    if (String.fromCharCodes(bytes.sublist(0, 4)) != 'RIFF' || String.fromCharCodes(bytes.sublist(8, 12)) != 'WAVE') {
      return null;
    }
    final view = ByteData.sublistView(bytes);
    var at = 12;
    while (at + 8 <= bytes.length) {
      final id = String.fromCharCodes(bytes.sublist(at, at + 4));
      final size = view.getUint32(at + 4, Endian.little);
      final start = at + 8;
      if (id == 'data') {
        final end = math.min(start + size, bytes.length);
        return Uint8List.sublistView(bytes, start, end);
      }
      at = start + size + (size.isOdd ? 1 : 0);
    }
    return null;
  }

  void _panel(String status, {String detail = '', String phase = ''}) {
    unawaited(
      channel
          .invokeMethod<void>('setPanel', {'status': status, 'detail': detail, 'phase': phase})
          .catchError((Object _) {}),
    );
  }

  static String _callsSummary(List<VoiceRecipeCall> calls) => calls
      .map((call) {
        final app = call.args['app'] ?? call.args['destination'] ?? call.args['title'] ?? call.args['number'];
        return app == null ? call.name : '${call.name} $app';
      })
      .join('、');

  static String _short(String text, int limit) {
    final flat = text.replaceAll(RegExp(r'\s+'), ' ').trim();
    return flat.length <= limit ? flat : '${flat.substring(0, limit)}…';
  }

  static String _describe(Object error) =>
      error.toString().replaceFirst(RegExp(r'^(?:DshRemoteException|Exception):\s*'), '');

  static String _asrError(Object error) {
    if (error is DeepSeekSpeechError) {
      return switch (error.failure) {
        DeepSeekSpeechFailure.noCredential ||
        DeepSeekSpeechFailure.accountUnusable ||
        DeepSeekSpeechFailure.signIn => '没有可用的云端识别，请检查账号或「设置 → 语音输入」。',
        DeepSeekSpeechFailure.unauthorized => '识别服务的凭据被拒绝。',
        DeepSeekSpeechFailure.insufficientBalance => '账号余额不足，无法识别。',
        DeepSeekSpeechFailure.rateLimited => '识别太频繁，稍后再试。',
        DeepSeekSpeechFailure.network || DeepSeekSpeechFailure.busy => '识别服务暂时不可用。',
        DeepSeekSpeechFailure.rejected => '没有听清，再说一次。',
        DeepSeekSpeechFailure.tooLarge => '录音太长，识别服务不接受。',
        DeepSeekSpeechFailure.insecure => '识别地址不是 HTTPS，已拒绝发送。',
        DeepSeekSpeechFailure.protocol => '识别服务返回了无法理解的内容。',
      };
    }
    return '识别失败：${_short(_describe(error), 120)}';
  }
}

final yoyoVoiceServiceProvider = Provider<YoyoVoiceService>((ref) {
  final service = YoyoVoiceService(ref);
  ref.onDispose(service.dispose);
  return service;
});
