import 'package:dsh_app/remote/ssh/ssh_host_config.dart';
import 'package:dsh_app/remote/ssh/ssh_link.dart';
import 'package:flutter_test/flutter_test.dart';

import 'support/fake_ssh.dart';

void main() {
  SshHostLink linkFor(FakeTransport transport) => SshHostLink(
    config: sampleSsh,
    loadSecrets: () async => const SshSecrets(password: 'pw'),
    transportFactory: (_, _) async => transport,
    connectClient: FakeConnector().call,
    keepAliveInterval: const Duration(minutes: 1),
  );

  test('connecting publishes the phone gateway on the host loopback', () async {
    final transport = FakeTransport(FakeRemote()..pid = 500);
    final link = linkFor(transport);
    addTearDown(link.close);

    await link.open();

    expect(transport.remoteForwards, [('127.0.0.1', 8787), ('127.0.0.1', 8788)]);
    expect(transport.lastRemoteForward?.closed, isFalse);
  });

  test('closing the link stops the host listener', () async {
    final transport = FakeTransport(FakeRemote()..pid = 500);
    final link = linkFor(transport);
    await link.open();

    await link.close();

    expect(transport.lastRemoteForward?.closed, isTrue);
  });

  test('a host that refuses the port still connects', () async {
    final transport = FakeTransport(FakeRemote()..pid = 500)..refuseRemoteForward = true;
    final link = linkFor(transport);
    addTearDown(link.close);

    await link.open();

    expect(link.status.isConnected, isTrue);
    // The gateway forward is refused, so the engine forward is never attempted.
    expect(transport.remoteForwards, [('127.0.0.1', 8787)]);
  });
}
