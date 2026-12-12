<p align="right"><b>한국어</b> &nbsp;|&nbsp; <a href="README.en.md">English</a></p>

<div align="center">

<img src="docs/icon.svg" width="96" height="96" alt="Penbrim">

# Penbrim

### 강의는 PDF 위에서, 질문은 그 자리에서.

갤럭시 탭에서 S Pen으로 강의 자료에 쓰고, 막히는 부분은 보이는 그대로 AI에게 물어봅니다.<br>
같은 노트를 맥에서도 이어 봅니다.

<br>

<a href="https://github.com/JHKS24/penbrim/releases/latest/download/Penbrim.apk"><img src=".github/readme/download-android.png" width="241" alt="Android APK 다운로드"></a>
&nbsp;
<a href="https://github.com/JHKS24/penbrim/releases/latest/download/Penbrim-Mac.zip"><img src=".github/readme/download-mac.png" width="253" alt="Mac용 다운로드 (.zip)"></a>

<a href="https://github.com/JHKS24/penbrim/releases/latest"><img alt="최신 버전" src="https://img.shields.io/github/v/release/JHKS24/penbrim?style=flat-square&label=%EB%B2%84%EC%A0%84&color=364d9b"></a>
<a href="LICENSE"><img alt="MIT 라이선스" src="https://img.shields.io/github/license/JHKS24/penbrim?style=flat-square&label=%EB%9D%BC%EC%9D%B4%EC%84%A0%EC%8A%A4&color=364d9b"></a>
<img alt="Android 13 이상" src="https://img.shields.io/badge/Android-13%20%EC%9D%B4%EC%83%81-262626?style=flat-square&logo=android&logoColor=white">
<img alt="macOS 14 이상" src="https://img.shields.io/badge/macOS-14%20%EC%9D%B4%EC%83%81-262626?style=flat-square&logo=apple&logoColor=white">

[사이트](https://jhks24.github.io/penbrim/) &nbsp;|&nbsp; [기능](#기능) &nbsp;|&nbsp; [내려받기](#내려받기와-설치) &nbsp;|&nbsp; [자주 묻는 질문](#자주-묻는-질문) &nbsp;|&nbsp; [직접 빌드하기](#직접-빌드하기)

</div>

<br>

<img src=".github/readme/banner.webp" width="100%" alt="같은 강의 노트를 갤럭시 탭과 맥에서 연 모습. 냉동 사이클 강의 PDF에 펜으로 밑줄과 동그라미, 화살표를 긋고 h = const라고 썼다">

<p align="center"><sub>앱은 무료이고 광고가 없습니다. AI 기능은 내 ChatGPT 계정이나 OpenAI, Claude, Gemini 같은 서비스의 API 키로 씁니다.</sub></p>

<br>

## 기능

### 인쇄된 자료 위에 바로 씁니다

펜, 형광펜, 도형, 지우개를 위쪽 도구 막대에서 바로 바꿉니다. 손으로 쓴 수식도 종이에 쓴 그대로 남고, 올가미로 고른 필기와 메모는 다른 쪽으로 옮길 수 있습니다.

<img src="docs/shots/ko/write-zoom.webp" width="100%" alt="성능계수 강의 쪽. 인쇄된 COP 식에 파란 밑줄과 빨간 상자, 별표가 있고, 오른쪽에 손으로 쓴 풀이">

### 모르는 부분을 보이는 그대로 묻습니다

그래프든 식이든, 네모로 고른 부분을 보고 답합니다. 요약, 번역, 쉽게 설명, 핵심 정리, 문제 풀이, 교정, 퀴즈 같은 빠른 질문은 누르면 바로 보내고, 연필을 누르면 문구를 고쳐서 보낼 수 있습니다. 답은 수식까지 정리돼 노트 옆 창에 남아 다시 열어 볼 수 있습니다.

<img src="docs/shots/ko/ask-1.webp" width="100%" alt="P-h 선도 그래프를 네모 틀로 고르고, 아래에 이 범위 설명, 직접 묻기, 글자 읽기, 필기를 텍스트로 단추가 뜬 화면">

<p align="center">
  <img src="docs/shots/ko/ask-2.webp" width="44%" alt="빠른 질문 목록. 요약, 번역, 쉽게 설명, 핵심 정리, 문제 풀이, 교정, 퀴즈">
  &nbsp;&nbsp;
  <img src="docs/shots/ko/ask-3.webp" width="44%" alt="팽창밸브가 왜 수직선인지 묻고 수식이 들어간 답을 받은 AI 창">
</p>

> [!NOTE]
> 다음 업데이트에 프롬프트 관리 창이 들어갑니다. 자주 쓰는 질문 문구를 직접 만들고 한곳에서 정리할 수 있게 됩니다.

### 내 AI를 연결합니다

ChatGPT 계정으로 로그인하거나 API 키를 넣습니다. 내 컴퓨터에 띄운 모델 서버도 붙일 수 있습니다. 요금은 연결한 서비스에서 나가고, Penbrim이 따로 받는 돈은 없습니다.

| 연결 방법 | 서비스 |
| --- | --- |
| 계정으로 로그인 | ChatGPT |
| API 키 | OpenAI, Claude, Gemini, DeepSeek, OpenRouter |
| 내 컴퓨터 | 직접 띄운 모델 서버 |

키와 로그인 정보는 기기 안에 암호화해 저장합니다. 질문할 때 고른 화면과 노트만 그 AI로 보냅니다.

<p align="center"><img src="docs/shots/ko/connect.webp" width="52%" alt="AI 연결 추가 창. ChatGPT 계정, OpenAI API, Claude API, Gemini API, DeepSeek, OpenRouter"></p>

### 영어 자료를 한국어로 겹쳐 읽습니다 (베타)

번역을 켜면 쪽의 글이 제자리에서 한국어로 바뀝니다. 원래 글의 크기와 굵기, 색에 맞춰 다시 쓰고, 수식이나 숫자만 있는 줄과 목록 기호는 건드리지 않습니다. 펜으로 쓴 필기는 번역 위에 그대로 보입니다.

<p align="center"><img src="docs/shots/ko/translate-zoom.webp" width="72%" alt="영어 냉동 사이클 강의 쪽을 한국어로 번역해 겹친 화면. 목록 기호와 손글씨 동그라미, 화살표는 그대로 남아 있다"></p>

### 다시 볼 곳은 표시해 둡니다

쪽마다 메모를 붙이고, 북마크한 쪽은 목록에서 바로 엽니다. 메모는 색을 바꾸거나 접어 둘 수 있습니다.

<p align="center">
  <img src="docs/shots/ko/memo.webp" width="54%" alt="시험 포인트라는 제목의 노란 메모가 성능계수 풀이 옆에 붙은 화면">
  &nbsp;&nbsp;
  <img src="docs/shots/ko/bookmarks.webp" width="40%" alt="3쪽, 4쪽 시험 포인트, 5쪽이 나열된 북마크 목록">
</p>

### 녹음하면서 필기합니다

녹음은 끊기지 않고, 필기도 그대로 이어집니다. 잠깐 놓쳤다면 **놓친 부분**을 누르세요. 녹음을 글로 바꾼 내용과 보이는 화면을 AI에 보내, 지금 다루는 내용과 놓친 설명을 알려 줍니다. **위치 보기**를 누르면 지금 설명하는 쪽을 찾아 줍니다.

<img src="docs/shots/ko/recording-1280.webp" width="100%" alt="녹음 중인 강의 쪽. 위쪽 막대에 녹음 시간, 위치 보기, 메모, 받아쓰기, API 전사, 놓친 부분 단추">

<p align="center"><sub>녹음을 글로 바꾸는 데에는 OpenAI API를 씁니다.</sub></p>

### 태블릿에서 쓴 노트를 맥에서 이어 봅니다

Google Drive를 연결하면 같은 노트를 맥에서 열어 읽고, 쓰고, 묻습니다. 원하면 기기에서 암호화한 파일만 Drive에 올립니다.

<table>
  <tr>
    <th>갤럭시 탭</th>
    <th>맥</th>
  </tr>
  <tr>
    <td><img src="docs/shots/ko/tablet.webp" width="400" alt="갤럭시 탭에서 연 냉동 사이클 강의 2쪽과 손글씨"></td>
    <td><img src="docs/shots/ko/mac-1280.webp" width="400" alt="맥의 Penbrim 창에서 연 같은 강의 2쪽. 태블릿에서 쓴 필기가 그대로 보인다"></td>
  </tr>
</table>

<br>

## 내려받기와 설치

| 기기 | 파일 | 필요 |
| --- | --- | --- |
| 갤럭시 탭 (Android) | [**Penbrim.apk**](https://github.com/JHKS24/penbrim/releases/latest/download/Penbrim.apk) | Android 13 이상, 64비트 ARM |
| Mac | [**Penbrim-Mac.zip**](https://github.com/JHKS24/penbrim/releases/latest/download/Penbrim-Mac.zip) | macOS 14 이상, Apple 실리콘 |

설치한 뒤에는 앱이 새 버전을 알려 주고 그대로 업데이트합니다. 모든 버전과 바뀐 점은 [릴리스](https://github.com/JHKS24/penbrim/releases)에 있습니다.

**갤럭시 탭**

1. 태블릿의 브라우저에서 APK를 내려받습니다.
2. 설치를 물으면 그 브라우저의 앱 설치를 허용합니다.
3. 내려받은 파일을 다시 눌러 설치합니다.

<details>
<summary>설치가 막히면</summary>
<br>

갤럭시의 자동 차단(Auto Blocker)이 켜져 있으면 브라우저에서 받은 앱을 설치할 수 없습니다. **설정 > 보안 및 개인정보 보호 > 자동 차단**에서 잠시 끄고 설치한 뒤 다시 켜세요.

</details>

**Mac**

1. zip 파일을 열어 나온 Penbrim을 응용 프로그램 폴더로 옮깁니다.
2. Penbrim을 엽니다.

<details>
<summary>처음 열 때 막히면</summary>
<br>

앱 스토어 밖에서 받은 앱이라 처음 한 번 확인 창이 뜰 수 있습니다. **시스템 설정 > 개인정보 보호 및 보안** 아래쪽에서 **그래도 열기**를 누른 뒤 다시 여세요.

</details>

<br>

## 자주 묻는 질문

<details>
<summary><b>정말 무료인가요?</b></summary>
<br>

네. 앱은 무료이고 광고도 없습니다. AI 기능을 쓰면 연결한 서비스의 요금이 그 계정에 청구됩니다.

</details>

<details>
<summary><b>노트는 어디에 저장되나요?</b></summary>
<br>

기기 안에 저장됩니다. Google Drive를 연결하면 내 Drive의 앱 전용 공간에 백업되고, 맥과 같은 노트를 나눕니다. 암호화를 켜면 기기에서 암호화한 파일만 올라갑니다. 자세한 내용은 [개인정보처리방침](https://jhks24.github.io/penbrim/privacy.html)에 있습니다.

</details>

<details>
<summary><b>어떤 기기에서 쓸 수 있나요?</b></summary>
<br>

Android 13 이상의 태블릿(64비트 ARM)과 macOS 14 이상의 Apple 실리콘 맥입니다. S Pen이 있는 갤럭시 탭에 맞춰 만들었습니다.

</details>

<details>
<summary><b>맥만 있어도 되나요?</b></summary>
<br>

네. 맥에서도 PDF를 가져와 쓰고 물을 수 있습니다.

</details>

<details>
<summary><b>Google 계정이 꼭 있어야 하나요?</b></summary>
<br>

아니요. 한 기기에서만 쓸 때는 필요 없습니다. 맥과 이어 쓰거나 백업하려면 연결하세요.

</details>

<br>

## 직접 빌드하기

| 폴더 | 내용 |
| --- | --- |
| `app/` | 안드로이드 앱 (Kotlin, Android 13 이상) |
| `mac/` | 맥 앱 (Swift, macOS 14 이상, Apple 실리콘) |
| `docs/` | 사이트 |
| `tools/` | 배포 파일 만들기 |

안드로이드는 JDK 17과 Android SDK(compileSdk 36)가 필요합니다.

```bash
./gradlew :app:assembleDebug
```

맥은 Xcode 16 이상이 필요합니다.

```bash
cd mac && ./build-app.sh
```

### Google Drive 동기화

앱은 Drive의 앱 전용 폴더(`drive.appdata`)만 씁니다. 직접 빌드한 앱으로 동기화하려면 Google Cloud 프로젝트에서 Drive API를 켜고 OAuth 클라이언트를 만듭니다.

- **안드로이드**: 유형 Android, 패키지 이름 `kr.penlens.next`(debug 빌드는 `kr.penlens.next.debug`)와 서명 키의 SHA-1
- **맥**: 유형 데스크톱 앱. 받은 JSON을 `mac/oauth-client.json`으로 두고 빌드합니다.

<br>

## 라이선스

앱 코드는 [MIT 라이선스](LICENSE)를 따릅니다. 아래 제3자 구성 요소는 각자의 라이선스를 따릅니다.

- Lucide 아이콘: `Lucide-LICENSE.txt`
- KaTeX, markdown-it, mermaid 등 답 화면 라이브러리: `app/src/main/assets/answer/THIRD-PARTY-LICENSES.txt`
- 맥의 수식 그리기(SwiftMath)와 수식 글꼴: `mac/Vendor/SwiftMath/LICENSE`, `mac/Vendor/SwiftMath/Sources/SwiftMath/mathFonts.bundle/`
- 그 밖의 고지: `app/src/main/assets/licenses/`
