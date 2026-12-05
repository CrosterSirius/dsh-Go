// The live activity (native: android/.../notify/LiveActivity.kt): one ongoing
// notification Android 16 promotes to a Live Update — the status bar chip, the
// top of the shade, the lock screen — and HyperOS, ColorOS and MagicOS draw in
// their islands.
//
// What it says is the pet's mood (pet_mood.dart) put into words, from the same
// reducer, so the island and the pet never disagree; it shows the pet's own
// picture for that state. Phone control is added natively and outranks this.
//
// 空闲时不占胶囊（老板 2026-12-05 定的）：只有叫醒、干活、等你、操控手机、
// 完成或失败时才有内容。
//
// | 状态 | 胶囊 | 正文 |
// |---|---|---|
// | 在听 | 在听 | 你说，我听着 |
// | 想 / 干活 / 帮手 / 整理 | 计时 | 标题 + 手上忙着呢/先想一下… |
// | 等你点头 / 等你一句 | 等你… | 标题 + 有一步要你同意/有个问题想问你 |
// | 完成 | 搞定啦 | 这轮收工（原生补用时） |
// | 失败 | 没办成 | 点开看看怎么回事 |

import 'package:flutter/foundation.dart';

import '../l10n/l10n.dart';
import '../pets/pet_mood.dart';
import '../pets/pet_state.dart';
import 'chat_alerts.dart' show alertTitle;

enum LiveKind { listening, running, waiting, done, failed }

/// What the live activity says. Equal values are not pushed again.
@immutable
class LiveActivity {
  const LiveActivity({
    required this.kind,
    required this.title,
    required this.text,
    required this.chip,
    required this.publicText,
    required this.mood,
    this.since,
    this.target,
    this.eventId,
  });

  final LiveKind kind;

  /// The conversation's title, masked. 在听 / 本地完成时是「悠悠」。
  final String title;
  final String text;

  /// A word or two for the chip and the island.
  final String chip;

  /// The lock screen's line when it hides sensitive content.
  final String publicText;

  /// The pet state whose picture goes with it. 在听用 idle，原生换成歪头帧。
  final PetStateName mood;

  /// When the run started: the chip counts up from it; 完成时原生用它算用时。
  final DateTime? since;

  /// The conversation a tap opens.
  final PetTarget? target;

  /// The request it waits on.
  final String? eventId;

  Map<String, Object?> toMap() => {
    'kind': kind.name,
    'title': title,
    'text': text,
    'chip': chip,
    'publicText': publicText,
    'mood': mood.name,
    'sinceMs': ?since?.millisecondsSinceEpoch,
    if (target case final target?) ...target.toMap(),
    'eventId': ?eventId,
  };

  @override
  bool operator ==(Object other) =>
      other is LiveActivity &&
      other.kind == kind &&
      other.title == title &&
      other.text == text &&
      other.chip == chip &&
      other.publicText == publicText &&
      other.mood == mood &&
      other.since == since &&
      other.target == target &&
      other.eventId == eventId;

  @override
  int get hashCode => Object.hash(
    kind,
    title,
    text,
    chip,
    publicText,
    mood,
    since,
    target,
    eventId,
  );

  @override
  String toString() => 'LiveActivity(${kind.name} "$title" · $text)';
}

/// What the live activity shows for [pet] (the global pet state); null: nothing.
///
/// [listening] is the voice panel with the microphone open; it only takes the
/// capsule when nothing else needs it (手机操控/等你/干活都优先于它).
/// [voiceDone] is a local voice command that finished without a conversation:
/// a short 「搞定啦」rather than a conversation's completion.
///
/// [titles] holds the titles of conversations seen running (unmasked), so a
/// finished one keeps its name for its moment. [starts] holds the earliest
/// start seen for each running conversation, so a completion can show its
/// duration after the run is gone. [showDone] / [showFailed] follow the
/// 「一轮完成」 / 「出错或被停下」 notification switches.
LiveActivity? liveActivityOf({
  required PetState pet,
  required List<PetRun> runs,
  required List<PetPending> pending,
  PetFocus? focus,
  Map<PetTarget, String> titles = const {},
  Map<PetTarget, DateTime> starts = const {},
  bool listening = false,
  bool voiceDone = false,
  bool showDone = true,
  bool showFailed = true,
}) {
  final l10n = appL10n;
  final roots = {for (final r in runs) PetTarget(r.host, r.root)};
  final running = roots.isNotEmpty;
  // 空闲不占胶囊：没有在跑的、没有等待、没有在听、没有完成，就什么都不显示。
  final target =
      pet.target ??
      pending.firstOrNull?.target ??
      (running ? roots.first : null);

  String? titleOf(PetTarget t) {
    var title = titles[t];
    for (final r in runs) {
      final runTitle = r.title;
      if (r.host == t.host &&
          r.root == t.sessionId &&
          runTitle != null &&
          runTitle.trim().isNotEmpty) {
        title = runTitle;
        break;
      }
    }
    final focusedTitle = focus?.title;
    if (focus?.target == t &&
        focusedTitle != null &&
        focusedTitle.trim().isNotEmpty) {
      title = focusedTitle;
    }
    return title;
  }

  DateTime? started(PetTarget t) {
    DateTime? first;
    for (final r in runs) {
      final since = r.since;
      if (r.host != t.host || r.root != t.sessionId || since == null) continue;
      if (first == null || since.isBefore(first)) first = since;
    }
    return first;
  }

  // More conversations than the one it names: 「· 3 个在跑」.
  String counted(String line) =>
      roots.length > 1 ? '$line · ${l10n.liveRunsCount(roots.length)}' : line;

  // 等你：需要你动手的事，优先于干活和在听。
  if (target != null && pet.state == PetStateName.notification) {
    final request =
        pending.where((p) => p.target == target).firstOrNull ??
        pending.firstOrNull;
    if (request != null) {
      final question = request.question ?? false;
      return LiveActivity(
        kind: LiveKind.waiting,
        title: alertTitle(titleOf(target)),
        text: counted(
          question ? l10n.liveWaitingQuestion : l10n.liveWaitingApproval,
        ),
        chip: question ? l10n.liveChipQuestion : l10n.liveChipApproval,
        publicText: l10n.livePublicWaiting,
        mood: pet.state,
        target: target,
        eventId: request.key,
      );
    }
  }

  // 干活：标题 + 计时 + 当前一步；多个对话时带 「· N 个在跑」。
  final working = switch (pet.state) {
    PetStateName.thinking ||
    PetStateName.working ||
    PetStateName.juggling ||
    PetStateName.sweeping => true,
    _ => false,
  };
  if (target != null && (running || working)) {
    final text = switch (pet.state) {
      PetStateName.juggling => l10n.liveJuggling,
      PetStateName.sweeping => l10n.liveSweeping,
      PetStateName.working => l10n.liveWorking,
      _ => l10n.liveThinking,
    };
    final mood = pet.state == PetStateName.notification
        ? PetStateName.working
        : pet.state;
    return LiveActivity(
      kind: LiveKind.running,
      title: alertTitle(titleOf(target)),
      text: counted(text),
      chip: l10n.liveChipWorking,
      publicText: l10n.livePublicRunning,
      mood: mood,
      since: started(target),
      target: target,
    );
  }

  // 在听：只在上面都没有时占胶囊；语音面板本身负责显示录音状态。
  if (listening) {
    return LiveActivity(
      kind: LiveKind.listening,
      title: l10n.liveListeningTitle,
      text: l10n.liveListeningText,
      chip: l10n.liveChipListening,
      publicText: l10n.livePublicListening,
      mood: PetStateName.idle,
    );
  }

  // 本地快命令：没有会话，也不需要「干活」一闪，直接「搞定啦」。
  if (voiceDone) {
    return LiveActivity(
      kind: LiveKind.done,
      title: l10n.liveListeningTitle,
      text: l10n.liveDone,
      chip: l10n.liveChipDone,
      publicText: l10n.livePublicDone,
      mood: PetStateName.attention,
    );
  }

  // 完成 / 失败：尾音；新任务或新唤醒会立刻顶掉。
  if (target != null) {
    if (pet.state == PetStateName.attention && showDone) {
      return LiveActivity(
        kind: LiveKind.done,
        title: alertTitle(titleOf(target)),
        text: l10n.liveDone,
        chip: l10n.liveChipDone,
        publicText: l10n.livePublicDone,
        mood: PetStateName.attention,
        since: starts[target] ?? started(target),
        target: target,
      );
    }
    if (pet.state == PetStateName.error && showFailed) {
      return LiveActivity(
        kind: LiveKind.failed,
        title: alertTitle(titleOf(target)),
        text: l10n.liveFailed,
        chip: l10n.liveChipFailed,
        publicText: l10n.livePublicFailed,
        mood: PetStateName.error,
        target: target,
      );
    }
  }
  return null;
}

/// Remembers titles from [runs] and then the current [focus], newest last,
/// keeping at most [max].
void learnLiveTitles(
  Map<PetTarget, String> titles,
  List<PetRun> runs, {
  PetFocus? focus,
  int max = 32,
}) {
  for (final r in runs) {
    final title = r.title;
    if (title == null || title.trim().isEmpty) continue;
    final key = PetTarget(r.host, r.root);
    titles.remove(key);
    titles[key] = title;
  }
  final focusedTitle = focus?.title;
  if (focus != null && focusedTitle != null && focusedTitle.trim().isNotEmpty) {
    titles.remove(focus.target);
    titles[focus.target] = focusedTitle;
  }
  while (titles.length > max) {
    titles.remove(titles.keys.first);
  }
}

/// Remembers when each running conversation started (the earliest run under
/// that root), so a completion can still say how long it took after the run is
/// gone. Conversations that already have a start keep it until they run again.
void learnLiveStarts(
  Map<PetTarget, DateTime> starts,
  List<PetRun> runs, {
  int max = 32,
}) {
  final current = <PetTarget, DateTime>{};
  for (final r in runs) {
    final since = r.since;
    if (since == null) continue;
    final key = PetTarget(r.host, r.root);
    final old = current[key];
    if (old == null || since.isBefore(old)) current[key] = since;
  }
  for (final entry in current.entries) {
    starts.remove(entry.key);
    starts[entry.key] = entry.value;
  }
  while (starts.length > max) {
    starts.remove(starts.keys.first);
  }
}
