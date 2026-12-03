<p align="center">
  <img src="assets/app-icon.png" width="96" height="96" alt="FileUC Icon" />
</p>

<h1 align="center">FileUC</h1>

<p align="center">
  <strong>Universal File Utility for Windows &amp; Android</strong>
</p>

<p align="center">
  <img src="https://img.shields.io/badge/Platform-Windows%2010%20%7C%2011%20%2B%20Android-0078D6?style=flat-square" alt="Platform" />
  <img src="https://img.shields.io/badge/License-AGPLv3-blue?style=flat-square" alt="License" />
</p>

---

## Overview

**FileUC** is a lightweight desktop file utility for Windows and companion Android app (**FileUC Mobile**) designed to handle everyday file conversions, compression, document protection, batch renaming, and seamless encrypted phone-to-PC transfers without launching heavy applications or uploading private files to third-party sites.

Everything on Windows runs on demand from two cursor-anchored floating interfaces and a system tray companion, while FileUC Mobile connects directly over Wi-Fi or QR dropzones.

---

## Two View Modes

FileUC provides two distinct ways to trigger actions depending on whether you prefer mouse gestures or keyboard speed.

### 1. Donut HUD (`Ctrl + Drag`)

Designed for quick mouse-driven workflows in File Explorer:

- Hold **Ctrl** (or your configured modifier key) and drag one or more selected files or folders to open the radial Donut HUD around your cursor.
- Slices adapt automatically to the selected file types, expanding nested sub-menus such as **Office** or **Icon** options when hovered.
- Release the mouse button over any slice to run the action immediately.

### 2. Search HUD (`Ctrl + Space`)

Designed for keyboard navigation, clipboard workflows, and quick transfers from anywhere in Windows:

- **With files selected**: Opens a floating command bar with smart action chips and typo-tolerant keyword search. Press **Enter** or click a chip to run conversions, compress, rename, or share, or type `receive` to open Receive from Phone directly.
- **With clipboard content copied**: Automatically detects copied images, links, plain text, or file paths, previews them inline, and offers one-click conversion or **Share** actions.
- **With nothing selected**: Surfaces quick-access **Receive**, **Send**, and **QR Generator** chips so you can start a transfer or create a QR code in one step.

---

## Features

### Two-Way Phone and PC Sharing

- **Send Files and Folders (`Share` / `Send`)**: Pick files via the Search HUD **Send** action or trigger **Share** on selected items to generate a QR code and browser link. Single files download directly; multiple files or folders package into a downloadable ZIP archive.
- **Share Copied Text and Links**: Trigger **Share** when plain text or a URL is in your clipboard to open a mobile-friendly preview page with one-tap copy and direct link opening.
- **Receive from Phone (`Receive`)**: Summon a Receive QR code from the Search HUD, system tray (**Receive from Phone**), or an optional custom global shortcut. Scan with any standard mobile camera to upload multiple photos or files straight to your PC (`%USERPROFILE%\Documents\FileUC Received` by default, or any custom folder), or paste a quick note or link directly to your Windows clipboard.
- **Local Wi-Fi and Internet Modes**: Switch seamlessly between **LOCAL** (direct Wi-Fi LAN transfer) and **INTERNET** (temporary HTTPS Cloudflare Tunnel) directly on the QR card.

### FileUC Mobile Companion (Android)

- **QR Pairing & Persistent LAN Sync**: Pair your Android phone with your PC from **Preferences** (**Pair Phone**) over local Wi-Fi using certificate-pinned TLS and mDNS discovery (up to 3 paired PCs per phone, 2 paired phones per PC).
- **Direct Send & Instant Clipboard Push**: Once paired, push files, photos, links, or copied text in either direction without scanning a QR code each time — select paired PCs on Android or click **`Send to <Phone Name>`** directly inside the Windows Search or Share HUDs.
- **Quick Settings Drawer Tile**: Add **Send via FileUC** to your Android Quick Settings / notification drawer tiles to summon the compact Quick Actions bottom sheet over any screen for instant clipboard pushes, file picks, or QR scanning.
- **Notification Status Banner Trigger**: Tapping the ongoing FileUC status notification opens the same Quick Actions bottom sheet directly from your notification shade without launching the full app.
- **Android Share Sheet & Direct Share**: Send files, text, or links straight from any Android app into FileUC or directly to a pinned PC shortcut, and tap incoming PC notification banners to download files or copy pushed clipboard text.

### Instant QR Code Generator (`Ctrl + Shift + Q`)

- Generate standalone QR codes at any time without uploading anything.
- Supports **Link**, **Text**, and **Wi-Fi** modes (including automatic detection of your active Wi-Fi network name).

### Local File Conversions

- **Images**: Convert between **PNG**, **JPG**, **WebP**, **SVG**, and **ICO** (including multi-resolution **Icon Packs**), convert images to **PDF**, and accept **HEIC**, **AVIF**, **BMP**, and **TIFF** inputs.
- **PDF Suite**: Convert PDFs to **Word (DOCX)** or **Excel**, extract searchable text with **PDF OCR**, export pages as images, **Merge** multiple PDFs, and **Split** multi-page PDFs.
- **Office and Data Documents**: Convert **Word** (`doc`, `docx`), **PowerPoint** (`ppt`, `pptx`), and **Excel** (`xls`, `xlsx`) to **PDF**; convert across **XLSX**, **CSV**, and **JSON**; render **Markdown**, **Text**, and **HTML** to **PDF**, **HTML**, **TXT**, or **MD**.
- **Video and Audio** *(via optional FFmpeg plugin)*: Convert video to **GIF** or extract **MP3** audio, and transcode audio across **MP3**, **WAV**, **OGG**, **AAC**, and **FLAC**.
- **Archives**: Create **ZIP** or **7z** archives from any selection, and extract **ZIP**, **RAR**, **7z**, **TAR**, **GZ**, **BZ2**, and **XZ** archives.

### Compression, Security, and Utilities

- **Reduce Size**: Interactive HUD card to compress images, PDFs, videos, and audio toward a target file size (KB/MB).
- **PDF Lock and Unlock**: Encrypt PDFs with password protection or unlock existing password-protected PDFs right from the HUD.
- **Strip Metadata**: Remove EXIF and embedded metadata from images, video, and audio files before sharing.
- **Bulk Rename**: Batch-rename multiple selected files with sequential numbering and live output preview before applying changes.

### Preferences and Customization

- **Customizable Shortcuts**: Remap the Donut trigger modifier, Quick QR shortcut, Search HUD shortcut, and optional Receive from Phone shortcut.
- **Default Receive Folder**: Choose where phone uploads are saved or reset to the default location at any time.
- **Appearance and Behavior**: Switch between Light, Dark, and System themes, configure output placement (next to originals, custom folder, or ask), toggle detailed conversion progress, pause or resume from the system tray, and install optional plugins on demand.

---

## Installation

### Windows Desktop
1. Download **`FileUC-Setup.exe`** from the latest [GitHub Releases](https://github.com/Venkateshwar-T/fileuc/releases).
2. Double-click the installer to set up FileUC for your user account (no administrator prompt required).
3. Launch FileUC from the Start Menu or Desktop shortcut; it stays ready in your System Tray.

### Android Companion (`FileUC Mobile`)
1. Open FileUC **Preferences** on Windows and generate the local download QR code to transfer the bundled Android APK straight over Wi-Fi (or download **`FileUC-Mobile.apk`** from [GitHub Releases](https://github.com/Venkateshwar-T/fileuc/releases)).
2. Install the APK on Android, open **FileUC**, and tap **`+ Pair PC`** to scan the pairing QR shown in Windows **Preferences**.
3. *(Optional)* Edit your Android Quick Settings tiles and drag **Send via FileUC** into your notification drawer for one-tap access anywhere.

---

## License

Licensed under the [GNU Affero General Public License v3.0 (AGPLv3)](LICENSE).
