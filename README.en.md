<p align="right"><a href="README.md">한국어</a> &nbsp;|&nbsp; <b>English</b></p>

<div align="center">

<img src="docs/icon.svg" width="96" height="96" alt="Penbrim">

# Penbrim

### Write on the lecture. Ask right where you are.

Annotate lecture PDFs with the S Pen on a Galaxy Tab, and ask an AI about exactly what's on the page.<br>
Pick up the same notes on your Mac.

<br>

<a href="https://github.com/JHKS24/penbrim/releases/latest/download/Penbrim.apk"><img src=".github/readme/download-android-en.png" width="267" alt="Download Android APK"></a>
&nbsp;
<a href="https://github.com/JHKS24/penbrim/releases/latest/download/Penbrim-Mac.zip"><img src=".github/readme/download-mac-en.png" width="274" alt="Download for Mac (.zip)"></a>

<a href="https://github.com/JHKS24/penbrim/releases/latest"><img alt="Latest version" src="https://img.shields.io/github/v/release/JHKS24/penbrim?style=flat-square&label=version&color=364d9b"></a>
<a href="LICENSE"><img alt="MIT License" src="https://img.shields.io/github/license/JHKS24/penbrim?style=flat-square&label=license&color=364d9b"></a>
<img alt="Android 13 or later" src="https://img.shields.io/badge/Android-13%2B-262626?style=flat-square&logo=android&logoColor=white">
<img alt="macOS 14 or later" src="https://img.shields.io/badge/macOS-14%2B-262626?style=flat-square&logo=apple&logoColor=white">

[Site](https://jhks24.github.io/penbrim/en/) &nbsp;|&nbsp; [Features](#features) &nbsp;|&nbsp; [Download](#download-and-install) &nbsp;|&nbsp; [FAQ](#faq) &nbsp;|&nbsp; [Build from source](#build-from-source)

</div>

<br>

<img src=".github/readme/banner-en.webp" width="100%" alt="The same lecture notes open on a Galaxy Tab and on a Mac: a refrigeration cycle PDF with a pen underline, a circle, an arrow and the note h = const">

<p align="center"><sub>The app is free and has no ads. AI features use your own ChatGPT account or an API key for a service such as OpenAI, Claude or Gemini.</sub></p>

<br>

## Features

### Write right on the printed page

Switch between pen, highlighter, shapes and eraser from the toolbar. Handwritten formulas stay exactly as you wrote them, and you can lasso your writing and memos to move them to another page.

<img src="docs/shots/en/write-zoom.webp" width="100%" alt="A lecture page on the coefficient of performance: printed COP formulas with a blue underline, a red box and a star, and handwritten working beside them">

### Ask about exactly what you see

A graph or a formula: the AI answers about the part you pick. Quick questions such as Summarize, Translate, Explain simply, Key points, Solve, Proofread and Quiz send in one tap, and the pencil lets you edit the wording before it goes. Answers, formulas included, stay in the panel beside your notes, ready to open again.

<img src="docs/shots/en/ask-1.webp" width="100%" alt="A P-h chart framed by a selection box, with Explain this area, Ask your own, Read text and Handwriting to text buttons below">

<p align="center">
  <img src="docs/shots/en/ask-2.webp" width="44%" alt="The quick question list: Summarize, Translate, Explain simply, Key points, Solve, Proofread and Quiz">
  &nbsp;&nbsp;
  <img src="docs/shots/en/ask-3.webp" width="44%" alt="The AI panel answering why the expansion valve is a vertical line, with a formula">
</p>

> [!NOTE]
> The next update adds a prompt manager, where you write your own question prompts and keep them in one place.

### Bring your own AI

Sign in with a ChatGPT account or add an API key. A model server on your own computer works too. You pay the service you connect; Penbrim charges nothing.

| How you connect | Services |
| --- | --- |
| Sign in with an account | ChatGPT |
| API key | OpenAI, Claude, Gemini, DeepSeek, OpenRouter |
| Your own computer | A model server you run |

Keys and sign-ins are stored encrypted on the device. Only the screen and notes you choose go to that AI when you ask.

<p align="center"><img src="docs/shots/en/connect.webp" width="52%" alt="The Add AI connection dialog: ChatGPT account, OpenAI API, Claude API, Gemini API, DeepSeek, OpenRouter"></p>

### Read a Korean handout in English (beta)

Turn on translation and the page's text changes to English in place, set again in its original size, weight and colour. Lines that hold only formulas or numbers and list markers stay as they are. Your handwriting stays on top of the translation.

<p align="center"><img src="docs/shots/en/translate-zoom.webp" width="72%" alt="A Korean refrigeration cycle lecture page translated into English in place. List markers and the handwritten circle and arrow stay"></p>

### Mark what you'll come back to

Stick a memo on any page, and open bookmarked pages straight from the list. A memo can change colour or fold away.

<p align="center">
  <img src="docs/shots/en/memo.webp" width="54%" alt="A yellow memo titled On the exam next to handwritten working">
  &nbsp;&nbsp;
  <img src="docs/shots/en/bookmarks.webp" width="40%" alt="The bookmark list: Page 3, Page 4 On the exam, Page 5">
</p>

### Record while you write

Recording keeps going and so does your writing. Drifted off for a moment? Tap **Catch up**: the transcript and the screen go to your AI, which tells you what is being covered and what you missed. **Find place** shows the page the lecture is on.

<img src="docs/shots/en/recording-1280.webp" width="100%" alt="A lecture page while recording, with time, Find place, Memo, Dictation, API transcription and Catch up in the top bar">

<p align="center"><sub>Transcription uses the OpenAI API.</sub></p>

### Pick up your tablet notes on the Mac

Connect Google Drive and open the same notes on your Mac to read, write and ask. If you like, only files encrypted on your device go to Drive.

<table>
  <tr>
    <th>Galaxy Tab</th>
    <th>Mac</th>
  </tr>
  <tr>
    <td><img src="docs/shots/en/tablet.webp" width="400" alt="Page 2 of the refrigeration lecture with handwriting, on a Galaxy Tab"></td>
    <td><img src="docs/shots/en/mac-1280.webp" width="400" alt="The same page in Penbrim's Mac window, with the handwriting from the tablet"></td>
  </tr>
</table>

<br>

## Download and install

| Device | File | Requires |
| --- | --- | --- |
| Galaxy Tab (Android) | [**Penbrim.apk**](https://github.com/JHKS24/penbrim/releases/latest/download/Penbrim.apk) | Android 13 or later, 64-bit ARM |
| Mac | [**Penbrim-Mac.zip**](https://github.com/JHKS24/penbrim/releases/latest/download/Penbrim-Mac.zip) | macOS 14 or later, Apple silicon |

Once installed, the app tells you about new versions and updates itself. Every version and what changed is in [Releases](https://github.com/JHKS24/penbrim/releases).

**Galaxy Tab**

1. Download the APK in the tablet's browser.
2. When asked, allow that browser to install apps.
3. Tap the downloaded file again to install.

<details>
<summary>If installation is blocked</summary>
<br>

With Auto Blocker on, Galaxy devices refuse apps from a browser. Turn it off in **Settings > Security and privacy > Auto Blocker**, install, then turn it back on.

</details>

**Mac**

1. Open the zip and move Penbrim to your Applications folder.
2. Open Penbrim.

<details>
<summary>If macOS stops it the first time</summary>
<br>

Penbrim comes from outside the App Store, so macOS may ask once. Go to **System Settings > Privacy & Security**, click **Open Anyway** near the bottom, then open it again.

</details>

<br>

## FAQ

<details>
<summary><b>Is it really free?</b></summary>
<br>

Yes. The app is free and has no ads. If you use AI features, the service you connect bills your account with it.

</details>

<details>
<summary><b>Where are my notes kept?</b></summary>
<br>

On your device. Connect Google Drive and they are backed up to the app's own space in your Drive and shared with your Mac. With encryption on, only files encrypted on your device are uploaded. The details are in the [privacy policy](https://jhks24.github.io/penbrim/en/privacy.html).

</details>

<details>
<summary><b>Which devices does it run on?</b></summary>
<br>

Tablets with Android 13 or later (64-bit ARM) and Macs with Apple silicon on macOS 14 or later. It is made for Galaxy Tabs with an S Pen.

</details>

<details>
<summary><b>Can I use it with just a Mac?</b></summary>
<br>

Yes. You can import PDFs on the Mac and write and ask there too.

</details>

<details>
<summary><b>Do I need a Google account?</b></summary>
<br>

No, not on a single device. Connect one to continue on your Mac or to back up.

</details>

<br>

## Build from source

| Folder | Contents |
| --- | --- |
| `app/` | Android app (Kotlin, Android 13 or later) |
| `mac/` | Mac app (Swift, macOS 14 or later, Apple silicon) |
| `docs/` | Website |
| `tools/` | Release packaging |

The Android app needs JDK 17 and the Android SDK (compileSdk 36).

```bash
./gradlew :app:assembleDebug
```

The Mac app needs Xcode 16 or later.

```bash
cd mac && ./build-app.sh
```

### Google Drive sync

The app uses only its own app-data folder in Drive (`drive.appdata`). To sync with an app you built yourself, turn on the Drive API in a Google Cloud project and create OAuth clients.

- **Android**: type Android, package name `kr.penlens.next` (`kr.penlens.next.debug` for debug builds) and the SHA-1 of your signing key
- **Mac**: type Desktop app. Save the downloaded JSON as `mac/oauth-client.json` and build.

<br>

## License

The app code is under the [MIT License](LICENSE). The third-party components below keep their own licenses.

- Lucide icons: `Lucide-LICENSE.txt`
- KaTeX, markdown-it, mermaid and the other libraries in the answer view: `app/src/main/assets/answer/THIRD-PARTY-LICENSES.txt`
- Math drawing on the Mac (SwiftMath) and its math fonts: `mac/Vendor/SwiftMath/LICENSE`, `mac/Vendor/SwiftMath/Sources/SwiftMath/mathFonts.bundle/`
- Other notices: `app/src/main/assets/licenses/`
