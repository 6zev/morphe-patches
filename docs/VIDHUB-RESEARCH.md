# VidHub reverse-engineering notes

Target: VidHub 3.0.4 (versionCode 329), `com.oumi.utility.media.hub` (TV) and
`com.mac.utility.media.hub` (mobile). A local copy of the XAPK used for this analysis is in
`/tmp/vhcheck/v.xapk`; the base APK carries the shell dex and `assets/nedata.db`, while the
split `config.armeabi_v7a.apk` carries the native libraries.

## Framework and packing

Not Flutter: the APK has no `libflutter.so`/`libapp.so`. It is a Kotlin/Android TV app on VLC
(`libvlc.so`, `libvlcjni.so`, `libffmpegJNI.so`) with Play Billing and Firebase.

The manifest application is `com.netease.nis.wrapper.MyApplication` (NetEase NIS / 易盾
`7.6.0_744`). The visible `classes.dex` is only 55 KB of shell classes; the real application is
encrypted in `assets/nedata.db` (18 MB) and decrypted at runtime by `libnesec.so`.

## Native boundary

`libnesec.so` is a self-decrypting ELF:

- `.gnu.fragment` (vaddr `0x154`–`0x80000`) is ciphertext on disk; disassembly of it yields
  random instructions. `JNI_OnLoad` is not an exported symbol; the only defined dynamic symbol
  is a single obfuscated-named function.
- `DT_INIT_ARRAY` has three real constructors (`0x95188`, `0x95224`, `0x95a38`) plus a zero
  entry. They unpack the library, so turning them into `ret`, as the tvQuickActions engine
  patch does, breaks the app.
- Imports include `dlopen`/`dlsym`, `mmap`/`mprotect`, `popen`, `getenv`, `readlink`, `uname`,
  `memcmp` — the usual anti-tamper/environment vocabulary.
- SONAME is `libsecexe.so`, which identifies the NIS build structurally.

There is no patchable install-source routine in the on-disk bytes. A native patch that edits
those bytes corrupts the unpacker. The native check is therefore defeated at the two layers
that *are* present in the APK:

1. **Verdict consumer** — the native engine reports its risk verdict to
   `NEDialog.showRiskMessage(int, String)`. `showProbation` calls it during
   `attachBaseContext`, and `exitApp` terminates the process. Those methods are in the visible
   shell dex and are reduced to no-ops.
2. **Library identity** — `libnesec.so` is checked by its ELF `DT_SONAME` (`libsecexe.so`) before
   the app is rebuilt, so a wrong or tampered shell is refused instead of patched blindly.

Morphe patcher 2.1, which this bundle compiles against, has no `retainOriginalV1Signature` /
`retainOriginalV2Signature` helpers. The functions do exist from patcher 2.9 onward, so
`VidhubNativePatch` looks them up reflectively at patch time and skips them on older patchers.
A build that verifies the original certificate from the signing block then keeps the developer's
certificate while Android installs it with the new signature.

## Shell classes (decompiled with jadx from the 55 KB dex)

`MyApplication.attachBaseContext`:

- loads `libnesec.so` through `MyJni.load`, unpacks the real application with `MyJni.cl`/`ra`;
- calls `NEDialog.showProbation(...)`, which calls `showRiskMessage(9, "")` when the probe string
  is empty;
- `mOfficial` is already `true` by default, but the patch reasserts it.

`NEDialog.showRiskMessage` shows the risk toast only when the package name returned by the
native side equals the app's package name — this is the "install from official source" gate.
`exitApp` starts a home intent and calls `System.exit(0)`.

`MyJni` exposes the native surface: `load`, `ra`, `run`, `ip`, `cl`, `cp`, `getEnvInfo`. The
premium classes behind the shell are named `com.mac.utility.media.hub.core.licenses.*` in both
packages.

## Premium logic (cross-checked with vipfucker v0.0.9)

`qianqi32/vipfucker` lists VidHub as "全版本通杀 / 解锁本地会员". Its rule hooks:

| Class / preference | Forced value |
| --- | --- |
| `LicensesHelper.isVip()` | `true` |
| `LicensesHelper.getLicenses()` / `getValidLicenses()` | `[VHLicense(0, null)]` |
| `LicensesHelper.setLicenses(List)` | no-op |
| `SharedUtils.isLogon()` | `true` |
| `MCSettings.getVideoPlayLimitCount()` | `Integer.MAX_VALUE` |
| `MCSettings.getPlayedMediaCount()` | `0` |
| `PlayableMediaItem.isVipLimited*()` | `false` |
| `PurchasedActivity` launch / `VideoPlayActivity.needShowPurchase` | redirected / `false` |

Morphe, like ReSeam, has no runtime hooking API. The patch reproduces the data state those
hooks force: it seeds every plausible preference file with the VIP/login booleans, maximum
expiry timestamps, a permanent VIP type and unlimited/zero playback counters, and reflects into
`LicensesHelper.setLicenses([VHLicense(0, null)])` once the decrypted classes are visible.
Because this happens in `attachBaseContext`, before the real `Application.onCreate`, the values
are in place before the first licence read.

## Leaked preference keys

`VHLicensePrefs`, `encrypted_licenses`, `encrypted_licenses_iv`, `licenses`,
`licenses_response_key`, `licenses_api_key`, `licenses_api_secret`, `iap_licenses_updated`,
`logon`, `PERMANENT_VIP`, `vip_type`, `vip_info`, `vip_level_label`, `isVip`, `vip`, `svip`,
`vip_expire`, `thirdPartyVipExpire`, `VIDEO_PLAY_LIMIT_COUNT`, `PLAYED_MEDIA_COUNT`.

## Testing on a device

Install the patched XAPK with an official installer tag so the NIS install-source probe has a
chance to pass even before the patch takes effect:

```sh
adb install-multiple -r -i com.android.vending base.apk config.armeabi_v7a.apk
```

Uninstall any previous VidHub first so stale `shared_preferences` cannot overwrite the seeded
values. Check the purchase page and the playback quota, then read logcat for `NEDialog` risk
messages; none should appear.
