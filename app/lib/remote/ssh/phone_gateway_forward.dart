import 'dart:async';
import 'dart:io';
import 'dart:typed_data';

import 'ssh_transport.dart';

/// Publishes the phone's MCP gateway on the SSH host's loopback.
///
/// The server side listens on `127.0.0.1:[port]`; every channel it accepts is
/// piped to the gateway on this phone at `127.0.0.1:[localPort]`. Closing the
/// forward cancels the server listener and ends the accepted channels, so one
/// forward lives exactly as long as one SSH transport.
class PhoneGatewayForward {
  PhoneGatewayForward._(this._forward, this.localPort);

  /// The port the app claims on every SSH host.
  static const int remotePort = 8787;

  /// The port the built-in phone gateway listens on.
  static const int gatewayPort = 8787;

  final RemoteForward _forward;
  final int localPort;
  final _pipes = <_GatewayPipe>{};
  StreamSubscription<TunnelChannel>? _channels;
  bool _closed = false;

  /// Asks [forwarder] for the server listener and starts piping its channels.
  static Future<PhoneGatewayForward> start(
    SshRemoteForwarder forwarder, {
    int port = remotePort,
    int localPort = gatewayPort,
  }) async {
    final forward = await forwarder.forwardRemote('127.0.0.1', port);
    final gateway = PhoneGatewayForward._(forward, localPort);
    gateway._channels = forward.channels.listen(gateway._accept);
    return gateway;
  }

  void _accept(TunnelChannel channel) {
    if (_closed) {
      channel.destroy();
      return;
    }
    unawaited(_pipe(channel));
  }

  Future<void> _pipe(TunnelChannel channel) async {
    final Socket socket;
    try {
      socket = await Socket.connect(InternetAddress.loopbackIPv4, localPort, timeout: const Duration(seconds: 5));
    } catch (_) {
      // Nothing listens on the phone: the server side sees a closed channel.
      channel.destroy();
      return;
    }
    if (_closed) {
      socket.destroy();
      channel.destroy();
      return;
    }
    _pipes.add(_GatewayPipe(channel, socket, _pipes.remove));
  }

  /// Stops the server listener; accepted connections end with it.
  void close() {
    if (_closed) return;
    _closed = true;
    unawaited(_channels?.cancel());
    _channels = null;
    _forward.close();
    for (final pipe in _pipes.toList()) {
      pipe.close();
    }
    _pipes.clear();
  }
}

/// One accepted server channel piped into one local socket.
class _GatewayPipe {
  _GatewayPipe(this._channel, this._socket, this._onClosed) {
    _channelSub = _channel.stream.listen(_toSocket, onDone: close, onError: (_, _) => close(), cancelOnError: true);
    _socketSub = _socket.listen(_toChannel, onDone: close, onError: (_, _) => close(), cancelOnError: true);
  }

  final TunnelChannel _channel;
  final Socket _socket;
  final void Function(_GatewayPipe pipe) _onClosed;
  StreamSubscription<Uint8List>? _channelSub;
  StreamSubscription<Uint8List>? _socketSub;
  bool _closed = false;

  void _toSocket(Uint8List data) {
    try {
      _socket.add(data);
    } catch (_) {
      close();
    }
  }

  void _toChannel(Uint8List data) {
    try {
      _channel.sink.add(data);
    } catch (_) {
      close();
    }
  }

  void close() {
    if (_closed) return;
    _closed = true;
    _onClosed(this);
    unawaited(_channelSub?.cancel());
    unawaited(_socketSub?.cancel());
    _socket.destroy();
    _channel.destroy();
  }
}
