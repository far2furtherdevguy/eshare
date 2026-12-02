import 'package:flutter/material.dart';

import 'screens.dart';

void main() {
  WidgetsFlutterBinding.ensureInitialized();
  runApp(const TouchShareApp());
}

class TouchShareApp extends StatelessWidget {
  const TouchShareApp({super.key});

  @override
  Widget build(BuildContext context) {
    return MaterialApp(
      title: 'TouchShare',
      debugShowCheckedModeBanner: false,
      theme: ThemeData(
        brightness: Brightness.dark,
        useMaterial3: true,
        colorSchemeSeed: Colors.teal,
      ),
      home: const HomeScreen(),
    );
  }
}
