import 'package:dsh_app/notifications/notification_speech.dart';
import 'package:flutter_test/flutter_test.dart';

void main() {
  test('short SMS keeps the sender and the whole sentence', () {
    expect(smsSpeechText('10086', '您的快递已到。'), '短信，10086：您的快递已到。');
    expect(smsSpeechText('', '今晚七点开会。'), '短信：今晚七点开会。');
  });

  test('long SMS stops at a sentence and adds an ellipsis', () {
    final text = '【某银行】您尾号1234的信用卡本期账单已出，应还金额为人民币8888.00元，'
        '最后还款日为12月20日，请及时还款。详情请登录手机银行查看。';
    final spoken = smsSpeechText('95588', text);
    expect(spoken, startsWith('短信，95588：'));
    expect(spoken, endsWith('…'));
    expect(spoken.length, lessThanOrEqualTo('短信，95588：'.length + smsSpeechMaxChars + 1));
    expect(spoken, isNot(contains('详情请登录')));
  });

  test('newlines and links are removed before speaking', () {
    final spoken = smsSpeechText('朋友', '今晚\n七点见 https://example.com/a 好吗？');
    expect(spoken, '短信，朋友：今晚 七点见 好吗？');
  });

  test('an over-long first sentence is cut to the limit', () {
    final spoken = smsSpeechText('10010', '一' * 120);
    expect(spoken, '短信，10010：${'一' * smsSpeechMaxChars}…');
  });

  test('empty body keeps only the sender', () {
    expect(smsSpeechText('10086', ''), '短信，10086');
    expect(smsSpeechText('', ''), '');
  });
}
