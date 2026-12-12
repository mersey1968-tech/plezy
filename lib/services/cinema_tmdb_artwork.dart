import 'dart:convert';
import 'package:http/http.dart' as http;
import 'package:shared_preferences/shared_preferences.dart';
import 'sensitive_prefs.dart';

/// Optional, user-provided developer credentials. Never put a shared API key
/// in the APK or send Plex credentials to a third-party endpoint.
class CinemaTmdbArtwork {
  static final _cache = <String, String?>{};
  static String? _cacheCredential;
  static int _active = 0;
  static int _epoch = 0;

  static Future<String> credential() async =>
      (await SharedPreferences.getInstance()).getString(cinemaTmdbCredentialPref)?.trim() ?? '';

  static bool validCredential(String key) =>
      RegExp(r'^[0-9a-fA-F]{32}$').hasMatch(key) ||
      RegExp(r'^[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+$').hasMatch(key);

  static Future<void> saveCredential(String input) async {
    final key = input.trim();
    if (key.isNotEmpty && !validCredential(key)) throw ArgumentError('Invalid TMDB credential');
    final prefs = await SharedPreferences.getInstance();
    final ok = key.isEmpty
        ? await prefs.remove(cinemaTmdbCredentialPref)
        : await prefs.setString(cinemaTmdbCredentialPref, key);
    if (!ok) throw StateError('Unable to save artwork credential');
    _cache.clear();
    _cacheCredential = key;
    _epoch++;
  }

  static Future<Map<String, dynamic>> _get(String path, String key, Map<String, String> query) async {
    final bearer = key.contains('.');
    final response = await http.get(
      Uri.https('api.themoviedb.org', '/3/$path', {...query, if (!bearer) 'api_key': key}),
      headers: {'Accept': 'application/json', if (bearer) 'Authorization': 'Bearer $key'},
    ).timeout(const Duration(seconds: 5));
    if (response.statusCode != 200) throw StateError('TMDB request unsuccessful');
    return jsonDecode(response.body) as Map<String, dynamic>;
  }

  static Future<bool> validate(String key) async {
    if (!validCredential(key)) return false;
    try {
      await _get('configuration', key, const {});
      return true;
    } catch (_) {
      return false;
    }
  }

  static Future<String?> find(String imdb, String key) async {
    if (!validCredential(key) || !RegExp(r'^tt[0-9]{7,12}$').hasMatch(imdb)) return null;
    if (_cacheCredential != key) {
      _cache.clear();
      _cacheCredential = key;
      _epoch++;
    }
    if (_cache.containsKey(imdb)) {
      final value = _cache.remove(imdb);
      _cache[imdb] = value;
      return value;
    }
    if (_active >= 2) return null;
    final epoch = _epoch;
    _active++;
    try {
      final match = await _get('find/$imdb', key, {'external_source': 'imdb_id'});
      final movies = match['movie_results'];
      String? result;
      if (movies is List && movies.length == 1 && movies.first is Map) {
        final movie = movies.first as Map;
        final id = movie['id'];
        if (id is int && id > 0) {
          final images = await _get('movie/$id/images', key, const {'include_image_language': 'null'});
          result = chooseBackdrop(images['backdrops'], movie['backdrop_path']);
        }
      }
      if (epoch != _epoch) return null;
      if (_cache.length >= 128) _cache.remove(_cache.keys.first);
      _cache[imdb] = result;
      return result;
    } catch (_) {
      return null;
    } finally {
      _active--;
    }
  }

  /// Prefer a high-resolution, language-neutral alternative to TMDB's default
  /// backdrop. TMDB has no dependable field proving an image is a film still.
  static String? chooseBackdrop(Object? backdrops, Object? defaultPath) {
    if (backdrops is! List) return null;
    final candidates = <Map>[];
    for (final entry in backdrops) {
      if (entry is! Map) continue;
      final path = entry['file_path'];
      final w = entry['width'];
      final h = entry['height'];
      if (entry['iso_639_1'] != null || path is! String || path == defaultPath ||
          !RegExp(r'^/[A-Za-z0-9_.-]+\.(jpg|jpeg|png)$', caseSensitive: false).hasMatch(path) ||
          w is! num || h is! num || w < 1280 || h < 720 || w / h < 1.5 || w / h > 2.5) continue;
      candidates.add(entry);
    }
    double score(Map entry) {
      final vote = entry['vote_average'] is num ? (entry['vote_average'] as num).toDouble() : 0.0;
      final count = entry['vote_count'] is num ? (entry['vote_count'] as num).toDouble() : 0.0;
      return (vote * count + 5.0 * 5.0) / (count + 5.0);
    }
    candidates.sort((a,b) => score(b).compareTo(score(a)));
    if (candidates.isEmpty) return null;
    return 'https://image.tmdb.org/t/p/w1280${candidates.first['file_path']}';
  }
}
