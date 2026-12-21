<p align="right"><b>한국어</b> &nbsp;|&nbsp; <a href="README.en.md">English</a></p>

<div align="center">

<h1>
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset=".github/readme/penbrim-dark.svg">
    <img src=".github/readme/penbrim.svg" width="308" alt="Penbrim">
  </picture>
</h1>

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

<img src=".github/readme/banner.webp" width="100%" alt="태블릿에서 냉동 사이클 강의 자료에 손으로 쓴 메모와 화살표">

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
> 화면은 예제 강의와 대화로 구성했습니다. 번역 예시는 미리 준비한 번역문을 사용했습니다.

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

<p align="center"><sub>녹음 전사에는 OpenAI, Groq, 호환 서버 또는 같은 네트워크의 Mac을 선택할 수 있습니다. Mac 직접 연결에는 macOS 26 이상과 지원 언어 모델이 필요합니다.</sub></p>

받아쓴 원문과 수정본을 보관하고 한국어와 영어 용어를 단어장에 담습니다. 뜻과 관련 지식은 직접 찾아 붙이거나 노트별 자동 조회를 켠 뒤 검토할 수 있습니다.

### 태블릿에서 쓴 노트를 맥에서 이어 봅니다

같은 Wi-Fi에 연결한 Mac과 태블릿에서 필기, 녹음, 단어장과 받아쓰기 내역을 함께 봅니다. 어느 쪽에서 고쳐도 수정 내역이 반영되고 휴지통 이동과 복원도 동기화됩니다.

Mac의 설정 → 백업 및 동기화에서 태블릿 연결을 켜고, 태블릿에서 같은 메뉴를 열어 QR 코드를 스캔하세요.

Mac에서 Penbrim에 로컬 네트워크와 들어오는 연결을 허용할지 묻는 창이 나타날 수 있습니다. 직접 연결을 사용할 때만 허용하세요. 다른 사람에게 연결 코드를 보여 주지 마세요.

Mac이 켜져 있고 Penbrim을 실행 중이어야 합니다. 다른 Wi-Fi에서는 두 기기가 서로 통신할 수 있는 개인 VPN이 필요합니다. 연결이 끊기면 기기에 저장하고 다음 연결 때 반영합니다.

AI 인증 정보 공유는 기본으로 꺼져 있습니다. 로그인과 키를 주고받으려면 두 기기에서 각각 허용하세요.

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

새 버전이 나오면 앱에서 GitHub 공개 릴리스를 확인하고 설치 파일의 서명을 검증합니다. Mac에서는 ‘설치하고 다시 열기’를 누르세요. Android는 기기 설정에 따라 설치 확인을 요청할 수 있습니다. [릴리스 기록](https://github.com/JHKS24/penbrim/releases)

**갤럭시 탭**

1. 태블릿의 브라우저에서 APK를 내려받습니다.
2. 설치를 물으면 그 브라우저의 앱 설치를 허용합니다.
3. 내려받은 파일을 다시 눌러 설치합니다.

<details>
<summary>설치가 막히면</summary>
<br>

이 APK는 GitHub에서 직접 배포합니다. 보안 경고가 나타나면 출처와 파일의 SHA-256을 확인하세요. 학교나 회사가 관리하는 기기에서는 설치가 제한될 수 있습니다.

</details>

**Mac**

1. zip 파일을 열어 나온 Penbrim을 응용 프로그램 폴더로 옮깁니다.
2. Penbrim을 엽니다.

<details>
<summary>처음 열 때 막히면</summary>
<br>

이 Mac 앱에는 자체 코드 서명이 있으며 Apple 공증을 받지 않았습니다. macOS가 실행을 차단할 수 있습니다. 출처와 파일을 확인한 뒤 [Apple의 앱 안전 안내](https://support.apple.com/ko-kr/102445)를 참고하세요.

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

노트는 기기에 저장됩니다. 원하는 경우에만 Mac 직접 연결, 폴더 백업 또는 태블릿의 WebDAV를 설정하세요. [개인정보처리방침](https://jhks24.github.io/penbrim/privacy.html)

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

Google 계정 없이 Mac과 동기화할 수 있습니다. Google Drive에 사본을 보관할 때만 데스크톱용 Drive에 로그인합니다.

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

Mac 빌드는 Xcode 27.2에서 확인했습니다.

```bash
cd mac && ./build-app.sh
```

### 백업과 복원

Mac의 백업 폴더에서 비공개 폴더를 선택하세요. 데스크톱용 Google Drive를 쓰면 동기화되는 폴더를 고를 수 있습니다. 사본에는 별도 암호화가 적용되지 않습니다. 새 Mac에서는 ‘백업 불러오기’로 Penbrim Backup 폴더를 골라 누락된 노트만 가져올 수 있습니다.

Mac 직접 연결에는 Google Cloud 등록이나 OAuth 설정 파일이 필요 없습니다.

<br>

## 라이선스

앱 코드는 [MIT 라이선스](LICENSE)를 따릅니다. 아래 제3자 구성 요소는 각자의 라이선스를 따릅니다.

- Lucide 아이콘: `Lucide-LICENSE.txt`
- KaTeX, markdown-it, mermaid 등 답 화면 라이브러리: `app/src/main/assets/answer/THIRD-PARTY-LICENSES.txt`
- 맥의 수식 그리기(SwiftMath)와 수식 글꼴: `mac/Vendor/SwiftMath/LICENSE`, `mac/Vendor/SwiftMath/Sources/SwiftMath/mathFonts.bundle/`
- 그 밖의 고지: `app/src/main/assets/licenses/`
