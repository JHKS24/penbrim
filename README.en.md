<p align="right"><a href="README.md">한국어</a> &nbsp;|&nbsp; <b>English</b></p>

<div align="center">

<h1>
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset=".github/readme/penbrim-dark.svg">
    <img src=".github/readme/penbrim.svg" width="308" alt="Penbrim">
  </picture>
</h1>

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

<img src=".github/readme/banner-en.webp" width="100%" alt="Handwritten notes on a refrigeration lecture slide">

<p align="center"><sub>The app is free and has no ads. AI features use your own ChatGPT account or an API key for a service such as OpenAI, Claude or Gemini.</sub></p>

<br>

## Quick start

You can read PDFs and write notes offline without an account.

1. Choose **Import PDF** in the library to open a handout. For blank paper, tap **＋** in the lower right.
2. Select the pen and tap it again to change the colour or width. Drag the six dots to move the toolbar out of your writing hand’s way.
3. Bookmark a page to revisit it later. Touch and hold the bookmark button to see all your saved pages.

[Write and navigate](https://jhks24.github.io/penbrim/en/#write) · [Ask about a diagram](https://jhks24.github.io/penbrim/en/#ask) · [Translate a page](https://jhks24.github.io/penbrim/en/#translate) · [Record and transcribe](https://jhks24.github.io/penbrim/en/#record) · [Review terms](https://jhks24.github.io/penbrim/en/#review) · [Sync with Mac](https://jhks24.github.io/penbrim/en/#mac)

## Features

### Write right on the printed page

Switch between pen, highlighter, shapes and eraser from the toolbar. Handwritten formulas stay exactly as you wrote them, and you can lasso your writing and memos to move them to another page.

<img src="docs/shots/en/write-zoom.webp" width="100%" alt="A lecture page on the coefficient of performance: printed COP formulas with a blue underline, a red box and a star, and handwritten working beside them">

### Ask about exactly what you see

Touch and hold the AI button and choose **Ask about an area**. Select a chart, including its axes and legend, and ask “What does the point where the two curves cross mean?” The answer and follow-up questions stay beside your notes.

Tap a quick question to request a summary, solution or correction. To edit a question before sending it, tap its pencil.

<img src="docs/shots/en/ask-1.webp" width="100%" alt="A P-h chart framed by a selection box, with Explain this area, Ask your own, Read text and Handwriting to text buttons below">

<p align="center">
  <img src="docs/shots/en/ask-2.webp" width="44%" alt="The quick question list: Summarize, Translate, Explain simply, Key points, Solve, Proofread and Quiz">
  &nbsp;&nbsp;
  <img src="docs/shots/en/ask-3.webp" width="44%" alt="The AI panel answering why the expansion valve is a vertical line, with a formula">
</p>

<details>
<summary>Move, hide or bring back the Tutor icon</summary>

Enable **Tutor** under **Settings → Per-task models**. Drag the graduation cap to move it or touch and hold to hide it. To bring it back, open **More → Show Tutor icon** in the note.

</details>

### Bring your own AI

Choose a service under **Settings → AI connections → Add connection**, then select a model for each job under **Per-task models**.

| How you connect | Services |
| --- | --- |
| Sign in with an account | ChatGPT |
| API key | OpenAI, Claude, Gemini, DeepSeek, OpenRouter |
| Your own computer | A model server you run |

Your device encrypts saved credentials. Check which notes and screen content you are including before sending a question.

<p align="center"><img src="docs/shots/en/connect.webp" width="52%" alt="The Add AI connection dialog: ChatGPT account, OpenAI API, Claude API, Gemini API, DeepSeek, OpenRouter"></p>

### Compare a translation with the original (beta)

1. Touch and hold the AI button in the toolbar and select **Show page translated**.
2. For a Korean handout, set **Translate into → English**, choose a service and tap **Turn on**. Penbrim places translated text over the words it recognises. You can change the language or service later under **AI → Translation settings**.
3. Tap the translation button beside the title to return to the original. To read or copy the translated passages together, open the AI menu and select **Show the full translation**.

On a PDF, Penbrim looks at text size, colour and weight to match the original. Handwriting stays on top. If a passage will not fit, the original stays visible and you can read it under **Show the full translation**. Check technical terms, equations and small print against the original.

| Original | Translation |
| --- | --- |
| ![A Korean slide on heat transfer with a handwritten red underline and check mark](docs/shots/en/translate-origin.png) | ![English text about heat transfer on the same slide with the red ink in place](docs/shots/en/translate-translated.png) |

[Compare the same page](https://jhks24.github.io/penbrim/en/#translate)

### Mark what you'll come back to

Stick a memo on any page, and open bookmarked pages straight from the list. A memo can change colour or fold away.

<p align="center">
  <img src="docs/shots/en/memo.webp" width="54%" alt="A yellow memo titled On the exam next to handwritten working">
  &nbsp;&nbsp;
  <img src="docs/shots/en/bookmarks.webp" width="40%" alt="The bookmark list: Page 3, Page 4 On the exam, Page 5">
</p>

### Record while you write

Tap the microphone at the top of a note to record while you write. Use **Dictation** to capture spoken words as text or **API transcription** to send audio to your chosen service. **Catch up** sends the transcript and your current screen to your connected AI for an explanation. Choose **Find place** to locate the page being discussed.

<img src="docs/shots/en/recording-1280.webp" width="100%" alt="A lecture page while recording, with time, Find place, Memo, Dictation, API transcription and Catch up in the top bar">

- **Transcription service** · Choose OpenAI, Groq or a compatible API and set the model. The chosen service processes the recording and may charge for usage.
- **A Mac on your network** · On the Mac, enable live tablet transcription in **Settings → Per-task models**. Enter its connection code on the tablet. Processing speech on the Mac requires macOS 26 or later and a supported language model.

### Build a vocabulary list from your transcript

Open **＋ → Vocabulary and dictation history** at the top of a note. You can correct a term and still see exactly what the speech recogniser heard.

1. **Review** · Open a suggestion and compare what you heard with the term you want to keep. You can correct a technical term and add its equivalent in another language.
2. **Saved** · Save the word and its meaning. Look it up on Wikidata, then insert the definition and source you need into your note.
3. **History** · Select an entry and choose **Edit reviewed text**. The original and revisions stay together. **Export all history** saves this note’s records as JSON.

Automatic lookup is optional for each note. When enabled, it sends up to six suggested terms per new dictation entry to Wikidata.

### Pick up your tablet notes on the Mac

Pair once on the same Wi-Fi to open notes and recordings and edit vocabulary and transcripts on either device. Moving a note to Trash or restoring it syncs too.

1. **Start on your Mac** · Open **Settings → Backup and sync → Connect a tablet**. Check the local network and incoming connection prompts for Penbrim.
2. **Scan the QR code** · Open **Settings → Backup & sync** on the tablet and scan the code shown on the Mac. You can also type the code. Keep it private.
3. **Check your changes** · Keep Penbrim running on the Mac and tap **Sync now** on the tablet. Offline edits stay on the device until you reconnect.

Across networks, keep the Mac awake and use a private VPN that lets the devices reach each other.

AI credential sharing starts off. Approve it separately on both devices if you want to share supported sign-ins and keys.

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

The app checks public GitHub releases and verifies the installer signature. On the Mac, choose Install and relaunch. Android may request confirmation depending on device settings. [Release history](https://github.com/JHKS24/penbrim/releases)

**Galaxy Tab**

1. Download the APK in the tablet's browser.
2. When asked, allow that browser to install apps.
3. Tap the downloaded file again to install.

<details>
<summary>If installation is blocked</summary>
<br>

This APK is distributed directly on GitHub. If your device shows a security warning, check the download source and SHA-256. Managed devices may restrict installation.

</details>

**Mac**

1. Open the zip and move Penbrim to your Applications folder.
2. Open Penbrim.

<details>
<summary>If macOS stops it the first time</summary>
<br>

The Mac app uses a local code-signing certificate and has no Apple notarization. macOS may block it at first launch. Verify the source and the file before following [Apple’s guide to opening apps safely](https://support.apple.com/en-us/102445).

</details>

<br>

## FAQ

<details>
<summary><b>Can I translate without internet access?</b></summary>

Select **On this device (free)** and download the language model before you go offline. Google Translate (online) and AI services receive the recognised text when you choose them.

</details>

<details>
<summary><b>How does a folder backup differ from sync?</b></summary>

Direct sync exchanges edits between devices. A folder backup keeps a separate copy for recovery on the Mac. The tablet can also connect to WebDAV.

</details>

<details>
<summary><b>What if changes have not appeared yet?</b></summary>

Check that the Mac is awake and running Penbrim. On the tablet, check automatic sync and the wait after typing under **Backup & sync**. Close the note on both devices and tap **Sync now**.

</details>

<details>
<summary><b>Is it really free?</b></summary>
<br>

Yes. The app is free and has no ads. Your AI or transcription provider may charge for usage under your plan.

</details>

<details>
<summary><b>Where are my notes kept?</b></summary>
<br>

Notes live on your device. You can turn on direct Mac sync, folder backups or WebDAV on Android. [Privacy policy](https://jhks24.github.io/penbrim/en/privacy.html)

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

Direct sync works without a Google account. Sign in to Google Drive for desktop only if you want to keep backup copies there.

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

The Mac build was tested with Xcode 27.2.

```bash
cd mac && ./build-app.sh
```

### Backup and restore

Choose a private backup folder on the Mac. If you use Google Drive for desktop, you can choose a folder it syncs. Copies have no separate backup encryption. On a new Mac, use Import to select the Penbrim Backup folder and bring in missing notes.

Direct sync works without a Google Cloud project or an OAuth client file.

<br>

## License

The app code is under the [MIT License](LICENSE). The third-party components below keep their own licenses.

The pen, eraser and search buttons use [Lucide icons, including designs based on Feather](app/src/main/assets/licenses/Lucide-LICENSE.txt). On Android and Mac, open **Settings → Advanced → Icon licenses** to read the ISC and MIT notices offline.

- [KaTeX, markdown-it, mermaid and other answer view libraries](app/src/main/assets/answer/THIRD-PARTY-LICENSES.txt)
- [SwiftMath](mac/Vendor/SwiftMath/LICENSE) and [Latin Modern Math font](mac/Vendor/SwiftMath/Sources/SwiftMath/mathFonts.bundle/GUST-FONT-LICENSE.txt) on the Mac
- [JLaTeXMath](app/src/main/assets/licenses/JLaTeXMath.txt), [NoteKonverter](app/src/main/assets/licenses/NoteKonverter.txt), [ZXing](app/src/main/assets/licenses/ZXing.txt)
