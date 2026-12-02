// 语音配方的 SSH 备份：连上 SSH 主机后，用 dartssh2 的 SFTP 拉取/上传
// /root/projects/ai-auto-phone/voice-recipes/{deviceId}.json。
//
// 合并按 updatedAt 较新覆盖；同一时间以本地为准。远端文件不存在时上传本地，
// 远端解析失败时保留本地并以本地覆盖（不再把坏文件当作有效数据）。

import 'dart:async';
import 'dart:convert';
import 'dart:typed_data';

import 'package:dartssh2/dartssh2.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';

import '../remote/ssh/ssh_link.dart';
import '../state/connection_state.dart';
import '../state/hosts_state.dart';
import 'voice_recipe.dart';
import 'voice_recipe_store.dart';

class VoiceRecipeBackup {
  VoiceRecipeBackup(this._ref, {VoiceRecipeStore? store}) : _store = store ?? VoiceRecipeStore() {
    _ref.listen(activeHostProvider, (_, host) => _watch(host), fireImmediately: true);
  }

  static const remoteDir = '/root/projects/ai-auto-phone/voice-recipes';

  final Ref _ref;
  final VoiceRecipeStore _store;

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

  /// 学习/删除规则后调用；没连 SSH 时什么也不做，下次连上再合并。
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
      // 网络或 SFTP 失败：保留本地规则，下一次连接/学习后再合并。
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
      final local = await _store.load();
      final remote = VoiceRecipeBook.fromJson(remoteText);
      final merged = mergeVoiceRecipeBooks(local, remote);
      final latest = await _store.load();
      final combined = mergeVoiceRecipeBooks(latest, merged.book).book;
      if (merged.changed) await _store.save(combined);
      final wanted = combined.encode();
      if (remoteText != wanted && (combined.length > 0 || remoteText != null)) {
        await _write(sftp, path, wanted);
      }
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
      final bytes = await file.readBytes();
      return utf8.decode(bytes, allowMalformed: true);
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

final voiceRecipeBackupProvider = Provider<VoiceRecipeBackup>(
  (ref) => VoiceRecipeBackup(ref, store: ref.watch(voiceRecipeStoreProvider)),
);
