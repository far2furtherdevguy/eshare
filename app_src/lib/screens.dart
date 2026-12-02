import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import 'applog.dart';
import 'engine.dart';

void _openLog(BuildContext context) {
  Navigator.of(context).push(
    MaterialPageRoute<void>(builder: (_) => const LogScreen()),
  );
}

// ======================================================================
// Home
// ======================================================================
class HomeScreen extends StatelessWidget {
  const HomeScreen({super.key});

  void _open(BuildContext context, bool sending) {
    Navigator.of(context).push(MaterialPageRoute<void>(
      builder: (_) => SessionScreen(sending: sending),
    ));
  }

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      body: SafeArea(
        child: Padding(
          padding: const EdgeInsets.all(24),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.stretch,
            children: [
              const SizedBox(height: 32),
              const Icon(Icons.nfc, size: 72),
              const SizedBox(height: 12),
              const Text('TouchShare',
                  textAlign: TextAlign.center,
                  style: TextStyle(fontSize: 32, fontWeight: FontWeight.bold)),
              const SizedBox(height: 8),
              const Text(
                'Send files by touching two phones together.',
                textAlign: TextAlign.center,
                style: TextStyle(color: Colors.white70, fontSize: 16),
              ),
              const Spacer(),
              _BigButton(
                  icon: Icons.upload_file,
                  label: 'Send',
                  onTap: () => _open(context, true)),
              const SizedBox(height: 16),
              _BigButton(
                  icon: Icons.download,
                  label: 'Receive',
                  onTap: () => _open(context, false)),
              const Spacer(),
              const Text(
                'Tip: turn on Bluetooth and Wi-Fi on both phones.',
                textAlign: TextAlign.center,
                style: TextStyle(color: Colors.white54, fontSize: 13),
              ),
              TextButton(
                onPressed: () => _openLog(context),
                child: const Text('Troubleshooting log'),
              ),
            ],
          ),
        ),
      ),
    );
  }
}

class _BigButton extends StatelessWidget {
  final IconData icon;
  final String label;
  final VoidCallback onTap;
  const _BigButton(
      {required this.icon, required this.label, required this.onTap});

  @override
  Widget build(BuildContext context) {
    return SizedBox(
      height: 110,
      child: FilledButton.tonal(
        onPressed: onTap,
        child: Column(
          mainAxisAlignment: MainAxisAlignment.center,
          children: [
            Icon(icon, size: 40),
            const SizedBox(height: 8),
            Text(label, style: const TextStyle(fontSize: 22)),
          ],
        ),
      ),
    );
  }
}

// ======================================================================
// Technical log (only place with technical text)
// ======================================================================
class LogScreen extends StatelessWidget {
  const LogScreen({super.key});

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      appBar: AppBar(
        title: const Text('Troubleshooting log'),
        actions: [
          IconButton(
            tooltip: 'Copy',
            icon: const Icon(Icons.copy),
            onPressed: () async {
              await Clipboard.setData(ClipboardData(text: AppLog.I.text));
              if (context.mounted) {
                ScaffoldMessenger.of(context).showSnackBar(
                  const SnackBar(content: Text('Log copied')),
                );
              }
            },
          ),
          IconButton(
            tooltip: 'Clear',
            icon: const Icon(Icons.delete_outline),
            onPressed: AppLog.I.clear,
          ),
        ],
      ),
      body: AnimatedBuilder(
        animation: AppLog.I,
        builder: (context, _) {
          final text = AppLog.I.text;
          return SingleChildScrollView(
            padding: const EdgeInsets.all(12),
            child: SelectableText(
              text.isEmpty ? '(empty)' : text,
              style: const TextStyle(fontFamily: 'monospace', fontSize: 11),
            ),
          );
        },
      ),
    );
  }
}

// ======================================================================
// Session (send / receive)
// ======================================================================
class SessionScreen extends StatefulWidget {
  final bool sending;
  const SessionScreen({super.key, required this.sending});

  @override
  State<SessionScreen> createState() => _SessionScreenState();
}

class _SessionScreenState extends State<SessionScreen>
    with SingleTickerProviderStateMixin {
  late final SessionController c = SessionController(widget.sending);
  late final AnimationController _pulse = AnimationController(
    vsync: this,
    duration: const Duration(milliseconds: 1400),
  )..repeat(reverse: true);

  @override
  void initState() {
    super.initState();
    c.init();
  }

  @override
  void dispose() {
    c.dispose();
    _pulse.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    return AnimatedBuilder(
      animation: c,
      builder: (context, _) {
        return Scaffold(
          appBar: AppBar(
            title: Text(widget.sending ? 'Send' : 'Receive'),
            actions: [
              IconButton(
                tooltip: 'Troubleshooting log',
                icon: const Icon(Icons.article_outlined),
                onPressed: () => _openLog(context),
              ),
            ],
          ),
          body: SafeArea(child: _body()),
        );
      },
    );
  }

  Widget _body() {
    switch (c.phase) {
      case Phase.pick:
        return _pick();
      case Phase.starting:
        return const Center(child: CircularProgressIndicator());
      case Phase.touching:
        return _touch();
      case Phase.connecting:
        return _connecting();
      case Phase.offer:
        return _offer();
      case Phase.transferring:
        return _transferring();
      case Phase.done:
        return _done();
      case Phase.declined:
        return _result(
          Icons.block,
          Colors.orangeAccent,
          'Transfer declined',
          'The other phone chose not to receive the files.',
        );
      case Phase.error:
        return _error();
    }
  }

  // ---------- shared bits ----------
  Widget _card(IconData icon, Color color, String text, {Widget? trailing}) {
    return Card(
      margin: const EdgeInsets.symmetric(vertical: 6),
      child: Padding(
        padding: const EdgeInsets.all(14),
        child: Row(
          children: [
            Icon(icon, color: color),
            const SizedBox(width: 12),
            Expanded(child: Text(text, style: const TextStyle(fontSize: 15))),
            if (trailing != null) trailing,
          ],
        ),
      ),
    );
  }

  Widget _fileTile(FileInfo f) {
    return ListTile(
      dense: true,
      contentPadding: EdgeInsets.zero,
      leading: const Icon(Icons.insert_drive_file_outlined),
      title: Text(f.name, maxLines: 1, overflow: TextOverflow.ellipsis),
      subtitle: Text(fmtBytes(f.size)),
    );
  }

  Widget _badge() {
    if (c.via.isEmpty) return const SizedBox.shrink();
    final fast = c.via == 'Wi-Fi';
    return Chip(
      avatar: Icon(fast ? Icons.bolt : Icons.bluetooth,
          size: 18, color: fast ? Colors.amber : Colors.lightBlueAccent),
      label: Text(fast ? 'Fast (Wi-Fi)' : 'Slow (Bluetooth)'),
    );
  }

  // ---------- pick files ----------
  Widget _pick() {
    final total = c.files.fold<int>(0, (a, f) => a + f.size);
    return Padding(
      padding: const EdgeInsets.all(16),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          const Text('1. Choose what to send',
              style: TextStyle(fontSize: 20, fontWeight: FontWeight.w600)),
          const SizedBox(height: 12),
          FilledButton.tonalIcon(
            onPressed: c.pickFiles,
            icon: const Icon(Icons.add),
            label: Text(c.files.isEmpty ? 'Add files' : 'Choose different files'),
          ),
          const SizedBox(height: 8),
          Expanded(
            child: c.files.isEmpty
                ? const Center(
                    child: Text(
                      'Photos, videos, documents, apps - any file, any size.',
                      textAlign: TextAlign.center,
                      style: TextStyle(color: Colors.white60),
                    ),
                  )
                : ListView(children: [for (final f in c.files) _fileTile(f)]),
          ),
          if (c.files.isNotEmpty)
            Padding(
              padding: const EdgeInsets.only(bottom: 8),
              child: Text('${c.files.length} file(s) - ${fmtBytes(total)}',
                  textAlign: TextAlign.center),
            ),
          FilledButton(
            onPressed: c.files.isEmpty ? null : c.startTouch,
            child: const Text('Next'),
          ),
        ],
      ),
    );
  }

  // ---------- touch ----------
  Widget _touch() {
    final near = c.nearby();
    final warns = c.warnings();
    final total = c.files.fold<int>(0, (a, f) => a + f.size);
    return ListView(
      padding: const EdgeInsets.all(20),
      children: [
        const SizedBox(height: 8),
        Center(
          child: ScaleTransition(
            scale: Tween<double>(begin: 0.88, end: 1.0).animate(
                CurvedAnimation(parent: _pulse, curve: Curves.easeInOut)),
            child: Container(
              width: 180,
              height: 180,
              decoration: const BoxDecoration(
                  shape: BoxShape.circle, color: Color(0x3326A69A)),
              child: const Icon(Icons.nfc, size: 88),
            ),
          ),
        ),
        const SizedBox(height: 16),
        Text(
          widget.sending
              ? 'Touch this phone to the receiving phone'
              : 'Touch this phone to the sending phone',
          textAlign: TextAlign.center,
          style: const TextStyle(fontSize: 20, fontWeight: FontWeight.w600),
        ),
        if (widget.sending)
          Padding(
            padding: const EdgeInsets.only(top: 6),
            child: Text('${c.files.length} file(s) ready - ${fmtBytes(total)}',
                textAlign: TextAlign.center,
                style: const TextStyle(color: Colors.white70)),
          ),
        const SizedBox(height: 20),
        for (final w in warns) _card(Icons.warning_amber, Colors.orangeAccent, w),
        if (near.isEmpty)
          _card(
            Icons.search,
            Colors.white60,
            widget.sending
                ? 'Looking for the other phone. It needs to be on the Receive screen.'
                : 'Looking for the other phone. It needs to be on the Send screen.',
          )
        else
          for (final p in near)
            _card(
              p.type == 2 ? Icons.tablet_android : Icons.smartphone,
              Colors.greenAccent,
              '${p.kind} found - ${c.distanceLabel(p.avgRssi ?? -100)}',
              trailing: FilledButton(
                onPressed: () => c.connectManually(p),
                child: const Text('Connect'),
              ),
            ),
        const SizedBox(height: 8),
        ExpansionTile(
          tilePadding: EdgeInsets.zero,
          title: const Text('More options'),
          children: [
            Align(
              alignment: Alignment.centerLeft,
              child: Text('How close counts as touching: ${c.threshold.round()}'),
            ),
            Slider(
              value: c.threshold,
              min: -90,
              max: -30,
              divisions: 60,
              onChanged: (v) {
                c.threshold = v;
                setState(() {});
              },
            ),
            SwitchListTile(
              contentPadding: EdgeInsets.zero,
              title: const Text('Detect touch by sound'),
              subtitle: const Text('Helps tablets. Needs media volume up.'),
              value: c.useUltra,
              onChanged: c.setUltra,
            ),
            OutlinedButton(
              onPressed: c.simulateTap,
              child: const Text('Pretend we just touched (press on both)'),
            ),
          ],
        ),
      ],
    );
  }

  // ---------- connecting ----------
  Widget _connecting() {
    final prompt = c.stageCode == 'prompt';
    return Center(
      child: Padding(
        padding: const EdgeInsets.all(24),
        child: Column(
          mainAxisSize: MainAxisSize.min,
          children: [
            const Icon(Icons.check_circle, size: 72, color: Colors.greenAccent),
            const SizedBox(height: 8),
            const Text('Phones found each other',
                style: TextStyle(fontSize: 20, fontWeight: FontWeight.w600)),
            const SizedBox(height: 28),
            const CircularProgressIndicator(),
            const SizedBox(height: 20),
            Text(c.stageMsg,
                textAlign: TextAlign.center, style: const TextStyle(fontSize: 17)),
            if (prompt)
              Padding(
                padding: const EdgeInsets.only(top: 16),
                child: _card(Icons.touch_app, Colors.amber,
                    'Android will ask to join a Wi-Fi network. Tap Connect.'),
              ),
            const SizedBox(height: 24),
            TextButton(
              onPressed: () => Navigator.of(context).pop(),
              child: const Text('Cancel'),
            ),
          ],
        ),
      ),
    );
  }

  // ---------- offer ----------
  Widget _offer() {
    return Padding(
      padding: const EdgeInsets.all(16),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Text('${c.offerFrom} wants to send you',
              textAlign: TextAlign.center,
              style: const TextStyle(fontSize: 20, fontWeight: FontWeight.w600)),
          const SizedBox(height: 4),
          Text('${c.offerFiles.length} file(s) - ${fmtBytes(c.total)}',
              textAlign: TextAlign.center,
              style: const TextStyle(color: Colors.white70)),
          const SizedBox(height: 12),
          Expanded(
            child: ListView(children: [for (final f in c.offerFiles) _fileTile(f)]),
          ),
          FilledButton(
              onPressed: () => c.respond(true), child: const Text('Accept')),
          const SizedBox(height: 8),
          OutlinedButton(
              onPressed: () => c.respond(false), child: const Text('Decline')),
        ],
      ),
    );
  }

  // ---------- transferring ----------
  Widget _transferring() {
    final frac = c.total <= 0 ? 0.0 : (c.done / c.total).clamp(0.0, 1.0);
    final remaining = c.total - c.done;
    final eta = (c.speed > 1 && remaining > 0) ? (remaining / c.speed).round() : 0;
    return Center(
      child: Padding(
        padding: const EdgeInsets.all(24),
        child: Column(
          mainAxisSize: MainAxisSize.min,
          children: [
            Text(widget.sending ? 'Sending...' : 'Receiving...',
                style: const TextStyle(fontSize: 24, fontWeight: FontWeight.w600)),
            const SizedBox(height: 8),
            _badge(),
            const SizedBox(height: 20),
            LinearProgressIndicator(value: frac, minHeight: 12),
            const SizedBox(height: 14),
            Text('${(frac * 100).toStringAsFixed(0)}%',
                style: const TextStyle(fontSize: 32, fontWeight: FontWeight.bold)),
            const SizedBox(height: 4),
            Text('${fmtBytes(c.done)} of ${fmtBytes(c.total)}'),
            const SizedBox(height: 4),
            Text(
              '${fmtBytes(c.speed)}/s${eta > 0 ? "  -  about ${fmtEta(eta)} left" : ""}',
              style: const TextStyle(color: Colors.white70),
            ),
            const SizedBox(height: 14),
            if (c.curFile.isNotEmpty)
              Text('File ${c.idx} of ${c.count}: ${c.curFile}',
                  maxLines: 2,
                  textAlign: TextAlign.center,
                  overflow: TextOverflow.ellipsis,
                  style: const TextStyle(color: Colors.white70)),
            const SizedBox(height: 24),
            const Text('Keep both phones close together and the screens on.',
                textAlign: TextAlign.center,
                style: TextStyle(color: Colors.white54, fontSize: 13)),
            const SizedBox(height: 8),
            TextButton(
              onPressed: () => Navigator.of(context).pop(),
              child: const Text('Cancel'),
            ),
          ],
        ),
      ),
    );
  }

  // ---------- done ----------
  Widget _done() {
    return ListView(
      padding: const EdgeInsets.all(24),
      children: [
        const SizedBox(height: 16),
        const Icon(Icons.check_circle, size: 110, color: Colors.greenAccent),
        const SizedBox(height: 12),
        Text(
          widget.sending
              ? 'Sent ${c.sentCount} file(s)'
              : 'Received ${c.saved.length} file(s)',
          textAlign: TextAlign.center,
          style: const TextStyle(fontSize: 26, fontWeight: FontWeight.bold),
        ),
        const SizedBox(height: 6),
        Center(child: _badge()),
        if (widget.sending)
          Text(fmtBytes(c.sentBytes),
              textAlign: TextAlign.center,
              style: const TextStyle(color: Colors.white70)),
        if (!widget.sending)
          const Padding(
            padding: EdgeInsets.only(top: 4),
            child: Text(
              'Saved in your Downloads, Pictures, Movies or Music folder, inside "TouchShare".',
              textAlign: TextAlign.center,
              style: TextStyle(color: Colors.white70, fontSize: 13),
            ),
          ),
        const SizedBox(height: 16),
        if (!widget.sending)
          for (final f in c.saved)
            ListTile(
              contentPadding: EdgeInsets.zero,
              leading: const Icon(Icons.insert_drive_file_outlined),
              title: Text(f.name, maxLines: 1, overflow: TextOverflow.ellipsis),
              subtitle: Text(fmtBytes(f.size)),
              trailing: TextButton(
                onPressed: () => c.openSaved(f),
                child: const Text('Open'),
              ),
            ),
        const SizedBox(height: 16),
        FilledButton(
          onPressed: () => Navigator.of(context).pop(),
          child: const Text('Done'),
        ),
      ],
    );
  }

  // ---------- error / result ----------
  Widget _result(IconData icon, Color color, String title, String text) {
    return Center(
      child: Padding(
        padding: const EdgeInsets.all(24),
        child: Column(
          mainAxisSize: MainAxisSize.min,
          children: [
            Icon(icon, size: 80, color: color),
            const SizedBox(height: 16),
            Text(title,
                textAlign: TextAlign.center,
                style: const TextStyle(fontSize: 22, fontWeight: FontWeight.w600)),
            const SizedBox(height: 8),
            Text(text, textAlign: TextAlign.center, style: const TextStyle(fontSize: 16)),
            const SizedBox(height: 24),
            FilledButton(onPressed: c.retry, child: const Text('Try again')),
            const SizedBox(height: 8),
            TextButton(
              onPressed: () => Navigator.of(context).pop(),
              child: const Text('Back'),
            ),
          ],
        ),
      ),
    );
  }

  Widget _error() {
    return Center(
      child: SingleChildScrollView(
        padding: const EdgeInsets.all(24),
        child: Column(
          mainAxisSize: MainAxisSize.min,
          children: [
            const Icon(Icons.error_outline, size: 80, color: Colors.redAccent),
            const SizedBox(height: 16),
            const Text("That didn't work",
                style: TextStyle(fontSize: 22, fontWeight: FontWeight.w600)),
            const SizedBox(height: 8),
            Text(c.error,
                textAlign: TextAlign.center, style: const TextStyle(fontSize: 16)),
            const SizedBox(height: 16),
            if (!c.permissionIssue)
              const Text(
                'Check that Bluetooth and Wi-Fi are on and the phones are touching. '
                'If it keeps failing, turn Bluetooth off and on.',
                textAlign: TextAlign.center,
                style: TextStyle(color: Colors.white60, fontSize: 13),
              ),
            const SizedBox(height: 20),
            FilledButton(onPressed: c.retry, child: const Text('Try again')),
            if (c.permissionIssue)
              TextButton(
                onPressed: c.openSettings,
                child: const Text('Open app settings'),
              ),
            TextButton(
              onPressed: () => _openLog(context),
              child: const Text('View details'),
            ),
            TextButton(
              onPressed: () => Navigator.of(context).pop(),
              child: const Text('Back'),
            ),
          ],
        ),
      ),
    );
  }
}
