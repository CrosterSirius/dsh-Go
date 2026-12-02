import 'package:dsh_app/voice_recipe/voice_recipe.dart';
import 'package:dsh_app/voice_recipe/voice_recipe_blocks.dart';
import 'package:dsh_app/voice_recipe/voice_recipe_builtins.dart';
import 'package:flutter_test/flutter_test.dart';

void main() {
  group('normalize', () {
    test('strips edge punctuation and collapses whitespace', () {
      expect(normalizeVoiceText('  打开微信。  '), '打开微信');
      expect(normalizeVoiceText('“打开  微信！”'), '打开 微信');
      expect(normalizeVoiceText('……'), '');
    });
  });

  group('builtins', () {
    VoiceRecipeCall one(String text) => matchBuiltinVoiceRecipe(text)!.recipe.calls.single;

    test('opens an app by name', () {
      final call = one('打开微信');
      expect(call.name, 'open');
      expect(call.args['app'], '微信');
      expect(one('打开微信app').args['app'], '微信');
    });

    test('system keys', () {
      expect(one('回桌面').args['key'], 'home');
      expect(one('返回').args['key'], 'back');
      expect(one('打开最近任务').args['key'], 'recents');
    });

    test('system settings pages', () {
      final wifi = one('打开WiFi');
      expect(wifi.name, 'intent');
      expect(wifi.args['kind'], 'settings');
      expect(wifi.args['page'], 'wifi');
      expect(one('关闭蓝牙').args['page'], 'bluetooth');
      expect(one('打开系统设置').args['page'], 'home');
      final notifications = one('打开微信的通知设置');
      expect(notifications.args['page'], 'app_notifications');
      expect(notifications.args['app'], '微信');
    });

    test('alarms parse Chinese clock forms', () {
      final early = one('定个7点半的闹钟');
      expect(early.args['kind'], 'alarm');
      expect(early.args['hour'], 7);
      expect(early.args['minute'], 30);
      final evening = one('定个晚上8点10分的闹钟');
      expect(evening.args['hour'], 20);
      expect(evening.args['minute'], 10);
    });

    test('timers parse durations', () {
      expect(one('计时5分钟').args['seconds'], 300);
      expect(one('倒计时30秒').args['seconds'], 30);
      expect(one('定个两分钟的计时器').args['seconds'], 120);
    });

    test('calendar uses tomorrow and 24h time', () {
      final call = one('明天下午3点开会');
      expect(call.args['kind'], 'calendar');
      expect(call.args['title'], '开会');
      final tomorrow = DateTime.now().add(const Duration(days: 1));
      final expected =
          '${tomorrow.year}-${tomorrow.month.toString().padLeft(2, '0')}-'
          '${tomorrow.day.toString().padLeft(2, '0')}T15:00';
      expect(call.args['begin'], expected);
    });

    test('dial, sms and navigation', () {
      final dial = one('打电话给10086');
      expect(dial.args['kind'], 'dial');
      expect(dial.args['number'], '10086');
      final sms = one('给10086发短信说明天见');
      expect(sms.args['kind'], 'sms_draft');
      expect(sms.args['number'], '10086');
      expect(sms.args['text'], '明天见');
      final nav = one('导航去公司');
      expect(nav.args['kind'], 'navigate');
      expect(nav.args['destination'], '公司');
      expect(nav.args['mode'], 'drive');
    });

    test('closing an app is a built-in-only action', () {
      final call = one('关闭微信');
      expect(call.name, 'close_app');
      expect(call.args['app'], '微信');
      expect(learnableVoiceTools.contains(call.name), isFalse);
    });

    test('unknown speech is left to the session', () {
      expect(matchBuiltinVoiceRecipe('今天天气怎么样'), isNull);
    });

    test('composite commands are not half-executed locally', () {
      expect(matchBuiltinVoiceRecipe('打开微信给张三发消息'), isNull);
      expect(matchBuiltinVoiceRecipe('打开微信然后回桌面'), isNull);
      expect(matchBuiltinVoiceRecipe('打开微信搜索周杰伦'), isNull);
    });
  });

  group('recipe json', () {
    Map<String, Object?> valid({String name = 'open', Map<String, Object?>? args, int updatedAt = 10}) => {
      'version': 1,
      'text': '打开微信',
      'calls': [
        {
          'name': name,
          'args': args ?? {'app': '微信'},
        },
      ],
      'updatedAt': updatedAt,
    };

    test('parses the documented shape', () {
      final recipe = VoiceRecipe.tryParse(valid())!;
      expect(recipe.text, '打开微信');
      expect(recipe.key, '打开微信');
      expect(recipe.calls.single.name, 'open');
      expect(recipe.toJson()['text'], '打开微信');
      expect((recipe.toJson()['calls'] as List).single, {
        'name': 'open',
        'args': {'app': '微信'},
      });
    });

    test('rejects screen-bound tools', () {
      for (final name in ['tap', 'type', 'tap_xy', 'scroll']) {
        expect(
          VoiceRecipe.tryParse(valid(name: name, args: {'x': 1})),
          isNull,
          reason: name,
        );
      }
    });

    test('rejects unknown tools and broken fields', () {
      expect(VoiceRecipe.tryParse(valid(name: 'android_shell', args: {'command': 'rm -rf /'})), isNull);
      expect(VoiceRecipe.tryParse({'version': 2, 'text': 'x', 'calls': [], 'updatedAt': 1}), isNull);
      expect(VoiceRecipe.tryParse({'version': 1, 'text': '', 'calls': [], 'updatedAt': 1}), isNull);
    });

    test('settings alias is learnable', () {
      final recipe = VoiceRecipe.tryParse(valid(name: 'settings', args: {'page': 'wifi'}));
      expect(recipe, isNotNull);
      expect(recipe!.calls.single.name, 'settings');
    });

    test('stable calls stay learnable', () {
      expect(VoiceRecipe.tryParse(valid(name: 'open', args: {'app': '微信'})), isNotNull);
      expect(VoiceRecipe.tryParse(valid(name: 'key', args: {'key': 'home'})), isNotNull);
      expect(VoiceRecipe.tryParse(valid(name: 'settings', args: {'page': 'wifi'})), isNotNull);
      expect(
        VoiceRecipe.tryParse(valid(name: 'intent', args: {'kind': 'settings', 'page': 'wifi'})),
        isNotNull,
      );
    });

    test('parameterized calls are never learned', () {
      const calls = [
        VoiceRecipeCall('notify', {'title': '提醒', 'text': '开会'}),
        VoiceRecipeCall('intent', {'kind': 'sms_draft', 'number': '10086', 'text': '到了'}),
        VoiceRecipeCall('intent', {'kind': 'navigate', 'destination': '公司'}),
        VoiceRecipeCall('intent', {'kind': 'alarm', 'hour': 7, 'minute': 30}),
        VoiceRecipeCall('open', {'app': '微信', 'query': '张三'}),
        VoiceRecipeCall('key', {'key': 'shell'}),
      ];
      for (final call in calls) {
        expect(
          VoiceRecipe.tryParse(valid(name: call.name, args: call.args)),
          isNull,
          reason: '${call.name} ${call.args}',
        );
      }
    });

    test('a parameterized dsh-recipe is reported as not learned', () {
      final parsed = parseLearnedVoiceRecipe(
        '好的。\n\n```dsh-recipe\n'
        '{"version":1,"text":"给10086发短信","calls":[{"name":"intent","args":'
        '{"kind":"sms_draft","number":"10086","text":"到了"}}],"updatedAt":1}\n```',
        '给10086发短信',
      );
      expect(parsed.foundBlock, isTrue);
      expect(parsed.recipe, isNull);
      expect(parsed.error, contains('不学习'));
    });

    test('book merge keeps the newer updatedAt', () {
      final older = VoiceRecipe(
        text: '打开微信',
        calls: const [
          VoiceRecipeCall('open', {'app': '微信'}),
        ],
        updatedAt: 10,
      );
      final newer = VoiceRecipe(
        text: '打开微信',
        calls: const [
          VoiceRecipeCall('open', {'app': 'WeChat'}),
        ],
        updatedAt: 20,
      );
      final merged = mergeVoiceRecipeBooks(VoiceRecipeBook([older]), VoiceRecipeBook([newer]));
      expect(merged.changed, isTrue);
      expect(merged.book['打开微信']!.calls.single.args['app'], 'WeChat');
      expect(merged.book.upsert(older).length, 1);
    });

    test('book survives JSON round trip', () {
      final recipe = VoiceRecipe.tryParse(valid())!;
      final again = VoiceRecipeBook.fromJson(VoiceRecipeBook([recipe]).encode());
      expect(again['打开微信']!.calls.single.args['app'], '微信');
    });

    test('accepts a single rule and a text-keyed backup', () {
      final rule = valid();
      expect(VoiceRecipeBook.fromJson(rule).length, 1);
      expect(VoiceRecipeBook.fromJson({'打开微信': rule}).length, 1);
      expect(VoiceRecipeBook.fromJson('[1,2,3]').isEmpty, isTrue);
    });

    test('equal timestamps keep the local rule', () {
      final local = VoiceRecipe(
        text: '打开微信',
        calls: const [
          VoiceRecipeCall('open', {'app': 'local'}),
        ],
        updatedAt: 10,
      );
      final remote = VoiceRecipe(
        text: '打开微信',
        calls: const [
          VoiceRecipeCall('open', {'app': 'remote'}),
        ],
        updatedAt: 10,
      );
      final merged = mergeVoiceRecipeBooks(VoiceRecipeBook([local]), VoiceRecipeBook([remote]));
      expect(merged.changed, isFalse);
      expect(merged.book['打开微信']!.calls.single.args['app'], 'local');
    });
  });

  group('dsh-recipe blocks', () {
    String block(String body) => '好的。\n\n```dsh-recipe\n$body\n```\n';

    test('extracts the last recipe block', () {
      final text = '${block('{"version":1}')}\n${block('{"second":true}')}';
      expect(extractVoiceRecipeBlock(text), '{"second":true}');
      expect(extractVoiceRecipeBlock('```json\n{"x":1}\n```'), isNull);
    });

    test('learns a valid block and keeps the spoken text', () {
      final recipe = parseLearnedVoiceRecipe(
        block('{"version":1,"text":"打开薇信","calls":[{"name":"open","args":{"app":"微信"}}],"updatedAt":1}'),
        '打开微信',
        now: 99,
      );
      expect(recipe.foundBlock, isTrue);
      expect(recipe.recipe!.text, '打开微信');
      expect(recipe.recipe!.updatedAt, 99);
    });

    test('rejects recipes that touch the screen', () {
      final parsed = parseLearnedVoiceRecipe(
        block('{"version":1,"text":"点一下","calls":[{"name":"tap","args":{"id":1}}],"updatedAt":1}'),
        '点一下',
      );
      expect(parsed.foundBlock, isTrue);
      expect(parsed.recipe, isNull);
      expect(parsed.error, isNotNull);
    });

    test('reports invalid JSON without learning', () {
      final parsed = parseLearnedVoiceRecipe(block('{not json'), '打开微信');
      expect(parsed.foundBlock, isTrue);
      expect(parsed.recipe, isNull);
      expect(parsed.error, contains('JSON'));
    });
  });
}
