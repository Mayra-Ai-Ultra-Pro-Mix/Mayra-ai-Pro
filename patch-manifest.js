// Adds the permissions and app-visibility entries Mayra needs to AndroidManifest.xml
const fs = require('fs');
let mode = process.argv[2] || 'native';
const f = 'android/app/src/main/AndroidManifest.xml';
let x = fs.readFileSync(f, 'utf8');
const perms = [
  'android.permission.INTERNET', 'android.permission.RECORD_AUDIO', 'android.permission.MODIFY_AUDIO_SETTINGS',
  'android.permission.CAMERA', 'android.permission.READ_CONTACTS', 'android.permission.CALL_PHONE',
  'android.permission.ACCESS_COARSE_LOCATION', 'android.permission.ACCESS_FINE_LOCATION',
  'android.permission.FOREGROUND_SERVICE', 'android.permission.FOREGROUND_SERVICE_MICROPHONE',
  'android.permission.POST_NOTIFICATIONS', 'android.permission.WAKE_LOCK',
  'android.permission.USE_EXACT_ALARM', 'android.permission.SCHEDULE_EXACT_ALARM', 'com.android.alarm.permission.SET_ALARM',
  'android.permission.SEND_SMS', 'android.permission.READ_PHONE_STATE', 'android.permission.ANSWER_PHONE_CALLS', 'android.permission.FOREGROUND_SERVICE_MEDIA_PROJECTION', 'android.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS'
];
let add = '';
for (const p of perms) if (!x.includes('"' + p + '"')) add += '    <uses-permission android:name="' + p + '" />\n';
// app usage time (Android "Usage access"): only works after the user turns it on for Mayra in Settings himself
if (!x.includes('android.permission.PACKAGE_USAGE_STATS')) {
  if (!x.includes('xmlns:tools=')) x = x.replace('<manifest ', '<manifest xmlns:tools="http://schemas.android.com/tools" ');
  add += '    <uses-permission android:name="android.permission.PACKAGE_USAGE_STATS" tools:ignore="ProtectedPermissions" />\n';
}
if (!x.includes('android.hardware.camera')) add += '    <uses-feature android:name="android.hardware.camera" android:required="false" />\n';
if (!x.includes('<queries>')) {
  add += `    <queries>
        <package android:name="com.whatsapp" />
        <package android:name="com.whatsapp.w4b" />
        <package android:name="org.telegram.messenger" />
        <package android:name="org.telegram.messenger.web" />
        <package android:name="com.google.android.youtube" />
        <package android:name="com.zhiliaoapp.musically" />
        <package android:name="com.ss.android.ugc.trill" />
        <package android:name="com.instagram.android" />
        <package android:name="com.snapchat.android" />
        <package android:name="com.facebook.katana" />
        <package android:name="com.mxtech.videoplayer.ad" />
        <package android:name="com.mxtech.videoplayer.pro" />
        <package android:name="com.android.chrome" />
        <package android:name="com.google.android.apps.maps" />
        <intent><action android:name="android.intent.action.VIEW" /><data android:scheme="whatsapp" /></intent>
        <intent><action android:name="android.intent.action.VIEW" /><data android:scheme="tel" /></intent>
        <intent><action android:name="android.intent.action.VIEW" /><data android:scheme="https" /></intent>
        <intent><action android:name="android.intent.action.VIEW" /><data android:scheme="tiktok" /></intent>
        <intent><action android:name="android.intent.action.VIEW" /><data android:scheme="instagram" /></intent>
        <intent><action android:name="android.intent.action.VIEW" /><data android:scheme="snapchat" /></intent>
        <intent><action android:name="android.intent.action.VIEW" /><data android:scheme="fb" /></intent>
        <intent><action android:name="android.intent.action.VIEW" /><data android:scheme="geo" /></intent>
        <intent><action android:name="android.intent.action.VIEW" /><data android:scheme="google.navigation" /></intent>
        <intent><action android:name="android.intent.action.VIEW" /><data android:scheme="sms" /></intent>
        <intent><action android:name="android.intent.action.VIEW" /><data android:scheme="market" /></intent>
        <intent><action android:name="android.intent.action.MAIN" /><category android:name="android.intent.category.LAUNCHER" /></intent>
    </queries>
`;
}
const pkg = JSON.parse(fs.readFileSync('capacitor.config.json', 'utf8')).appId;
const dir = 'android/app/src/main/java/' + pkg.replace(/\./g, '/');
fs.mkdirSync(dir, { recursive: true });
const javaFiles = ['MayraContactsPlugin.java'];
let reg = '        registerPlugin(MayraContactsPlugin.class);\n';
// (2026-12-17) native-noupd = the full native build without the Software Update part
const noUpd = mode === 'native-noupd';
if (noUpd) mode = 'native';
if (mode === 'native' || mode === 'access') {
  const withMedia = mode === 'native';
  let svc = '    <service android:name=".MayraAccessService" android:permission="android.permission.BIND_ACCESSIBILITY_SERVICE" android:exported="true"><intent-filter><action android:name="android.accessibilityservice.AccessibilityService" /></intent-filter><meta-data android:name="android.accessibilityservice" android:resource="@xml/mayra_access_config" /></service>\n';
  if (withMedia) svc += '    <service android:name=".ScreenCaptureService" android:exported="false" android:foregroundServiceType="mediaProjection" />\n';
  if (withMedia) svc += '    <service android:name=".ScreenRecordService" android:exported="false" android:foregroundServiceType="mediaProjection" />\n';
  if (withMedia) svc += '    <activity android:name=".MayraRecConsentActivity" android:theme="@android:style/Theme.Translucent.NoTitleBar" android:taskAffinity="com.rjbilal.mayraai.rec" android:excludeFromRecents="true" android:noHistory="false" android:exported="false" android:launchMode="singleTask" />\n';
  x = x.replace('</application>', svc + '</application>');
  javaFiles.push('MayraAccessPlugin.java', 'MayraAccessService.java');
  reg += '        registerPlugin(MayraAccessPlugin.class);\n';
  javaFiles.push('MayraBubble.java', 'MayraBubblePlugin.java', 'MayraTeamSpeaker.java');
  reg += '        registerPlugin(MayraBubblePlugin.class);\n';
  if (withMedia) { javaFiles.push('MayraMediaPlugin.java', 'ScreenCaptureService.java'); reg += '        registerPlugin(MayraMediaPlugin.class);\n'; }
  // screen + voice recording of a conversation (one video in the gallery)
  if (withMedia) { javaFiles.push('MayraRecPlugin.java', 'ScreenRecordService.java', 'MayraRecConsentActivity.java'); reg += '        registerPlugin(MayraRecPlugin.class);\n'; }
  fs.mkdirSync('android/app/src/main/res/xml', { recursive: true });
  fs.copyFileSync('mayra_access_config.xml', 'android/app/src/main/res/xml/mayra_access_config.xml');
  fs.mkdirSync('android/app/src/main/res/values', { recursive: true });
  fs.copyFileSync('mayra_strings.xml', 'android/app/src/main/res/values/mayra_strings.xml');
}
x = x.replace('</manifest>', '<uses-permission android:name="android.permission.FOREGROUND_SERVICE"/><uses-permission android:name="android.permission.FOREGROUND_SERVICE_MICROPHONE"/><uses-permission android:name="android.permission.POST_NOTIFICATIONS"/><uses-permission android:name="android.permission.RECORD_AUDIO"/></manifest>');

// Native advanced ad: only when the ads library was added to the build (marker written by add_native_ad.sh)
if (fs.existsSync('android/.native_ad_ok')) {
  javaFiles.push('MayraNativeAd.java');
  reg += '        registerPlugin(MayraNativeAd.class);\n';
}
// Saves files (generated web pages) to Downloads
javaFiles.push('MayraSave.java');
reg += '        registerPlugin(MayraSave.class);\n';
// Call & message alerts: a notification listener (Android runs it even when the app is closed)
javaFiles.push('MayraNotifyPlugin.java', 'MayraNotifyService.java');
reg += '        registerPlugin(MayraNotifyPlugin.class);\n';
x = x.replace('</application>', '    <service android:name=".MayraNotifyService" android:label="Mayra AI · call &amp; message alerts" android:permission="android.permission.BIND_NOTIFICATION_LISTENER_SERVICE" android:exported="true"><intent-filter><action android:name="android.service.notification.NotificationListenerService" /></intent-filter></service>\n</application>');
// (2026-12-04) "Hi Mayra" wake word (opt-in switch in the app) + the "both speakers" switch.
// The service runs in its own process so "Exit app" does not stop it. Without the speech model it simply stays off.
javaFiles.push('MayraSpeech.java', 'MayraWakeService.java');
reg += '        registerPlugin(MayraSpeech.class);\n';
x = x.replace('</application>', '    <service android:name=".MayraWakeService" android:process=":wake" android:exported="false" android:foregroundServiceType="microphone" />\n</application>');
// (2026-12-17) Software Update inside the app (downloads the new page files / the new APK from this repo)
if (!noUpd && mode !== 'plain') {
  javaFiles.push('MayraUpdate.java');
  reg += '        registerPlugin(MayraUpdate.class);\n';
  if (!x.includes('android.permission.REQUEST_INSTALL_PACKAGES')) add += '    <uses-permission android:name="android.permission.REQUEST_INSTALL_PACKAGES" />\n';
}
// (2026-12-25) YouTube Automation (Premium): Google's own permission window + the official YouTube API, no screen taps.
// Left out of native-noupd, so a problem with Google's sign-in library can never cost the whole app.
if (mode === 'native' && !noUpd) {
  const gf = 'android/app/build.gradle';
  let g = fs.readFileSync(gf, 'utf8');
  if (!g.includes('play-services-auth:')) { g = g.replace(/\ndependencies\s*\{/, m => m + '\n    implementation "com.google.android.gms:play-services-auth:21.6.0"'); fs.writeFileSync(gf, g); }
  if (g.includes('play-services-auth:')) { javaFiles.push('MayraYouTube.java'); reg += '        registerPlugin(MayraYouTube.class);\n'; }
}
// (2026-12-20) Mayra Remote (developer only): his own phone from a friend's WhatsApp / SMS
// (it needs MayraAccessService, so only in the builds that have it; other builds get a do-nothing MayraRemote)
if (mode === 'native' || mode === 'access') {
  javaFiles.push('RemoteCore.java', 'MayraRemote.java', 'MayraRemotePlugin.java');
  reg += '        registerPlugin(MayraRemotePlugin.class);\n';
  if (!x.includes('android.permission.MANAGE_EXTERNAL_STORAGE"')) add += '    <uses-permission android:name="android.permission.MANAGE_EXTERNAL_STORAGE" />\n';
  if (!x.includes('android.permission.ACCESS_BACKGROUND_LOCATION"')) add += '    <uses-permission android:name="android.permission.ACCESS_BACKGROUND_LOCATION" />\n';   // (2026-12-20) "#M location" while the app is closed
} else {
  fs.writeFileSync(dir + '/MayraRemote.java', 'package ' + pkg + ';\nfinal class MayraRemote { static boolean onPosted(android.content.Context c, android.service.notification.StatusBarNotification s) { return false; } }\n');
}
// (2026-12-19) Theme on the phone itself: still wallpaper (Home / Lock) and a Live Wallpaper service
javaFiles.push('MayraWallpaper.java', 'MayraWallpaperService.java');
reg += '        registerPlugin(MayraWallpaper.class);\n';
if (!x.includes('android.permission.SET_WALLPAPER"')) add += '    <uses-permission android:name="android.permission.SET_WALLPAPER" />\n';
fs.mkdirSync('android/app/src/main/res/xml', { recursive: true });
fs.copyFileSync('mayra_wallpaper.xml', 'android/app/src/main/res/xml/mayra_wallpaper.xml');
if (!fs.existsSync('android/app/src/main/res/values/mayra_strings.xml')) { fs.mkdirSync('android/app/src/main/res/values', { recursive: true }); fs.copyFileSync('mayra_strings.xml', 'android/app/src/main/res/values/mayra_strings.xml'); }
x = x.replace('</application>', '    <service android:name=".MayraWallpaperService" android:label="Mayra AI Theme" android:permission="android.permission.BIND_WALLPAPER" android:exported="true"><intent-filter><action android:name="android.service.wallpaper.WallpaperService" /></intent-filter><meta-data android:name="android.service.wallpaper" android:resource="@xml/mayra_wallpaper" /></service>\n</application>');
// Guide voice (phone's own text-to-speech)
javaFiles.push('MayraTTS.java');
reg += '        registerPlugin(MayraTTS.class);\n';
for (const jf of javaFiles) {
  if (!fs.existsSync(jf)) throw new Error('MISSING FILE in the repository root: ' + jf);
  const src = fs.readFileSync(jf, 'utf8').replace(/^package\s+[\w.]+;/m, 'package ' + pkg + ';');
  fs.writeFileSync(dir + '/' + jf, src);
}
fs.writeFileSync(dir + '/MainActivity.java', 'package ' + pkg + ';\n\nimport android.os.Bundle;\nimport com.getcapacitor.BridgeActivity;\n\npublic class MainActivity extends BridgeActivity {\n    @Override\n    public void onCreate(Bundle savedInstanceState) {\n' + reg + '        super.onCreate(savedInstanceState);\n    }\n}\n');
x = x.replace('</application>', '<meta-data android:name="com.google.android.gms.ads.APPLICATION_ID" android:value="ca-app-pub-3076525107457572~8103665304"/></application>');
x = x.replace('</manifest>', add + '</manifest>');
fs.writeFileSync(f, x);
console.log('Manifest patched (' + mode + ').');

// Google "Android developer verification": if the file adi-registration.properties exists in the repository root,
// put it into the app's assets folder so it ends up inside the APK (token comes from Play Console).
if (fs.existsSync('adi-registration.properties')) {
  fs.mkdirSync('android/app/src/main/assets', { recursive: true });
  fs.copyFileSync('adi-registration.properties', 'android/app/src/main/assets/adi-registration.properties');
  console.log('adi-registration.properties copied into the app assets');
} else {
  console.log('adi-registration.properties not found in the repository root (skipped)');
}

// Developer face check (2026-12-14): put the face-api library (MIT) and its 3 models into www/faceapi, so the face check
// works on the phone without downloading anything. If this step fails, the build goes on and the app loads them from the internet.
try {
  const path = require('path'), os = require('os'), cp = require('child_process');
  const out = 'www/faceapi', names = ['ssd_mobilenetv1_model', 'face_landmark_68_model', 'face_recognition_model'];
  if (fs.existsSync(out + '/face-api.js') && names.every(n => fs.existsSync(out + '/model/' + n + '.bin'))) {
    console.log('faceapi already in www/faceapi');
  } else {
    const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'faceapi-'));
    cp.execSync('npm pack @vladmandic/face-api@1.7.15 --silent', { cwd: tmp, stdio: ['ignore', 'pipe', 'inherit'], timeout: 240000 });
    const tgz = fs.readdirSync(tmp).find(n => n.endsWith('.tgz'));
    cp.execSync('tar xzf "' + tgz + '"', { cwd: tmp, timeout: 120000 });
    const P = path.join(tmp, 'package');
    fs.mkdirSync(out + '/model', { recursive: true });
    fs.copyFileSync(P + '/dist/face-api.js', out + '/face-api.js');
    if (fs.existsSync(P + '/LICENSE')) fs.copyFileSync(P + '/LICENSE', out + '/LICENSE');
    for (const n of names) {
      fs.copyFileSync(P + '/model/' + n + '-weights_manifest.json', out + '/model/' + n + '-weights_manifest.json');
      fs.copyFileSync(P + '/model/' + n + '.bin', out + '/model/' + n + '.bin');
    }
    console.log('faceapi copied into www/faceapi');
  }
} catch (e) { console.log('faceapi SKIPPED (the app will load it from the internet): ' + (e && e.message)); }
