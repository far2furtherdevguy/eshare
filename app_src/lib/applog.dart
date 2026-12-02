import 'package:flutter/foundation.dart';

/// Technical log (kept separate from the friendly UI).
class AppLog extends ChangeNotifier {
  AppLog._();
  static final AppLog I = AppLog._();

  final List<String> lines = [];

  void add(String s) {
    final t = DateTime.now().toIso8601String().substring(11, 23);
    lines.add('$t  $s');
    if (lines.length > 600) {
      lines.removeRange(0, lines.length - 600);
    }
    notifyListeners();
  }

  void clear() {
    lines.clear();
    notifyListeners();
  }

  String get text => lines.join('\n');
}
