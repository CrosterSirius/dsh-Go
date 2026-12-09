// YOYO 悬浮面板的 Dart 侧：接住原生录好的 WAV，云端识别，归一化，先查学习
// 规则再查内置规则；命中就在 App 进程内分发手机工具，未命中就发到「语音助手」
// 固定会话学习（对话也落在那里）。面板上的状态全部由这里推回原生。

import 'dart:async';
import 'dart:math' as math;
import 'dart:typed_data';

import 'package:flutter/services.dart';
import 'package:sherpa_onnx/sherpa_onnx.dart' as sherpa;
import 'package:flutter_riverpod/flutter_riverpod.dart';

import '../speech/deepseek_speech.dart';
import '../speech/voice_cloud.dart';
import '../state/streaming_asr_model_state.dart';
import '../state/voice_model_state.dart' show voiceModelPlatformProvider;
import '../state/voice_panel_state.dart';
import '../state/voice_settings.dart';
import '../state/connection_state.dart';
import '../state/hosts_state.dart';

import '../ui/chat/voice/voice_bridge.dart';
import '../voice/streaming_pcm.dart';
import '../voice/wav_pcm.dart';
import '../voice/yoyo_vad.dart';
import '../voiceprint/voiceprint_backup.dart';
import '../voiceprint/voiceprint_store.dart';
import '../voiceprint/voiceprint_verifier.dart';
import 'voice_recipe.dart';
import 'voice_recipe_backup.dart';
import 'voice_recipe_builtins.dart';
import 'voice_recipe_executor.dart';
import 'voice_assistant_tts.dart';
import 'voice_recipe_learner.dart';
import 'voice_recipe_store.dart';
import '../voice/streaming_asr.dart';
import '../voice/voice_model_assets.dart' show VoiceModelPaths;

class YoyoVoiceService {
  YoyoVoiceService(this._ref);

  static const MethodChannel channel = MethodChannel('dsh/yoyo_voice');

  final Ref _ref;
  final VoiceRecipeExecutor _executor = VoiceRecipeExecutor();
  final VoiceRecipeLearner _learner = VoiceRecipeLearner();
  final YoyoVadModel _vadModel = YoyoVadModel();
  late final VoiceprintVerifier _voiceprint = VoiceprintVerifier(store: _ref.read(voiceprintStoreProvider));
  /// 规则库缓存：每条语音都读一次磁盘会凭空多出几十到几百毫秒。
  VoiceRecipeBook? _bookCache;

  bool _started = false;
  /// 任务模式：耳机下说「任务模式」进入，连续对话不用再唤醒。
  bool _taskMode = false;
  /// 同一次唤醒内只核验一次声纹：第一句通过后，后续句子不再重复核验（防丢话）。
  bool _verifiedThisSession = false;
  int _run = 0;
  int _activeSession = 0;
  int _confirmSession = 0;
  Completer<void>? _learnCancel;
  YoyoVadSession? _vad;
  Timer? _phaseReset;

  void start() {
    if (_started) return;
    _started = true;
    channel.setMethodCallHandler(_handleCall);
    unawaited(_loadBook());
    // 备份先挂上：等 SSH 连上后自动合并；这里只实例化监听器。
    _ref.read(voiceRecipeBackupProvider);
    _ref.read(voiceprintBackupProvider);
  }

  void dispose() {
    _run++;
    _phaseReset?.cancel();
    _phaseReset = null;
    _learnCancel?.complete();
    _learnCancel = null;
    unawaited(_vad?.cancel());
    _vad = null;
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
      case 'dismissed':
        final args = call.arguments;
        final session = args is Map ? args['session'] : null;
        if (session is int && session > 0) _dismiss(session);
        return null;
      case 'woken':
        // 新的唤醒：下次录音重新做一次声纹核验。
        _verifiedThisSession = false;
        // 锁屏被系统冻结后通道经常是断的：趁着这次唤醒立刻探一次链路，
        // 断了就重连，别等服务器回合来调手机工具时才发现通道没连上。
        _kickRemoteLink();
        return null;
      case 'recordingStarted':
        final args = call.arguments;
        final session = args is Map ? args['session'] : null;
        if (session is int && session > 0) {
          _beginSession(session);
          unawaited(_startVad(session));
        }
        return null;
      case 'recordingFinished':
        final args = call.arguments;
        final session = args is Map ? args['session'] : null;
        if (session is int) unawaited(_finishVad(session));
        return null;
      case 'confirmListen':
        // S6 微信确认：复用 S3 的录音 + Silero VAD + 本地 SenseVoice，
        // 只返回识别文本，不执行规则、不上云、不触发声纹流程。
        final args = call.arguments;
        final maxMs = args is Map ? (args['maxMs'] as num?)?.toInt() : null;
        return _confirmListen((maxMs ?? 10000).clamp(1000, 15000).toInt());
      default:
        return null;
    }
  }

  Future<Map<String, Object?>> _confirmListen(int maxMs) async {
    final bridge = MethodChannelVoiceBridge();
    StreamSubscription<VoiceEvent>? events;
    YoyoVadSession? vad;
    try {
      final caps = await bridge.capabilities();
      if (!caps.recorder) return {'failure': 'voice_stt_unavailable'};
      final permission = await bridge.requestPermission();
      if (permission != VoicePermission.granted) return {'failure': 'microphone_permission'};

      final finished = Completer<YoyoVadEnd>();
      final session = ++_confirmSession;
      final localVad = YoyoVadSession(
        session: session,
        model: _vadModel,
        source: StreamingPcmSource.dictation,
        onEnd: (end) {
          if (!finished.isCompleted) finished.complete(end);
        },
      );
      vad = localVad;
      events = bridge.events.listen((event) {
        if (event is VoiceError && !finished.isCompleted) finished.complete(YoyoVadEnd.error);
      });
      await bridge.startRecorder(maxSeconds: (maxMs / 1000).ceil().clamp(1, 15).toInt());
      await localVad.start();
      final end = await finished.future.timeout(
        Duration(milliseconds: maxMs + 2500),
        onTimeout: () {
          unawaited(localVad.cancel());
          return YoyoVadEnd.noSpeech;
        },
      );
      if (end == YoyoVadEnd.error || end == YoyoVadEnd.cancelled) {
        await bridge.cancel();
        return {'failure': 'voice_stt_unavailable'};
      }
      final wav = await bridge.stop();
      if (wav == null || wav.isEmpty) return {'failure': 'voice_no_speech'};
      final local = await _transcribeLocal(wav);
      final text = local.text?.trim() ?? '';
      _log('wechat confirm: local=${text.isEmpty ? 'empty' : 'ok'} failure=${local.failure?.name ?? '-'}');
      if (text.isNotEmpty) return {'text': text};
      if (local.failure == _LocalAsrFailure.noSpeech) return {'failure': 'voice_no_speech'};
      return {'failure': 'voice_stt_unavailable'};
    } on Object {
      return {'failure': 'voice_stt_unavailable'};
    } finally {
      await events?.cancel();
      await vad?.cancel();
      await bridge.cancel();
    }
  }

  Future<void> _loadBook() async {
    try {
      _bookCache = await _ref.read(voiceRecipeStoreProvider).load();
    } on Object {
      _bookCache = null;
    }
  }

  /// 唤醒时催一下远端链路：connected 时做一次快速探活，断了立即重连。
  void _kickRemoteLink() {
    unawaited(() async {
      try {
        final host = _ref.read(activeHostProvider);
        if (host.kind != HostKind.ssh) return;
        final link = _ref.read(hostLinkProvider(host));
        if (link == null) return;
        link.kick();
        _log('wake: kicked remote link');
      } on Object catch (error) {
        _log('wake: link kick failed ${error.runtimeType}');
      }
    }());
  }

  void _cancel(int session) {
    // 原生每次录音的 session 单调递增；旧 session 的取消不能停掉新一轮。
    if (session != _activeSession) return;
    _taskMode = false;
    _verifiedThisSession = false;
    _activeSession = 0;
    _run++;
    _learnCancel?.complete();
    _learnCancel = null;
    _log('cancelled session=$session');
    unawaited(_vad?.cancel());
    _vad = null;
    _panel('已停止', detail: '这次语音没有继续。', phase: 'stopped');
  }

  /// 用户主动退出（面板「停止」或屏幕空白点按）：停 VAD、清掉语音阶段，
  /// 胶囊立即消失；不显示「已停止」。
  void _dismiss(int session) {
    if (session != _activeSession) return;
    // 点空白/面板停止/耳机断开：任务模式随之结束。
    _taskMode = false;
    _verifiedThisSession = false;
    _activeSession = 0;
    _run++;
    _learnCancel?.complete();
    _learnCancel = null;
    _log('dismissed session=$session');
    unawaited(_vad?.cancel());
    _vad = null;
    _phaseReset?.cancel();
    _phaseReset = null;
    if (_ref.read(yoyoVoicePhaseProvider) != '') {
      _ref.read(yoyoVoicePhaseProvider.notifier).setPhase('');
    }
  }

  /// 每次原生开录都是一轮新的语音：上一轮的本地识别或服务器回包
  /// 不能覆盖这一轮的面板，也不能把上一轮的文字补发出去。
  void _beginSession(int session) {
    final previous = _activeSession;
    if (session != previous) {
      _run++;
      _learnCancel?.complete();
      _learnCancel = null;
      _log('recording session=$session retired=$previous');
    }
    _activeSession = session;
    _panel('正在听…', detail: '说完停一下，最多 15 秒。', phase: 'listening');
  }

  Future<void> _startVad(int session) async {
    final old = _vad;
    _vad = null;
    if (old != null) await old.cancel();
    if (session != _activeSession) return;
    _log('vad start session=$session');
    final vad = YoyoVadSession(session: session, model: _vadModel, onEnd: (end) => _onVadEnd(session, end));
    _vad = vad;
    await vad.start();
  }

  Future<void> _finishVad(int session) async {
    final vad = _vad;
    _vad = null;
    if (vad != null && vad.session == session) await vad.cancel();
  }

  Future<void> _onVadEnd(int session, YoyoVadEnd end) async {
    if (session != _activeSession) return;
    _vad = null;
    _log('vad end session=$session reason=${end.name}');
    switch (end) {
      case YoyoVadEnd.speechEnd:
        _panel('识别中…', detail: '正在核对声纹并转成文字。', phase: 'recognizing');
        await _stopNative(session, deliver: true);
        break;
      case YoyoVadEnd.noSpeech:
        _panel('没有听到说话', detail: '再说一次，或靠近一点。', phase: 'error');
        await _stopNative(session, deliver: false);
        break;
      case YoyoVadEnd.cancelled:
        break;
      case YoyoVadEnd.error:
        // The native 15 s cap is still a safe fallback: no energy threshold,
        // just the recorder's own limit. The clip still passes the voiceprint.
        _panel('正在听…', detail: 'VAD 未就绪，最多 15 秒。', phase: 'listening');
        break;
    }
  }

  Future<void> _stopNative(int session, {required bool deliver}) async {
    try {
      await channel.invokeMethod<void>('stopRecording', {'session': session, 'deliver': deliver});
    } on Object {
      // The panel is gone; the recording will end at its own 15 s cap.
    }
  }

  Future<void> _onClip(int session, Uint8List wav) async {
    _log('clip session=$session bytes=${wav.length}');
    final run = ++_run;
    _activeSession = session;
    _learnCancel?.complete();
    _learnCancel = null;
    await _finishVad(session);
    if (wav.length <= 44) {
      _panel('没有录到声音', detail: '再说一次，或换到安静一点的地方。', phase: 'error');
      return;
    }
    // 声纹和识别并行跑：总耗时取两者最大值，而不是相加。
    final needsVerify = !_verifiedThisSession;
    final startedAt = DateTime.now();
    VoiceprintVerification? voice;
    Object? voiceError;
    final verifyFuture = needsVerify
        ? _voiceprint.verifyWav(wav).then<void>((v) { voice = v; }).catchError((Object e) { voiceError = e; })
        : Future<void>.value();
    final asrFuture = _transcribe(wav);
    _panel('识别中…', detail: needsVerify ? '正在识别（同时核对声纹）。' : '正在转成文字。', phase: 'recognizing');
    final String transcript;
    try {
      transcript = await asrFuture;
    } on Object catch (error) {
      if (run != _run) return;
      _panel('识别失败', detail: _asrError(error), phase: 'error');
      return;
    }
    if (run != _run) return;
    _log('perf asr=${
        DateTime.now().difference(startedAt).inMilliseconds}ms verify=$needsVerify');
    if (needsVerify) {
      await verifyFuture;
      if (run != _run) return;
      final decision = voice?.decision;
      if (voiceError != null) {
        // 声纹模型偶发失败不该把这次语音整个丢掉：放行并记录，安全边界靠首句核验。
        _log('voiceprint error, allow: $voiceError');
        _verifiedThisSession = true;
      } else if (decision == VoiceprintDecision.notEnrolled) {
        _verifiedThisSession = false;
      } else if (decision == VoiceprintDecision.owner) {
        _verifiedThisSession = true;
      } else if (decision == VoiceprintDecision.other) {
        final shortCommand = normalizeVoiceText(transcript).length <= 12;
        if (shortCommand) {
          _log('voiceprint other but short command (${voice?.score}/${voice?.threshold}), allow');
          _verifiedThisSession = true;
        } else {
          _panel('不是机主，已忽略', detail: '声纹和已录入的不匹配；这句话有两个人的声音可能较长。', phase: 'error');
          return;
        }
      } else {
        // tooShort / unavailable：识别已经有文字，先让命令执行，不再因为核验而丢话。
        _log('voiceprint ${decision?.name}, allow');
        _verifiedThisSession = true;
      }
      _log('perf verify=${
          DateTime.now().difference(startedAt).inMilliseconds}ms decision=${decision?.name}');
    }
    final heard = transcript.trim();
    final text = normalizeVoiceText(heard);
    if (text.isEmpty) {
      _panel('没有识别到文字', detail: '再说一次。', phase: 'error');
      return;
    }
    if (_taskMode && _isTaskModeEnd(text)) {
      await _leaveTaskMode();
      return;
    }
    if (!_taskMode && _isTaskModeEnter(text)) {
      await _enterTaskMode();
      return;
    }
    _panel('识别：${_short(heard, 88)}', detail: '正在匹配规则…', phase: 'matching');

    final store = _ref.read(voiceRecipeStoreProvider);
    final VoiceRecipeBook book;
    try {
      book = _bookCache ?? await store.load();
      _bookCache = book;
    } on Object catch (error) {
      if (run != _run) return;
      _panel('读取规则失败', detail: _short(_describe(error), 120), phase: 'error');
      return;
    }
    if (run != _run) return;
    final stored = book[text];
    // 顺序：完全一致的旧规则 → 参数化模板（云端学来的相似句式）→ 内置规则 → 云端。
    final match = stored != null
        ? VoiceRecipeMatch(stored, learned: true)
        : (book.matchParametric(text) ?? matchBuiltinVoiceRecipe(text));

    _log('perf match=${match != null ? (match.learned ? 'learned' : 'builtin') : 'none'} total=${DateTime.now().difference(startedAt).inMilliseconds}ms');
    if (match != null) {
      final label = match.parametric
          ? '模板规则'
          : (match.learned ? '学习规则' : '内置规则');
      // 彩光：本地执行不产生会话回合，单独告诉原生这轮语音正在操作手机。
      // 走 finally，取消、异常和降级到服务器时都会熄灭。
      await _setVoiceGlow(true);
      try {
        _panel('本地执行', detail: '“${_short(heard, 60)}”\n$label：${_callsSummary(match.recipe.calls)}', phase: 'executing');
        unawaited(VoiceAssistantTts.speakAcknowledgment());
        final result = await _executor.execute(match.recipe.calls);
        if (run != _run) return;
        if (result.ok) {
          _panel('本地执行', detail: _short(result.text, 200), phase: 'done');
          unawaited(VoiceAssistantTts.speakReply(result.text));
          return;
        }
        if (match.learned) {
          try {
            await store.removeKey(match.key);
            _bookCache = null;
            _ref.read(voiceRecipeBackupProvider).requestSync();
          } on Object {
            // 删除失败也继续降级：这一条这次仍然交给服务器。
          }
        }
        if (run != _run) return;
        _panel('本地执行失败', detail: '${_short(result.text, 120)}\n已把原文发给服务器。', phase: 'fallback');
        await _sendToServer(heard, run);
      } finally {
        await _setVoiceGlow(false);
        if (run == _run) await _afterTurnMaybeListen();
      }
      return;
    }

    await _sendToServer(heard, run);
    if (run == _run) await _afterTurnMaybeListen();
  }

  static bool _isTaskModeEnter(String text) {
    final t = text.replaceAll(RegExp(r'\s+'), '');
    return t == '任务模式' || t == '开启任务模式' || t == '进入任务模式' || t == '打开任务模式';
  }

  static bool _isTaskModeEnd(String text) {
    final t = text.replaceAll(RegExp(r'\s+'), '');
    return t.contains('任务结束') || t.contains('结束任务') || t.contains('退出任务模式') ||
        t == '退出任务' || t.contains('退出长对话') || t == '结束';
  }

  Future<void> _enterTaskMode() async {
    bool ok = false;
    try {
      ok = await channel.invokeMethod<bool>('taskModeEnter') ?? false;
    } on Object {
      ok = false;
    }
    if (!ok) {
      _panel('任务模式需要耳机', detail: '戴上耳机后再说一次「任务模式」。', phase: 'error');
      return;
    }
    _taskMode = true;
    _log('task mode entered');
    // 进入后立即开麦继续听，不用再叫悠悠。
    await Future<void>.delayed(const Duration(milliseconds: 350));
    final live = await _listenAgainInTaskMode();
    if (!live) {
      _taskMode = false;
      _panel('任务模式未开启', detail: '麦克风没有打开，再试一次。', phase: 'error');
    }
  }

  Future<void> _leaveTaskMode() async {
    _taskMode = false;
    try {
      await channel.invokeMethod<void>('taskModeExit');
    } on Object {
      // 原生面板不在也能退出。
    }
    _log('task mode left');
  }

  Future<bool> _listenAgainInTaskMode() async {
    if (!_taskMode) return false;
    try {
      return await channel.invokeMethod<bool>('listenAgain') ?? false;
    } on Object {
      return false;
    }
  }

  /// 本轮说完后：如果还在任务模式，等播报结束再自动开麦听下一句。
  Future<void> _afterTurnMaybeListen() async {
    if (!_taskMode) return;
    await VoiceAssistantTts.waitIdle();
    if (!_taskMode) return;
    final live = await _listenAgainInTaskMode();
    if (!live) _taskMode = false;
  }

  Future<void> _sendToServer(String original, int run) async {
    final connection = _ref.read(activeConnectionProvider).value;
    if (connection == null) {
      if (run == _run) _panel('无法发送', detail: '还没有连上主机。', phase: 'error');
      return;
    }
    // 语音产生的回合仍落在「语音助手」会话里，但不切走老板当前看的会话。
    _panel('已发送', detail: '“${_short(original, 60)}”\n等待会话回复学习配方…', phase: 'sent');
    // 纯问答不该先来一句“收到”：先等 0.9 秒，若助手已经开始念答案，
    // 说明它在回答；只有迟迟没有开口（多半在执行操作）才补一句应答。
    final sentAt = DateTime.now();
    var streamedSpeech = false;
    Timer? ackTimer;
    ackTimer = Timer(const Duration(milliseconds: 900), () {
      if (!streamedSpeech) unawaited(VoiceAssistantTts.speakAcknowledgment());
    });
    final cancel = Completer<void>();
    _learnCancel = cancel;
    VoiceRecipeLearnResult result;
    VoiceAssistantTts.beginStream();
    try {
      result = await _learner.request(
        connection.client,
        original,
        cancel: cancel,
        onSentence: (sentence) {
          if (!streamedSpeech) {
            _log('perf firstSentence=${DateTime.now().difference(sentAt).inMilliseconds}ms');
          }
          streamedSpeech = true;
          ackTimer?.cancel();
          unawaited(VoiceAssistantTts.speakSentence(sentence));
        },
      );
    } on Object catch (error) {
      if (run != _run) return;
      _panel('已发送', detail: '等回复失败：${_short(_describe(error), 120)}', phase: 'sent');
      return;
    } finally {
      ackTimer?.cancel();
      if (identical(_learnCancel, cancel)) _learnCancel = null;
    }
    if (run != _run) return;
    // 已经在流式念了就不再整套重念；没有流式（如配置/网络）才念最终回复。
    if (!streamedSpeech) unawaited(VoiceAssistantTts.speakReply(result.answer));
    final recipe = result.recipe;
    if (recipe != null) {
      try {
        await _ref.read(voiceRecipeStoreProvider).upsert(recipe);
        _bookCache = null;
        _ref.read(voiceRecipeBackupProvider).requestSync();
      } on Object catch (error) {
        if (run != _run) return;
        _panel('学习未保存', detail: _short(_describe(error), 120), phase: 'error');
        return;
      }
      if (run != _run) return;
      _panel(
        '已学习',
        detail: recipe.parametric
            ? '下次类似说法会在本地直接执行。'
            : '下次说「${recipe.text}」会在本地执行。',
        phase: 'learned',
      );
      return;
    }
    _panel('已发送', detail: result.error ?? (result.foundBlock ? '配方无效，没有学习。' : '回复里没有可学习的 dsh-recipe。'), phase: 'sent');
  }

  Future<String> _transcribe(Uint8List wav) async {
    // 先本地：SenseVoice 在主模型里，不依赖云端、离线可用。
    final local = await _transcribeLocal(wav);
    final text = local.text?.trim();
    if (text != null && text.isNotEmpty) return text;
    // 本地失败时才用云端；把本地原因留下，云端也失败时一起报，
    // 不再让「没有可用的云端识别」盖住真正的本地故障。
    try {
      return await _transcribeCloud(wav);
    } on Object catch (error) {
      throw _YoyoAsrError(local.failure, error);
    }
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

  /// Local recognition: the Chinese SenseVoice model in the on-device engine's
  /// rootfs first (it is the model the app's own 语音模型 setting downloads),
  /// then the smaller streaming decoder as a last resort. The failure reason is
  /// kept so the panel can say whether the main model is missing, nothing was
  /// heard, or decoding failed.
  Future<_LocalAsrResult> _transcribeLocal(Uint8List wav) async {
    final rate = wavSampleRate(wav);
    var pcm = wavPcm(wav);
    _log('local: wav=${wav.length} rate=${rate ?? -1} pcm=${pcm?.length ?? -1}');
    if (pcm == null || pcm.isEmpty) return const _LocalAsrResult.failure(_LocalAsrFailure.decodeFailed);
    if (rate != null) pcm = resample16k(pcm, rate);
    final offline = await _transcribeOffline(pcm);
    if (offline.text != null && offline.text!.trim().isNotEmpty) return offline;
    // The streaming model is English-only. If the main Chinese model is not
    // there, sending the clip through it produces noise, not a fallback.
    if (offline.failure == _LocalAsrFailure.noEngine || offline.failure == _LocalAsrFailure.modelMissing) {
      return offline;
    }
    final streaming = await _transcribeStreaming(pcm);
    if (streaming.text != null && streaming.text!.trim().isNotEmpty) return streaming;
    return _LocalAsrResult.failure(offline.failure ?? streaming.failure ?? _LocalAsrFailure.noSpeech);
  }

  /// SenseVoice (int8) from the engine's rootfs: offline, Chinese-first, and
  /// the model the person already downloaded in 语音设置.
  Future<_LocalAsrResult> _transcribeOffline(Uint8List pcm) async {
    sherpa.OfflineRecognizer? recognizer;
    try {
      sherpa.initBindings();
      final files = await _ref.read(voiceModelPlatformProvider).files();
      if (files == null) {
        _log('offline: no rootfs');
        return const _LocalAsrResult.failure(_LocalAsrFailure.noEngine);
      }
      final model = files.host('${VoiceModelPaths.recognizerDir}/model.int8.onnx');
      final tokens = files.host('${VoiceModelPaths.recognizerDir}/tokens.txt');
      if (!model.existsSync() || !tokens.existsSync()) {
        _log('offline: model missing model=${model.path} exists=${model.existsSync()} tokens=${tokens.existsSync()}');
        return const _LocalAsrResult.failure(_LocalAsrFailure.modelMissing);
      }
      final samples = Float32List(pcm.length ~/ 2);
      final bytes = ByteData.sublistView(pcm);
      for (var i = 0; i < samples.length; i++) {
        samples[i] = bytes.getInt16(i * 2, Endian.little) / 32768.0;
      }
      recognizer = sherpa.OfflineRecognizer(
        sherpa.OfflineRecognizerConfig(
          model: sherpa.OfflineModelConfig(
            senseVoice: sherpa.OfflineSenseVoiceModelConfig(
              model: model.path,
              language: 'zh',
              useInverseTextNormalization: true,
            ),
            tokens: tokens.path,
            numThreads: 2,
          ),
        ),
      );
      final stream = recognizer.createStream();
      stream.acceptWaveform(samples: samples, sampleRate: 16000);
      recognizer.decode(stream);
      final text = recognizer.getResult(stream).text.trim();
      _log('offline: text=$text');
      return text.isEmpty ? const _LocalAsrResult.failure(_LocalAsrFailure.noSpeech) : _LocalAsrResult.text(text);
    } catch (error) {
      _log('offline failed: $error');
      return const _LocalAsrResult.failure(_LocalAsrFailure.decodeFailed);
    } finally {
      recognizer?.free();
    }
  }

  /// The streaming decoder (small, realtime captions). Kept as a fallback for
  /// hosts whose rootfs has no SenseVoice model.
  Future<_LocalAsrResult> _transcribeStreaming(Uint8List pcm) async {
    StreamingAsr? asr;
    StreamSubscription<StreamingAsrEvent>? sub;
    try {
      final store = await _ref.read(streamingAsrModelStoreProvider.future);
      final model = await store.installed();
      _log('local: model=${model == null ? 'null' : (model.isSystem ? 'system' : model.encoder.split('/').last)}');
      if (model == null) return const _LocalAsrResult.failure(_LocalAsrFailure.modelMissing);
      asr = StreamingAsr();
      final finals = <String>[];
      var partials = 0;
      var lastPartial = '';
      sub = asr.events.listen((event) {
        final text = event.text.trim();
        if (text.isEmpty) return;
        if (event is StreamingAsrFinal) {
          finals.add(text);
        } else {
          partials++;
          lastPartial = text;
        }
      });
      await asr.start(model);
      _log('local: decoder started');
      const chunk = 3200; // 100 ms of 16 kHz PCM16.
      for (var at = 0; at < pcm.length; at += chunk) {
        final end = math.min(at + chunk, pcm.length);
        await asr.feed(Uint8List.sublistView(pcm, at, end));
      }
      await asr.stop(finalize: true);
      await Future<void>.delayed(const Duration(milliseconds: 300));
      _log('local: finals=${finals.length} partials=$partials last=${finals.isEmpty ? lastPartial : finals.last}');
      if (finals.isNotEmpty) return _LocalAsrResult.text(finals.last);
      return lastPartial.isEmpty
          ? const _LocalAsrResult.failure(_LocalAsrFailure.noSpeech)
          : _LocalAsrResult.text(lastPartial);
    } catch (error) {
      _log('local failed: $error');
      return const _LocalAsrResult.failure(_LocalAsrFailure.decodeFailed);
    } finally {
      await sub?.cancel();
      await asr?.dispose();
    }
  }

  void _log(String message) {
    unawaited(channel.invokeMethod<void>('log', message).then((_) {}, onError: (Object _) {}));
  }

  /// Edge glow while a local recipe drives the phone. It is separate from the
  /// session's running state: a local command has no turn, so the usual beam
  /// never sees one.
  Future<void> _setVoiceGlow(bool on) async {
    try {
      await channel.invokeMethod<void>('controlVoiceGlow', on);
    } on Object {
      // The activity may be gone; the phone tools still ran.
    }
  }

  void _panel(String status, {String detail = '', String phase = ''}) {
    // 胶囊和语音面板说同一件事：在听/本地完成由这里喂给实时活动。
    if (_ref.read(yoyoVoicePhaseProvider) != phase) {
      _ref.read(yoyoVoicePhaseProvider.notifier).setPhase(phase);
    }
    _phaseReset?.cancel();
    _phaseReset = null;
    final hold = switch (phase) {
      'done' || 'learned' => const Duration(seconds: 8),
      'error' || 'stopped' => const Duration(milliseconds: 1500),
      _ => null,
    };
    if (hold != null) {
      _phaseReset = Timer(hold, () {
        if (_ref.read(yoyoVoicePhaseProvider) == phase) {
          _ref.read(yoyoVoicePhaseProvider.notifier).setPhase('');
        }
      });
    }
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
    // 面板只说人话：去掉代码块、Markdown 记号；按“字”截断，避免把 emoji/汉字
    // 切成半个码点变成乱码。
    var flat = text
        .replaceAll(RegExp(r'```[\s\S]*?```'), ' ')
        .replaceAll(RegExp(r'`([^`\n]*)`'), r'$1')
        .replaceAllMapped(RegExp(r'\[([^\]]*)\]\([^)]*\)'), (m) => m.group(1) ?? ' ')
        .replaceAll(RegExp(r'https?://\S+'), ' ')
        .replaceAll(RegExp(r'^\s{0,3}#{1,6}\s*', multiLine: true), '')
        .replaceAll(RegExp(r'^\s*[-*+]\s+', multiLine: true), '')
        .replaceAll(RegExp(r'^\s*\d+[.)]\s+', multiLine: true), '')
        .replaceAll(RegExp(r'[*_~|>]+'), ' ')
        .replaceAll(RegExp(r'\s+'), ' ')
        .trim();
    final runes = flat.runes.toList();
    if (runes.length <= limit) return flat;
    return '${String.fromCharCodes(runes.take(limit))}…';
  }

  static String _describe(Object error) =>
      error.toString().replaceFirst(RegExp(r'^(?:DshRemoteException|Exception):\s*'), '');

  static String _asrError(Object error) {
    if (error is _YoyoAsrError) {
      final local = switch (error.local) {
        _LocalAsrFailure.noEngine ||
        _LocalAsrFailure.modelMissing => '主模型未就绪：本机引擎未连接或 SenseVoice 模型未下载。',
        _LocalAsrFailure.noSpeech => '没听清，再说一次。',
        _LocalAsrFailure.decodeFailed => '本地识别解码失败，再说一次；仍失败请重新下载主模型。',
        null => null,
      };
      if (local == null) return _cloudError(error.cloud);
      // 没听清就是这次没说话，别再补一段云端故障把话说复杂。
      if (error.local == _LocalAsrFailure.noSpeech) return local;
      return '$local\n云端也不可用：${_cloudError(error.cloud)}';
    }
    return _cloudError(error);
  }

  static String _cloudError(Object error) {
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
  /// 通知确认用：录一小段，然后用本机离线模型识别。
  /// 不走系统 SpeechRecognizer（依赖厂商云端，网络差时直接“网络连接失败”）。
  Future<String?> listenForConfirmation({Duration window = const Duration(seconds: 5)}) async {
    final bridge = MethodChannelVoiceBridge();
    try {
      await bridge.startRecorder(maxSeconds: window.inSeconds.clamp(2, 30));
      await Future<void>.delayed(window - const Duration(milliseconds: 400));
      final wav = await bridge.stop();
      if (wav == null || wav.isEmpty) {
        _log('confirm: no wav');
        return null;
      }
      final result = await _transcribeLocal(wav);
      _log('confirm: text=${result.text}');
      return result.text;
    } on Object catch (e) {
      _log('confirm error: $e');
      try {
        await bridge.cancel();
      } on Object {
        // 已经停了。
      }
      return null;
    }
  }

}

/// Why local recognition had no text. The panel shows the specific reason.
enum _LocalAsrFailure { noEngine, modelMissing, noSpeech, decodeFailed }

class _LocalAsrResult {
  const _LocalAsrResult.text(this.text) : failure = null;
  const _LocalAsrResult.failure(this.failure) : text = null;

  final String? text;
  final _LocalAsrFailure? failure;
}

/// Local failure plus the cloud error that followed it: the panel can name both
/// instead of reporting only "云端不可用" when the main model was the problem.
class _YoyoAsrError implements Exception {
  const _YoyoAsrError(this.local, this.cloud);

  final _LocalAsrFailure? local;
  final Object cloud;

}

final yoyoVoiceServiceProvider = Provider<YoyoVoiceService>((ref) {
  final service = YoyoVoiceService(ref);
  ref.onDispose(service.dispose);
  return service;
});
