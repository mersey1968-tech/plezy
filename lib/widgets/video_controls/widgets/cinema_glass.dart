import 'package:flutter/material.dart';

/// Static translucent chrome: no backdrop sampling or blur.
BoxDecoration cinemaGlass({double radius = 24}) => BoxDecoration(
  borderRadius: BorderRadius.circular(radius),
  gradient: const LinearGradient(
    begin: Alignment.topCenter,
    end: Alignment.bottomCenter,
    colors: [Color(0xBA464646), Color(0xB5222222)],
  ),
  border: Border.all(color: const Color(0x30FFFFFF), width: 0.7),
);
