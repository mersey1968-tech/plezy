import 'dart:async';
import 'dart:math' as math;
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import '../media/media_hub.dart';
import '../media/media_item.dart';
import '../media/media_item_types.dart';
import '../media/media_server_client.dart';
import '../utils/media_image_helper.dart';
import 'media_rating_badge.dart';
import 'optimized_media_image.dart';
import 'system_clock.dart';

/// A separate TV home composition. No legacy rail, poster-density setting,
/// spotlight scaffold or side-navigation sizing participates in its geometry.
class CinematicHome extends StatefulWidget {
  const CinematicHome({
    super.key, required this.hubs, required this.clientFor,
    required this.onOpen, required this.onPlay, required this.onMovies,
    required this.onShows, required this.onSearch, required this.onSettings,
    required this.onRefresh, required this.loading, this.error, this.hideSpoilers = false,
  });
  final List<MediaHub> hubs;
  final MediaServerClient? Function(MediaItem?) clientFor;
  final void Function(MediaItem, bool) onOpen;
  final void Function(MediaItem) onPlay;
  final VoidCallback onMovies, onShows, onSearch, onSettings, onRefresh;
  final bool loading, hideSpoilers;
  final String? error;
  @override
  State<CinematicHome> createState() => CinematicHomeState();
}

class CinematicHomeState extends State<CinematicHome> {
  static const amber = Color(0xffffbc68);
  final _nav = FocusNode(debugLabel: 'cinematic_home_nav');
  final _play = FocusNode(debugLabel: 'cinematic_play');
  final _cards = <String, FocusNode>{};
  final _pages = <int, int>{};
  final _details = <String, MediaItem>{};
  int _firstRow = 0;
  int _selectedRow = 0;
  int _selectedIndex = 0;
  String? _selectedKey;
  Timer? _settle;
  int _generation = 0;

  @override
  void dispose() {
    _settle?.cancel();
    _nav.dispose();
    _play.dispose();
    for (final node in _cards.values) { node.dispose(); }
    super.dispose();
  }

  @override
  void didUpdateWidget(CinematicHome oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (widget.hubs.isEmpty) {
      _firstRow = 0; _selectedRow = 0; _selectedIndex = 0; _selectedKey = null;
    } else {
      _firstRow = _firstRow.clamp(0, math.max(0, widget.hubs.length - 2)).toInt();
      _selectedRow = _selectedRow.clamp(0, widget.hubs.length - 1).toInt();
    }
  }

  void focusNavigation() => _nav.requestFocus();
  void requestFocus() {
    if (widget.hubs.isEmpty) { focusNavigation(); return; }
    _focusCard(_selectedRow, _selectedIndex);
  }
  int _count(int row) => widget.hubs[row].isContinueWatchingHub ? 4 : 6;
  String _key(int row, int index) => '${widget.hubs[row].id}:${widget.hubs[row].items[index].globalKey}';
  FocusNode _node(int row, int index) => _cards.putIfAbsent(_key(row, index), () => FocusNode());

  MediaItem? get _selected {
    if (widget.hubs.isEmpty) return null;
    for (final hub in widget.hubs) {
      for (final item in hub.items) {
        if (item.globalKey == _selectedKey) return item;
      }
    }
    for (final hub in widget.hubs) {
      if (hub.items.isNotEmpty) return hub.items.first;
    }
    return null;
  }

  void _focusCard(int row, int index) {
    if (row < 0 || row >= widget.hubs.length) return;
    final items = widget.hubs[row].items;
    if (items.isEmpty) return;
    final target = index.clamp(0, items.length - 1).toInt();
    setState(() {
      if (row < _firstRow) _firstRow = row;
      if (row > _firstRow + 1) _firstRow = row - 1;
      _pages[row] = target ~/ _count(row);
      _selectedRow = row;
      _selectedIndex = target;
      _selectedKey = items[target].globalKey;
    });
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (mounted && row < widget.hubs.length && target < widget.hubs[row].items.length) {
        _node(row, target).requestFocus();
      }
    });
  }

  void _selectedCard(int row, int index) {
    final item = widget.hubs[row].items[index];
    setState(() { _selectedRow = row; _selectedIndex = index; _selectedKey = item.globalKey; });
    _settle?.cancel();
    final token = ++_generation;
    if (_details.containsKey(item.globalKey)) return;
    _settle = Timer(const Duration(milliseconds: 300), () async {
      try {
        final detail = await widget.clientFor(item)?.fetchItem(item.id);
        if (!mounted || detail == null) return;
        if (_details.length >= 48) _details.remove(_details.keys.first);
        _details[item.globalKey] = detail;
        if (token == _generation) setState(() {});
      } catch (_) {}
    });
  }

  KeyEventResult _cardKey(KeyEvent e, int row, int index) {
    if (e is! KeyDownEvent && e is! KeyRepeatEvent) return KeyEventResult.ignored;
    final key = e.logicalKey;
    if (key == LogicalKeyboardKey.arrowLeft) { if (index > 0) _focusCard(row, index - 1); return KeyEventResult.handled; }
    if (key == LogicalKeyboardKey.arrowRight) { if (index + 1 < widget.hubs[row].items.length) _focusCard(row, index + 1); return KeyEventResult.handled; }
    if (key == LogicalKeyboardKey.arrowUp) {
      if (row > 0) _focusCard(row - 1, (_pages[row - 1] ?? 0) * _count(row - 1) + math.min(index % _count(row), _count(row - 1) - 1));
      else if (_selected != null) _play.requestFocus(); else focusNavigation();
      return KeyEventResult.handled;
    }
    if (key == LogicalKeyboardKey.arrowDown) {
      if (row + 1 < widget.hubs.length) _focusCard(row + 1, (_pages[row + 1] ?? 0) * _count(row + 1) + math.min(index % _count(row), _count(row + 1) - 1));
      return KeyEventResult.handled;
    }
    if (key == LogicalKeyboardKey.select || key == LogicalKeyboardKey.enter || key == LogicalKeyboardKey.gameButtonA) {
      if (e is KeyDownEvent) widget.onOpen(widget.hubs[row].items[index], widget.hubs[row].isContinueWatchingHub);
      return KeyEventResult.handled;
    }
    return KeyEventResult.ignored;
  }

  String _title(MediaItem item) => item.grandparentTitle ?? item.displayTitle;
  String _subtitle(MediaItem item) {
    if (item.isEpisode) return 'S${item.parentIndex ?? 0} E${item.index ?? 0}  ·  ${item.title ?? ''}';
    return item.year?.toString() ?? '';
  }

  Widget _button(String title, double s, VoidCallback action, {FocusNode? node, bool selected = false, bool solid = false}) =>
    TextButton(
      focusNode: node, onPressed: action,
      style: ButtonStyle(
        padding: WidgetStatePropertyAll(EdgeInsets.symmetric(horizontal: 20*s, vertical: 10*s)),
        foregroundColor: WidgetStateProperty.resolveWith((states) => solid ? Colors.black : Colors.white),
        backgroundColor: WidgetStateProperty.resolveWith((states) => solid ? Colors.white : states.contains(WidgetState.focused) ? const Color(0xff452811) : selected ? const Color(0xff2b1c0d) : const Color(0x22101010)),
        side: WidgetStateProperty.resolveWith((states) => BorderSide(color: states.contains(WidgetState.focused) || selected ? amber : const Color(0x44666666), width: 2*s)),
        shape: WidgetStatePropertyAll(RoundedRectangleBorder(borderRadius: BorderRadius.circular(9*s))),
        textStyle: WidgetStatePropertyAll(TextStyle(fontSize: 25*s, fontWeight: FontWeight.w600)),
      ),
      child: Text(title, maxLines: 1),
    );

  Widget _header(double s, double height) => SizedBox(
    height: height,
    child: Row(children: [
      Text('REFLITE', style: TextStyle(fontSize: 33*s, fontWeight: FontWeight.w800, letterSpacing: 3*s)),
      SizedBox(width: 40*s),
      _button('Home', s, requestFocus, node: _nav, selected: true),
      SizedBox(width: 13*s),
      _button('Movies', s, widget.onMovies), SizedBox(width: 13*s),
      _button('TV Shows', s, widget.onShows), SizedBox(width: 13*s),
      _button('Recently Added', s, () { final row = widget.hubs.indexWhere((h) => !h.isContinueWatchingHub); if (row >= 0) _focusCard(row, 0); }),
      SizedBox(width: 13*s), _button('Search', s, widget.onSearch),
      const Spacer(),
      SystemClock(style: TextStyle(fontSize: 22*s, color: Colors.white70)),
      SizedBox(width: 12*s), _button('Settings', s, widget.onSettings),
    ]),
  );

  Widget _hero(MediaItem item, double s, double width, double height) {
    final detail = _details[item.globalKey] ?? item;
    final summary = widget.hideSpoilers && item.shouldHideSpoiler ? '' : detail.summary ?? item.summary ?? '';
    final ratings = mediaRatingsFor(detail);
    final duration = item.durationMs ?? detail.durationMs ?? 0;
    final remaining = duration - (item.viewOffsetMs ?? 0);
    final directors = detail.directors;
    final cast = detail.roles;
    final credits = [
      if (directors != null && directors.isNotEmpty) 'Director: ${directors.first}',
      if (cast != null && cast.isNotEmpty) 'Cast: ${cast.take(3).map((r) => r.tag).join(', ')}',
    ].join('    ·    ');
    final info = [
      if (item.year != null) '${item.year}',
      if (duration > 0) '${duration ~/ 3600000}h ${duration ~/ 60000 % 60}m',
      if (detail.contentRating?.isNotEmpty ?? false) detail.contentRating!,
      ...?detail.genres?.take(2),
    ].join('   ·   ');
    return SizedBox(height: height, width: width, child: Stack(children: [
      Positioned(right: 0, top: 0, bottom: 0, width: width*.62,
        child: OptimizedMediaImage(client: widget.clientFor(item), imagePath: item.artPath ?? detail.artPath ?? item.thumbPath, imageType: ImageType.art, width: width*.62, height: height, fit: BoxFit.cover)),
      Positioned.fill(child: DecoratedBox(decoration: BoxDecoration(gradient: LinearGradient(colors: [const Color(0xff090909), const Color(0xff090909), const Color(0xd9090909), const Color(0x10090909)], stops: const [0,.37,.58,1])))),
      Positioned.fill(child: DecoratedBox(decoration: BoxDecoration(gradient: LinearGradient(begin: Alignment.topCenter,end: Alignment.bottomCenter,colors: [const Color(0x00090909),const Color(0x00090909),const Color(0xff090909)],stops: const [0,.79,1])))),
      Positioned(left: 0, top: 8*s, bottom: 10*s, width: width*.62,
        child: Column(crossAxisAlignment: CrossAxisAlignment.start, children: [
          Text(_title(item), maxLines: 1, overflow: TextOverflow.ellipsis, style: TextStyle(fontSize: 63*s, height: 1.03, fontWeight: FontWeight.w800)),
          if (item.isEpisode) Text(_subtitle(item), maxLines: 1, overflow: TextOverflow.ellipsis, style: TextStyle(fontSize: 25*s, color: Colors.white)),
          SizedBox(height: 8*s),
          Row(children: [
            Flexible(child: Text(info, maxLines: 1, overflow: TextOverflow.ellipsis, style: TextStyle(fontSize: 24*s, color: Colors.white))),
            if (ratings.isNotEmpty) ...[SizedBox(width: 16*s), InlineRatingBadges(ratings: ratings, textStyle: TextStyle(fontSize: 23*s, color: Colors.white), iconSize: 22*s)],
          ]),
          SizedBox(height: 9*s),
          Expanded(child: Align(alignment: Alignment.topLeft, child: Text(summary, maxLines: 5, overflow: TextOverflow.ellipsis, style: TextStyle(fontSize: 27*s, height: 1.22, color: Colors.white)))),
          if (credits.isNotEmpty) Padding(padding: EdgeInsets.only(bottom: 8*s), child: Text(credits, maxLines: 1, overflow: TextOverflow.ellipsis, style: TextStyle(fontSize: 20*s, color: Colors.white70))),
          Row(children: [
            _button(item.hasActiveProgress ? '▶  Resume' : '▶  Play', s, () => widget.onPlay(item), node: _play, solid: true),
            SizedBox(width: 12*s), _button('More Info', s, () => widget.onOpen(item, false)),
            if (item.hasActiveProgress && remaining > 0) ...[SizedBox(width: 20*s), Text('${(remaining/60000).ceil()} min remaining', style: TextStyle(fontSize: 21*s,color: Colors.white70))],
          ]),
        ])),
    ]));
  }

  Widget _card(int row, int index, double width, double height, double s) {
    final hub = widget.hubs[row], item = hub.items[index];
    final wide = hub.isContinueWatchingHub;
    final node = _node(row,index);
    final captionHeight = (wide ? 65 : 70)*s;
    final imageHeight = math.max(20.0, height - captionHeight);
    final progress = (item.durationMs ?? 0) > 0 ? ((item.viewOffsetMs ?? 0) / item.durationMs!).clamp(0.0, 1.0).toDouble() : 0.0;
    final path = wide ? (item.isEpisode ? item.thumbPath ?? item.artPath : item.artPath ?? item.thumbPath) : item.thumbPath ?? item.artPath;
    return Focus(
      focusNode: node,
      onFocusChange: (focused) { if (focused) _selectedCard(row, index); else if (mounted) setState(() {}); },
      onKeyEvent: (_, e) => _cardKey(e, row, index),
      child: GestureDetector(
        onTap: () => widget.onOpen(item,wide),
        child: SizedBox(width: width,height: height,child: Column(crossAxisAlignment: CrossAxisAlignment.start,children: [
          Container(width: width,height: imageHeight,
            decoration: BoxDecoration(borderRadius: BorderRadius.circular(11*s),border: Border.all(color: node.hasFocus ? amber : const Color(0xff303030),width: (node.hasFocus ? 4 : 1.5)*s),boxShadow: node.hasFocus ? [BoxShadow(color: amber.withValues(alpha:.20),blurRadius: 11*s)] : null),
            clipBehavior: Clip.antiAlias,
            child: Stack(fit: StackFit.expand,children: [
              OptimizedMediaImage(client: widget.clientFor(item),imagePath: path,imageType: wide ? ImageType.art : ImageType.poster,width: width,height: imageHeight,fit: BoxFit.cover),
              if (wide && progress>0) Positioned(left: 10*s,right: 10*s,bottom: 9*s,child: LinearProgressIndicator(value: progress,minHeight: 5*s,color: amber,backgroundColor: const Color(0x88444444))),
            ])),
          Padding(padding: EdgeInsets.only(top: 7*s,left: 3*s,right: 3*s),
            child: SizedBox(height: captionHeight-7*s,width: width-6*s,
              child: FittedBox(fit: BoxFit.scaleDown,alignment: Alignment.topLeft,
                child: SizedBox(width: width-6*s,child: Column(crossAxisAlignment: CrossAxisAlignment.start,mainAxisSize: MainAxisSize.min,children: [
                  Text(_title(item),softWrap: true,style: TextStyle(fontSize: 25*s,fontWeight: FontWeight.w600,height: 1.12,color: node.hasFocus ? amber : Colors.white)),
                  if (_subtitle(item).isNotEmpty) Text(_subtitle(item),softWrap: true,style: TextStyle(fontSize: 19*s,color: Colors.white70,height: 1.13)),
                ]))))),
        ])),
      ),
    );
  }

  Widget _shelf(int row, double s, double width, double height) {
    final hub = widget.hubs[row], count = _count(row);
    final page = (_pages[row] ?? 0).clamp(0, math.max(0,(hub.items.length-1)~/count)).toInt();
    final start = page*count;
    final gap = 19*s;
    final cardWidth = (width-gap*(count-1))/count;
    final headerHeight = 40*s;
    return SizedBox(height: height,child: Column(crossAxisAlignment: CrossAxisAlignment.start,children: [
      SizedBox(height: headerHeight,child: Row(children: [
        Expanded(child: Text(hub.title,maxLines: 1,overflow: TextOverflow.ellipsis,style: TextStyle(fontSize: 33*s,fontWeight: FontWeight.w700))),
        if (hub.items.length > count) Text('${page+1} / ${(hub.items.length/count).ceil()}   ›',style: TextStyle(fontSize: 21*s,color: Colors.white70)),
      ])),
      SizedBox(height: 4*s),
      Row(crossAxisAlignment: CrossAxisAlignment.start,children: [
        for(int i=start;i<math.min(start+count,hub.items.length);i++) ...[
          if(i>start) SizedBox(width:gap),
          _card(row,i,cardWidth,height-headerHeight-4*s,s),
        ],
      ]),
    ]));
  }

  @override
  Widget build(BuildContext context) => ColoredBox(color:const Color(0xff090909),child: DefaultTextStyle(style:const TextStyle(color:Colors.white,fontFamily:'Roboto'),child: LayoutBuilder(builder:(context,c){
    final h=c.maxHeight,w=c.maxWidth,s=math.min(w/1920,h/1080);
    final inset=58*s,inner=w-2*inset;
    final navH=h*.075,heroH=h*.365,shelfH=(h-navH-heroH-25*s)/2;
    final item=_selected;
    return Padding(padding:EdgeInsets.symmetric(horizontal:inset),child: Column(crossAxisAlignment:CrossAxisAlignment.start,children:[
      _header(s,navH),
      if(item!=null) _hero(item,s,inner,heroH) else SizedBox(height:heroH,child:Center(child:widget.loading ? const CircularProgressIndicator() : _button(widget.error ?? 'Refresh library',s,widget.onRefresh))),
      for(int row=_firstRow;row<math.min(_firstRow+2,widget.hubs.length);row++) ...[
        if(row>_firstRow) SizedBox(height:12*s),
        _shelf(row,s,inner,shelfH),
      ],
    ]));
  })));
}
