// The live activity in words (lib/notify/live_activity.dart): the pet's mood,
// the conversation it names, the chip, the voice panel's listening, and when it
// says nothing.

import 'package:dsh_app/notify/live_activity.dart';
import 'package:dsh_app/notify/notify_channel.dart';
import 'package:dsh_app/pets/pet_mood.dart';
import 'package:dsh_app/pets/pet_state.dart';
import 'package:dsh_app/state/hosts_state.dart';
import 'package:flutter_test/flutter_test.dart';

const _local = HostRef.local;
const _ssh = HostRef.ssh('lab');
final _t0 = DateTime(2026, 11, 1, 9);

PetRun _run(
  String id, {
  HostRef host = _local,
  String? root,
  bool subagent = false,
  int at = 0,
  String? title,
}) => PetRun(
  host,
  id,
  root: root,
  subagent: subagent,
  since: _t0.add(Duration(seconds: at)),
  title: title,
);

PetState _pet(
  PetStateName state, {
  PetTarget? target,
  bool foreground = false,
}) => PetState(
  state: state,
  target: target,
  foreground: foreground,
  packId: 'deepy',
);

void main() {
  const a = PetTarget(_local, 'a');

  test('nothing runs, waits or listens: nothing to show (no 在线 capsule)', () {
    expect(
      liveActivityOf(
        pet: _pet(PetStateName.idle),
        runs: const [],
        pending: const [],
      ),
      isNull,
    );
    expect(
      liveActivityOf(
        pet: _pet(PetStateName.sleeping, target: a),
        runs: const [],
        pending: const [],
      ),
      isNull,
    );
  });

  test('a run names its conversation and counts from its start', () {
    final live = liveActivityOf(
      pet: _pet(PetStateName.working, target: a),
      runs: [
        _run('a', at: 5, title: '修登录页'),
        _run('sub', root: 'a', subagent: true, at: 2),
      ],
      pending: const [],
    )!;
    expect(live.kind, LiveKind.running);
    expect(live.title, '修登录页');
    expect(live.text, '手上忙着呢');
    expect(live.chip, '在忙');
    expect(live.publicText, '悠悠在忙');
    expect(live.mood, PetStateName.working);
    // The subagent started first: the conversation has been at it since then.
    expect(live.since, _t0.add(const Duration(seconds: 2)));
    expect(live.target, a);
  });

  test('other conversations running are counted, across hosts', () {
    final live = liveActivityOf(
      pet: _pet(PetStateName.thinking, target: a),
      runs: [
        _run('a', title: 'A'),
        _run('b'),
        _run('c', host: _ssh),
      ],
      pending: const [],
    )!;
    expect(live.text, '先想一下… · 3 个在跑');
  });

  test('titles are masked, and an untitled one says so', () {
    final secret = liveActivityOf(
      pet: _pet(PetStateName.working, target: a),
      runs: [_run('a', title: '部署 sk-abcdefghijklmnopqrstuvwxyz0123')],
      pending: const [],
    )!;
    expect(secret.title, isNot(contains('qrstuvwxyz0123')));
    final untitled = liveActivityOf(
      pet: _pet(PetStateName.working, target: a),
      runs: [_run('a')],
      pending: const [],
    )!;
    expect(untitled.title, isNotEmpty);
  });

  test('a waiting request says which kind and carries its event', () {
    final approval = liveActivityOf(
      pet: _pet(PetStateName.notification, target: a),
      runs: [_run('a', title: 'A')],
      pending: [const PetPending(host: _local, sessionId: 'a', key: 'e1')],
    )!;
    expect(approval.kind, LiveKind.waiting);
    expect(approval.text, '有一步要你同意');
    expect(approval.chip, '等你点头');
    expect(approval.publicText, '悠悠在等你');
    expect(approval.eventId, 'e1');
    expect(approval.since, isNull);

    final question = liveActivityOf(
      pet: _pet(PetStateName.notification, target: a),
      runs: [_run('a', title: 'A')],
      pending: [
        const PetPending(
          host: _local,
          sessionId: 'a',
          key: 'q1',
          question: true,
        ),
      ],
    )!;
    expect(question.chip, '等你一句');
    expect(question.text, '有个问题想问你');
    expect(question.eventId, 'q1');
  });

  test('done shows 搞定啦, keeps the start for its duration, and no longer waits for background', () {
    final titles = {a: '修登录页'};
    final starts = {a: _t0.add(const Duration(seconds: 10))};
    final done = liveActivityOf(
      pet: _pet(PetStateName.attention, target: a, foreground: true),
      runs: const [],
      pending: const [],
      titles: titles,
      starts: starts,
    )!;
    expect(done.kind, LiveKind.done);
    expect(done.title, '修登录页');
    expect(done.text, '这轮收工');
    expect(done.chip, '搞定啦');
    expect(done.publicText, '悠悠搞定啦');
    expect(done.since, starts[a]);

    final failed = liveActivityOf(
      pet: _pet(PetStateName.error, target: a),
      runs: const [],
      pending: const [],
      titles: titles,
    )!;
    expect(failed.kind, LiveKind.failed);
    expect(failed.text, '点开看看怎么回事');
    expect(failed.chip, '没办成');
    expect(failed.since, isNull);

    expect(
      liveActivityOf(
        pet: _pet(PetStateName.attention, target: a),
        runs: const [],
        pending: const [],
        showDone: false,
      ),
      isNull,
    );
    expect(
      liveActivityOf(
        pet: _pet(PetStateName.error, target: a),
        runs: const [],
        pending: const [],
        showFailed: false,
      ),
      isNull,
    );
    // Another conversation still runs: working outranks the finished one.
    final other = liveActivityOf(
      pet: _pet(PetStateName.attention, target: a),
      runs: [_run('b', title: 'B')],
      pending: const [],
    )!;
    expect(other.kind, LiveKind.running);
  });

  test('listening fills the capsule only when nothing else needs it', () {
    final listening = liveActivityOf(
      pet: _pet(PetStateName.idle),
      runs: const [],
      pending: const [],
      listening: true,
    )!;
    expect(listening.kind, LiveKind.listening);
    expect(listening.title, '悠悠');
    expect(listening.text, '你说，我听着');
    expect(listening.chip, '在听');
    expect(listening.publicText, '悠悠在听你说话');
    expect(listening.target, isNull);
    expect(listening.since, isNull);

    // Working outranks listening.
    final working = liveActivityOf(
      pet: _pet(PetStateName.working, target: a),
      runs: [_run('a', title: 'A')],
      pending: const [],
      listening: true,
    )!;
    expect(working.kind, LiveKind.running);

    // Listening outranks a lingering completion.
    final afterDone = liveActivityOf(
      pet: _pet(PetStateName.attention, target: a),
      runs: const [],
      pending: const [],
      listening: true,
    )!;
    expect(afterDone.kind, LiveKind.listening);
  });

  test('a local voice command finishes with 搞定啦 without a conversation', () {
    final done = liveActivityOf(
      pet: _pet(PetStateName.idle),
      runs: const [],
      pending: const [],
      voiceDone: true,
    )!;
    expect(done.kind, LiveKind.done);
    expect(done.title, '悠悠');
    expect(done.text, '这轮收工');
    expect(done.chip, '搞定啦');
    expect(done.target, isNull);

    // A run still outranks it.
    final working = liveActivityOf(
      pet: _pet(PetStateName.working, target: a),
      runs: [_run('a', title: 'A')],
      pending: const [],
      voiceDone: true,
    )!;
    expect(working.kind, LiveKind.running);
  });

  test('start memory keeps the earliest start and feeds the done duration', () {
    final starts = <PetTarget, DateTime>{};
    learnLiveStarts(starts, [
      _run('a', at: 8),
      _run('sub', root: 'a', subagent: true, at: 3),
    ]);
    expect(starts[a], _t0.add(const Duration(seconds: 3)));

    // A new run replaces the old start.
    learnLiveStarts(starts, [_run('a', at: 20)]);
    expect(starts[a], _t0.add(const Duration(seconds: 20)));

    // No run now: the last start is kept for the terminal state.
    learnLiveStarts(starts, const []);
    expect(starts[a], _t0.add(const Duration(seconds: 20)));
    final done = liveActivityOf(
      pet: _pet(PetStateName.attention, target: a),
      runs: const [],
      pending: const [],
      titles: {a: 'A'},
      starts: starts,
    )!;
    expect(done.since, _t0.add(const Duration(seconds: 20)));
  });

  test('titles are remembered from runs, newest kept', () {
    final titles = <PetTarget, String>{};
    learnLiveTitles(titles, [
      _run('a', title: 'A'),
      _run('sub', root: 'a', subagent: true, title: 'A'),
      _run('b'),
    ]);
    expect(titles, {a: 'A'});
    learnLiveTitles(titles, [
      for (var i = 0; i < 40; i++) _run('s$i', title: 'S$i'),
    ], max: 32);
    expect(titles.length, 32);
    expect(titles.containsKey(a), isFalse);
    expect(titles[const PetTarget(_local, 's39')], 'S39');
  });

  test(
    'the push carries the pet and the conversation the way native reads it',
    () {
      final live = liveActivityOf(
        pet: _pet(PetStateName.working, target: a),
        runs: [_run('a', title: 'A')],
        pending: const [],
      )!;
      final map = LivePush(
        enabled: true,
        packId: 'deepy',
        activity: live,
      ).toMap();
      expect(map['enabled'], true);
      expect(map['packId'], 'deepy');
      final activity = map['activity']! as Map<String, Object?>;
      expect(activity['kind'], 'running');
      expect(activity['mood'], 'working');
      expect(activity['sessionId'], 'a');
      expect(activity['host'], _local.encode());
      expect(activity['sinceMs'], _t0.millisecondsSinceEpoch);
      expect(const LivePush(enabled: false).toMap(), {'enabled': false});
    },
  );

  test('listening pushes without a session and with its own kind', () {
    final live = liveActivityOf(
      pet: _pet(PetStateName.idle),
      runs: const [],
      pending: const [],
      listening: true,
    )!;
    final map = live.toMap();
    expect(map['kind'], 'listening');
    expect(map['title'], '悠悠');
    expect(map['chip'], '在听');
    expect(map['mood'], 'idle');
    expect(map.containsKey('sessionId'), isFalse);
    expect(map.containsKey('sinceMs'), isFalse);
  });
}
