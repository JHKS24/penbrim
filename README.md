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

## 빠른 시작

PDF를 읽고 필기하는 데는 계정이나 인터넷 연결이 필요하지 않습니다.

1. 서재에서 **PDF 가져오기**를 눌러 강의 자료를 엽니다. 빈 페이지에 쓰려면 오른쪽 아래 **＋**를 누르세요.
2. 도구 막대에서 펜을 고르고 한 번 더 누르면 굵기와 색을 바꿀 수 있습니다. 도구 막대의 점 여섯 개를 끌어 쓰는 손에 맞춰 옮기세요.
3. 책갈피를 눌러 복습할 쪽을 표시하세요. 길게 누르면 표시해 둔 쪽을 모아 볼 수 있습니다.

[필기와 페이지 이동](https://jhks24.github.io/penbrim/#write) · [AI에 질문](https://jhks24.github.io/penbrim/#ask) · [화면 번역](https://jhks24.github.io/penbrim/#translate) · [녹음과 전사](https://jhks24.github.io/penbrim/#record) · [단어장과 교정](https://jhks24.github.io/penbrim/#review) · [Mac 동기화](https://jhks24.github.io/penbrim/#mac)

## 기능

### 인쇄된 자료 위에 바로 씁니다

펜, 형광펜, 도형, 지우개를 위쪽 도구 막대에서 바로 바꿉니다. 손으로 쓴 수식도 종이에 쓴 그대로 남고, 올가미로 고른 필기와 메모는 다른 쪽으로 옮길 수 있습니다.

<img src="docs/shots/ko/write-zoom.webp" width="100%" alt="성능계수 강의 쪽. 인쇄된 COP 식에 파란 밑줄과 빨간 상자, 별표가 있고, 오른쪽에 손으로 쓴 풀이">

### 모르는 부분을 보이는 그대로 묻습니다

노트에서 AI 버튼을 길게 누른 뒤 **범위 골라 묻기**를 선택하세요. 그래프의 축과 범례까지 함께 골라 “두 곡선이 만나는 점은 무슨 뜻이야?”라고 물어보세요. 답과 후속 질문은 노트 옆 대화창에 남습니다.

빠른 질문을 누르면 요약, 풀이, 교정 등을 바로 요청할 수 있습니다. 질문을 먼저 고치려면 옆의 연필을 누르세요.

<img src="docs/shots/ko/ask-1.webp" width="100%" alt="P-h 선도 그래프를 네모 틀로 고르고, 아래에 이 범위 설명, 직접 묻기, 글자 읽기, 필기를 텍스트로 단추가 뜬 화면">

<p align="center">
  <img src="docs/shots/ko/ask-2.webp" width="44%" alt="빠른 질문 목록. 요약, 번역, 쉽게 설명, 핵심 정리, 문제 풀이, 교정, 퀴즈">
  &nbsp;&nbsp;
  <img src="docs/shots/ko/ask-3.webp" width="44%" alt="팽창밸브가 왜 수직선인지 묻고 수식이 들어간 답을 받은 AI 창">
</p>

<details>
<summary>과외 아이콘을 옮기거나 숨기려면</summary>

**설정 → 기능별 모델 → 과외 선생**에서 켜면 노트에 학사모가 나타납니다. 아이콘을 끌어 옮기거나 길게 눌러 숨기세요. 다시 꺼내려면 노트의 **더 보기 → 과외 아이콘 표시**를 선택하세요.

</details>

### 내 AI를 연결합니다

**설정 → AI 연결 → 연결 추가**에서 연결 방법을 고르고, **기능별 모델**에서 질문이나 전사에 쓸 모델을 선택하세요.

| 연결 방법 | 서비스 |
| --- | --- |
| 계정으로 로그인 | ChatGPT |
| API 키 | OpenAI, Claude, Gemini, DeepSeek, OpenRouter |
| 내 컴퓨터 | 직접 띄운 모델 서버 |

키와 로그인 정보는 기기에 암호화해 저장합니다. 질문을 보내기 전에 함께 보낼 화면과 노트를 확인하세요.

<p align="center"><img src="docs/shots/ko/connect.webp" width="52%" alt="AI 연결 추가 창. ChatGPT 계정, OpenAI API, Claude API, Gemini API, DeepSeek, OpenRouter"></p>

### 원문과 번역을 같은 쪽에서 비교하세요 (베타)

1. 도구 막대에서 AI 버튼을 길게 누르고 **화면 번역해서 보기**를 선택하세요.
2. 처음에는 번역할 언어와 서비스를 고른 다음 **켜기**를 누릅니다. 인식한 글 위에 번역문이 표시됩니다. 나중에 바꾸려면 AI 버튼을 길게 누르고 **번역 언어 및 서비스**를 선택하세요.
3. 원문을 보려면 제목 옆 번역 버튼을 누르세요. 번역이 끝나면 AI 메뉴의 **번역문 전체 보기**에서 글을 모아 읽거나 복사할 수 있습니다.

PDF에서 제목과 본문의 크기, 글자의 색과 굵기를 읽어 번역문에 반영합니다. 필기는 원래 위치에 남습니다. 번역문이 들어갈 자리가 부족하면 원문을 남겨 둡니다. 이때는 **번역문 전체 보기**에서 읽을 수 있습니다. 전문 용어와 수식, 작은 글씨는 원문과 대조하세요.

| 원문 | 번역 |
| --- | --- |
| ![영어 히트펌프 강의에 빨간색으로 밑줄을 긋고 첫 번째 항목에 체크한 화면](docs/shots/ko/translate-origin.png) | ![히트펌프의 작동 원리와 냉동 사이클을 한국어로 읽는 화면. 원래 위치에 빨간 필기가 보입니다.](docs/shots/ko/translate-translated.png) |

[같은 쪽의 원문과 번역](https://jhks24.github.io/penbrim/#translate)

### 다시 볼 곳은 표시해 둡니다

쪽마다 메모를 붙이고, 북마크한 쪽은 목록에서 바로 엽니다. 메모는 색을 바꾸거나 접어 둘 수 있습니다.

<p align="center">
  <img src="docs/shots/ko/memo.webp" width="54%" alt="시험 포인트라는 제목의 노란 메모가 성능계수 풀이 옆에 붙은 화면">
  &nbsp;&nbsp;
  <img src="docs/shots/ko/bookmarks.webp" width="40%" alt="3쪽, 4쪽 시험 포인트, 5쪽이 나열된 북마크 목록">
</p>

### 녹음하면서 필기합니다

필기 중 위쪽 마이크를 누르면 녹음이 시작됩니다. **받아쓰기**로 말한 내용을 글로 남기거나, **API 전사**로 녹음을 지정한 서비스에 보낼 수 있습니다. **놓친 부분**을 누르면 전사한 글과 현재 화면을 연결한 AI에 보내 설명을 요청합니다. **위치 보기**로 설명에 해당하는 쪽을 찾아보세요.

<img src="docs/shots/ko/recording-1280.webp" width="100%" alt="녹음 중인 강의 쪽. 위쪽 막대에 녹음 시간, 위치 보기, 메모, 받아쓰기, API 전사, 놓친 부분 단추">

- **외부 전사 서비스** · OpenAI, Groq 또는 호환 API의 주소와 모델을 설정하세요. 선택한 서비스가 녹음 파일을 처리하며 사용량에 따라 비용이 들 수 있습니다.
- **같은 네트워크의 Mac** · Mac의 **설정 → 기능별 모델**에서 태블릿 실시간 전사를 켠 뒤 태블릿에서 연결 코드를 입력하세요. Mac에서 음성을 처리하려면 macOS 26 이상과 지원하는 언어 모델이 필요합니다.

### 받아쓴 문장을 단어장으로 옮기세요

노트 상단의 **＋ → 단어장과 받아쓰기 기록**을 여세요. 잘못 들은 단어를 바로잡고, 교정 전의 문장도 다시 확인할 수 있습니다.

1. **검토** · 후보를 눌러 들린 표현과 저장할 단어를 비교합니다. 예를 들어 ‘연력학’을 ‘열역학’으로 고치고 영어 표현을 덧붙입니다.
2. **단어장** · 확인한 용어와 뜻을 저장합니다. Wikidata에서 관련 지식을 찾고, 필요한 뜻과 출처를 노트에 넣을 수 있습니다.
3. **기록** · 항목을 열고 **교정본 수정**을 누르세요. 원문과 수정 이력이 남습니다. **전체 기록 저장**으로 이 노트의 기록을 JSON 파일로 내보냅니다.

자동 검색은 기본으로 꺼져 있습니다. 켜면 새 받아쓰기 기록에서 용어 후보를 최대 6개까지 Wikidata에 보냅니다.

### 태블릿에서 쓴 노트를 맥에서 이어 봅니다

같은 Wi-Fi에서 Mac과 태블릿을 한 번 연결하면 필기와 녹음을 두 기기에서 열고, 단어장과 받아쓰기 기록을 어느 쪽에서든 고칠 수 있습니다. 휴지통으로 옮기거나 복원한 상태도 동기화됩니다.

1. **Mac에서 연결 준비** · **설정 → 백업 및 동기화 → 태블릿 연결**을 켜세요. 직접 연결에 필요한 로컬 네트워크와 들어오는 연결 권한을 확인합니다.
2. **태블릿에서 QR 코드 스캔** · **설정 → 백업 및 동기화 → Mac 직접 연결**에서 Mac의 QR 코드를 스캔하세요. 연결 코드는 다른 사람에게 보여 주지 마세요. 카메라를 쓸 수 없으면 **코드 입력**을 선택합니다.
3. **변경 내용 확인** · Mac에서 펜브림을 열어 두고 태블릿에서 **지금 동기화**를 누르세요. 연결이 끊겨도 편집 내용은 기기에 저장되고 다음에 연결되면 반영됩니다.

다른 Wi-Fi에서 동기화하려면 두 기기가 서로 통신할 수 있는 개인 VPN을 연결하고 Mac을 깨어 있는 상태로 두세요.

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
<summary><b>인터넷 없이 번역할 수 있나요?</b></summary>

처음 번역할 때 **이 기기에서 (무료)**를 선택하고 필요한 언어 모델을 미리 받으세요. **Google 번역 (온라인)**과 연결한 AI를 선택하면 인식한 글이 해당 서비스로 전송됩니다.

</details>

<details>
<summary><b>Mac 연결과 폴더 백업은 어떻게 다른가요?</b></summary>

Mac 직접 연결은 두 기기에서 고친 내용을 주고받습니다. 폴더 백업은 Mac이 선택한 폴더에 복구용 사본을 남깁니다. 태블릿에서 WebDAV 서버도 사용할 수 있습니다.

</details>

<details>
<summary><b>태블릿에서 바꾼 내용이 바로 보이지 않으면요?</b></summary>

Mac이 깨어 있고 펜브림이 실행 중인지 확인하세요. 태블릿의 **백업 및 동기화**에서 자동 동기화와 입력 후 대기 시간을 확인하고, 양쪽에서 노트를 닫은 뒤 **지금 동기화**를 누르세요.

</details>

<details>
<summary><b>정말 무료인가요?</b></summary>
<br>

네. 앱은 무료이고 광고도 없습니다. AI 기능을 쓰면 연결한 서비스의 요금제에 따라 별도 비용이 들 수 있습니다.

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

펜, 지우개, 검색 버튼에는 [Lucide 아이콘과 Feather에서 가져온 도안](app/src/main/assets/licenses/Lucide-LICENSE.txt)을 사용합니다. Android와 Mac의 **설정 → 고급 설정 → 아이콘 라이선스**에서 인터넷 없이 ISC와 MIT 고지 원문을 읽을 수 있습니다.

- KaTeX, markdown-it, mermaid 등 [답변 표시 라이브러리](app/src/main/assets/answer/THIRD-PARTY-LICENSES.txt)
- Mac의 [SwiftMath](mac/Vendor/SwiftMath/LICENSE)와 [Latin Modern Math 글꼴](mac/Vendor/SwiftMath/Sources/SwiftMath/mathFonts.bundle/GUST-FONT-LICENSE.txt)
- [JLaTeXMath](app/src/main/assets/licenses/JLaTeXMath.txt), [NoteKonverter](app/src/main/assets/licenses/NoteKonverter.txt), [ZXing](app/src/main/assets/licenses/ZXing.txt)
