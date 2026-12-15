# 앱 구조와 안정성 메모

## 구성
- **MainActivity (Java)**: WebView로 `assets/index.html`을 띄우고, `window.Native` 브리지 제공.
  - `refresh()`: raw.githubusercontent.com의 `data/lessons.json`을 받아 내부 저장소에 캐시 → `window.onLessons()` 호출.
- **TtsService (Java, 포그라운드 서비스 · mediaPlayback)**: 안드로이드 내장 TextToSpeech로 줄 단위 낭독.
  - 재생 목록은 화면이 만들어 `play(json)`으로 넘김: `{lessons:[{key,title,lines:[{t|p,s,h}]}], index, line, autoNext}`.
  - `t`=읽을 문장, `p`=무음 밀리초(생각할 시간), `s`=섹션 번호, `h`=섹션 제목.
  - 레슨 끝 → 들음 기록(SharedPreferences `heard`) → 3초 카운트다운 → 다음 레슨.
  - MediaSession으로 블루투스/이어폰 재생·일시정지·다음(다음 섹션)·이전(이전 섹션).
  - 오디오 포커스: 내비 안내·전화 등 일시적 손실이면 멈췄다가 자동 재개.
- **index.html**: 목록·본문 보기(marked)·재생 컨트롤. 들음 기록의 원본은 네이티브(SharedPreferences).

## ⚠️ 안정성 확인 포인트
1. **빌드 검증**: 작성 환경에서 Android SDK에 접근할 수 없어 로컬 컴파일 검증을 못 했다. 첫 GitHub Actions 빌드 로그를 반드시 확인.
2. **제조사 절전(삼성 등)**: 화면 꺼짐 시 서비스가 멈추면 배터리 "제한 없음" 설정 필요.
3. **TTS 엔진**: 한국어 음성 데이터가 없으면 오류 배너 → "음성 설정" 버튼.
4. **서명 키**: `android/app/release-shared.keystore`(비밀번호 android)는 공개 저장소에 있다. 개인용 앱이라 업데이트 설치 편의를 위해 커밋했지만, 스토어 배포 시에는 GitHub Secrets로 옮겨야 한다.
5. **데이터 URL**: `main` 브랜치 기준. 브랜치명이 다르면 `MainActivity.DATA_URL` 수정.
6. **GitHub raw 캐시**: 갱신 후 최대 약 5분 지연 가능.
