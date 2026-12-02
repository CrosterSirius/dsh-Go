// Keeps the app alive while a remote link is open: the SSH transport and the phone
// gateway it publishes do not answer once Android freezes the process (screen off).

import 'package:flutter/services.dart';

const _channel = MethodChannel('dsh/app');
int _links = 0;

/// Adds (or removes) one open link; the foreground service runs only while any is open.
Future<void> linkKeepAlive(bool open) async {
  final next = open ? _links + 1 : (_links > 0 ? _links - 1 : 0);
  final changed = next > 0 != (_links > 0);
  _links = next;
  if (!changed) return;
  try {
    await _channel.invokeMethod<void>('linkKeepAlive', next > 0);
  } catch (_) {
    // Older hosts/embedders without the channel simply keep the old behaviour.
  }
}
