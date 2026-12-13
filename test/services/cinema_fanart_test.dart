import 'package:flutter_test/flutter_test.dart';
import 'package:plezy/services/cinema_fanart.dart';

void main() {
  test('selects an alternate neutral fanart backdrop, rejects unrelated hosts', () {
    expect(CinemaFanart.chooseBackdrop([
      {'url': 'https://example.org/fanart/wrong.jpg', 'likes': '100'},
      {'url': 'https://assets.fanart.tv/fanart/top.jpg', 'likes': '20', 'lang': '00'},
      {'url': 'http://assets.fanart.tv/fanart/alternate.jpg', 'likes': '10', 'lang': ''},
      {'url': 'https://assets.fanart.tv/fanart/text.jpg', 'likes': '99', 'lang': 'en'},
    ]), 'https://assets.fanart.tv/fanart/alternate.jpg');
  });
  test('empty response falls back', () {
    expect(CinemaFanart.chooseBackdrop([]), isNull);
    expect(CinemaFanart.chooseBackdrop(null), isNull);
  });
}
