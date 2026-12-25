# collab

`collab` is a general-purpose Android URL shell. It scans QR codes, stores URLs in an encrypted local list, and opens them in a single WebView. Links can point to any site or service.

## Features

- Add links by scanning QR codes. Any valid HTTPS URL from any site with a valid host is supported; fragments are optional and userinfo is rejected. Only HTTPS is supported.
- Follow the device language automatically, with English and Simplified Chinese interface resources.
- Follow the system light/dark theme for app chrome and web content: app screens use Material 3 light and dark color schemes, and the retained WebView receives updated theme and darkening settings when the system UI mode changes without being recreated. Web content follows `prefers-color-scheme` from the app theme; algorithmic darkening uses AndroidX WebKit (`FORCE_DARK_AUTO` on Android 10-12 where supported and `setAlgorithmicDarkeningAllowed` on Android 13+ where supported). Page colors remain controlled by each site's CSS; the app never injects CSS or JavaScript to invert pages, a page may opt out of algorithmic darkening, and Android 8-9 have no platform algorithmic darkening fallback. Older WebView implementations may need a page refresh before `prefers-color-scheme` changes are repainted.
- Store each URL verbatim, byte-for-byte identical to the scanned result, without decoding or normalization. This preserves `%2F`, additional `#` characters, Unicode, duplicate query parameters, and other original content.
- Deduplicate identical URLs exactly. Scanning a duplicate selects the existing entry and updates its most-recent-opened timestamp.
- Sort entries by most recent use; unopened entries are ordered by creation/last-seen time.
- Give custom names priority over page titles. Trimmed non-empty page titles from the current WebView are kept as-is, so generic titles are not split or suffixed; blank and placeholder titles such as `collab`, `WebView`, and `about:blank` are ignored. Automatic titles never overwrite custom names.
- Delete entries. Deleting the entry currently being viewed returns to the list.
- Encrypt local storage with a non-exportable AES key in Android Keystore, AES/GCM/NoPadding, random IVs, a versioned envelope with AAD, whole-file JSON encryption, and atomic replacement via a temporary file and rename. Load or write failures produce a readable error instead of falling back to plaintext.
- Persist only `screen` and `currentEntryId` (a UUID) in `SavedStateHandle` for navigation; never persist URLs there. The scanner returns to the list after process restoration, and the web view returns to the list if its entry no longer exists.

## Build

A JDK and the Android SDK are required. The project uses these local toolchain paths by default:

```bash
export JAVA_HOME=$HOME/.local/share/craft-toolchain/jdk
export ANDROID_HOME=$HOME/.local/share/craft-toolchain/android-sdk
./gradlew assembleDebug
```

Run the JVM unit tests:

```bash
export JAVA_HOME=$HOME/.local/share/craft-toolchain/jdk
export ANDROID_HOME=$HOME/.local/share/craft-toolchain/android-sdk
./gradlew testDebugUnitTest
```

## Permissions

- `android.permission.CAMERA`: scan QR codes containing URLs.
- `android.permission.INTERNET`: open HTTPS pages in the WebView.

The app does not request storage, location, or background-execution permissions. It sets `usesCleartextTraffic=false` and loads only HTTPS. Backup and device migration are disabled with `allowBackup=false` and `fullBackupContent=false`; `dataExtractionRules` excludes every storage domain.

## Security boundaries

- **No service-specific integration required**: collab works directly with scanned URLs and does not require changes to the destination site or service, client plugins, or new APIs.
- **One WebView retained across configuration changes**: the app maintains a single WebView retained by the ViewModel. Rotation and other configuration changes reuse that WebView and do not reload the page. Switching to a different entry still reloads the single WebView. System light/dark changes refresh the retained WebView's theme and darkening settings in place; page colors are still ultimately controlled by the site's CSS and the installed WebView implementation.
- **In-memory retention is best-effort**: the retained page stays in memory and may keep active connections only while the Android process survives. The app starts no foreground service to keep the process alive, and background connectivity is best-effort; Android process death or the network dropping idle connections is not prevented and still requires the page to reconnect or reload. Real-time connectivity is not guaranteed while the app is in the background.
- **Deletion cannot be undone**: deleting an entry immediately and permanently removes its local record. There is no trash or undo operation.
- **Changed URLs require a new scan**: if a site creates a new room or session at a different URL, the old saved entry does not follow it automatically. Scan the new QR code to add the new URL.
- **Local data protection**: the entire entry list is encrypted in the app-private `filesDir`. The key is non-exportable and remains in Android Keystore. Ciphertext does not contain the original URLs. Tampered files or a mismatched key cause decryption to fail; the app never falls back to reading plaintext.
