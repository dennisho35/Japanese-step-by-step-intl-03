import 'dart:async';
import 'dart:convert';
import 'package:connectivity_plus/connectivity_plus.dart';
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:permission_handler/permission_handler.dart';
import 'package:webview_flutter/webview_flutter.dart';
import 'package:webview_flutter_android/webview_flutter_android.dart';

void main() {
  WidgetsFlutterBinding.ensureInitialized();
  runApp(const JapaneseStepByStepOfflineApp());
}

class JapaneseStepByStepOfflineApp extends StatelessWidget {
  const JapaneseStepByStepOfflineApp({super.key});

  @override
  Widget build(BuildContext context) {
    return MaterialApp(
      title: 'Japanese Step by Step Offline',
      debugShowCheckedModeBanner: false,
      theme: ThemeData(
        colorScheme: ColorScheme.fromSeed(seedColor: const Color(0xFF1B365D)),
        useMaterial3: true,
      ),
      home: const OfflineWebViewShell(),
    );
  }
}

class OfflineWebViewShell extends StatefulWidget {
  const OfflineWebViewShell({super.key});

  @override
  State<OfflineWebViewShell> createState() => _OfflineWebViewShellState();
}

class _OfflineWebViewShellState extends State<OfflineWebViewShell> {
  static const MethodChannel _nativeChannel =
      MethodChannel('com.dennisho35.japanesestepbystep/native_bridge');

  late final WebViewController _webController;
  StreamSubscription<List<ConnectivityResult>>? _connSub;

  @override
  void initState() {
    super.initState();
    _initNativeCallbacks();
    _initWebView();
    _initConnectivityListener();
  }

  void _initNativeCallbacks() {
    _nativeChannel.setMethodCallHandler((MethodCall call) async {
      if (call.method == 'onNativeEvent') {
        final String jsonPayload = call.arguments as String;
        await _sendJsonToWeb(jsonPayload);
      }
    });
  }

  Future<void> _sendJsonToWeb(String rawJson) async {
    final String escaped = jsonEncode(rawJson);
    await _webController.runJavaScript(
      'if (window.onAndroidNativeBridgeResult) { window.onAndroidNativeBridgeResult($escaped); }',
    );
  }

  void _initConnectivityListener() {
    _connSub = Connectivity().onConnectivityChanged.listen((List<ConnectivityResult> results) {
      final bool online = results.any((r) => r != ConnectivityResult.none);
      final String msg = jsonEncode(<String, dynamic>{
        'event': 'network_change',
        'online': online,
      });
      _sendJsonToWeb(msg);
    });
  }

  void _initWebView() {
    late final PlatformWebViewControllerCreationParams params =
        const PlatformWebViewControllerCreationParams();
    final WebViewController controller =
        WebViewController.fromPlatformCreationParams(params);

    controller
      ..setJavaScriptMode(JavaScriptMode.unrestricted)
      ..setBackgroundColor(const Color(0xFFFAF8F5))
      ..addJavaScriptChannel(
        'AndroidNativeBridge',
        onMessageReceived: (JavaScriptMessage message) async {
          await _handleJsBridgeRequest(message.message);
        },
      )
      ..loadFlutterAsset('assets/japanese_step_by_step_app.html');

    if (controller.platform is AndroidWebViewController) {
      final AndroidWebViewController androidController =
          controller.platform as AndroidWebViewController;
      AndroidWebViewController.enableDebugging(false);
      androidController.setMediaPlaybackRequiresUserGesture(false);
      androidController.setOnPlatformPermissionRequest(
        (PlatformWebViewPermissionRequest request) async {
          final List<WebViewPermissionResourceType> types = request.types;
          bool granted = true;
          if (types.contains(WebViewPermissionResourceType.microphone)) {
            final PermissionStatus st = await Permission.microphone.request();
            if (!st.isGranted) granted = false;
          }
          if (types.contains(WebViewPermissionResourceType.camera)) {
            final PermissionStatus st = await Permission.camera.request();
            if (!st.isGranted) granted = false;
          }
          if (granted) {
            await request.grant();
          } else {
            await request.deny();
          }
        },
      );
    }

    _webController = controller;
  }

  Future<void> _handleJsBridgeRequest(String rawMessage) async {
    Map<String, dynamic> req = <String, dynamic>{};
    try {
      req = jsonDecode(rawMessage) as Map<String, dynamic>;
    } catch (_) {
      return;
    }

    final String action = (req['action'] ?? '').toString();
    final String reqId = (req['reqId'] ?? '').toString();

    try {
      if (action == 'startStt') {
        final PermissionStatus micStatus = await Permission.microphone.request();
        if (!micStatus.isGranted) {
          await _sendJsonToWeb(jsonEncode(<String, dynamic>{
            'reqId': reqId,
            'ok': false,
            'error': 'microphone_permission_denied',
          }));
          await _sendJsonToWeb(jsonEncode(<String, dynamic>{
            'event': 'stt_state',
            'state': 'ERROR',
            'error': 'microphone_permission_denied',
          }));
          return;
        }
      } else if (action == 'recognizeImageOcr') {
        await Permission.camera.request();
      }

      final String? nativeResp = await _nativeChannel.invokeMethod<String>(
        action,
        req,
      );
      if (nativeResp != null) {
        await _sendJsonToWeb(nativeResp);
      }
    } catch (e) {
      if (reqId.isNotEmpty) {
        await _sendJsonToWeb(jsonEncode(<String, dynamic>{
          'reqId': reqId,
          'ok': false,
          'error': e.toString(),
        }));
      }
    }
  }

  @override
  void dispose() {
    _connSub?.cancel();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      body: SafeArea(
        child: WebViewWidget(controller: _webController),
      ),
    );
  }
}
