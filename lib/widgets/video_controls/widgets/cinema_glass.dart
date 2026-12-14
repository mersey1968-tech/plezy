import 'package:flutter/material.dart';

/// Static translucent chrome: no backdrop sampling or blur.
BoxDecoration cinemaGlass({double radius = 24}) => BoxDecoration(
  borderRadius: BorderRadius.circular(radius),
  gradient: const LinearGradient(
    begin: Alignment.topCenter,
    end: Alignment.bottomCenter,
    colors: [Color(0x805D5D5D), Color(0x88222222)],
  ),
  border: Border.all(color: const Color(0x30FFFFFF), width: 0.7),
);
