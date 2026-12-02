// SFTP backup for the speaker profile: pull on SSH connect, push after every
// change. A newer remote profile wins (same rule as the recipe backup). Only
// the embeddings JSON is transferred; the enrolment audio is never saved.

import 'dart:async';
import 'dart:convert';
import 'dart:typed_data';

import 'package:dartssh2/dartssh2.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';

import '../remote/ssh/ssh_link.dart';
import '../state/connection_state.dart';
import '../state/hosts_state.dart';
import 'voiceprint.dart';
import 'voiceprint_store.dart';

class VoiceprintBackup {
  VoiceprintBackup(this._ref, {VoiceprintStore? store}) : _store = store ?? VoiceprintStore() {
    _ref.listen(activeHostProvider, (_, host) => _watch(host), fireImmediately: true);
  }

  static const remoteDir = '/root/projects/ai-auto-phone/voiceprints';

  final Ref _ref;
  final VoiceprintStore _store;

  ProviderSubscription<AsyncValue<HostLinkStatus>>? _statusSub;
  HostRef _host = HostRef.local;
  bool _connected = false;
  bool _syncing = false;
  bool _again = false;

  void _watch(HostRef host) {
    _host = host;
    _connected = false;
    _statusSub?.close();
    _statusSub = null;
    if (host.kind != HostKind.ssh) return;
    _statusSub = _ref.listen(hostLinkStatusProvider(host), (_, async) {
      final status = async.value;
      if (status == null || !status.isConnected) {
        _connected = false;
        return;
      }
      final was = _connected;
      _connected = true;
      if (!was) unawaited(sync());
    }, fireImmediately: true);
    if (_connected) unawaited(sync());
  }

  void requestSync() {
    if (!_connected || _host.kind != HostKind.ssh) return;
    unawaited(sync());
  }

  Future<void> sync() async {
    if (_syncing) {
      _again = true;
      return;
    }
    _syncing = true;
    try {
      await _syncOnce();
    } on Object {
      // Keep the local profile; the next change/connection retries.
    } finally {
      _syncing = false;
      if (_again) {
        _again = false;
        unawaited(sync());
      }
    }
  }

  Future<void> _syncOnce() async {
    final host = _host;
    if (host.kind != HostKind.ssh || !_connected) return;
    final link = _ref.read(hostLinkProvider(host));
    if (link is! SshHostLink) return;
    final sftp = await link.openSftp();
    if (sftp == null) return;
    try {
      final id = await _store.deviceId();
      final path = '$remoteDir/$id.json';
      final remoteText = await _read(sftp, path);
      final remote = remoteText == null ? null : VoiceprintProfile.fromJson(remoteText);
      final local = await _store.load();
      if (remote != null && remote.updatedAt > local.updatedAt) await _store.save(remote);
      final latest = await _store.load();
      final want = latest.encode();
      final upload = remoteText != want && (latest.updatedAt > 0 || latest.enrolled);
      if (upload) await _write(sftp, path, want);
    } finally {
      await sftp.close();
    }
  }

  Future<String?> _read(SftpClient sftp, String path) async {
    final SftpFileAttrs attrs;
    try {
      attrs = await sftp.stat(path);
    } on Object {
      return null;
    }
    if ((attrs.size ?? 0) > 1 << 20) return null;
    final file = await sftp.open(path);
    try {
      return utf8.decode(await file.readBytes(), allowMalformed: true);
    } finally {
      await file.close();
    }
  }

  Future<void> _write(SftpClient sftp, String path, String text) async {
    await _ensureDir(sftp, remoteDir);
    final temp = '$path.tmp';
    final file = await sftp.open(
      temp,
      mode: SftpFileOpenMode.create | SftpFileOpenMode.write | SftpFileOpenMode.truncate,
    );
    try {
      await file.writeBytes(Uint8List.fromList(utf8.encode(text)));
    } finally {
      await file.close();
    }
    await sftp.rename(temp, path);
  }

  Future<void> _ensureDir(SftpClient sftp, String path) async {
    var current = '';
    for (final part in path.split('/').where((part) => part.isNotEmpty)) {
      current += '/$part';
      try {
        await sftp.stat(current);
      } on Object {
        await sftp.mkdir(current);
      }
    }
  }
}

final voiceprintBackupProvider = Provider<VoiceprintBackup>(
  (ref) => VoiceprintBackup(ref, store: ref.watch(voiceprintStoreProvider)),
);
