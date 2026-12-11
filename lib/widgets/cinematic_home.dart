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

/// A separate TV home composition. No legacy rail, poster-density setting,
/// spotlight scaffold or side-navigation sizing participates in its geometry.
class CinematicHome extends StatefulWidget {
  const CinematicHome({
    super.key, required this.hubs, required this.clientFor,
    required this.onOpen, required this.onPlay, required this.onSidebar,
    required this.onRefresh, required this.loading, this.error, this.hideSpoilers = false,
  });
  final List<MediaHub> hubs;
  final MediaServerClient? Function(MediaItem?) clientFor;
  final void Function(MediaItem, bool) onOpen;
  final void Function(MediaItem) onPlay;
  final VoidCallback onSidebar, onRefresh;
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

  void focusNavigation() => widget.onSidebar();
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
    if (key == LogicalKeyboardKey.arrowLeft) { if (index > 0) _focusCard(row, index - 1); else widget.onSidebar(); return KeyEventResult.handled; }
    if (key == LogicalKeyboardKey.arrowRight) { if (index + 1 < widget.hubs[row].items.length) _focusCard(row, index + 1); return KeyEventResult.handled; }
    if (key == LogicalKeyboardKey.arrowUp) {
      if (row > 0) _focusCard(row - 1, (_pages[row - 1] ?? 0) * _count(row - 1) + math.min(index % _count(row), _count(row - 1) - 1));
      else focusNavigation();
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

  Widget _hero(MediaItem item, double s, double width, double height) {
    final detail = _details[item.globalKey] ?? item;
    final summaries = [item.summary, detail.summary].whereType<String>().where((v) => v.trim().isNotEmpty).toList()
      ..sort((a,b) => b.length.compareTo(a.length));
    final summary = widget.hideSpoilers && item.shouldHideSpoiler ? '' : summaries.isEmpty ? '' : summaries.first;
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
    final artWidth = math.min(width * .43, height * 16 / 9);
    final textWidth = width - artWidth - 24*s;
    return SizedBox(height: height, width: width, child: Row(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        SizedBox(width: textWidth, height: height, child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Text(_title(item), maxLines: 2, overflow: TextOverflow.ellipsis,
              style: TextStyle(fontSize: 88*s, height: 1.0, fontWeight: FontWeight.w800)),
            if (item.isEpisode) Text(_subtitle(item), maxLines: 2, overflow: TextOverflow.ellipsis,
              style: TextStyle(fontSize: 42*s, height: 1.05, color: Colors.white)),
            SizedBox(height: 14*s),
            Wrap(spacing: 20*s, runSpacing: 3*s, crossAxisAlignment: WrapCrossAlignment.center, children: [
              Text(info, style: TextStyle(fontSize: 39*s, color: Colors.white70)),
              if (ratings.isNotEmpty) InlineRatingBadges(ratings: ratings,
                textStyle: TextStyle(fontSize: 37*s, color: Colors.white), iconSize: 36*s),
            ]),
            SizedBox(height: 14*s),
            Expanded(child: LayoutBuilder(builder: (context, bounds) {
              final style = TextStyle(fontSize: 43*s, height: 1.22, color: Colors.white);
              final lines = math.max(1, (bounds.maxHeight / (43*s*1.22)).floor());
              return Text(summary.isEmpty ? ' ' : summary, maxLines: lines, overflow: TextOverflow.ellipsis, style: style);
            })),
            if (credits.isNotEmpty) Text(credits, maxLines: 1, overflow: TextOverflow.ellipsis,
              style: TextStyle(fontSize: 32*s, color: Colors.white70)),
            if (item.hasActiveProgress && remaining > 0)
              Text('${(remaining/60000).ceil()} min remaining', style: TextStyle(fontSize: 31*s,color: Colors.white60)),
          ],
        )),
        SizedBox(width: 24*s),
        SizedBox(width: artWidth, height: height, child: ClipRRect(
          borderRadius: BorderRadius.circular(16*s),
          child: OptimizedMediaImage(client: widget.clientFor(item),
            imagePath: item.artPath ?? detail.artPath ?? item.thumbPath,
            imageType: ImageType.art, width: artWidth, height: height, fit: BoxFit.contain),
        )),
      ],
    ));
  }

  Widget _card(int row, int index, double width, double height, double s) {
    final hub = widget.hubs[row], item = hub.items[index];
    final wide = hub.isContinueWatchingHub;
    final node = _node(row,index);
    final imageHeight = width * (wide ? 9 / 16 : 3 / 2);
    final captionHeight = height - imageHeight;
    final progress = (item.durationMs ?? 0) > 0 ? ((item.viewOffsetMs ?? 0) / item.durationMs!).clamp(0.0, 1.0).toDouble() : 0.0;
    final path = wide ? (item.isEpisode ? item.thumbPath ?? item.artPath : item.artPath ?? item.thumbPath) : (item.isEpisode ? item.grandparentThumbPath ?? item.parentThumbPath ?? item.thumbPath : item.thumbPath) ?? item.artPath;
    return Focus(
      focusNode: node,
      onFocusChange: (focused) { if (focused) _selectedCard(row, index); else if (mounted) setState(() {}); },
      onKeyEvent: (_, e) => _cardKey(e, row, index),
      child: GestureDetector(
        onTap: () => widget.onOpen(item,wide),
        child: SizedBox(width: width,height: height,child: Column(crossAxisAlignment: CrossAxisAlignment.start,children: [
          Container(width: width,height: imageHeight,
            decoration: BoxDecoration(borderRadius: BorderRadius.circular(11*s),border: Border.all(color: node.hasFocus ? amber : const Color(0xff303030),width: (node.hasFocus ? 6 : 2)*s),boxShadow: node.hasFocus ? [BoxShadow(color: amber.withValues(alpha:.20),blurRadius: 11*s)] : null),
            clipBehavior: Clip.antiAlias,
            child: Stack(fit: StackFit.expand,children: [
              OptimizedMediaImage(client: widget.clientFor(item),imagePath: path,imageType: wide ? ImageType.art : ImageType.poster,width: width,height: imageHeight,fit: BoxFit.contain),
              if (wide && progress>0) Positioned(left: 10*s,right: 10*s,bottom: 9*s,child: LinearProgressIndicator(value: progress,minHeight: 5*s,color: amber,backgroundColor: const Color(0x88444444))),
            ])),
          Padding(padding: EdgeInsets.only(top: 7*s,left: 3*s,right: 3*s),
            child: SizedBox(height: captionHeight-7*s,width: width-6*s,
              child: FittedBox(fit: BoxFit.scaleDown,alignment: Alignment.topLeft,
                child: SizedBox(width: width-6*s,child: Column(crossAxisAlignment: CrossAxisAlignment.start,mainAxisSize: MainAxisSize.min,children: [
                  Text(_title(item),softWrap: true,style: TextStyle(fontSize: 41*s,fontWeight: FontWeight.w600,height: 1.1,color: node.hasFocus ? amber : Colors.white)),
                  if (_subtitle(item).isNotEmpty) Text(_subtitle(item),softWrap: true,style: TextStyle(fontSize: 31*s,color: Colors.white70,height: 1.1)),
                ]))))),
        ])),
      ),
    );
  }

  Widget _shelf(int row, double s, double width, double height) {
    final hub = widget.hubs[row], count = _count(row);
    final page = (_pages[row] ?? 0).clamp(0, math.max(0,(hub.items.length-1)~/count)).toInt();
    final start = page*count;
    final gap = 28*s;
    final cardWidth = (width-gap*(count-1))/count;
    final headerHeight = 57*s;
    return SizedBox(height: height,child: Column(crossAxisAlignment: CrossAxisAlignment.start,children: [
      SizedBox(height: headerHeight,child: Row(children: [
        Expanded(child: Text(hub.title,maxLines: 1,overflow: TextOverflow.ellipsis,style: TextStyle(fontSize: 50*s,fontWeight: FontWeight.w700))),
        if (hub.items.length > count) Text('${page+1} / ${(hub.items.length/count).ceil()}   ›',style: TextStyle(fontSize: 34*s,color: Colors.white70)),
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
    // Dimensions are derived from a 3840 x 2160 reference canvas.
    // The physical Flutter framebuffer is reported separately; no claim
    // that the HDMI output mode proves native 4K rendering.
    final h=c.maxHeight,w=c.maxWidth,s=math.min(w/3300,h/2160);
    final inset=48*s,inner=w-2*inset;
    final top=44*s,bottom=34*s,heroH=h*.29,gap=28*s;
    final rows=[for(int row=_firstRow;row<math.min(_firstRow+2,widget.hubs.length);row++) row];
    double aspectCost=0, fixed=0;
    for(final row in rows) {
      final count=_count(row);
      final aspect=count==4 ? 9/16 : 3/2;
      aspectCost+=aspect/count;
      fixed+=57*s+4*s+105*s-(28*s*(count-1))*aspect/count;
    }
    final available=h-top-bottom-heroH-gap*rows.length;
    final rowWidth=rows.isEmpty ? inner : math.min(inner, math.max(100*s,(available-fixed)/aspectCost));
    double rowHeight(int row) {
      final count=_count(row);
      return 57*s+4*s+105*s+(rowWidth-28*s*(count-1))/count*(count==4 ? 9/16 : 3/2);
    }
    final item=_selected;
    final physical=View.of(context).physicalSize;
    return Padding(padding:EdgeInsets.fromLTRB(inset,top,inset,bottom),child: Column(crossAxisAlignment:CrossAxisAlignment.start,children:[
      if(item!=null) _hero(item,s,inner,heroH) else SizedBox(height:heroH,child:Center(child:widget.loading ? const CircularProgressIndicator() : _button(widget.error ?? 'Refresh library',s,widget.onRefresh))),
      for(final row in rows) ...[
        SizedBox(height:gap),
        _shelf(row,s,rowWidth,rowHeight(row)),
      ],
      const Spacer(),
      Align(alignment:Alignment.bottomRight,child:Text('GUI framebuffer ${physical.width.round()} × ${physical.height.round()}',style:TextStyle(fontSize:24*s,color:Colors.white54))),
    ]));
  })));
}
