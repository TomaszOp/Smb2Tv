# SMB2TV

[Polska wersja](README.PL.md) · [How it is built](SOURCE.md)

A simple app for Android TV for copying files to the TV over the home network, without a USB stick. Open the app on the TV,
then send files from a computer or a phone. They land in the TV's **Download** folder.

<p align="center">
  <img src="docs/transfer.svg" width="640" alt="A phone and a computer send files over the home network to the Download folder on Android TV">
</p>

## What it does

- Shares the **Download** folder in two ways at the same time:
  - as a **network folder** (Samba/SMB), for computers and file managers,
  - as a **web page**, for any device with a browser.
- Shows everything you need on the TV screen: the addresses, a ready command for Windows and a **QR code** that opens
  the web page on a phone.
- Shows the free space, and the name, amount copied and speed of the current transfer.
- Needs no login and no password.
- Copies files larger than 4 GB, if the TV's storage allows them.
- Keeps the screen on while the app is open, and asks before closing if files are being copied.
- Speaks English, Polish, German, French, Spanish and Czech. The app follows the language of the TV, the web page follows the language of the browser.

### The web page

- Browse folders and create new ones.
- Upload many files at once, also by drag and drop, with a progress bar. It asks before replacing a file.
- Download files from the TV.
- Delete files. Folders cannot be deleted from the web page.

## How to use it

1. Open SMB2TV on the TV and allow access to files.
2. Connect from another device in the same network. `ADDRESS` is the number shown on the TV screen.
   If another app on the TV already uses port 8080, the web page takes the first free port from 8081 to 8090, so copy
   the whole address from the screen or scan the QR code.

| From | What to do |
|---|---|
| Phone | Scan the QR code or open `http://ADDRESS:8080/` |
| Any computer | Open `http://ADDRESS:8080/` in a browser |
| Linux (Thunar, Nautilus) | Type `smb://ADDRESS:4450/Download` in the address bar; if asked, choose anonymous access |
| Windows 11 24H2 or newer | In Command Prompt: `net use Z: \\ADDRESS\Download /tcpport:4450 /user:tv tv` |
| File manager on a phone | Server ADDRESS, port 4450, share Download, guest |

3. Keep the app open until the files are copied. Leaving the app stops sharing.

Older versions of Windows can only use SMB port 445, which Android does not give to ordinary apps. Use the web page there.

The network folder always uses port 4450. If another app has taken it, the screen says so, and the web page still works.

## Security

- **There is no password.** While the app is open, anyone in the same network can read, change and delete files in the
  Download folder. Use it only in a network you trust.
- **Transfers are not encrypted.** Others in the same network may be able to see the files being copied.
- Connections are accepted only from the local network, and only while the app is on the screen.
- Only the Download folder is shared; nothing outside it can be reached.
- The `tv` account with the password `tv` is not a protection. Windows 11 may refuse passwordless access, so it needs
  some password to connect.

## Requirements

Android TV or Google TV with Android 5.0 or newer, connected to the home network by Wi-Fi or cable.

The app is not meant for Google Play: it deliberately targets Android 10 (`targetSdk 29`), because newer targets need
the "all files access" permission, which many TVs have no way to turn on.

## Adding a language

All texts of the app and of the web page are in one file. Copy `app/src/main/res/values/strings.xml` to
`app/src/main/res/values-xx/strings.xml` (for example `values-it`), remove the `app_name` line, translate the texts and
set `language` to the code of the language. No code changes are needed. Languages without a translation use English.

## Building

JDK 17 or newer and Android SDK 36:

    ./gradlew testDebugUnitTest lintRelease assembleRelease

The result is `app/build/outputs/apk/release/app-release-unsigned.apk`. Sign it with your own key (`apksigner`).

The SMB and web servers (`pl.smb2tv.core`) are plain Java with no libraries. `DevServer`, in the tests, runs both on
an ordinary computer.

## Disclaimer

This is a hobby project, made for private use and shared free of charge. It is provided "as is", without any warranty.
You use it at your own risk: to the extent permitted by law, the author is not liable for any damage, including lost or
damaged files. Keep copies of important files, and remember that the app has no password.

The project is independent. It is not affiliated with or endorsed by Google, Microsoft, the Samba project or any other
company. Android TV and Google TV are trademarks of Google LLC. QR Code is a registered trademark of DENSO WAVE
INCORPORATED. Other names belong to their owners and are used only to describe compatibility.

## License

[MIT](LICENSE), © 2026 tomaszop. Third-party notices: [THIRD-PARTY-NOTICES.md](THIRD-PARTY-NOTICES.md).
