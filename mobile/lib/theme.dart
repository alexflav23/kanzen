import 'package:flutter/material.dart';

/// F00/F47 design tokens — both the warm-paper companion surface tokens (`K.*`)
/// and the signature Kanzen obsidian & champagne-gold palette (`KSig.*`,
/// ported 1:1 from `web/src/styles/themes/kanzen.stylex.ts`).
class K {
  static const bg = Color(0xFFFAF8F5);
  static const bgElev = Color(0xFFFFFFFF);
  static const bgSunken = Color(0xFFF2EFE9);
  static const ink = Color(0xFF1A1A1A);
  static const ink2 = Color(0xFF3A3A3A);
  static const ink3 = Color(0xFF6B6B6B);
  static const line = Color(0xFFE7E3DC);
  static const accent = Color(0xFF4F46E5);
  static const accentSoft = Color(0xFFEEF2FF);
  static const accentInk = Color(0xFFFFFFFF);
  static const positive = Color(0xFF15803D);
  static const warn = Color(0xFFB45309);
  static const warnSoft = Color(0xFFFFF7ED);
  static const danger = Color(0xFFB91C1C);

  static BoxDecoration get card => BoxDecoration(
        color: bgElev,
        border: Border.all(color: line),
        borderRadius: BorderRadius.circular(14),
      );
}

/// Signature "Kanzen" obsidian & champagne-gold palette — forged from the
/// brushed champagne-gold calligraphic 完 crest on matte obsidian
/// (`#08080A` / `#131210` / `#DFB96B` / `#F6F1E7`).
class KSig {
  static const bg = Color(0xFF08080A);
  static const bgElev = Color(0xFF131210);
  static const bgSunken = Color(0xFF050507);
  static const gold = Color(0xFFDFB96B);
  static const goldSoft = Color(0x21DFB96B);
  static const goldInk = Color(0xFF0B0906);
  static const ink = Color(0xFFF6F1E7);
  static const ink2 = Color(0xFFE4DDD0);
  static const ink3 = Color(0xFFB8AF9F);
  static const ink4 = Color(0xFF8B8274);
  static const line = Color(0x21DAB872);
  static const lineStrong = Color(0x42DAB872);
  static const positive = Color(0xFF6EE7A8);
  static const warn = Color(0xFFF7C552);
  static const danger = Color(0xFFFB7B8E);
  static const dangerSoft = Color(0x21FB7B8E);

  static BoxDecoration get card => BoxDecoration(
        color: bgElev,
        border: Border.all(color: line),
        borderRadius: BorderRadius.circular(14),
      );

  static BoxDecoration get elevatedCard => BoxDecoration(
        color: bgElev,
        border: Border.all(color: lineStrong),
        borderRadius: BorderRadius.circular(16),
      );
}

String _group(int n) =>
    n.toString().replaceAllMapped(RegExp(r'\B(?=(\d{3})+(?!\d))'), (_) => ',');

/// Money in integer minor units → display, matching the web's en-GB formatting:
/// GBP renders with the £ symbol, other currencies with the ISO code prefix.
String money(int minor, String currency) {
  final whole = (minor / 100).round();
  if (currency == 'GBP') return '£${_group(whole)}';
  if (currency == 'SGD') {
    return 'S\$${_group(whole)}'; // design style, matches web
  }
  return '$currency ${_group(whole)}';
}

/// Whole-pound value (asset valuations are already in pounds).
String pounds(int whole) => '£${_group(whole)}';
