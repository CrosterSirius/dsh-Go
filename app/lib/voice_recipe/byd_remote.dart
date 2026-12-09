// 比亚迪车辆命令的本地快路：语音模板命中后直接打服务器专用接口，
// 不再经过服务器上的模型回合（省 1~3 秒）。车联网唤醒时间省不掉。

import 'dart:async';
import 'dart:convert';

import 'package:http/http.dart' as http;

const _bydApiUrl = 'https://wb.chengyousmart.com/byd-api/command';
const _bydToken = '55348d04ea708f1c8f4be50a7b8fa13b6cba18ef8e683412';

class BydRemoteResult {
  const BydRemoteResult(this.ok, this.text);

  final bool ok;
  final String text;
}

Future<BydRemoteResult> bydRemoteCommand(String action, {Object? value}) async {
  try {
    final response = await http
        .post(
          Uri.parse(_bydApiUrl),
          headers: const {'Content-Type': 'application/json', 'X-Byd-Token': _bydToken},
          body: jsonEncode({'action': action, if (value != null) 'value': value}),
        )
        .timeout(const Duration(seconds: 100));
    final data = jsonDecode(utf8.decode(response.bodyBytes));
    if (data is Map && data['ok'] == true) {
      return BydRemoteResult(true, (data['speech'] ?? '完成').toString());
    }
    final reason = data is Map ? (data['error'] ?? data['speech'] ?? '车辆命令失败') : '车辆命令失败';
    return BydRemoteResult(false, reason.toString());
  } on TimeoutException {
    return const BydRemoteResult(false, '车辆没有响应，稍后再试');
  } catch (_) {
    return const BydRemoteResult(false, '连不上车辆服务，检查一下网络');
  }
}
