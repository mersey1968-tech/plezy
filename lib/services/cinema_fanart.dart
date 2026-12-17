import 'dart:async';
import 'dart:convert';

import 'package:flutter/services.dart';
import 'package:http/http.dart' as http;

/// Fanart.tv project key is injected into the packaged asset at local signing.
/// Public CI artifacts intentionally have no credential and use Plex only.
/// No Plex URLs or credentials are sent to Fanart.tv.
class CinemaFanart {
  static Future<String?>? _key;
  static final _cache = <String, String?>{};
  static final _pending = <String, Future<String?>>{};
  static const _capacity = 128;

  static Future<String?> _readKey() async {
    try {
      final key = (await rootBundle.loadString('assets/cinema_fanart_key.txt')).trim();
      return RegExp(r'^[a-fA-F0-9]{32}$').hasMatch(key) ? key : null;
    } catch (_) {
      return null;
    }
  }

  static Future<bool> get enabled async => await (_key ??= _readKey()) != null;

  static Future<String?> backdrop(String id) async {
    if (!RegExp(r'^(movies/(tt[0-9]{7,12}|[0-9]+)|tv/[0-9]+)$').hasMatch(id)) return null;
    final key = await (_key ??= _readKey());
    if (key == null) return null;
    if (_cache.containsKey(id)) {
      final result = _cache.remove(id);
      _cache[id] = result;
      return result;
    }
    final existing = _pending[id];
    if (existing != null) return existing;
    if (_pending.length >= 2) return null;
    final future = _fetch(id, key);
    _pending[id] = future;
    try {
      return await future;
    } finally {
      // The future has already completed; remove only the cache entry.
      unawaited(_pending.remove(id));
    }
  }

  static void _remember(String id, String? url) {
    if (_cache.length >= _capacity) _cache.remove(_cache.keys.first);
    _cache[id] = url;
  }

  static Future<String?> _fetch(String id, String key) async {
    try {
      final response = await http.get(
        Uri.https('webservice.fanart.tv', '/v3.2/$id'),
        headers: {'api-key': key, 'Accept': 'application/json', 'User-Agent': 'RefliteCinema'},
      ).timeout(const Duration(seconds: 5));
      if (response.statusCode == 404) {
        _remember(id, null);
        return null;
      }
      if (response.statusCode != 200) return null;
      final data = jsonDecode(response.body);
      if (data is! Map) return null;
      final url = chooseBackdrop(data[id.startsWith('movies/') ? 'moviebackground' : 'showbackground']);
      _remember(id, url);
      return url;
    } catch (_) {
      // Never log request details containing the project credential.
      return null;
    }
  }

  /// Fanart.tv backgrounds are curated separately from posters and clear art.
  /// Prefer language-neutral backgrounds and high community approval.
  /// If there are alternatives, avoid always selecting the first listed image.
  static String? chooseBackdrop(Object? images) {
    if (images is! List) return null;
    final candidates = <({String url, int likes})>[];
    for (final image in images) {
      if (image is! Map || image['url'] is! String) continue;
      final lang = image['lang']?.toString().toLowerCase() ?? '';
      if (lang.isNotEmpty && lang != '00' && lang != 'null') continue;
      final uri = Uri.tryParse(image['url'] as String);
      if (uri == null || !['http', 'https'].contains(uri.scheme) ||
          !['assets.fanart.tv', 'fanart.tv', 'www.fanart.tv'].contains(uri.host) ||
          uri.userInfo.isNotEmpty || !uri.path.startsWith('/fanart/')) {
        continue;
      }
      final w = int.tryParse('${image['width'] ?? ''}');
      final h = int.tryParse('${image['height'] ?? ''}');
      if (w != null && h != null && (w < 1280 || h < 720 || w / h < 1.5)) continue;
      final url = uri.replace(scheme: 'https').toString();
      final likes = int.tryParse('${image['likes'] ?? 0}') ?? 0;
      candidates.add((url: url, likes: likes));
    }
    candidates.sort((a,b) {
      final byLikes = b.likes.compareTo(a.likes);
      return byLikes != 0 ? byLikes : a.url.compareTo(b.url);
    });
    if (candidates.isEmpty) return null;
    return candidates[candidates.length > 1 ? 1 : 0].url;
  }
}
