import 'dart:async';
import 'dart:convert';

import 'package:flutter/material.dart';
import 'package:http/http.dart' as http;

import '../utils/media_image_helper.dart';

const _commonsAgent =
    'RefliteCinema/2.26 (https://github.com/mersey1968-tech/plezy)';

/// Experimental Commons film stills. Only the IMDb identifier is sent to
/// Wikimedia. Never send a Plex URL, title, token, or account information.
class _CommonsStills {
  static final _cache = <String, String?>{};
  static int _active = 0;

  static Future<Map<String, dynamic>> _json(String host, Map<String, String> params) async {
    final response = await http.get(
      Uri.https(host, '/w/api.php', {...params, 'format': 'json', 'formatversion': '2'}),
      headers: const {'User-Agent': _commonsAgent, 'Accept': 'application/json'},
    ).timeout(const Duration(seconds: 4));
    if (response.statusCode != 200) throw StateError('Commons request failed');
    return jsonDecode(response.body) as Map<String, dynamic>;
  }

  static Iterable<String> _claims(Map entity, String property) sync* {
    final claims = entity['claims'];
    if (claims is! Map) return;
    final entries = claims[property];
    if (entries is! List) return;
    for (final entry in entries) {
      if (entry is! Map || entry['rank'] == 'deprecated') continue;
      final snak = entry['mainsnak'];
      final datavalue = snak is Map ? snak['datavalue'] : null;
      final value = datavalue is Map ? datavalue['value'] : null;
      if (value is String) yield value;
    }
  }

  static String? _meta(Map info, String name) {
    final meta = info['extmetadata'];
    final entry = meta is Map ? meta[name] : null;
    final value = entry is Map ? entry['value'] : null;
    return value is String ? value : null;
  }

  static Future<String?> find(String imdb) async {
    if (!RegExp(r'^tt[0-9]{7,12}$').hasMatch(imdb)) return null;
    if (_cache.containsKey(imdb)) {
      final result = _cache.remove(imdb);
      _cache[imdb] = result;
      return result;
    }
    if (_active >= 2) return null;
    _active++;
    try {
      final result = await _find(imdb);
      if (_cache.length >= 128) _cache.remove(_cache.keys.first);
      _cache[imdb] = result;
      return result;
    } catch (_) {
      // Network failures are not permanent negative matches.
      return null;
    } finally {
      _active--;
    }
  }

  static Future<String?> _find(String imdb) async {
    final search = await _json('www.wikidata.org', {
      'action': 'query', 'list': 'search', 'srnamespace': '0',
      'srsearch': 'haswbstatement:P345=$imdb', 'srlimit': '3',
    });
    final query = search['query'];
    final hits = query is Map ? query['search'] : null;
    if (hits is! List || hits.length != 1) return null;
    final hit = hits.first;
    final id = hit is Map ? hit['title'] : null;
    if (id is! String || !RegExp(r'^Q[0-9]+$').hasMatch(id)) return null;
    final data = await _json('www.wikidata.org', {
      'action': 'wbgetentities', 'ids': id, 'props': 'claims',
    });
    final entities = data['entities'];
    final entity = entities is Map ? entities[id] : null;
    if (entity is! Map || !_claims(entity, 'P345').contains(imdb)) return null;
    final posters = _claims(entity, 'P3383').toSet();
    // P18 can also be a poster or a photo of an unrelated subject. Be
    // conservative: require an explicitly named still/scene/publicity photo.
    final files = _claims(entity, 'P18').where((name) =>
        !posters.contains(name) &&
        !RegExp(r'poster|logo|cover|title card', caseSensitive: false).hasMatch(name) &&
        RegExp(r'film still|movie still|publicity|production still|film scene|movie scene|screenshot|screen shot|\bstill\b', caseSensitive: false).hasMatch(name) &&
        RegExp(r'\.(jpe?g|png)$', caseSensitive: false).hasMatch(name)).take(4).toList();
    if (files.isEmpty) return null;
    final commons = await _json('commons.wikimedia.org', {
      'action': 'query', 'titles': files.map((file) => 'File:$file').join('|'),
      'prop': 'imageinfo', 'iiprop': 'url|size|mime|extmetadata',
      'iiurlwidth': '1920',
      'iiextmetadatafilter': 'LicenseShortName|Copyrighted|AttributionRequired',
    });
    final commonsQuery = commons['query'];
    final pages = commonsQuery is Map ? commonsQuery['pages'] : null;
    if (pages is! List) return null;
    for (final page in pages) {
      final infos = page is Map ? page['imageinfo'] : null;
      if (infos is! List || infos.isEmpty || infos.first is! Map) continue;
      final info = infos.first as Map;
      final w = info['width'];
      final h = info['height'];
      if (w is! num || h is! num || w < 640 || h < 360 || w / h < 1.25) continue;
      final licence = _meta(info, 'LicenseShortName')?.toLowerCase();
      // First test accepts only unambiguously marked public-domain files.
      if (licence != 'public domain' ||
          _meta(info, 'Copyrighted')?.toLowerCase() != 'false' ||
          _meta(info, 'AttributionRequired')?.toLowerCase() == 'true') continue;
      final url = info['thumburl'] ?? info['url'];
      final uri = url is String ? Uri.tryParse(url) : null;
      if (uri != null && uri.scheme == 'https' && uri.host == 'upload.wikimedia.org') {
        return url as String;
      }
    }
    return null;
  }
}

class CinematicArtwork extends StatefulWidget {
  final String url;
  final String itemKey;
  final Future<String?> Function()? imdbLookup;
  final bool active;
  final BoxFit fit;

  const CinematicArtwork({
    super.key,
    required this.url,
    required this.itemKey,
    this.imdbLookup,
    required this.active,
    required this.fit,
  });

  @override
  State<CinematicArtwork> createState() => _CinematicArtworkState();
}

class _CinematicArtworkState extends State<CinematicArtwork> {
  Timer? _timer;
  int _generation = 0;
  String? _external;

  @override
  void initState() {
    super.initState();
    _schedule();
  }

  @override
  void didUpdateWidget(covariant CinematicArtwork oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (oldWidget.itemKey != widget.itemKey || oldWidget.active != widget.active ||
        (oldWidget.imdbLookup == null) != (widget.imdbLookup == null)) {
      _external = null;
      _schedule();
    }
  }

  void _schedule() {
    _timer?.cancel();
    final generation = ++_generation;
    final lookup = widget.imdbLookup;
    if (!widget.active || lookup == null) return;
    _timer = Timer(const Duration(milliseconds: 700), () async {
      if (!mounted || generation != _generation) return;
      try {
        final imdb = await lookup().timeout(const Duration(seconds: 4));
        if (!mounted || generation != _generation || imdb == null) return;
        final result = await _CommonsStills.find(imdb);
        if (!mounted || generation != _generation || result == null) return;
        setState(() => _external = result);
      } catch (_) {
        // Plex remains visible during any external provider failure.
      }
    });
  }

  @override
  void dispose() {
    _timer?.cancel();
    _generation++;
    super.dispose();
  }

  ImageProvider _provider(String url, String agent) => MediaImageHelper.boundedDecode(
    NetworkImage(url, headers: {'User-Agent': agent}), memWidth: 1920, memHeight: 1080,
  );

  @override
  Widget build(BuildContext context) {
    if (!widget.active || widget.url.isEmpty) return const SizedBox.expand();
    final plex = Image(
      key: ValueKey(widget.url),
      image: _provider(widget.url, 'Plezy'),
      fit: widget.fit, alignment: Alignment.centerLeft, gaplessPlayback: false,
      errorBuilder: (_, __, ___) => const SizedBox.shrink(),
    );
    final external = _external;
    if (external == null) return plex;
    return Image(
      key: ValueKey(external),
      image: _provider(external, _commonsAgent),
      fit: BoxFit.cover, alignment: Alignment.centerLeft, gaplessPlayback: false,
      errorBuilder: (_, __, ___) => plex,
      frameBuilder: (context, child, frame, synchronous) {
        if (frame == null) return plex;
        return Stack(fit: StackFit.expand, children: [
          child,
          Positioned(right: 4, bottom: 4, child: DecoratedBox(
            decoration: const BoxDecoration(color: Colors.black54),
            child: const Padding(padding: EdgeInsets.all(3),
              child: Text('Wikimedia Commons · Public domain', style: TextStyle(color: Colors.white, fontSize: 10))),
          )),
        ]);
      },
    );
  }
}
